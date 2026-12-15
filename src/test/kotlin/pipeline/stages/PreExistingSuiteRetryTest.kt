package pipeline.stages

import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.config.ApplicationSection
import pipeline.config.BuildSection
import pipeline.config.CoverageGateMode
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
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.ports.CheckerDiagnostic
import pipeline.ports.CheckerResult
import pipeline.ports.DatabasePort
import pipeline.ports.TestOutcome
import pipeline.ports.TestRunResult
import pipeline.ports.TestStatus
import pipeline.util.Git

class PreExistingSuiteRetryTest {

    private class RecordingDatabase : DatabasePort {
        val retries = mutableListOf<RetryEvent>()
        val discarded = mutableListOf<DiscardedAttemptRecord>()
        val projections = mutableListOf<TelemetryProjection>()

        override suspend fun recordRunStart(run: EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) {
            projections += projection
        }
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun updateCommit(update: CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: RetryEvent) {
            retries += event
        }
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

    private class AnnotatingAgent : AgentRunner {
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
            val source = File(cwd, "src/main/java/Main.java")
            source.parentFile.mkdirs()
            source.writeText("class Main {\n    @example.NonNull String target() { return \"\"; }\n}\n")
            val now = Instant.now().toString()
            return AgentRunResult(
                exitCode = 0,
                stepsCounted = 1,
                transcript = listOf(
                    AgentTranscriptEvent(now, AgentEventType.INITIAL_PROMPT, 0, content = prompt),
                    AgentTranscriptEvent(now, AgentEventType.STEP_FINISH, 1),
                ),
                timedOut = false,
            )
        }
    }

    private class ScriptedSuiteBuildRunner(
        private val onRunTests: (TestCoordinate?, Int) -> TestRunResult,
    ) : BuildRunner {
        val testFilters = mutableListOf<TestCoordinate?>()
        private var checkerCalls = 0

        override suspend fun compile(worktreeDir: File, checker: CheckerConfig?, extraClasspath: List<File>) =
            BuildResult(true, 0, "ok")

        override suspend fun runTests(
            worktreeDir: File,
            testFilter: TestCoordinate?,
            checker: CheckerConfig?,
            extraClasspath: List<File>,
        ): TestRunResult {
            testFilters += testFilter
            return onRunTests(testFilter, testFilters.size)
        }

        override suspend fun runChecker(
            worktreeDir: File,
            checkerHome: File,
            customQualsJar: File,
            processor: String,
            quals: List<Fqcn>,
            checkerCategory: CheckerCategory,
            guardrailsMode: GuardrailsMode,
        ): CheckerResult {
            checkerCalls++
            val log = File(worktreeDir.parentFile, ".pipeline-logs/suite-$checkerCalls.log")
            log.parentFile.mkdirs()
            log.writeText("")
            val diags = if (checkerCalls == 1) emptyList() else listOf(
                CheckerDiagnostic("src/main/java/Main.java", 2, null, "error", "contracts.precondition", "err")
            )
            return CheckerResult(true, 0, true, diags.size, 0, diags, log)
        }
    }

    private fun passingOutcomes(count: Int, prefix: String = "com.example.SuiteTest"): List<TestOutcome> =
        (1..count).map { i ->
            TestOutcome(Fqcn(prefix), "test$i", TestStatus.PASSED, 5L)
        }

    private fun initRepo(dir: File) {
        dir.mkdirs()
        Git.run(dir, "init")
        Git.run(dir, "config", "user.email", "test@example.com")
        Git.run(dir, "config", "user.name", "Test")
        File(dir, "src/main/java/Main.java").apply {
            parentFile.mkdirs()
            writeText("class Main {\n    String target() { return \"\"; }\n}\n")
        }
        Git.run(dir, "add", "-A")
        Git.run(dir, "commit", "--no-gpg-sign", "-q", "-m", "baseline")
    }

    private fun appContext(
        root: File,
        worktree: File,
        db: RecordingDatabase,
        excludedTests: List<String> = emptyList(),
    ) = RunContext(
        config = ProjectConfig().copy(
            paths = PathsSection(database = root.resolve("db.sqlite").absolutePath),
            application = ApplicationSection(retrySessions = 1, coverageGate = CoverageGateMode.OFF),
        ),
        build = BuildSection(excludedTests = excludedTests),
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("suite-retry"),
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = root.resolve("no-repo"),
        casDir = root.resolve("cas"),
        worktreeDir = worktree,
        agentWorkspaceDir = root.resolve("agent"),
        database = db,
        stepId = "step-suite",
        stageName = StageName.APPLICATION,
    )

    private fun lattice(root: File) = SynthesizedLattice(
        customQualsJar = root.resolve("quals.jar").apply { writeText("x") },
        placementGuideFile = root.resolve("guide.md").apply { writeText("# default\n") },
        customQualsSrcDir = root.resolve("quals").apply { mkdirs() },
        qualifierClassNames = listOf(Fqcn("example.NonNull")),
        qualifiersCount = 1,
        processor = "example.Checker",
        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
    )

    @Test
    fun `application ignores failures listed in build excluded_tests`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("suite-excluded").toFile()
        try {
            val worktree = root.resolve("worktree")
            initRepo(worktree)
            val db = RecordingDatabase()
            val excludedOutcome = TestOutcome(
                Fqcn("com.github.tomakehurst.wiremock.extension.responsetemplating.ResponseTemplateTransformerTest"),
                "templatizeBodyFile()",
                TestStatus.ERROR,
                10L,
                "Not found in blob store: /greet-Ram.txt",
            )
            val build = ScriptedSuiteBuildRunner { _, _ ->
                TestRunResult(
                    success = false,
                    exitCode = 1,
                    outcomes = passingOutcomes(10) + excludedOutcome,
                    xmlPaths = emptyList(),
                    compileFailed = false,
                    testsFound = 11,
                    output = "",
                )
            }
            val stage = ApplicationStage(AnnotatingAgent(), build)
            val ctx = appContext(
                root,
                worktree,
                db,
                excludedTests = listOf(
                    "com.github.tomakehurst.wiremock.extension.responsetemplating.ResponseTemplateTransformerTest.templatizeBodyFile"
                ),
            )

            val result = stage.execute(
                ctx,
                ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
            )

            assertIs<StageResult.Success<AnnotatedRepo>>(result)
            assertEquals(listOf<TestCoordinate?>(null), build.testFilters)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `application retries single flaky class when at most 3 of 50+ tests fail and absorbs flake`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("suite-flake-pass").toFile()
        try {
            val worktree = root.resolve("worktree")
            initRepo(worktree)
            val db = RecordingDatabase()
            val flakyClass = Fqcn("edu.cornell.cmsx.CommentTest")
            val build = ScriptedSuiteBuildRunner { filter, _ ->
                if (filter == null) {
                    TestRunResult(
                        success = false,
                        exitCode = 1,
                        outcomes = passingOutcomes(55) + TestOutcome(
                            flakyClass,
                            "submitCommentWithCommentsOn()",
                            TestStatus.ERROR,
                            15L,
                            "NoHttpResponseException",
                        ),
                        xmlPaths = emptyList(),
                        compileFailed = false,
                        testsFound = 56,
                        output = "",
                    )
                } else {
                    assertEquals(TestCoordinate(flakyClass, "*"), filter)
                    TestRunResult(
                        success = true,
                        exitCode = 0,
                        outcomes = listOf(TestOutcome(flakyClass, "submitCommentWithCommentsOn()", TestStatus.PASSED, 12L)),
                        xmlPaths = emptyList(),
                        compileFailed = false,
                        testsFound = 1,
                        output = "",
                    )
                }
            }
            val stage = ApplicationStage(AnnotatingAgent(), build)
            val result = stage.execute(
                appContext(root, worktree, db),
                ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
            )

            assertIs<StageResult.Success<AnnotatedRepo>>(result)
            assertEquals(listOf(null, TestCoordinate(flakyClass, "*")), build.testFilters)
            assertEquals(1, db.retries.size)
            assertEquals("FlakyTestAbsorbed", db.retries.single().errorClass)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `application halts when retried failing test still fails`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("suite-flake-fail").toFile()
        try {
            val worktree = root.resolve("worktree")
            initRepo(worktree)
            val db = RecordingDatabase()
            val failingClass = Fqcn("com.example.RealFailureTest")
            val build = ScriptedSuiteBuildRunner { _, _ ->
                TestRunResult(
                    success = false,
                    exitCode = 1,
                    outcomes = passingOutcomes(55) + TestOutcome(
                        failingClass,
                        "realBug()",
                        TestStatus.FAILED,
                        10L,
                        "assertion failed",
                    ),
                    xmlPaths = emptyList(),
                    compileFailed = false,
                    testsFound = 56,
                    output = "",
                )
            }
            val stage = ApplicationStage(AnnotatingAgent(), build)

            val error = assertFailsWith<StageHaltException> {
                stage.execute(
                    appContext(root, worktree, db),
                    ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                )
            }
            assertEquals("existing tests fail on annotated tree", error.message)
            assertEquals(listOf(null, TestCoordinate(failingClass, "*")), build.testFilters)
            assertEquals(1, db.retries.size)
            assertEquals("FlakyTestRetryFailed", db.retries.single().errorClass)
            assertEquals(1, db.discarded.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `application does not flake-retry when more than 3 tests fail`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("suite-many-fail").toFile()
        try {
            val worktree = root.resolve("worktree")
            initRepo(worktree)
            val db = RecordingDatabase()
            val failures = (1..4).map { i ->
                TestOutcome(Fqcn("com.example.FailTest"), "fails$i()", TestStatus.FAILED, 10L, "boom")
            }
            val build = ScriptedSuiteBuildRunner { _, _ ->
                TestRunResult(
                    success = false,
                    exitCode = 1,
                    outcomes = passingOutcomes(55) + failures,
                    xmlPaths = emptyList(),
                    compileFailed = false,
                    testsFound = 59,
                    output = "",
                )
            }
            val stage = ApplicationStage(AnnotatingAgent(), build)

            assertFailsWith<StageHaltException> {
                stage.execute(
                    appContext(root, worktree, db),
                    ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                )
            }
            assertEquals(listOf<TestCoordinate?>(null), build.testFilters)
            assertEquals(0, db.retries.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `verification excludes configured tests and absorbs single-class suite flake`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("verify-suite-flake").toFile()
        try {
            val repo = root.resolve("repo")
            initRepo(repo)
            val db = RecordingDatabase()
            val ctx = RunContext(
                config = ProjectConfig().copy(paths = PathsSection(database = root.resolve("db.sqlite").absolutePath)),
                build = BuildSection(excludedTests = listOf("com.example.BrokenTest#templatizeBodyFile")),
                sourceCompatibility = "17",
                targetCompatibility = "17",
                runId = RunId("verify-flake"),
                sampleIndex = 0,
                sampleTemperature = 0.0,
                repoDir = repo,
                casDir = root.resolve("cas"),
                worktreeDir = repo,
                agentWorkspaceDir = root.resolve("agent"),
                database = db,
                stepId = "step-verify",
                stageName = StageName.VERIFICATION,
            )
            val xmlFile = root.resolve("TEST-suite.xml").apply { writeText("<testsuite/>") }
            val regCoord = TestCoordinate(Fqcn("com.example.RegTest"), "testFix")
            val flakyClass = Fqcn("com.example.FlakyTest")
            val runner = object : BuildRunner {
                override suspend fun compile(worktreeDir: File, checker: CheckerConfig?, extraClasspath: List<File>) =
                    BuildResult(true, 0, "")

                override suspend fun runTests(
                    worktreeDir: File,
                    testFilter: TestCoordinate?,
                    checker: CheckerConfig?,
                    extraClasspath: List<File>,
                ): TestRunResult = when (testFilter) {
                    regCoord -> TestRunResult(
                        success = true,
                        exitCode = 0,
                        outcomes = listOf(TestOutcome(regCoord.testClass, "testFix()", TestStatus.PASSED, 5L)),
                        xmlPaths = listOf(xmlFile),
                        compileFailed = false,
                        testsFound = 1,
                        output = "",
                    )
                    null -> TestRunResult(
                        success = false,
                        exitCode = 1,
                        outcomes = passingOutcomes(55) +
                            TestOutcome(Fqcn("com.example.BrokenTest"), "templatizeBodyFile()", TestStatus.ERROR, 5L, "broken") +
                            TestOutcome(flakyClass, "flaky()", TestStatus.ERROR, 5L, "NoHttpResponseException"),
                        xmlPaths = listOf(xmlFile),
                        compileFailed = false,
                        testsFound = 57,
                        output = "",
                    )
                    TestCoordinate(flakyClass, "*") -> TestRunResult(
                        success = true,
                        exitCode = 0,
                        outcomes = listOf(TestOutcome(flakyClass, "flaky()", TestStatus.PASSED, 5L)),
                        xmlPaths = listOf(xmlFile),
                        compileFailed = false,
                        testsFound = 1,
                        output = "",
                    )
                    else -> error("unexpected filter: $testFilter")
                }

                override suspend fun runChecker(
                    worktreeDir: File,
                    checkerHome: File,
                    customQualsJar: File,
                    processor: String,
                    quals: List<Fqcn>,
                    checkerCategory: CheckerCategory,
                    guardrailsMode: GuardrailsMode,
                ): CheckerResult {
                    val log = root.resolve("checker.log").apply { writeText("") }
                    return CheckerResult(true, 0, true, 0, 0, emptyList(), log)
                }
            }
            val emptyPatch = root.resolve("empty.patch").apply { writeText("") }
            val input = VerificationInput(
                sample = VerifiedSample(
                    benchmarkId = BenchmarkId.of("demo", CommitHash("a".repeat(40))),
                    commitHash = CommitHash("a".repeat(40)),
                    parentHash = CommitHash("b".repeat(40)),
                    regressionTest = regCoord,
                    testPatchFile = emptyPatch,
                    testSupportPatchFile = null,
                ),
                repair = RepairResult(
                    repairPatch = emptyPatch,
                    finalCheckerErrorsLog = root.resolve("final.log").apply { writeText("") },
                    antiCheatAuditFile = root.resolve("anti.json").apply { writeText("{}") },
                    guardrailEventsFile = root.resolve("guard.json").apply { writeText("[]") },
                    remainingTypeErrors = 0,
                ),
                lattice = lattice(root),
                annotationsPatch = emptyPatch,
                worktreeDir = repo,
                verificationScope = VerificationScope.FULL_SUITE,
            )

            val result = VerificationStage(runner).execute(ctx, input)

            val success = assertIs<StageResult.Success<VerificationResult>>(result)
            assertEquals(EvalVerdict.FULL_SUCCESS, success.data.verdict)
            assertEquals(true, success.data.originalTestsPassed)
            assertEquals(1, db.retries.size)
            assertEquals("FlakyTestAbsorbed", db.retries.single().errorClass)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun resolveDirect(
        initial: TestRunResult,
        onRetry: (TestCoordinate?) -> TestRunResult = { filter -> error("no retry expected: $filter") },
        isExcluded: (TestOutcome) -> Boolean,
    ): TestRunResult = runBlocking {
        val root = kotlin.io.path.createTempDirectory("suite-direct").toFile()
        try {
            val ctx = appContext(root, root.resolve("worktree"), RecordingDatabase())
            val build = ScriptedSuiteBuildRunner { filter, _ -> onRetry(filter) }
            resolvePreExistingSuiteWithFlakeRetry(
                ctx = ctx,
                metrics = pipeline.runners.BuildMetrics(ctx, build),
                worktree = root.resolve("worktree"),
                checker = lattice(root).toCheckerConfig(),
                initial = initial,
                stageLabel = "verification",
                isExcluded = isExcluded,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private val excludedClass = Fqcn("com.example.RegTest")

    private val executorCrash =
        "Execution failed for task ':test'.\n> Process 'Gradle Test Executor 2' finished with non-zero exit value 137"

    private fun suiteRun(success: Boolean, exitCode: Int, excludedStatus: TestStatus, output: String = "") = TestRunResult(
        success = success,
        exitCode = exitCode,
        outcomes = passingOutcomes(10) + TestOutcome(excludedClass, "testFix()", excludedStatus, 5L),
        xmlPaths = emptyList(),
        compileFailed = false,
        testsFound = 11,
        output = output,
    )

    @Test
    fun `failing excluded test does not explain a crashed test worker`() {
        // A patch-added (excluded) test failed, then the worker was killed and
        // later classes never ran: the excluded failure cannot vouch for them.
        val resolved = resolveDirect(suiteRun(false, 1, TestStatus.FAILED, executorCrash)) { it.testClass == excludedClass }
        assertEquals(false, resolved.success)
        assertEquals(1, resolved.exitCode)
    }

    private val flakyClass = Fqcn("com.example.FlakyTest")

    private val crashedWithFlake = TestRunResult(
        success = false,
        exitCode = 1,
        outcomes = passingOutcomes(55) +
            TestOutcome(flakyClass, "flaky()", TestStatus.ERROR, 5L, "OutOfMemoryError"),
        xmlPaths = emptyList(),
        compileFailed = false,
        testsFound = 56,
        output = "Could not complete execution for Gradle Test Executor 3.",
    )

    private fun flakyRetry(status: TestStatus): (TestCoordinate?) -> TestRunResult = { filter ->
        assertEquals(TestCoordinate(flakyClass, "*"), filter)
        TestRunResult(
            success = status == TestStatus.PASSED,
            exitCode = if (status == TestStatus.PASSED) 0 else 1,
            outcomes = listOf(TestOutcome(flakyClass, "flaky()", status, 5L)),
            xmlPaths = emptyList(),
            compileFailed = false,
            testsFound = 1,
            output = "",
        )
    }

    @Test
    fun `passing flake retry after a crashed test worker leaves missing evidence, not success`() {
        // The retry clears the recorded failure, but the crash left classes
        // unrun: no failing outcome remains and the run stays unsuccessful.
        val retried = mutableListOf<TestCoordinate?>()
        val retry = flakyRetry(TestStatus.PASSED)
        val resolved = resolveDirect(crashedWithFlake, { filter -> retried += filter; retry(filter) }) { false }
        assertEquals(listOf<TestCoordinate?>(TestCoordinate(flakyClass, "*")), retried)
        assertEquals(false, resolved.success)
        assertEquals(1, resolved.exitCode)
        assertTrue(resolved.outcomes.none { it.status == TestStatus.FAILED || it.status == TestStatus.ERROR })
    }

    @Test
    fun `failing flake retry after a crashed test worker keeps the confirmed failure`() {
        val retried = mutableListOf<TestCoordinate?>()
        val retry = flakyRetry(TestStatus.FAILED)
        val resolved = resolveDirect(crashedWithFlake, { filter -> retried += filter; retry(filter) }) { false }
        assertEquals(listOf<TestCoordinate?>(TestCoordinate(flakyClass, "*")), retried)
        assertEquals(false, resolved.success)
        assertEquals(1, resolved.exitCode)
        assertEquals(1, resolved.outcomes.count { it.status == TestStatus.ERROR })
    }

    @Test
    fun `test executor crash markers are recognised in Gradle output`() {
        assertTrue(testExecutorCrashed(executorCrash))
        assertTrue(testExecutorCrashed("Could not complete execution for Gradle Test Executor 12."))
        assertTrue(testExecutorCrashed("> Test process encountered an unexpected problem."))
        assertTrue(testExecutorCrashed("org.gradle.api.internal.tasks.testing.TestSuiteExecutionException at DefaultTestExecuter.java:64"))
        assertEquals(false, testExecutorCrashed("There were failing tests. See the report at: file:///x/index.html"))
        assertEquals(false, testExecutorCrashed(""))
    }

    @Test
    fun `non-zero exit with no failing test at all stays unsuccessful`() {
        // A killed test worker or System.exit: every recorded test passed,
        // including the excluded one, so nothing explains exit 137.
        val resolved = resolveDirect(suiteRun(false, 137, TestStatus.PASSED)) { it.testClass == excludedClass }
        assertEquals(false, resolved.success)
        assertEquals(137, resolved.exitCode)
        assertEquals(10, resolved.outcomes.size)
        assertTrue(resolved.outcomes.none { it.testClass == excludedClass })
    }

    @Test
    fun `failing excluded test explains a non-zero exit`() {
        val resolved = resolveDirect(suiteRun(false, 1, TestStatus.FAILED)) { it.testClass == excludedClass }
        assertEquals(true, resolved.success)
        assertEquals(0, resolved.exitCode)
        assertEquals(10, resolved.outcomes.size)
    }

    @Test
    fun `excluded test erroring explains a non-zero exit`() {
        val resolved = resolveDirect(suiteRun(false, 1, TestStatus.ERROR)) { it.testClass == excludedClass }
        assertEquals(true, resolved.success)
    }

    @Test
    fun `clean run with excluded tests stays clean`() {
        val resolved = resolveDirect(suiteRun(true, 0, TestStatus.PASSED)) { it.testClass == excludedClass }
        assertEquals(true, resolved.success)
        assertEquals(0, resolved.exitCode)
        assertEquals(10, resolved.outcomes.size)
    }

    @Test
    fun `verification reports missing evidence when the suite crashes after a passing regression test`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("verify-suite-crash").toFile()
        try {
            val repo = root.resolve("repo")
            initRepo(repo)
            val db = RecordingDatabase()
            val ctx = RunContext(
                config = ProjectConfig().copy(paths = PathsSection(database = root.resolve("db.sqlite").absolutePath)),
                build = BuildSection(),
                sourceCompatibility = "17",
                targetCompatibility = "17",
                runId = RunId("verify-crash"),
                sampleIndex = 0,
                sampleTemperature = 0.0,
                repoDir = repo,
                casDir = root.resolve("cas"),
                worktreeDir = repo,
                agentWorkspaceDir = root.resolve("agent"),
                database = db,
                stepId = "step-verify",
                stageName = StageName.VERIFICATION,
            )
            val xmlFile = root.resolve("TEST-suite.xml").apply { writeText("<testsuite/>") }
            val regCoord = TestCoordinate(Fqcn("com.example.RegTest"), "testFix")
            val runner = object : BuildRunner {
                override suspend fun compile(worktreeDir: File, checker: CheckerConfig?, extraClasspath: List<File>) =
                    BuildResult(true, 0, "")

                override suspend fun runTests(
                    worktreeDir: File,
                    testFilter: TestCoordinate?,
                    checker: CheckerConfig?,
                    extraClasspath: List<File>,
                ): TestRunResult = when (testFilter) {
                    regCoord -> TestRunResult(
                        success = true,
                        exitCode = 0,
                        outcomes = listOf(TestOutcome(regCoord.testClass, "testFix()", TestStatus.PASSED, 5L)),
                        xmlPaths = listOf(xmlFile),
                        compileFailed = false,
                        testsFound = 1,
                        output = "",
                    )
                    // The test worker was killed: the classes that finished all
                    // passed (T_reg among them), but the Test task exited 137.
                    null -> TestRunResult(
                        success = false,
                        exitCode = 137,
                        outcomes = passingOutcomes(55) +
                            TestOutcome(regCoord.testClass, "testFix()", TestStatus.PASSED, 5L),
                        xmlPaths = listOf(xmlFile),
                        compileFailed = false,
                        testsFound = 56,
                        output = "Process 'Gradle Test Executor 1' finished with non-zero exit value 137",
                    )
                    else -> error("unexpected filter: $testFilter")
                }

                override suspend fun runChecker(
                    worktreeDir: File,
                    checkerHome: File,
                    customQualsJar: File,
                    processor: String,
                    quals: List<Fqcn>,
                    checkerCategory: CheckerCategory,
                    guardrailsMode: GuardrailsMode,
                ): CheckerResult {
                    val log = root.resolve("checker.log").apply { writeText("") }
                    return CheckerResult(true, 0, true, 0, 0, emptyList(), log)
                }
            }
            val emptyPatch = root.resolve("empty.patch").apply { writeText("") }
            val input = VerificationInput(
                sample = VerifiedSample(
                    benchmarkId = BenchmarkId.of("demo", CommitHash("a".repeat(40))),
                    commitHash = CommitHash("a".repeat(40)),
                    parentHash = CommitHash("b".repeat(40)),
                    regressionTest = regCoord,
                    testPatchFile = emptyPatch,
                    testSupportPatchFile = null,
                ),
                repair = RepairResult(
                    repairPatch = emptyPatch,
                    finalCheckerErrorsLog = root.resolve("final.log").apply { writeText("") },
                    antiCheatAuditFile = root.resolve("anti.json").apply { writeText("{}") },
                    guardrailEventsFile = root.resolve("guard.json").apply { writeText("[]") },
                    remainingTypeErrors = 0,
                ),
                lattice = lattice(root),
                annotationsPatch = emptyPatch,
                worktreeDir = repo,
                verificationScope = VerificationScope.FULL_SUITE,
            )

            val result = VerificationStage(runner).execute(ctx, input)

            val success = assertIs<StageResult.Success<VerificationResult>>(result)
            assertEquals(EvalVerdict.VERIFICATION_MISSING, success.data.verdict)
        } finally {
            root.deleteRecursively()
        }
    }
}
