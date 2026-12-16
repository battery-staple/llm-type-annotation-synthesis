package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import pipeline.cas.ArtifactNames
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.ports.CheckerDiagnostic
import pipeline.ports.CheckerResult
import pipeline.ports.DatabasePort
import pipeline.ports.TestOutcome
import pipeline.ports.TestRunResult
import pipeline.ports.TestStatus
import pipeline.runners.CheckerDiagnosticKey
import pipeline.runners.DeclarationValidity
import pipeline.runners.DeclarationValidityEvidence
import pipeline.runners.key
import pipeline.util.Git
import pipeline.util.PipelineJson
import pipeline.validators.SourceRoots

/** Focused coverage for the test-side patch application and linkage evidence gate. */
class VerificationStageApplicationTest {

    private class RecordingDatabase : DatabasePort {
        val projections = mutableListOf<TelemetryProjection>()
        override suspend fun recordRunStart(run: EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) {
            projections += projection
        }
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

    private val supportPatch = """
        diff --git a/build.gradle b/build.gradle
        new file mode 100644
        --- /dev/null
        +++ b/build.gradle
        @@ -0,0 +1 @@
        +testImplementation 'jakarta.ws.rs:jakarta.ws.rs-api:3.0.0'
    """.trimIndent() + "\n"

    private val testPatch = """
        diff --git a/src/test/java/com/example/AppTest.java b/src/test/java/com/example/AppTest.java
        new file mode 100644
        --- /dev/null
        +++ b/src/test/java/com/example/AppTest.java
        @@ -0,0 +1 @@
        +class AppTest {}
    """.trimIndent() + "\n"

    private fun newPatch(dir: File, name: String, text: String = ""): File =
        File(dir, name).apply { writeText(text) }

    private fun newRepo(tmp: File): File {
        val repo = File(tmp, "repo").apply { mkdirs() }
        fun git(vararg args: String) {
            val result = Git.run(repo, *args)
            require(result.exitCode == 0) { "git ${args.joinToString(" ")} failed: ${result.output}" }
        }
        git("init", "-q")
        git("config", "user.email", "test@example.com")
        git("config", "user.name", "Test User")
        File(repo, "README.md").writeText("base\n")
        git("add", ".")
        git("commit", "-q", "--no-gpg-sign", "-m", "base")
        return repo
    }

    private fun newContext(tmp: File, repo: File): RunContext = RunContext(
        config = ProjectConfig(),
        build = BuildSection(),
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("verification-application"),
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = repo,
        casDir = File(tmp, "cas").apply { mkdirs() },
        worktreeDir = repo,
        agentWorkspaceDir = File(tmp, "agent").apply { mkdirs() },
        database = RecordingDatabase()
    )

    private fun cleanRunner(
        tmp: File,
        log: File,
        onTests: (File) -> Unit,
        linkage: Boolean,
        diagnostics: List<CheckerDiagnostic> = emptyList(),
        onChecker: () -> Unit = {},
    ): BuildRunner =
        object : BuildRunner {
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
                val xml = newPatch(tmp, "TEST-AppTest.xml", "<testsuite/>")
                return TestRunResult(
                    success = false,
                    exitCode = 1,
                    outcomes = listOf(
                        TestOutcome(
                            Fqcn("com.example.AppTest"),
                            "testFix",
                            TestStatus.ERROR,
                            1L,
                            if (linkage) "could not initialize" else "expected:<true> but was:<false>",
                            if (linkage) "java.lang.NoClassDefFoundError" else null
                        )
                    ),
                    xmlPaths = listOf(xml),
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
            ): CheckerResult {
                onChecker()
                return CheckerResult(
                success = true,
                exitCode = 0,
                checkerInvoked = true,
                errorCount = diagnostics.size,
                warningCount = 0,
                diagnostics = diagnostics,
                diagnosticsLog = log
                )
            }
        }

    private fun newInput(
        tmp: File,
        repo: File,
        support: File,
        test: File
    ): VerificationInput = VerificationInput(
        sample = VerifiedSample(
            benchmarkId = BenchmarkId.of("demo", CommitHash("a".repeat(40))),
            commitHash = CommitHash("a".repeat(40)),
            parentHash = CommitHash("b".repeat(40)),
            regressionTest = TestCoordinate(Fqcn("com.example.AppTest"), "testFix"),
            testPatchFile = test,
            testSupportPatchFile = support
        ),
        repair = RepairResult(
            repairPatch = newPatch(tmp, "repair.patch"),
            finalCheckerErrorsLog = newPatch(tmp, "checker-errors.log"),
            antiCheatAuditFile = newPatch(tmp, "anticheat.json"),
            guardrailEventsFile = newPatch(tmp, "guardrails.json"),
            remainingTypeErrors = 0
        ),
        lattice = SynthesizedLattice(
            customQualsJar = newPatch(tmp, "quals.jar"),
            placementGuideFile = newPatch(tmp, "guide.json"),
            customQualsSrcDir = newPatch(tmp, "quals-src"),
            qualifierClassNames = emptyList(),
            qualifiersCount = 0,
            processor = "org.checkerframework.checker.nullness.NullnessChecker",
            checkerCategory = CheckerCategory.BUILTIN_CHECKER
        ),
        annotationsPatch = newPatch(tmp, "annotations.patch"),
        worktreeDir = repo,
        verificationScope = VerificationScope.REGRESSION_ONLY
    )

    /**
     * A satisfiability diagnostic whose only fix is a declaration edit. Blind
     * repair cannot reach it, so it must be attributed to application.
     */
    private fun declarationOwnedDiagnostic(line: Int = 12) = CheckerDiagnostic(
        filePath = "src/main/java/com/example/App.java",
        lineNumber = line,
        severity = "error",
        errorCategory = "contracts.postcondition",
        message = "postcondition is not satisfied on every return path",
    )

    private fun evidenceFile(
        tmp: File,
        baselineDeclarationOwned: List<CheckerDiagnosticKey> = emptyList(),
    ): File = newPatch(
        tmp,
        ArtifactNames.DECLARATION_VALIDITY,
        PipelineJson.json.encodeToString(
            DeclarationValidityEvidence.serializer(),
            DeclarationValidityEvidence(
                gateVersion = DeclarationValidity.GATE_VERSION,
                classifierRev = DeclarationValidity.CLASSIFIER_REV,
                admissible = true,
                baselineFingerprint = DeclarationValidity.fingerprint(emptyList()),
                baselineMalformedKeys = emptyList(),
                malformedKeys = emptyList(),
                baselineDeclarationOwnedKeys = baselineDeclarationOwned,
                declarationOwnedKeys = emptyList(),
            ),
        ),
    )

    @Test
    fun `verification applies support before test and linkage is missing evidence`() = runBlocking {
        val tmp = Files.createTempDirectory("verification-application-").toFile()
        try {
            val repo = newRepo(tmp)
            val ctx = newContext(tmp, repo)
            val log = newPatch(tmp, "checker.log", "no checker diagnostics\n")
            val runner = cleanRunner(tmp, log, onTests = { dir ->
                // Both patches must already be applied at test time.
                assertTrue(File(dir, "build.gradle").readText().contains("jakarta.ws.rs-api"))
                assertTrue(File(dir, "src/test/java/com/example/AppTest.java").isFile)
            }, linkage = true)
            val stage = VerificationStage(runner)
            val result = stage.execute(
                ctx,
                newInput(
                    tmp,
                    repo,
                    newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH, supportPatch),
                    newPatch(tmp, ArtifactNames.TEST_PATCH, testPatch)
                )
            )
            assertTrue(result is StageResult.Success, "verification should complete: $result")
            assertEquals(EvalVerdict.VERIFICATION_MISSING, result.data.verdict)
            assertNull(result.data.regressionTestPassed)
            val summary = PipelineJson.json.parseToJsonElement(
                result.data.verificationSummaryFile.readText()
            ) as JsonObject
            assertEquals(true, summary["regression_linkage_error"]?.toString()?.toBoolean())
            assertEquals(JsonNull, summary["regression_test_passed"])
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `test patch is applied after the support patch it depends on`() = runBlocking {
        val tmp = Files.createTempDirectory("verification-order-").toFile()
        try {
            val repo = newRepo(tmp)
            val ctx = newContext(tmp, repo)
            val log = newPatch(tmp, "checker.log", "no checker diagnostics\n")
            var ran = false
            val runner = cleanRunner(tmp, log, onTests = { dir ->
                ran = true
                val text = File(dir, "build.gradle").readText()
                assertTrue(text.contains("plugins { }"))
                assertTrue(text.contains("dependencies { }"), "test hunk must be applied after the support hunk")
            }, linkage = false)
            // The test hunk's context is the line created by the support patch,
            // so applying it first would make `git apply --check` fail.
            val support = """
                diff --git a/build.gradle b/build.gradle
                new file mode 100644
                --- /dev/null
                +++ b/build.gradle
                @@ -0,0 +1 @@
                +plugins { }
            """.trimIndent() + "\n"
            val test = """
                diff --git a/build.gradle b/build.gradle
                --- a/build.gradle
                +++ b/build.gradle
                @@ -1 +1,2 @@
                 plugins { }
                +dependencies { }
            """.trimIndent() + "\n"
            val result = VerificationStage(runner).execute(
                ctx,
                newInput(
                    tmp,
                    repo,
                    newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH, support),
                    newPatch(tmp, ArtifactNames.TEST_PATCH, test)
                )
            )
            assertTrue(result is StageResult.Success, "verification should complete: $result")
            assertTrue(ran, "T_reg must run when the patches apply in the required order")
            assertEquals(EvalVerdict.TYPE_SUCCESS_RUNTIME_FAIL, result.data.verdict)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `new declaration-owned diagnostic terminates as invalid annotation`() = runBlocking {
        val tmp = Files.createTempDirectory("verification-declaration-owned-").toFile()
        try {
            val repo = newRepo(tmp)
            val ctx = newContext(tmp, repo)
            val log = newPatch(tmp, "checker.log", "contracts.postcondition\n")
            val diagnostic = declarationOwnedDiagnostic()
            val runner = cleanRunner(
                tmp,
                log,
                onTests = {},
                linkage = false,
                diagnostics = listOf(diagnostic),
            )
            val input = newInput(
                tmp,
                repo,
                newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH, supportPatch),
                newPatch(tmp, ArtifactNames.TEST_PATCH, testPatch),
            ).copy(declarationValidityFile = evidenceFile(tmp))

            val error = assertFailsWith<StageTerminalException> {
                VerificationStage(runner).execute(ctx, input)
            }
            assertEquals(StageTerminalException.INVALID_ANNOTATION, error.status)
            val message = error.message.orEmpty()
            assertTrue(message.contains("1 declaration-owned"), message)
            assertTrue(message.contains("App.java:12"), message)
            assertTrue(message.contains("[contracts.postcondition]"), message)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `baseline-owned declaration diagnostic alone does not terminate`() = runBlocking {
        val tmp = Files.createTempDirectory("verification-declaration-baseline-").toFile()
        try {
            val repo = newRepo(tmp)
            val ctx = newContext(tmp, repo)
            val log = newPatch(tmp, "checker.log", "contracts.postcondition\n")
            val diagnostic = declarationOwnedDiagnostic()
            val runner = cleanRunner(
                tmp,
                log,
                onTests = {},
                linkage = false,
                diagnostics = listOf(diagnostic),
            )
            val input = newInput(
                tmp,
                repo,
                newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH, supportPatch),
                newPatch(tmp, ArtifactNames.TEST_PATCH, testPatch),
            ).copy(declarationValidityFile = evidenceFile(tmp, listOf(diagnostic.key(repo))))

            val result = VerificationStage(runner).execute(ctx, input)
            assertTrue(result is StageResult.Success, "verification should complete: $result")
            assertEquals(EvalVerdict.FIXER_INCOMPLETE, result.data.verdict)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun reusableRepair(base: VerificationInput, diagnostics: List<CheckerDiagnostic>): RepairResult =
        base.repair.copy(
            finalCheckerDiagnostics = diagnostics,
            finalCheckerExitCode = 0,
            finalCheckerWarningCount = diagnostics.count { it.severity == "warning" },
            finalCheckerInvoked = true,
            finalCheckerSuccess = true,
            finalCheckerOnFinalTree = true,
            finalCheckerProcessor = base.lattice.processor,
            finalCheckerCategory = base.lattice.checkerCategory,
            finalCheckerQuals = base.lattice.qualifierClassNames.map { it.value },
            finalCheckerCustomQualsJarSha = IngestionStage.contentHashOrMissing(base.lattice.customQualsJar),
        )

    private fun reusable(
        input: VerificationInput,
        supportOk: Boolean = true,
        testOk: Boolean = true,
    ): Boolean = VerificationStage.repairCheckerReusable(
        SourceRoots.DEFAULT_PRODUCTION_ROOTS,
        SourceRoots.DEFAULT_TEST_ROOTS,
        input,
        supportOk,
        testOk,
    )

    @Test
    fun `repair checker reuse predicate fails closed on stale missing or mismatched evidence`() {
        val tmp = Files.createTempDirectory("verification-reuse-predicate-").toFile()
        try {
            val repo = newRepo(tmp)
            val warning = CheckerDiagnostic(
                filePath = "src/main/java/com/example/App.java",
                lineNumber = 3,
                severity = "warning",
                errorCategory = "cat",
                message = "a warning",
            )
            val base = newInput(
                tmp,
                repo,
                newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH),
                newPatch(tmp, ArtifactNames.TEST_PATCH, testPatch),
            )
            val good = reusableRepair(base, listOf(warning))
            assertTrue(reusable(base.copy(repair = good)), "complete fresh evidence on a test-only tree must be reusable")
            assertFalse(reusable(base), "legacy results without carried evidence must run a live checker")
            assertFalse(
                reusable(base.copy(repair = good.copy(finalCheckerOnFinalTree = false))),
                "a stale checker result (tree changed since) must not be reused",
            )
            assertFalse(
                reusable(base.copy(repair = good.copy(finalCheckerProcessor = "com.example.OtherChecker"))),
                "processor drift must not be reused",
            )
            assertFalse(
                reusable(base.copy(repair = good.copy(remainingTypeErrors = 1))),
                "diagnostics that disagree with the error count must not be reused",
            )
            assertFalse(
                reusable(base.copy(repair = good), supportOk = false),
                "unapplied test-side patches must not be reused",
            )

            val withSupport = newInput(
                tmp,
                repo,
                newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH, supportPatch),
                newPatch(tmp, ArtifactNames.TEST_PATCH, testPatch),
            )
            assertFalse(
                reusable(withSupport.copy(repair = reusableRepair(withSupport, listOf(warning)))),
                "any non-empty support patch (build config) must disqualify reuse",
            )

            val productionTestPatch = """
                diff --git a/src/main/java/com/example/App.java b/src/main/java/com/example/App.java
                --- a/src/main/java/com/example/App.java
                +++ b/src/main/java/com/example/App.java
                @@ -1 +1 @@
                -class App {}
                +class App { void m() {} }
            """.trimIndent() + "\n"
            val withProductionTest = newInput(
                tmp,
                repo,
                newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH),
                newPatch(tmp, ArtifactNames.TEST_PATCH, productionTestPatch),
            )
            assertFalse(
                reusable(withProductionTest.copy(repair = reusableRepair(withProductionTest, listOf(warning)))),
                "a test patch touching production sources must run a live checker",
            )
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `verification reuses the repair checker evidence and still records a final checker row`() = runBlocking {
        val tmp = Files.createTempDirectory("verification-checker-reuse-").toFile()
        try {
            val repo = newRepo(tmp)
            val ctx = newContext(tmp, repo)
            val database = ctx.database as RecordingDatabase
            val log = newPatch(tmp, "checker.log", "no checker diagnostics\n")
            var checkerCalls = 0
            val runner = cleanRunner(tmp, log, onTests = {}, linkage = false, onChecker = { checkerCalls++ })
            val warning = CheckerDiagnostic(
                filePath = "src/main/java/com/example/App.java",
                lineNumber = 3,
                severity = "warning",
                errorCategory = "cat",
                message = "a warning",
            )
            val base = newInput(
                tmp,
                repo,
                newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH),
                newPatch(tmp, ArtifactNames.TEST_PATCH, testPatch),
            )
            val input = base.copy(repair = reusableRepair(base, listOf(warning)))

            val result = VerificationStage(runner).execute(ctx, input)
            assertTrue(result is StageResult.Success, "verification should complete: $result")
            assertEquals(0, checkerCalls, "the live checker must not run when repair evidence is reused")
            assertEquals(EvalVerdict.TYPE_SUCCESS_RUNTIME_FAIL, result.data.verdict)
            val rows = database.projections.flatMap { it.checkerRuns }
            val finalRow = rows.singleOrNull { it.stage == "verification_final" }
            assertTrue(finalRow != null, "a synthesized verification_final row must be recorded: $rows")
            assertEquals(0, finalRow.errorCount)
            assertEquals(1, finalRow.warningCount)
            assertEquals(true, finalRow.success)
            assertEquals(true, finalRow.checkerInvoked)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `declaration validity gate still fires on reused repair diagnostics`() = runBlocking {
        val tmp = Files.createTempDirectory("verification-reuse-gate-").toFile()
        try {
            val repo = newRepo(tmp)
            val ctx = newContext(tmp, repo)
            val log = newPatch(tmp, "checker.log", "contracts.postcondition\n")
            var checkerCalls = 0
            val runner = cleanRunner(tmp, log, onTests = {}, linkage = false, onChecker = { checkerCalls++ })
            val diagnostic = declarationOwnedDiagnostic()
            val base = newInput(
                tmp,
                repo,
                newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH),
                newPatch(tmp, ArtifactNames.TEST_PATCH, testPatch),
            )
            val input = base.copy(
                repair = reusableRepair(base, listOf(diagnostic)).copy(
                    remainingTypeErrors = 1,
                    finalCheckerWarningCount = 0,
                    finalCheckerExitCode = 1,
                ),
                declarationValidityFile = evidenceFile(tmp),
            )

            val error = assertFailsWith<StageTerminalException> {
                VerificationStage(runner).execute(ctx, input)
            }
            assertEquals(0, checkerCalls, "reuse must skip the live checker but not the validity gate")
            assertEquals(StageTerminalException.INVALID_ANNOTATION, error.status)
            assertTrue(error.message.orEmpty().contains("1 declaration-owned"), error.message)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `pre-existing suite reverts test-side patches while preserving repair patch and ignored build cache`() = runBlocking {
        val tmp = Files.createTempDirectory("verification-suite-revert-").toFile()
        try {
            val repo = newRepo(tmp)
            // Add a .gitignore for build/ and a tracked production file so we can
            // verify both repair.patch and ignored build/ survive the pre-suite reset.
            File(repo, ".gitignore").writeText("build/\n")
            File(repo, "src/main/java/com/example").mkdirs()
            File(repo, "src/main/java/com/example/App.java").writeText("class App { int v() { return 1; } }\n")
            Git.requireOk(Git.run(repo, "add", "."), "git add")
            Git.requireOk(Git.run(repo, "commit", "-q", "--no-gpg-sign", "-m", "add app"), "git commit")

            val repairPatchText = """
                diff --git a/src/main/java/com/example/App.java b/src/main/java/com/example/App.java
                --- a/src/main/java/com/example/App.java
                +++ b/src/main/java/com/example/App.java
                @@ -1 +1 @@
                -class App { int v() { return 1; } }
                +class App { int v() { return 2; } }
            """.trimIndent() + "\n"

            val ctx = newContext(tmp, repo)
            val log = newPatch(tmp, "checker.log", "no checker diagnostics\n")
            var regSawTestPatch = false
            var regSawSupportPatch = false
            var suiteSawTestPatch = true
            var suiteSawSupportPatch = true
            var suiteSawRepairPatch = false
            var suiteSawBuildCache = false

            val runner = object : BuildRunner {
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
                    val xml = newPatch(tmp, if (testFilter != null) "TEST-reg.xml" else "TEST-suite.xml", "<testsuite/>")
                    return if (testFilter != null) {
                        regSawTestPatch = File(worktreeDir, "src/test/java/com/example/AppTest.java").isFile
                        regSawSupportPatch = File(worktreeDir, "build.gradle").isFile
                        // Simulate Gradle populating an ignored build/ directory during T_reg.
                        File(worktreeDir, "build/classes").mkdirs()
                        File(worktreeDir, "build/classes/marker.txt").writeText("warm")
                        TestRunResult(
                            success = false,
                            exitCode = 1,
                            outcomes = listOf(
                                TestOutcome(
                                    Fqcn("com.example.AppTest"),
                                    "testFix",
                                    TestStatus.FAILED,
                                    1L,
                                    "bug still fails",
                                    "AssertionError"
                                )
                            ),
                            xmlPaths = listOf(xml),
                            compileFailed = false,
                            testsFound = 1,
                            output = ""
                        )
                    } else {
                        suiteSawTestPatch = File(worktreeDir, "src/test/java/com/example/AppTest.java").exists()
                        suiteSawSupportPatch = File(worktreeDir, "build.gradle").exists()
                        suiteSawRepairPatch = File(worktreeDir, "src/main/java/com/example/App.java").readText().contains("return 2;")
                        suiteSawBuildCache = File(worktreeDir, "build/classes/marker.txt").isFile
                        TestRunResult(
                            success = true,
                            exitCode = 0,
                            outcomes = listOf(
                                TestOutcome(
                                    Fqcn("com.example.ExistingTest"),
                                    "existingPasses",
                                    TestStatus.PASSED,
                                    1L,
                                    null,
                                    null
                                )
                            ),
                            xmlPaths = listOf(xml),
                            compileFailed = false,
                            testsFound = 1,
                            output = ""
                        )
                    }
                }

                override suspend fun runChecker(
                    worktreeDir: File,
                    checkerHome: File,
                    customQualsJar: File,
                    processor: String,
                    quals: List<Fqcn>,
                    checkerCategory: CheckerCategory,
                    guardrailsMode: GuardrailsMode
                ): CheckerResult = CheckerResult(
                    success = true,
                    exitCode = 0,
                    checkerInvoked = true,
                    errorCount = 0,
                    warningCount = 0,
                    diagnostics = emptyList(),
                    diagnosticsLog = log
                )
            }

            val base = newInput(
                tmp,
                repo,
                newPatch(tmp, ArtifactNames.TEST_SUPPORT_PATCH, supportPatch),
                newPatch(tmp, ArtifactNames.TEST_PATCH, testPatch)
            )
            val input = base.copy(
                repair = base.repair.copy(repairPatch = newPatch(tmp, "repair.patch", repairPatchText)),
                verificationScope = VerificationScope.FULL_SUITE
            )

            val result = VerificationStage(runner).execute(ctx, input)
            assertTrue(result is StageResult.Success, "verification should complete: $result")
            assertTrue(regSawTestPatch, "T_reg must see test_patch.diff")
            assertTrue(regSawSupportPatch, "T_reg must see test_support.diff")
            assertFalse(suiteSawTestPatch, "pre-existing suite must not see test_patch.diff")
            assertFalse(suiteSawSupportPatch, "pre-existing suite must not see test_support.diff")
            assertTrue(suiteSawRepairPatch, "pre-existing suite must still have repair.patch applied")
            assertTrue(suiteSawBuildCache, "pre-existing suite reset must preserve ignored build/ caches")
            assertEquals(EvalVerdict.TYPE_SUCCESS_RUNTIME_FAIL, result.data.verdict)
        } finally {
            tmp.deleteRecursively()
        }
    }
}
