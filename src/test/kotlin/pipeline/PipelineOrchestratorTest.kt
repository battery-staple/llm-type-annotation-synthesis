package pipeline

import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.cas.CasEngine
import pipeline.config.CacheSection
import pipeline.config.ProjectConfig
import pipeline.config.StageRetrySection
import pipeline.db.CommitTriageUpdate
import pipeline.db.DiscardedAttemptRecord
import pipeline.db.EvaluationRunRecord
import pipeline.db.RetryEvent
import pipeline.db.StepTrajectoryRecord
import pipeline.db.SubprocessMetricRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.DatabasePort
import pipeline.stages.AgentEventType
import pipeline.stages.AgentTranscriptEvent
import pipeline.stages.ArtifactsManifest
import pipeline.stages.BenchmarkId
import pipeline.stages.CasKey
import pipeline.stages.CommitHash
import pipeline.stages.DiscardReason
import pipeline.stages.EvalVerdict
import pipeline.stages.Fqcn
import pipeline.stages.IngestionInput
import pipeline.stages.IngestionWorktree
import pipeline.stages.ManifestTriageInput
import pipeline.stages.PipelineStage
import pipeline.stages.RunContext
import pipeline.stages.RunId
import pipeline.stages.StageName
import pipeline.stages.StageResult
import pipeline.stages.StageUnmeteredSteps
import pipeline.stages.TestCoordinate
import pipeline.stages.TokenUsage
import pipeline.util.Hashing

class PipelineOrchestratorTest {

    private class RecordingDatabase : DatabasePort {
        val runs = mutableListOf<EvaluationRunRecord>()
        val steps = mutableListOf<StepTrajectoryRecord>()
        val finished = mutableListOf<Pair<RunId, String>>()
        override suspend fun recordRunStart(run: EvaluationRunRecord) { runs += run }
        override suspend fun recordStep(step: StepTrajectoryRecord) { steps += step }
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) = Unit
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) { finished += runId to status }
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun updateCommit(update: CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: RetryEvent) = Unit
        override suspend fun recordSubprocess(metric: SubprocessMetricRecord) = Unit
        override suspend fun recordDiscardedAttempt(record: DiscardedAttemptRecord) = Unit
        override suspend fun readDiscardedAttempts(
            runId: RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?
        ): List<DiscardedAttemptRecord> = emptyList()
    }

    private class FakeStage<TIn, TOut>(
        override val stageName: StageName,
        private val body: suspend (RunContext, TIn) -> StageResult<TOut>
    ) : PipelineStage<TIn, TOut> {
        var seenRepoId: String? = null
            private set

        override fun computeCacheKey(ctx: RunContext, input: TIn): CasKey =
            CasKey.fromHex("a".repeat(64))

        override suspend fun execute(ctx: RunContext, input: TIn): StageResult<TOut> {
            seenRepoId = ctx.repoId
            return body(ctx, input)
        }

        override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): TOut? = null
    }

    private fun success(data: Any, stage: StageName): StageResult.Success<Any> =
        StageResult.Success(
            data,
            CasKey.fromHex("b".repeat(64)),
            ArtifactsManifest(stage, CasKey.fromHex("b".repeat(64)), createdAt = Instant.now().toString()),
        )

    private fun fixture(
        root: File,
        database: RecordingDatabase,
        ingestion: FakeStage<IngestionInput, IngestionWorktree>,
        triage: FakeStage<ManifestTriageInput, pipeline.stages.VerifiedSample>,
        stopAfter: StageName? = StageName.TRIAGE
    ): Pair<PipelineOrchestrator, pipeline.stages.BenchmarkEntry> {
        val config = ProjectConfig(
            stage = StageRetrySection(attempts = 1),
            cache = CacheSection(enabled = false),
        )
        val entry = pipeline.stages.BenchmarkEntry(
            benchmarkId = BenchmarkId.of("demo", CommitHash("a".repeat(40))),
            repoUrl = root.resolve("repo").path,
            commitHash = CommitHash("a".repeat(40)),
            parentHash = CommitHash("b".repeat(40)),
            regressionTest = TestCoordinate(Fqcn("demo.AppTest"), "testFix"),
            description = "bug",
            repoIdentity = "https://example.com/demo.git"
        )
        fun <TIn, TOut> unreachable(name: StageName): FakeStage<TIn, TOut> =
            FakeStage(name) { _, _ -> error("$name must not run in this test") }
        val orchestrator = PipelineOrchestrator(
            ingestion = ingestion,
            triage = triage,
            synthesis = unreachable(StageName.SYNTHESIS),
            application = unreachable(StageName.APPLICATION),
            repair = unreachable(StageName.REPAIR),
            verification = unreachable(StageName.VERIFICATION),
            cas = CasEngine(File(root, "cas"), false),
            database = database,
            config = config,
            stopAfter = stopAfter
        )
        return orchestrator to entry
    }

    private fun unmeteredTranscript() = listOf(
        AgentTranscriptEvent(
            timestamp = "2026-01-01T00:00:00Z",
            eventType = AgentEventType.STEP_START,
            turnIndex = 1
        ),
        AgentTranscriptEvent(
            timestamp = "2026-01-01T00:00:01Z",
            eventType = AgentEventType.STEP_START,
            turnIndex = 2
        ),
        AgentTranscriptEvent(
            timestamp = "2026-01-01T00:00:02Z",
            eventType = AgentEventType.STEP_FINISH,
            turnIndex = 2,
            tokenUsage = TokenUsage(10, 5, 15),
            latencyMs = 12L
        ),
    )

    @Test
    fun `a terminal stage outcome closes the step and records invalid_annotation`() = runBlocking {
        val root = Files.createTempDirectory("orchestrator-terminal-").toFile()
        try {
            val database = RecordingDatabase()
            val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { _, _ ->
                throw pipeline.stages.StageTerminalException(
                    pipeline.stages.StageTerminalException.INVALID_ANNOTATION,
                    "application emitted a malformed declaration",
                )
            }
            val triage = FakeStage<ManifestTriageInput, pipeline.stages.VerifiedSample>(StageName.TRIAGE) { _, _ ->
                error("triage must not run after a terminal stage outcome")
            }
            val (orchestrator, entry) = fixture(root, database, ingestion, triage, stopAfter = null)
            val outcome = orchestrator.runSingleSample(entry, 0)

            assertEquals(listOf(outcome.runId to "invalid_annotation"), database.finished)
            val step = database.steps.last { it.stepName == StageName.INGESTION.identifier }
            assertEquals(false, step.success)
            assertEquals("application emitted a malformed declaration", step.compilerDiagnostics)
            assertNotNull(step.completedAt)
            val summary = outcome.result.verificationSummaryFile.readText()
            assertTrue(summary.contains("\"outcome_kind\": \"invalid_annotation\""), summary)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `computed repo id is passed into RunContext and stored on the run`() = runBlocking {
        val root = Files.createTempDirectory("orchestrator-repo-id-").toFile()
        try {
            val database = RecordingDatabase()
            var captured: RunContext? = null
            val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { ctx, input ->
                captured = ctx
                @Suppress("UNCHECKED_CAST")
                success(
                    IngestionWorktree(input.commitHash, input.parentHash, root.resolve("wt")),
                    StageName.INGESTION
                ) as StageResult<IngestionWorktree>
            }
            val triage = FakeStage<ManifestTriageInput, pipeline.stages.VerifiedSample>(StageName.TRIAGE) { _, _ ->
                throw AssertionError("triage must not run when stop-after is ingestion")
            }
            val (orchestrator, entry) = fixture(root, database, ingestion, triage, stopAfter = StageName.INGESTION)
            orchestrator.runSingleSample(entry, 0)

            val expected = "repo-" + Hashing.sha256(entry.repoIdentity).take(12)
            assertEquals(expected, database.runs.single().repoId)
            assertEquals(expected, captured?.repoId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `successful stage records unmetered steps from its agent runs`() = runBlocking {
        val root = Files.createTempDirectory("orchestrator-unmetered-").toFile()
        try {
            val database = RecordingDatabase()
            val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { _, input ->
                @Suppress("UNCHECKED_CAST")
                success(
                    IngestionWorktree(input.commitHash, input.parentHash, root.resolve("wt")),
                    StageName.INGESTION
                ) as StageResult<IngestionWorktree>
            }
            val triage = FakeStage<ManifestTriageInput, pipeline.stages.VerifiedSample>(StageName.TRIAGE) { ctx, _ ->
                StageUnmeteredSteps.add(ctx.runId, ctx.stepId, 2)
                val patch = root.resolve("test.patch").apply { writeText("patch") }
                @Suppress("UNCHECKED_CAST")
                success(
                    pipeline.stages.VerifiedSample(
                        pipeline.stages.BenchmarkId.of("demo", CommitHash("a".repeat(40))),
                        CommitHash("a".repeat(40)),
                        CommitHash("b".repeat(40)),
                        TestCoordinate(Fqcn("demo.AppTest"), "testFix"),
                        patch
                    ),
                    StageName.TRIAGE
                ) as StageResult<pipeline.stages.VerifiedSample>
            }
            val (orchestrator, entry) = fixture(root, database, ingestion, triage)
            orchestrator.runSingleSample(entry, 0)

            val triageSteps = database.steps.filter {
                it.stepName == StageName.TRIAGE.identifier && it.success
            }
            assertEquals(1, triageSteps.size)
            assertEquals(2, triageSteps.single().unmeteredSteps)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `transient failure records unmetered steps from the failing stage`() = runBlocking {
        val root = Files.createTempDirectory("orchestrator-unmetered-failure-").toFile()
        try {
            val database = RecordingDatabase()
            val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { _, input ->
                @Suppress("UNCHECKED_CAST")
                success(
                    IngestionWorktree(input.commitHash, input.parentHash, root.resolve("wt")),
                    StageName.INGESTION
                ) as StageResult<IngestionWorktree>
            }
            val triage = FakeStage<ManifestTriageInput, pipeline.stages.VerifiedSample>(StageName.TRIAGE) { ctx, _ ->
                StageUnmeteredSteps.add(ctx.runId, ctx.stepId, 1)
                StageResult.TransientFailure(
                    RuntimeException("triage failed"),
                    2,
                    unmeteredTranscript()
                )
            }
            val (orchestrator, entry) = fixture(root, database, ingestion, triage)
            runCatching { orchestrator.runSingleSample(entry, 0) }

            val failedStep = database.steps.last { it.stepName == StageName.TRIAGE.identifier }
            assertEquals(1, failedStep.unmeteredSteps)
            assertEquals(3, failedStep.agentTranscript?.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `discard path persists a step record with zero unmetered steps`() {
        // Block body (rather than `= runBlocking`) is deliberate: JUnit Jupiter
        // ignores non-void @Test methods. An expression-bodied lambda whose last
        // expression is assertNotNull(...) would make the compiled method return
        // String, silently skipping this test.
        runBlocking {
            val root = Files.createTempDirectory("orchestrator-discard-").toFile()
            try {
                val database = RecordingDatabase()
                val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { _, _ ->
                    StageResult.Discard(DiscardReason.NO_TEST_FOUND, "no test")
                }
                val triage = FakeStage<ManifestTriageInput, pipeline.stages.VerifiedSample>(StageName.TRIAGE) { _, _ ->
                    error("triage must not run after a discard")
                }
                val (orchestrator, entry) = fixture(root, database, ingestion, triage)
                orchestrator.runSingleSample(entry, 0)

                val step = database.steps.last { it.stepName == StageName.INGESTION.identifier }
                assertEquals(0, step.unmeteredSteps)
                assertNotNull(step.compilerDiagnostics)
                Unit
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun `thrown stage exception persists unmetered steps on a single step row`() {
        // Block body for the same reason as the discard test above: keep the
        // compiled @Test method void so Jupiter actually executes it.
        runBlocking {
            val root = Files.createTempDirectory("orchestrator-throw-").toFile()
            try {
                val database = RecordingDatabase()
                val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { _, input ->
                    @Suppress("UNCHECKED_CAST")
                    success(
                        IngestionWorktree(input.commitHash, input.parentHash, root.resolve("wt")),
                        StageName.INGESTION
                    ) as StageResult<IngestionWorktree>
                }
                val triage = FakeStage<ManifestTriageInput, pipeline.stages.VerifiedSample>(StageName.TRIAGE) { ctx, _ ->
                    StageUnmeteredSteps.add(ctx.runId, ctx.stepId, 1)
                    throw IllegalStateException("stage boom")
                }
                val (orchestrator, entry) = fixture(root, database, ingestion, triage)
                val thrown = runCatching { orchestrator.runSingleSample(entry, 0) }.exceptionOrNull()
                assertEquals(true, thrown != null)
                // The real database upserts on step_id; the fake records every
                // write, so dedupe before asserting the row count.
                val triageSteps = database.steps.filter { it.stepName == StageName.TRIAGE.identifier }
                assertEquals(1, triageSteps.distinctBy { it.stepId }.size)
                assertEquals(1, triageSteps.last().unmeteredSteps)
            } finally {
                root.deleteRecursively()
            }
        }
    }
}
