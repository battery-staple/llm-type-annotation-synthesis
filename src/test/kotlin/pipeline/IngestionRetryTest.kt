package pipeline

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.cas.CasEngine
import pipeline.config.CacheSection
import pipeline.config.PathsSection
import pipeline.config.ProjectConfig
import pipeline.config.StageRetrySection
import pipeline.db.CommitTriageUpdate
import pipeline.db.RetryEvent
import pipeline.db.SQLiteDatabaseManager
import pipeline.db.StepTrajectoryRecord
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.ports.DatabasePort
import pipeline.stages.ArtifactsManifest
import pipeline.stages.ApplicationInput
import pipeline.stages.AnnotatedRepo
import pipeline.stages.BenchmarkEntry
import pipeline.stages.BenchmarkId
import pipeline.stages.CasKey
import pipeline.stages.CheckerCategory
import pipeline.stages.CheckerConfig
import pipeline.stages.CommitHash
import pipeline.stages.Fqcn
import pipeline.stages.GuardrailsMode
import pipeline.stages.IngestionInput
import pipeline.stages.IngestionStage
import pipeline.stages.IngestionWorktree
import pipeline.stages.ManifestTriageInput
import pipeline.stages.PipelineStage
import pipeline.stages.RepairInput
import pipeline.stages.RepairResult
import pipeline.stages.RunContext
import pipeline.stages.RunId
import pipeline.stages.StageName
import pipeline.stages.StageResult
import pipeline.stages.SynthesisInput
import pipeline.stages.SynthesizedLattice
import pipeline.stages.TestCoordinate
import pipeline.stages.VerificationInput
import pipeline.stages.VerificationResult
import pipeline.stages.VerifiedSample
import pipeline.util.Git

/**
 * Track B orchestrator-level regression: only genuine transient signatures
 * produce `retry_events` with will_retry=1,1,0; an explicit Gradle
 * configuration error yields one step row and no retry events.
 */
class IngestionRetryTest {

    private class Runner(var result: BuildResult) : BuildRunner {
        override suspend fun compile(
            worktreeDir: File,
            checker: CheckerConfig?,
            extraClasspath: List<File>
        ): BuildResult = result

        override suspend fun runTests(
            worktreeDir: File,
            testFilter: TestCoordinate?,
            checker: CheckerConfig?,
            extraClasspath: List<File>
        ) = error("unused")

        override suspend fun runChecker(
            worktreeDir: File,
            checkerHome: File,
            customQualsJar: File,
            processor: String,
            quals: List<Fqcn>,
            checkerCategory: CheckerCategory,
            guardrailsMode: GuardrailsMode
        ) = error("unused")
    }

    /**
     * Delegates every write to a real SQLite database so the orchestrator's
     * retry events are verified as persisted rows, not just in-memory booleans.
     */
    private class RecordingDatabase(private val sqlite: SQLiteDatabaseManager) : DatabasePort by sqlite {
        val retries = mutableListOf<RetryEvent>()
        val steps = mutableListOf<StepTrajectoryRecord>()
        val statuses = mutableListOf<String>()
        val commitUpdates = mutableListOf<CommitTriageUpdate>()

        override suspend fun recordStep(step: StepTrajectoryRecord) { steps += step; sqlite.recordStep(step) }
        override suspend fun finishRun(runId: RunId, status: String) { statuses += status; sqlite.finishRun(runId, status) }
        override suspend fun updateCommit(update: CommitTriageUpdate) { commitUpdates += update; sqlite.updateCommit(update) }
        override suspend fun recordRetry(event: RetryEvent) { retries += event; sqlite.recordRetry(event) }

        /** Will-retry flags read back from the real retry_events rows. */
        suspend fun persistedWillRetry(): List<Int> = sqlite.read { c ->
            c.createStatement().executeQuery("SELECT will_retry FROM retry_events ORDER BY attempt_number")
                .use { rs -> mutableListOf<Int>().also { while (rs.next()) it += rs.getInt(1) } }
        }
    }

    private class FakeStage<TIn, TOut>(
        override val stageName: StageName,
        private val body: suspend (RunContext, TIn) -> StageResult<TOut>
    ) : PipelineStage<TIn, TOut> {
        override fun computeCacheKey(ctx: RunContext, input: TIn): CasKey = CasKey.fromHex("a".repeat(64))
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

    private fun entry(root: File, commit: String) = BenchmarkEntry(
        benchmarkId = BenchmarkId.of("demo", CommitHash(commit)),
        repoUrl = File(root, "source").absolutePath,
        commitHash = CommitHash(commit),
        parentHash = CommitHash(commit),
        regressionTest = TestCoordinate(Fqcn("demo.AppTest"), "testFix"),
        description = "bug",
        repoIdentity = "https://example.com/demo.git"
    )

    private fun orchestrator(
        root: File,
        mirror: File,
        database: RecordingDatabase,
        ingestion: PipelineStage<IngestionInput, IngestionWorktree>,
        cacheEnabled: Boolean = false
    ): PipelineOrchestrator {
        val casRoot = File(root, "cas")
        val config = ProjectConfig(
            stage = StageRetrySection(attempts = 3, backoffMs = 0),
            paths = PathsSection(evalReposDir = mirror.parentFile.absolutePath),
            cache = CacheSection(stagesDir = casRoot.absolutePath, enabled = cacheEnabled)
        )
        return PipelineOrchestrator(
            ingestion = ingestion,
            triage = FakeStage<ManifestTriageInput, VerifiedSample>(StageName.TRIAGE) { _, _ -> error("triage must not run") },
            synthesis = FakeStage<SynthesisInput, SynthesizedLattice>(StageName.SYNTHESIS) { _, _ -> error("synthesis must not run") },
            application = FakeStage<ApplicationInput, AnnotatedRepo>(StageName.APPLICATION) { _, _ -> error("application must not run") },
            repair = FakeStage<RepairInput, RepairResult>(StageName.REPAIR) { _, _ -> error("repair must not run") },
            verification = FakeStage<VerificationInput, VerificationResult>(StageName.VERIFICATION) { _, _ -> error("verification must not run") },
            cas = CasEngine(casRoot, cacheEnabled),
            database = database,
            config = config,
            stopAfter = StageName.INGESTION
        )
    }

    /**
     * Runs the real [IngestionStage] (with a fake BuildRunner) through the real
     * orchestrator retry loop, so retry_events exercise the production
     * classification rather than a hand-written fake verdict.
     */
    private fun runTransientFixture(
        output: String,
        timedOut: Boolean = false,
        cacheEnabled: Boolean = false,
        block: (RecordingDatabase, PipelineOrchestrator, BenchmarkEntry, File) -> Unit
    ) {
        val root = Files.createTempDirectory("ingestion-retry-").toFile()
        val runBases = mutableListOf<File>()
        var sqlite: SQLiteDatabaseManager? = null
        try {
            val (mirror, commit) = setupMirror(root)
            sqlite = SQLiteDatabaseManager(File(root, "test.db"))
            val database = RecordingDatabase(sqlite)
            val stage = IngestionStage(Runner(BuildResult(false, 1, output, timedOut = timedOut)))
            val ingestion = object : PipelineStage<IngestionInput, IngestionWorktree> by stage {
                override suspend fun execute(ctx: RunContext, input: IngestionInput): StageResult<IngestionWorktree> {
                    runBases += File(".worktrees/run_${ctx.runId.value}")
                    return stage.execute(ctx, input)
                }
            }
            block(
                database,
                orchestrator(root, mirror, database, ingestion, cacheEnabled),
                entry(root, commit),
                File(root, "cas")
            )
        } finally {
            sqlite?.close()
            runBases.forEach { it.deleteRecursively() }
            root.deleteRecursively()
        }
    }

    @Test
    fun `network signature retries three times with will retry 1 1 0`() {
        runTransientFixture("Could not resolve all files for configuration ':compileClasspath'.\nRead timed out") { db, orchestrator, entry, _ ->
            runBlocking {
                val thrown = assertFailsWith<RuntimeException> { orchestrator.runSingleSample(entry, 0) }
                assertTrue(thrown.message!!.contains("[class=TRANSIENT_NETWORK "), thrown.message)
                assertEquals(3, db.retries.size)
                assertEquals(listOf(true, true, false), db.retries.map { it.willRetry })
                assertEquals(listOf(1, 1, 0), db.persistedWillRetry())
                assertEquals(
                    3,
                    db.steps.filter { it.stepName == StageName.INGESTION.identifier }.distinctBy { it.stepId }.size
                )
                assertEquals(listOf("failed"), db.statuses)
            }
        }
    }

    @Test
    fun `observed client socket timeout still retries three times`() {
        runTransientFixture(
            "Timed out waiting for finished message from client socket connection " +
                "from /127.0.0.1:63445 to /127.0.0.1:63759. Discarding connection."
        ) { db, orchestrator, entry, _ ->
            runBlocking {
                assertFailsWith<RuntimeException> { orchestrator.runSingleSample(entry, 0) }
                assertEquals(listOf(true, true, false), db.retries.map { it.willRetry })
                assertEquals(listOf(1, 1, 0), db.persistedWillRetry())
            }
        }
    }

    @Test
    fun `config error yields exactly one attempt and no retry events`() {
        runTransientFixture(
            "Project directory '<harness>/x' is not part of the build defined by settings file '<harness>/settings.gradle.kts'. " +
                "If this is an unrelated build, it must have its own settings file."
        ) { db, orchestrator, entry, _ ->
            runBlocking {
                val outcome = orchestrator.runSingleSample(entry, 0)
                assertTrue(outcome.discarded)
                assertEquals(emptyList(), db.retries)
                assertEquals(emptyList(), db.persistedWillRetry())
                assertEquals(
                    1,
                    db.steps.filter { it.stepName == StageName.INGESTION.identifier }.distinctBy { it.stepId }.size
                )
                assertTrue(
                    db.steps.filter { it.stepName == StageName.INGESTION.identifier }
                        .mapNotNull { it.compilerDiagnostics }
                        .any { it.contains("[class=DETERMINISTIC_BUILD_CONFIG ") },
                    db.steps.toString()
                )
                assertEquals(listOf("failed"), db.statuses)
                assertTrue(db.commitUpdates.none { it.discardReason != null })
            }
        }
    }

    @Test
    fun `config error publishes no discard bundle even with cache enabled`() {
        runTransientFixture(
            "Project directory '<harness>/x' is not part of the build defined by settings file '<harness>/settings.gradle.kts'. " +
                "If this is an unrelated build, it must have its own settings file.",
            cacheEnabled = true
        ) { db, orchestrator, entry, casRoot ->
            runBlocking {
                val outcome = orchestrator.runSingleSample(entry, 0)
                assertTrue(outcome.discarded)
                assertEquals(emptyList(), db.retries)
                assertEquals(emptyList(), db.persistedWillRetry())
                val ingestionBundles = File(casRoot, StageName.INGESTION.identifier)
                assertTrue(
                    !ingestionBundles.isDirectory || ingestionBundles.listFiles().isNullOrEmpty(),
                    "config discard must not publish a discard bundle: ${ingestionBundles.listFiles()?.toList()}"
                )
            }
        }
    }
}
