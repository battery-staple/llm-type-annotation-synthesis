package pipeline.stages

import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.config.BuildSection
import pipeline.config.PathsSection
import pipeline.config.ProjectConfig
import pipeline.db.CommitTriageUpdate
import pipeline.db.DiscardedAttemptRecord
import pipeline.db.EvaluationRunRecord
import pipeline.db.RetryEvent
import pipeline.db.StepTrajectoryRecord
import pipeline.db.SubprocessMetricRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.AgentRunResult
import pipeline.ports.AgentRunner
import pipeline.ports.DatabasePort

/**
 * An abstraction session that times out, hits its step cap or exits non-zero
 * without writing `bug_abstraction.md` must fail the stage (uncached), not be
 * stored as a successful abstraction built from stderr or the description.
 */
class AbstractionStageFailureTest {

    private class RecordingDatabase : DatabasePort {
        val discarded = mutableListOf<DiscardedAttemptRecord>()

        override suspend fun recordRunStart(run: EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) = Unit
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun updateCommit(update: CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: RetryEvent) = Unit
        override suspend fun recordSubprocess(metric: SubprocessMetricRecord) = Unit
        override suspend fun recordDiscardedAttempt(record: DiscardedAttemptRecord) {
            discarded += record
        }
        override suspend fun readDiscardedAttempts(
            runId: RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?,
        ): List<DiscardedAttemptRecord> = discarded
    }

    /** Ends the session as scripted, optionally after writing the artifact. */
    private class ScriptedAgent(
        private val artifact: String?,
        private val exitCode: Int = 0,
        private val timedOut: Boolean = false,
        private val stepCapped: Boolean = false,
        private val lastMessage: String? = null,
    ) : AgentRunner {
        override suspend fun runAgent(
            prompt: String,
            cwd: File,
            agentRole: String,
            model: String,
            maxSteps: Int,
            timeoutSeconds: Long,
            seed: Long,
            temperature: Double,
            environment: Map<String, String>,
            onEvent: (suspend (AgentTranscriptEvent) -> Unit)?,
        ): AgentRunResult {
            if (artifact != null) {
                File(cwd, AbstractionStage.ARTIFACT_NAME).writeText(artifact)
            }
            val now = Instant.now().toString()
            val transcript = buildList {
                add(AgentTranscriptEvent(now, AgentEventType.INITIAL_PROMPT, 0, content = prompt))
                add(AgentTranscriptEvent(now, AgentEventType.STEP_FINISH, 1))
                add(AgentTranscriptEvent(now, AgentEventType.STEP_FINISH, 2))
                if (lastMessage != null) add(AgentTranscriptEvent(now, AgentEventType.MESSAGE, 2, content = lastMessage))
            }
            return AgentRunResult(
                exitCode = exitCode,
                stepsCounted = 2,
                transcript = transcript,
                timedOut = timedOut,
                stepCapped = stepCapped,
            )
        }
    }

    private fun context(root: File, db: RecordingDatabase) = RunContext(
        config = ProjectConfig().copy(
            paths = PathsSection(database = root.resolve("db.sqlite").absolutePath),
        ),
        build = BuildSection(),
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("abstraction-failure"),
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = root.resolve("no-repo"),
        casDir = root.resolve("cas"),
        worktreeDir = root.resolve("worktree"),
        agentWorkspaceDir = root.resolve("agent"),
        database = db,
        stepId = "step-abstraction",
        stageName = StageName.ABSTRACTION,
    )

    private val input = AbstractionInput(
        BugContext(
            benchmarkId = BenchmarkId("abstraction", "aaaaaaa"),
            commitHash = CommitHash("a".repeat(40)),
            parentHash = CommitHash("b".repeat(40)),
            commitDiff = "diff --git a/A.java b/A.java\n-int x = 1;\n+int x = 2;\n",
            bugDescription = "DESCRIPTION-FALLBACK",
        ),
    )

    private fun run(agent: ScriptedAgent): Pair<StageResult<BugAbstraction>, RecordingDatabase> = runBlocking {
        val root = kotlin.io.path.createTempDirectory("abstraction-failure").toFile()
        try {
            val db = RecordingDatabase()
            AbstractionStage(agent, AgentStartupRetryConfig(maxRetries = 0, backoffBaseMs = 0))
                .execute(context(root, db), input) to db
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `timed-out session without the artifact fails the stage`() {
        val (result, db) = run(ScriptedAgent(artifact = null, exitCode = 137, timedOut = true, lastMessage = "still thinking about the diff"))
        val failure = assertIs<StageResult.TransientFailure>(result)
        assertEquals("abstraction agent timed out without writing bug_abstraction.md", failure.error.message)
        assertEquals(listOf(StageName.ABSTRACTION.identifier), db.discarded.map { it.stage })
    }

    @Test
    fun `non-zero exit without the artifact fails the stage instead of caching stderr`() {
        val (result, db) = run(ScriptedAgent(artifact = null, exitCode = 1, lastMessage = "stderr:\nprovider error"))
        val failure = assertIs<StageResult.TransientFailure>(result)
        assertEquals("abstraction agent exited with code 1 without writing bug_abstraction.md", failure.error.message)
        assertEquals(1, db.discarded.size)
    }

    @Test
    fun `step-capped session without the artifact fails the stage`() {
        val (result, _) = run(ScriptedAgent(artifact = null, exitCode = 130, stepCapped = true))
        val failure = assertIs<StageResult.TransientFailure>(result)
        assertEquals("abstraction agent hit its step cap without writing bug_abstraction.md", failure.error.message)
    }

    @Test
    fun `blank artifact after a failed session still fails the stage`() {
        val (result, _) = run(ScriptedAgent(artifact = "  \n", exitCode = 1, lastMessage = "stderr:\nboom"))
        assertIs<StageResult.TransientFailure>(result)
    }

    @Test
    fun `artifact written before a timeout is accepted`() {
        val (result, db) = run(ScriptedAgent(artifact = "Off-by-one in an index bound.\n", exitCode = 137, timedOut = true))
        val success = assertIs<StageResult.Success<BugAbstraction>>(result)
        assertEquals("Off-by-one in an index bound.", success.data.invariantText)
        assertTrue(db.discarded.isEmpty())
    }

    @Test
    fun `normal exit without the artifact keeps the last-message fallback`() {
        val (result, db) = run(ScriptedAgent(artifact = null, lastMessage = "Signed comparison in a loop bound."))
        val success = assertIs<StageResult.Success<BugAbstraction>>(result)
        assertEquals("Signed comparison in a loop bound.", success.data.invariantText)
        assertTrue(db.discarded.isEmpty())
    }

    @Test
    fun `normal exit with nothing to use keeps the description fallback`() {
        val (result, _) = run(ScriptedAgent(artifact = null))
        val success = assertIs<StageResult.Success<BugAbstraction>>(result)
        assertEquals("DESCRIPTION-FALLBACK", success.data.invariantText)
    }

    @Test
    fun `session failure names the cause, preferring timeout and step cap over the exit code`() {
        fun result(exit: Int, timedOut: Boolean = false, capped: Boolean = false) =
            AgentRunResult(exitCode = exit, stepsCounted = 1, transcript = emptyList(), timedOut = timedOut, stepCapped = capped)
        assertNull(AbstractionStage.abstractionSessionFailure(result(0)))
        assertEquals("timed out", AbstractionStage.abstractionSessionFailure(result(137, timedOut = true)))
        assertEquals("hit its step cap", AbstractionStage.abstractionSessionFailure(result(137, capped = true)))
        assertEquals("exited with code 2", AbstractionStage.abstractionSessionFailure(result(2)))
    }
}
