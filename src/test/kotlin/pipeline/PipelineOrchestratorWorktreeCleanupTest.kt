package pipeline

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.cas.CasEngine
import pipeline.config.CacheSection
import pipeline.config.PathsSection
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
import pipeline.stages.ArtifactsManifest
import pipeline.stages.BenchmarkEntry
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
import pipeline.stages.TestCoordinate
import pipeline.stages.VerifiedSample
import pipeline.util.Git

/**
 * Track C regression: a run's registrations must be cleared on the paths where
 * `cleanupCompletedRun` cannot run (transient-retry exhaustion, discards), while
 * the retained worktree files stay on disk for forensics.
 */
class PipelineOrchestratorWorktreeCleanupTest {

    private class RecordingDatabase : DatabasePort {
        val runs = mutableListOf<EvaluationRunRecord>()
        val statuses = mutableListOf<String>()
        val steps = mutableListOf<StepTrajectoryRecord>()
        val retries = mutableListOf<RetryEvent>()

        override suspend fun recordRunStart(run: EvaluationRunRecord) { runs += run }
        override suspend fun recordStep(step: StepTrajectoryRecord) { steps += step }
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) = Unit
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) { statuses += status }
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun updateCommit(update: CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: RetryEvent) { retries += event }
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
        override fun computeCacheKey(ctx: RunContext, input: TIn): CasKey =
            CasKey.fromHex("a".repeat(64))

        override suspend fun execute(ctx: RunContext, input: TIn): StageResult<TOut> = body(ctx, input)

        override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): TOut? = null
    }

    private fun setupMirror(root: File): Pair<File, String> {
        val source = File(root, "source").apply { mkdirs() }
        assertEquals(0, Git.run(source, "init", "-q").exitCode)
        assertEquals(0, Git.run(source, "config", "user.email", "test@example.com").exitCode)
        assertEquals(0, Git.run(source, "config", "user.name", "Test").exitCode)
        File(source, "Example.java").writeText("class Example {}\n")
        assertEquals(0, Git.run(source, "add", "-A").exitCode)
        assertEquals(0, Git.run(source, "commit", "-q", "--no-gpg-sign", "-m", "baseline").exitCode)
        val commit = Git.revParse(source, "HEAD")

        val evalRepos = File(root, "eval-repos").apply { mkdirs() }
        val mirror = Git.mirrorPath(evalRepos, "source")
        val clone = Git.run(root, "clone", "-q", "--mirror", source.absolutePath, mirror.absolutePath)
        assertEquals(0, clone.exitCode, clone.output)
        return mirror to commit
    }

    private fun registeredPaths(repo: File): Set<String> =
        Git.run(repo, "worktree", "list", "--porcelain").stdout.lineSequence()
            .filter { it.startsWith("worktree ") }
            .map { File(it.removePrefix("worktree ")).canonicalPath }
            .toSet()

    private fun fixture(
        root: File,
        mirror: File,
        commit: String,
        database: RecordingDatabase,
        ingestion: FakeStage<IngestionInput, IngestionWorktree>,
        attempts: Int = 3
    ): Pair<PipelineOrchestrator, BenchmarkEntry> {
        val config = ProjectConfig(
            stage = StageRetrySection(attempts = attempts, backoffMs = 0),
            paths = PathsSection(evalReposDir = mirror.parentFile.absolutePath),
            cache = CacheSection(enabled = false)
        )
        val entry = BenchmarkEntry(
            benchmarkId = BenchmarkId.of("demo", CommitHash(commit)),
            repoUrl = File(root, "source").absolutePath,
            commitHash = CommitHash(commit),
            parentHash = CommitHash(commit),
            regressionTest = TestCoordinate(Fqcn("demo.AppTest"), "testFix"),
            description = "bug",
            repoIdentity = "https://example.com/demo.git"
        )
        fun <TIn, TOut> unreachable(name: StageName): FakeStage<TIn, TOut> =
            FakeStage(name) { _, _ -> error("$name must not run in this test") }
        val orchestrator = PipelineOrchestrator(
            ingestion = ingestion,
            triage = unreachable(StageName.TRIAGE),
            synthesis = unreachable(StageName.SYNTHESIS),
            application = unreachable(StageName.APPLICATION),
            repair = unreachable(StageName.REPAIR),
            verification = unreachable(StageName.VERIFICATION),
            cas = CasEngine(File(root, "cas"), false),
            database = database,
            config = config
        )
        return orchestrator to entry
    }

    @Test
    fun `transient retry exhaustion unregisters worktrees but keeps files`() {
        runBlocking {
            val root = Files.createTempDirectory("orchestrator-cleanup-transient-").toFile()
            var runBase: File? = null
            try {
                val (mirror, commit) = setupMirror(root)
                val database = RecordingDatabase()
                val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { ctx, input ->
                    runBase = File(".worktrees/run_${ctx.runId.value}")
                    Git.addWorktree(mirror, ctx.worktreeDir, input.parentHash.hash)
                    StageResult.TransientFailure(RuntimeException("prewarm failed"), 2, emptyList())
                }
                val (orchestrator, entry) = fixture(root, mirror, commit, database, ingestion)

                val thrown = assertFailsWith<RuntimeException> { orchestrator.runSingleSample(entry, 0) }

                assertEquals("prewarm failed", thrown.message)
                assertEquals(listOf("failed"), database.statuses)
                assertEquals(3, database.retries.size)
                assertEquals(listOf(true, true, false), database.retries.map { it.willRetry })
                assertEquals(
                    3,
                    database.steps.filter { it.stepName == StageName.INGESTION.identifier }
                        .distinctBy { it.stepId }.size
                )

                val worktree = runBase!!.resolve("ingestion")
                assertFalse(worktree.canonicalPath in registeredPaths(mirror))
                assertTrue(worktree.isDirectory)
                assertTrue(File(worktree, "Example.java").isFile)
                assertFalse(File(worktree, ".git").exists())
            } finally {
                runBase?.deleteRecursively()
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun `discard unregisters worktrees but keeps forensic files`() {
        runBlocking {
            val root = Files.createTempDirectory("orchestrator-cleanup-discard-").toFile()
            var runBase: File? = null
            try {
                val (mirror, commit) = setupMirror(root)
                val database = RecordingDatabase()
                val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { ctx, input ->
                    runBase = File(".worktrees/run_${ctx.runId.value}")
                    Git.addWorktree(mirror, ctx.worktreeDir, input.parentHash.hash)
                    StageResult.Discard(DiscardReason.NO_TEST_FOUND, "no test")
                }
                val (orchestrator, entry) = fixture(root, mirror, commit, database, ingestion)

                val outcome = orchestrator.runSingleSample(entry, 0)

                assertTrue(outcome.discarded)
                assertEquals(listOf("failed"), database.statuses)
                val base = runBase!!
                val worktree = base.resolve("ingestion")
                assertFalse(worktree.canonicalPath in registeredPaths(mirror))
                assertTrue(worktree.isDirectory)
                assertTrue(File(worktree, "Example.java").isFile)
                assertTrue(File(base, "incomplete_summary.json").isFile)
            } finally {
                runBase?.deleteRecursively()
                root.deleteRecursively()
            }
        }
    }
}
