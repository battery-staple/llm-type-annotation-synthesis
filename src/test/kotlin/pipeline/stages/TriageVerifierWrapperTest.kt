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

    /** Parent and fix commits with no test change, optionally adding one at the fix commit. */
    private fun initRepoWithoutTest(
        dir: File,
        wrapperName: String,
        testAtFix: String? = null
    ): Pair<String, String> {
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
        File(dir, "src/main/java/com/example/App.java").writeText(
            "package com.example;\nclass App { int f() { return 1; } }\n"
        )
        git("add", ".")
        git("commit", "-q", "--no-gpg-sign", "-m", "initial")
        val parent = Git.revParse(dir, "HEAD")

        File(dir, "src/main/java/com/example/App.java").writeText(
            "package com.example;\nclass App { int f() { return 2; } }\n"
        )
        testAtFix?.let { path ->
            File(dir, path).apply { parentFile.mkdirs() }
                .writeText("package com.example;\nclass AddedTest { void testFix() {} }\n")
        }
        git("add", ".")
        git("commit", "-q", "--no-gpg-sign", "-m", "fix")
        return parent to Git.revParse(dir, "HEAD")
    }

    /** A new-file diff for a test the benchmark supplies through `test_patch`. */
    private fun newTestPatch(path: String, content: String): String {
        val lines = content.trimEnd('\n').lines()
        return buildString {
            appendLine("diff --git a/$path b/$path")
            appendLine("new file mode 100644")
            appendLine("--- /dev/null")
            appendLine("+++ b/$path")
            appendLine("@@ -0,0 +1,${lines.size} @@")
            lines.forEach { appendLine("+$it") }
        }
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

    private fun request(
        repoDir: File,
        parent: String,
        commit: String,
        testPatchFile: File? = null,
        regressionTest: TestCoordinate = TestCoordinate(Fqcn("com.example.AppTest"), "testFix")
    ): TriageVerifier.VerificationRequest =
        TriageVerifier.VerificationRequest(
            benchmarkId = BenchmarkId.of("demo", CommitHash(commit)),
            worktree = IngestionWorktree(CommitHash(commit), CommitHash(parent), repoDir.resolve("wt"), repoDir),
            regressionTest = regressionTest,
            testPatchFile = testPatchFile,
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

    /** C-1 fails and C passes only when the supplied test file is present. */
    private fun explicitPatchRunner(testPath: String, onTests: (File) -> Unit): BuildRunner = object : BuildRunner {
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
            if (worktreeDir.name == "c" && !File(worktreeDir, testPath).isFile) {
                return TestRunResult(
                    success = false,
                    exitCode = 1,
                    outcomes = emptyList(),
                    xmlPaths = emptyList(),
                    compileFailed = false,
                    testsFound = 0,
                    output = "test not materialized"
                )
            }
            return TestRunResult(
                success = !isC1,
                exitCode = if (isC1) 1 else 0,
                outcomes = listOf(
                    TestOutcome(
                        Fqcn("com.example.AddedTest"),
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
    fun `explicit test patch is materialized in the fixed-commit sandbox`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-explicit-patch-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val (parent, commit) = initRepoWithoutTest(repo, "gradlew")
            val testPath = "src/test/java/com/example/AddedTest.java"
            val patch = tmp.resolve("added-test.patch").apply {
                writeText(newTestPatch(testPath, "package com.example;\nclass AddedTest { void testFix() {} }\n"))
            }
            val observed = mutableMapOf<String, Boolean>()
            val runner = explicitPatchRunner(testPath) { dir -> observed[dir.name] = File(dir, testPath).isFile }
            val result = TriageVerifier.verify(
                makeContext(tmp, repo, "./gradlew"),
                runner,
                request(
                    repo, parent, commit,
                    testPatchFile = patch,
                    regressionTest = TestCoordinate(Fqcn("com.example.AddedTest"), "testFix")
                )
            )

            assertTrue(result is StageResult.Success, "explicit test patch should verify: $result")
            assertEquals(true, observed["c1"], "C-1 must receive the benchmark test patch")
            assertEquals(true, observed["c"], "C must receive the benchmark test patch")
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `explicit test patch already present at C is a no-op`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-explicit-patch-applied-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val testPath = "src/test/java/com/example/AddedTest.java"
            val (parent, commit) = initRepoWithoutTest(repo, "gradlew", testAtFix = testPath)
            val patch = tmp.resolve("added-test.patch").apply {
                writeText(newTestPatch(testPath, "package com.example;\nclass AddedTest { void testFix() {} }\n"))
            }
            val result = TriageVerifier.verify(
                makeContext(tmp, repo, "./gradlew"),
                explicitPatchRunner(testPath) {},
                request(
                    repo, parent, commit,
                    testPatchFile = patch,
                    regressionTest = TestCoordinate(Fqcn("com.example.AddedTest"), "testFix")
                )
            )

            assertTrue(result is StageResult.Success, "already-applied patch should verify: $result")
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
                // All sandboxes have been materialized by the time the positive
                // control runs. Removing the anchor repo makes the finally-block's
                // Git.removeWorktree calls fail without affecting verify itself.
                if (dir.name == "production_control" && !sabotaged) {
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

    private fun configurableRunner(
        fails: (String) -> Boolean,
        failureMessage: (String) -> String? = { null }
    ): BuildRunner = object : BuildRunner {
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
            val failed = fails(worktreeDir.name)
            return TestRunResult(
                success = !failed,
                exitCode = if (failed) 1 else 0,
                outcomes = listOf(
                    TestOutcome(
                        Fqcn("com.example.AppTest"),
                        "testFix",
                        if (failed) TestStatus.FAILED else TestStatus.PASSED,
                        5L,
                        if (failed) failureMessage(worktreeDir.name) else null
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

    private val newBuildFilePatch = """
        diff --git a/build.gradle b/build.gradle
        new file mode 100644
        --- /dev/null
        +++ b/build.gradle
        @@ -0,0 +1 @@
        +version = 2
    """.trimIndent() + "\n"

    @Test
    fun `support patch is applied written to the bundle and restored`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-support-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val (parent, commit) = initRepo(repo, "gradlew")
            val req = request(repo, parent, commit).copy(testSupportPatch = newBuildFilePatch)
            val result = TriageVerifier.verify(
                makeContext(tmp, repo, "./gradlew"), configurableRunner(fails = { it == "c1" }), req
            )
            assertTrue(result is StageResult.Success, "verify should succeed: $result")
            val sample = result.data
            val supportFile = sample.testSupportPatchFile!!
            assertTrue(supportFile.isFile)
            assertEquals(newBuildFilePatch, supportFile.readText())
            assertTrue(result.artifactsManifest!!.artifacts.any { it.path == pipeline.cas.ArtifactNames.TEST_SUPPORT_PATCH })
            val restored = TriageVerifier.restoreCached(result.bundleDir!!, result.artifactsManifest!!)
            assertTrue(restored?.testSupportPatchFile?.isFile == true)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `legacy bundle without a support patch restores with a null support file`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-legacy-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val (parent, commit) = initRepo(repo, "gradlew")
            val result = TriageVerifier.verify(
                makeContext(tmp, repo, "./gradlew"), configurableRunner(fails = { it == "c1" }), request(repo, parent, commit)
            )
            assertTrue(result is StageResult.Success)
            result.bundleDir!!.resolve(pipeline.cas.ArtifactNames.TEST_SUPPORT_PATCH).delete()
            val restored = TriageVerifier.restoreCached(result.bundleDir!!, result.artifactsManifest!!)
            assertTrue(restored != null)
            assertEquals(null, restored.testSupportPatchFile)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `positive control applies the derived production-only diff and test patch`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-control-diff-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val (parent, commit) = initRepo(repo, "gradlew")
            val result = TriageVerifier.verify(
                makeContext(tmp, repo, "./gradlew"),
                successRunner { dir ->
                    if (dir.name == "production_control") {
                        // The control tree must carry C's production-only change
                        // as well as the derived test patch.
                        assertTrue(
                            File(dir, "src/main/java/com/example/App.java").readText().contains("return 2"),
                            "production-only hunk was not applied to the control tree"
                        )
                        assertTrue(
                            File(dir, "src/test/java/com/example/AppTest.java").readText().contains("testFix"),
                            "test hunk was not applied to the control tree"
                        )
                    }
                },
                request(repo, parent, commit).copy(commitDiff = null),
            )
            assertTrue(result is StageResult.Success, "verify should succeed: $result")
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `a failing positive control discards the benchmark as unusable`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-control-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val (parent, commit) = initRepo(repo, "gradlew")
            val result = TriageVerifier.verify(
                makeContext(tmp, repo, "./gradlew"),
                configurableRunner(fails = { it == "c1" || it == "production_control" }),
                request(repo, parent, commit),
            )
            assertTrue(result is StageResult.Discard, "$result")
            assertEquals(DiscardReason.UNUSABLE_REGRESSION_ENVIRONMENT, result.reason)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `a linkage error on C-1 is not accepted as regression evidence`() = runBlocking {
        val tmp = Files.createTempDirectory("triage-linkage-").toFile()
        try {
            val repo = tmp.resolve("repo")
            val (parent, commit) = initRepo(repo, "gradlew")
            val result = TriageVerifier.verify(
                makeContext(tmp, repo, "./gradlew"),
                configurableRunner(fails = { it == "c1" }) {
                    "java.lang.NoClassDefFoundError: jakarta/ws/rs/ClientErrorException"
                },
                request(repo, parent, commit),
            )
            assertTrue(result is StageResult.Discard, "$result")
            assertEquals(DiscardReason.UNUSABLE_REGRESSION_ENVIRONMENT, result.reason)
        } finally {
            tmp.deleteRecursively()
        }
    }
}
