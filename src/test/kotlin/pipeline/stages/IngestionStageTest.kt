package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.config.BuildSection
import pipeline.config.CacheSection
import pipeline.config.PathsSection
import pipeline.config.ProjectConfig
import pipeline.config.StageRetrySection
import pipeline.db.SQLiteDatabaseManager
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.util.Git

/**
 * Track B stage-level regression: an explicit Gradle configuration error is a
 * deterministic discard that must not poison the commit row, while genuine
 * network/timeout signatures still produce TransientFailure.
 */
class IngestionStageTest {

    private class Runner : BuildRunner {
        var result = BuildResult(true, 0, "")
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

    private val settingsFailure = """
        * What went wrong:
        Project directory '<harness>/.worktrees/run/ingestion' is not part of the build defined by settings file '<harness>/settings.gradle.kts'. If this is an unrelated build, it must have its own settings file.

        * Exception is:
        org.gradle.api.InvalidUserDataException: Project directory '<harness>/.worktrees/run/ingestion' is not part of the build defined by settings file '<harness>/settings.gradle.kts'.
            at org.gradle.api.internal.project.AbstractProjectSpec.selectProject(AbstractProjectSpec.java:102)
    """.trimIndent()

    private val socketTimeout =
        "Timed out waiting for finished message from client socket connection " +
            "from /127.0.0.1:63445 to /127.0.0.1:63759. Discarding connection."

    private fun mirrorWithCommit(root: File): Pair<File, String> {
        val source = File(root, "source").apply { mkdirs() }
        assertEquals(0, Git.run(source, "init", "-q").exitCode)
        assertEquals(0, Git.run(source, "config", "user.email", "test@example.com").exitCode)
        assertEquals(0, Git.run(source, "config", "user.name", "Test").exitCode)
        File(source, "Example.java").writeText("class Example {}\n")
        assertEquals(0, Git.run(source, "add", "-A").exitCode)
        assertEquals(0, Git.run(source, "commit", "-q", "--no-gpg-sign", "-m", "baseline").exitCode)
        val commit = Git.revParse(source, "HEAD")

        val mirror = Git.mirrorPath(File(root, "eval-repos"), "source")
        val clone = Git.run(root, "clone", "-q", "--mirror", source.absolutePath, mirror.absolutePath)
        assertEquals(0, clone.exitCode, clone.output)
        return mirror to commit
    }

    private fun setupFixture(root: File): Triple<IngestionStage, IngestionInput, RunContext> {
        val (mirror, commit) = mirrorWithCommit(root)
        val worktree = File(root, "worktrees/run_test/ingestion")
        val db = SQLiteDatabaseManager(File(root, "test.db"))
        db.jdbc.createStatement().use { s ->
            s.execute("INSERT INTO repositories(repo_id,name,git_url,default_branch,config_yaml) VALUES('r','r','u','main','')")
            // Seed a stale poisoned row: fresh ingestion must clear it.
            s.execute(
                """INSERT INTO commits(commit_hash,repo_id,parent_commit,author_date,commit_msg,
                   triage_status,discard_reason,compiler_error_log)
                   VALUES('$commit','r','$commit','','m','discarded_build_broken','build_broken_unpatched','stale error')"""
            )
        }
        val config = ProjectConfig(
            stage = StageRetrySection(attempts = 3, backoffMs = 0),
            paths = PathsSection(evalReposDir = File(root, "eval-repos").absolutePath),
            cache = CacheSection(enabled = false)
        )
        val ctx = RunContext(
            config = config,
            build = BuildSection(),
            sourceCompatibility = "17",
            targetCompatibility = "17",
            runId = RunId("run-test"),
            sampleIndex = 0,
            sampleTemperature = 0.0,
            repoDir = File(root, "source"),
            casDir = File(root, "cas"),
            worktreeDir = worktree,
            agentWorkspaceDir = File(root, "agent"),
            database = db,
            stepId = "step",
            stageName = StageName.INGESTION
        )
        val input = IngestionInput(
            benchmarkId = BenchmarkId.of("demo", CommitHash(commit)),
            repoUrl = File(root, "source").absolutePath,
            commitHash = CommitHash(commit),
            parentHash = CommitHash(commit),
            mirror = mirror
        )
        return Triple(IngestionStage(Runner()), input, ctx)
    }

    private suspend fun commitState(db: SQLiteDatabaseManager): Triple<String?, String?, String?> =
        db.read { c ->
            c.createStatement().executeQuery(
                "SELECT triage_status,discard_reason,compiler_error_log FROM commits"
            ).use { rs ->
                assertTrue(rs.next())
                Triple(rs.getString(1), rs.getString(2), rs.getString(3))
            }
        }

    @Test
    fun `deterministic settings error discards without poisoning the commit row`() = runBlocking {
        val root = Files.createTempDirectory("ingestion-config-discard-").toFile()
        try {
            val (_, input, ctx) = setupFixture(root)
            val runner = Runner().apply { result = BuildResult(false, 1, settingsFailure) }
            val stage = IngestionStage(runner)
            val result = stage.execute(ctx, input)

            assertTrue(result is StageResult.Discard)
            assertEquals(DiscardReason.BUILD_BROKEN_UNPATCHED, result.reason)
            assertTrue(result.details.contains("[class=DETERMINISTIC_BUILD_CONFIG "), result.details)
            assertTrue(result.details.contains("Gradle configuration failure"), result.details)
            // No discard bundle: stageOrDiscard's cached-discard branch must not
            // be able to skip this stage's (intentionally absent) DB side effects.
            assertTrue(result.artifactsManifest == null, "config discard must not publish a CAS manifest")
            assertTrue(result.bundleDir == null, "config discard must not publish a CAS bundle")
            assertEquals(Triple("pending", null, null), commitState(ctx.database as SQLiteDatabaseManager))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `genuine network failure stays transient and leaves the commit pending`() = runBlocking {
        val root = Files.createTempDirectory("ingestion-network-").toFile()
        try {
            val (_, input, ctx) = setupFixture(root)
            val output = "Could not resolve all files for configuration ':compileClasspath'.\nRead timed out"
            val runner = Runner().apply { result = BuildResult(false, 1, output) }
            val result = IngestionStage(runner).execute(ctx, input)

            assertTrue(result is StageResult.TransientFailure)
            assertTrue(result.error.message!!.contains("[class=TRANSIENT_NETWORK "), result.error.message)
            assertTrue(result.error.message!!.contains("signature=\"could not resolve all files for configuration\""), result.error.message)
            assertEquals(Triple("pending", null, null), commitState(ctx.database as SQLiteDatabaseManager))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `observed client socket timeout alone stays transient`() = runBlocking {
        val root = Files.createTempDirectory("ingestion-socket-").toFile()
        try {
            val (_, input, ctx) = setupFixture(root)
            val runner = Runner().apply { result = BuildResult(false, 1, socketTimeout) }
            val result = IngestionStage(runner).execute(ctx, input)

            assertTrue(result is StageResult.TransientFailure)
            assertTrue(
                result.error.message!!.contains("signature=\"timed out waiting for finished message from client socket connection\""),
                result.error.message
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `deterministic marker outranks incidental connection and daemon text`() = runBlocking {
        val root = Files.createTempDirectory("ingestion-precedence-").toFile()
        try {
            val (_, input, ctx) = setupFixture(root)
            val output = "$socketTimeout\n$settingsFailure\nConnection closed by daemon after the failure"
            val runner = Runner().apply { result = BuildResult(false, 1, output) }
            val result = IngestionStage(runner).execute(ctx, input)

            assertTrue(result is StageResult.Discard)
            assertTrue(result.details.contains("[class=DETERMINISTIC_BUILD_CONFIG "), result.details)
            assertEquals(Triple("pending", null, null), commitState(ctx.database as SQLiteDatabaseManager))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `timedOut wins even when deterministic text is present`() = runBlocking {
        val root = Files.createTempDirectory("ingestion-timed-out-").toFile()
        try {
            val (_, input, ctx) = setupFixture(root)
            val runner = Runner().apply {
                result = BuildResult(false, 1, settingsFailure, timedOut = true)
            }
            val result = IngestionStage(runner).execute(ctx, input)

            assertTrue(result is StageResult.TransientFailure)
            assertTrue(result.error.message!!.contains("signature=\"timedOut\""), result.error.message)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `compile failure still writes build_broken_unpatched metadata`() = runBlocking {
        val root = Files.createTempDirectory("ingestion-compile-").toFile()
        try {
            val (_, input, ctx) = setupFixture(root)
            val runner = Runner().apply {
                result = BuildResult(false, 1, "Example.java:3: error: cannot find symbol\nFAILURE: Build failed")
            }
            val result = IngestionStage(runner).execute(ctx, input)

            assertTrue(result is StageResult.Discard)
            val (status, reason, log) = commitState(ctx.database as SQLiteDatabaseManager)
            assertEquals("discarded_build_broken", status)
            assertEquals("build_broken_unpatched", reason)
            assertTrue(log!!.startsWith("[class=DETERMINISTIC_COMPILE "), log)
            assertTrue(result.details.startsWith("[class=DETERMINISTIC_COMPILE "), result.details)
        } finally {
            root.deleteRecursively()
        }
    }
}
