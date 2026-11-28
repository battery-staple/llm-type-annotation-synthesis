package pipeline.stages

import java.io.File
import java.nio.file.Files
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.ports.CheckerResult
import pipeline.ports.DatabasePort
import pipeline.ports.TestOutcome
import pipeline.ports.TestRunResult
import pipeline.ports.TestStatus
import pipeline.util.Git

/**
 * Regression coverage for the two deferred TriageVerifier items:
 *  - the configured wrapper basename reaches both sandbox `addWorktree` calls;
 *  - a swallowed sandbox-removal failure is surfaced as a warning without
 *    changing the verify outcome.
 */
class TriageVerifierWrapperTest {

    private class RecordingDatabase : DatabasePort {
        override suspend fun recordRunStart(run: EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) = Unit
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun recordRetry(event: pipeline.db.RetryEvent) = Unit
        override suspend fun recordSubprocess(metric: pipeline.db.SubprocessMetricRecord) = Unit
        override suspend fun recordDiscardedAttempt(record: pipeline.db.DiscardedAttemptRecord) = Unit
        override suspend fun readDiscardedAttempts(
            runId: RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?
        ): List<pipeline.db.DiscardedAttemptRecord> = emptyList()
        override suspend fun updateCommit(update: pipeline.db.CommitTriageUpdate) = Unit
    }

    /** Two commits whose test-only change supplies the derived regression patch. */
    private fun initRepo(dir: File, wrapperName: String): Pair<String, String> {
        fun git(vararg args: String) {
            val res = Git.run(dir, *args)
            require(res.exitCode == 0) { "git ${args.joinToString(" ")} failed: ${res.output}" }
        }
        dir.mkdirs()
        git("init", "-q")
        git("config", "user.email", "test@example.com")
        git("config", "user.name", "Test User")
        File(dir, wrapperName).writeText("#!/usr/bin/env bash\nexit 0\n")
        File(dir, "src/main/java/com/example").mkdirs()
        File(dir, "src/test/java/com/example").mkdirs()
        File(dir, "src/main/java/com/example/App.java").writeText(
            "package com.example;\nclass App { int f() { return 1; } }\n"
        )
        File(dir, "src/test/java/com/example/AppTest.java").writeText("package com.example;\nclass AppTest {}\n")
        git("add", ".")
        git("commit", "-q", "--no-gpg-sign", "-m", "initial")
        val parent = Git.revParse(dir, "HEAD")

        File(dir, "src/main/java/com/example/App.java").writeText(
            "package com.example;\nclass App { int f() { return 2; } }\n"
        )
        File(dir, "src/test/java/com/example/AppTest.java").writeText(
            "package com.example;\nclass AppTest { void testFix() {} }\n"
        )
        git("add", ".")
        git("commit", "-q", "--no-gpg-sign", "-m", "fix")
        return parent to Git.revParse(dir, "HEAD")
    }

    private fun makeContext(
        tmpRoot: File,
        repoDir: File,
        wrapperExecutable: String
    ): RunContext = RunContext(
        config = ProjectConfig(),
        build = BuildSection(wrapperExecutable = wrapperExecutable),
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("wrapper-test"),
        repoId = "repo-wrapper-test",
        stepId = "triage-step",
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = repoDir,
        casDir = tmpRoot.resolve("cas").apply { mkdirs() },
        worktreeDir = tmpRoot.resolve("worktrees/ingestion").apply { mkdirs() },
        agentWorkspaceDir = tmpRoot.resolve("agent").apply { mkdirs() },
        database = RecordingDatabase()
    )

    private fun request(repoDir: File, parent: String, commit: String): TriageVerifier.VerificationRequest =
        TriageVerifier.VerificationRequest(
            benchmarkId = BenchmarkId.of("demo", CommitHash(commit)),
            worktree = IngestionWorktree(CommitHash(commit), CommitHash(parent), repoDir.resolve("wt"), repoDir),
            regressionTest = TestCoordinate(Fqcn("com.example.AppTest"), "testFix"),
            // Supplied so fullCommitDiff never touches git during the cleanup test.
            commitDiff = "diff --git a/src/test/java/com/example/AppTest.java b/src/test/java/com/example/AppTest.java\n",
            cacheKey = CasKey.fromHex("a".repeat(64)),
            sourceProvenance = TriageMode.CRAWLER,
            sampleIndex = 0,
            sampleTemperature = 0.0
        )

    /** C-1 fails, C passes; records sandbox state while the worktrees still exist. */
    private fun successRunner(onTests: (File) -> Unit): BuildRunner = object : BuildRunner {
        override suspend fun compile(
            worktreeDir: File,
            checker: CheckerConfig?,
            extraClasspath: List<File>
        ): BuildResult = BuildResult(true, 0, "ok")

        override suspend fun runTests(
            worktreeDir: File,
            testFilter: TestCoordinate?,
            checker: CheckerConfig?,
            extraClasspath: List<File>
        ): TestRunResult {
            onTests(worktreeDir)
            val isC1 = worktreeDir.name == "c1"
            return TestRunResult(
                success = !isC1,
                exitCode = if (isC1) 1 else 0,
                outcomes = listOf(
                    TestOutcome(
                        Fqcn("com.example.AppTest"),
                        "testFix",
                        if (isC1) TestStatus.FAILED else TestStatus.PASSED,
                        5L
                    )
                ),
                xmlPaths = emptyList(),
                compileFailed = false,
                testsFound = 1,
                output = ""
            )
        }

        override suspend fun runChecker(
            worktreeDir: File,
            checkerHome: File,
            customQualsJar: File,
            processor: String,
            quals: List<Fqcn>,
            checkerCategory: CheckerCategory,
            guardrailsMode: GuardrailsMode
        ): CheckerResult = error("unused")
    }

    @Test
    fun `configured wrapper basename is threaded into both sandbox worktrees`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-wrapper-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val (parent, commit) = initRepo(repo, "custom-gradlew")
            val observed = mutableMapOf<String, Boolean>()
            val result = TriageVerifier.verify(
                makeContext(tmp, repo, "./custom-gradlew"),
                successRunner { dir -> observed[dir.name] = File(dir, Git.GRADLE_SETTINGS_STUB).isFile },
                request(repo, parent, commit)
            )

            assertTrue(result is StageResult.Success, "verify should succeed: $result")
            assertEquals(true, observed["c1"], "C-1 sandbox must use the configured wrapper name")
            assertEquals(true, observed["c"], "C sandbox must use the configured wrapper name")
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `default gradlew does not synthesize a stub for a differently named wrapper`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-wrapper-default-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val (parent, commit) = initRepo(repo, "custom-gradlew")
            val observed = mutableMapOf<String, Boolean>()
            val result = TriageVerifier.verify(
                makeContext(tmp, repo, "./gradlew"),
                successRunner { dir -> observed[dir.name] = File(dir, Git.GRADLE_SETTINGS_STUB).isFile },
                request(repo, parent, commit)
            )

            assertTrue(result is StageResult.Success, "verify should succeed: $result")
            assertEquals(false, observed["c1"], "default wrapper must not match custom-gradlew on C-1")
            assertEquals(false, observed["c"], "default wrapper must not match custom-gradlew on C")
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `swallowed sandbox removal failures are warned about without changing the outcome`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-cleanup-warn-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val (parent, commit) = initRepo(repo, "gradlew")
            var sabotaged = false
            val runner = successRunner { dir ->
                // Both sandboxes have been materialized by the time C's tests
                // run. Removing the anchor repo makes the finally-block's
                // Git.removeWorktree calls fail without affecting verify itself.
                if (dir.name == "c" && !sabotaged) {
                    sabotaged = true
                    repo.deleteRecursively()
                }
            }
            val verifierLogger = LoggerFactory.getLogger(TriageVerifier::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            verifierLogger.addAppender(appender)
            val result = try {
                TriageVerifier.verify(makeContext(tmp, repo, "./gradlew"), runner, request(repo, parent, commit))
            } finally {
                verifierLogger.detachAppender(appender)
                appender.stop()
            }

            assertTrue(result is StageResult.Success, "cleanup must stay non-throwing: $result")
            val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            assertTrue(warnings.any { it.contains("cannot remove C-1 sandbox") }, warnings.toString())
            assertTrue(warnings.any { it.contains("cannot remove C sandbox") }, warnings.toString())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
