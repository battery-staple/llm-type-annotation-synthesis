package pipeline.db

import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.ports.TestStatus
import pipeline.stages.CheckerCategory
import pipeline.stages.EvalVerdict
import pipeline.stages.GuardrailsMode
import pipeline.stages.RunId
import pipeline.stages.VerificationScope

class CachedVerificationEvidenceTest {

    private fun runRecord(runId: RunId, scope: VerificationScope) = EvaluationRunRecord(
        runId = runId,
        benchmarkId = "bench",
        commitHash = "abc123",
        repoId = "repo",
        repoName = "repo",
        gitUrl = "local",
        defaultBranch = "main",
        configYaml = "{}",
        parentCommit = "parent",
        authorDate = Instant.now().toString(),
        commitMsg = "test",
        sampleIndex = 0,
        sampleTemperature = 0.0,
        configSnapshot = "{}",
        guardrailsMode = GuardrailsMode.LENIENT,
        verificationScope = scope,
        startedAt = Instant.now().toString()
    )

    private suspend fun seedVerificationRun(
        db: SQLiteDatabaseManager,
        runId: RunId,
        scope: VerificationScope,
        stepId: String,
        casKey: String,
        cacheHit: Boolean = false,
        regStatus: TestStatus = TestStatus.PASSED,
        suiteStatuses: List<TestStatus> = listOf(TestStatus.PASSED),
        checkerErrors: Int = 0
    ) {
        db.recordRunStart(runRecord(runId, scope))
        db.recordStep(
            StepTrajectoryRecord(
                stepId = stepId,
                runId = runId,
                stepNumber = 6,
                attemptNumber = 1,
                stepName = "verification",
                casKey = casKey,
                cacheHit = cacheHit,
                success = true,
                startedAt = Instant.now().toString(),
                completedAt = Instant.now().toString()
            )
        )
        db.recordStageTelemetry(
            TelemetryProjection(
                checkerRuns = listOf(
                    CheckerRunRecord(
                        checkerRunId = "checker-$runId",
                        runId = runId,
                        stepId = stepId,
                        stage = "verification_final",
                        attemptNumber = 1,
                        processor = "proc",
                        checkerCategory = CheckerCategory.BUILTIN_CHECKER,
                        quals = "",
                        exitCode = 0,
                        success = true,
                        checkerInvoked = true,
                        errorCount = checkerErrors,
                        warningCount = 0,
                        diagnosticsLogPath = null
                    )
                ),
                checkerDiagnostics = listOf(
                    CheckerDiagnosticRecord(
                        diagnosticId = "diag-$runId",
                        runId = runId,
                        stepId = stepId,
                        checkerRunId = "checker-$runId",
                        stage = "verification_final",
                        turnIndex = null,
                        severity = "error",
                        checkerName = "Nullness",
                        errorCategory = "nullness",
                        filePath = "src/Foo.java",
                        lineNumber = 42,
                        enclosingMethod = "foo",
                        message = "problem",
                        localizationTier = 1
                    )
                )
            )
        )
        db.recordStageTelemetry(
            TelemetryProjection(
                testRuns = listOf(
                    TestRunRecord(
                        testRunId = "reg-$runId",
                        runId = runId,
                        stepId = stepId,
                        stage = "verification",
                        suiteKind = "regression_test",
                        attemptNumber = 1,
                        scope = scope,
                        exitCode = if (regStatus == TestStatus.PASSED) 0 else 1,
                        compileFailed = false,
                        testsFound = 1,
                        passedCount = if (regStatus == TestStatus.PASSED) 1 else 0,
                        failedCount = if (regStatus == TestStatus.PASSED) 0 else 1,
                        skippedCount = 0,
                        success = regStatus == TestStatus.PASSED,
                        xmlPath = "reg.xml"
                    ),
                    TestRunRecord(
                        testRunId = "suite-$runId",
                        runId = runId,
                        stepId = stepId,
                        stage = "verification",
                        suiteKind = "pre_existing_suite",
                        attemptNumber = 1,
                        scope = scope,
                        exitCode = if (suiteStatuses.all { it == TestStatus.PASSED }) 0 else 1,
                        compileFailed = false,
                        testsFound = suiteStatuses.size,
                        passedCount = suiteStatuses.count { it == TestStatus.PASSED },
                        failedCount = suiteStatuses.count { it == TestStatus.FAILED || it == TestStatus.ERROR },
                        skippedCount = 0,
                        success = suiteStatuses.all { it == TestStatus.PASSED },
                        xmlPath = "suite.xml"
                    )
                ),
                testExecutions = buildList {
                    add(
                        TestExecutionRecord(
                            executionId = "exec-reg-$runId",
                            runId = runId,
                            stepId = stepId,
                            testRunId = "reg-$runId",
                            stage = "verification",
                            turnIndex = null,
                            testSuite = "com.example",
                            testClass = "com.example.FooTest",
                            testMethod = "testBar",
                            isRegressionTest = true,
                            status = regStatus,
                            durationMs = 5,
                            failureMessage = null
                        )
                    )
                    suiteStatuses.forEachIndexed { index, status ->
                        add(
                            TestExecutionRecord(
                                executionId = "exec-suite-$runId-$index",
                                runId = runId,
                                stepId = stepId,
                                testRunId = "suite-$runId",
                                stage = "verification",
                                turnIndex = null,
                                testSuite = "com.example",
                                testClass = "com.example.OtherTest",
                                testMethod = "test$index",
                                isRegressionTest = false,
                                status = status,
                                durationMs = 5,
                                failureMessage = null
                            )
                        )
                    }
                }
            )
        )
        db.finishRun(runId, "success")
    }

    private fun withDb(block: suspend (SQLiteDatabaseManager) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("cached-verification-evidence-test").toFile()
        try {
            SQLiteDatabaseManager(File(dir, "pipeline.db")).use { db -> block(db) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun query(db: SQLiteDatabaseManager, sql: String, vararg params: String): List<String> =
        db.connectionForReads().prepareStatement(sql).use { s ->
            params.forEachIndexed { index, value -> s.setString(index + 1, value) }
            s.executeQuery().use { rs ->
                val values = mutableListOf<String>()
                while (rs.next()) values += rs.getString(1)
                values
            }
        }

    @Test
    fun `cache hit copies evidence and the verdict view reports the cached verdict`() = withDb { db ->
        val origin = RunId("origin-run")
        val cached = RunId("cached-run")
        val originStep = "origin-step"
        val cachedStep = "cached-step"
        val casKey = "verification-cas-key"
        seedVerificationRun(db, origin, VerificationScope.FULL_SUITE, originStep, casKey)
        db.recordRunStart(runRecord(cached, VerificationScope.FULL_SUITE))
        db.recordStep(
            StepTrajectoryRecord(
                stepId = cachedStep,
                runId = cached,
                stepNumber = 6,
                attemptNumber = 1,
                stepName = "verification",
                casKey = casKey,
                cacheHit = true,
                success = true,
                startedAt = Instant.now().toString(),
                completedAt = Instant.now().toString()
            )
        )
        db.finishRun(cached, "success")

        assertEquals(EvalVerdict.VERIFICATION_MISSING, db.readVerdict(cached))

        assertTrue(db.copyCachedVerificationEvidence(cached, cachedStep, casKey))
        assertEquals(EvalVerdict.FULL_SUCCESS, db.readVerdict(cached))

        val originChecker = query(db, "SELECT checker_run_id FROM checker_runs WHERE run_id=?", origin.value)
        val cachedChecker = query(db, "SELECT checker_run_id FROM checker_runs WHERE run_id=?", cached.value)
        assertEquals(listOf("checker-$origin"), originChecker, "origin checker row must be untouched")
        assertEquals(1, cachedChecker.size)
        assertNotEquals(originChecker.single(), cachedChecker.single())

        assertEquals(
            listOf(cachedStep),
            query(db, "SELECT DISTINCT step_id FROM checker_runs WHERE run_id=?", cached.value)
        )
        assertEquals(
            listOf(originStep),
            query(db, "SELECT DISTINCT step_id FROM checker_runs WHERE run_id=?", origin.value)
        )
        val cachedDiagnostics = query(db, "SELECT diagnostic_id FROM checker_diagnostics WHERE run_id=?", cached.value)
        assertEquals(1, cachedDiagnostics.size)
        assertNotEquals("diag-$origin", cachedDiagnostics.single())
        assertEquals(
            listOf("diag-$origin"),
            query(db, "SELECT diagnostic_id FROM checker_diagnostics WHERE run_id=?", origin.value)
        )
        assertEquals(2, query(db, "SELECT execution_id FROM test_executions WHERE run_id=?", cached.value).size)
        assertEquals(2, query(db, "SELECT test_run_id FROM test_runs WHERE run_id=?", cached.value).size)
    }

    @Test
    fun `repeated copy does not duplicate evidence`() = withDb { db ->
        val origin = RunId("origin")
        val cached = RunId("cached")
        val casKey = "key"
        seedVerificationRun(db, origin, VerificationScope.FULL_SUITE, "origin-step", casKey)
        db.recordRunStart(runRecord(cached, VerificationScope.FULL_SUITE))
        db.recordStep(
            StepTrajectoryRecord(
                stepId = "cached-step", runId = cached, stepNumber = 6, attemptNumber = 1,
                stepName = "verification", casKey = casKey, cacheHit = true, success = true
            )
        )
        db.finishRun(cached, "success")

        assertTrue(db.copyCachedVerificationEvidence(cached, "cached-step", casKey))
        val first = query(db, "SELECT checker_run_id FROM checker_runs WHERE run_id=?", cached.value)
        assertTrue(db.copyCachedVerificationEvidence(cached, "cached-step", casKey))
        assertEquals(first, query(db, "SELECT checker_run_id FROM checker_runs WHERE run_id=?", cached.value))
        assertEquals(2, query(db, "SELECT test_run_id FROM test_runs WHERE run_id=?", cached.value).size)
        assertEquals(EvalVerdict.FULL_SUCCESS, db.readVerdict(cached))
    }

    @Test
    fun `missing origin evidence leaves no fabricated verdict`() = withDb { db ->
        val cached = RunId("orphan-cached")
        db.recordRunStart(runRecord(cached, VerificationScope.FULL_SUITE))
        db.recordStep(
            StepTrajectoryRecord(
                stepId = "orphan-step", runId = cached, stepNumber = 6, attemptNumber = 1,
                stepName = "verification", casKey = "missing-origin", cacheHit = true, success = true
            )
        )
        db.finishRun(cached, "success")

        assertFalse(db.copyCachedVerificationEvidence(cached, "orphan-step", "missing-origin"))
        assertTrue(query(db, "SELECT checker_run_id FROM checker_runs WHERE run_id=?", cached.value).isEmpty())
        assertTrue(query(db, "SELECT test_run_id FROM test_runs WHERE run_id=?", cached.value).isEmpty())
        assertEquals(EvalVerdict.VERIFICATION_MISSING, db.readVerdict(cached))
    }

    @Test
    fun `backfill selection finds cached runs without evidence`() = withDb { db ->
        val origin = RunId("origin")
        val cached = RunId("cached")
        val casKey = "backfill-key"
        seedVerificationRun(db, origin, VerificationScope.FULL_SUITE, "origin-step", casKey)
        db.recordRunStart(runRecord(cached, VerificationScope.FULL_SUITE))
        db.recordStep(
            StepTrajectoryRecord(
                stepId = "cached-step", runId = cached, stepNumber = 6, attemptNumber = 1,
                stepName = "verification", casKey = casKey, cacheHit = true, success = true
            )
        )
        db.finishRun(cached, "success")

        assertEquals(listOf(cached), db.pendingCachedVerificationCopies().map { it.first })
        assertTrue(db.copyCachedVerificationEvidence(cached, "cached-step", casKey))
        assertTrue(db.pendingCachedVerificationCopies().isEmpty())
    }

    @Test
    fun `non cached verification keeps its own evidence and verdict`() = withDb { db ->
        val run = RunId("live-run")
        seedVerificationRun(
            db, run, VerificationScope.FULL_SUITE, "live-step", "live-key",
            regStatus = TestStatus.FAILED
        )
        assertEquals(EvalVerdict.TYPE_SUCCESS_RUNTIME_FAIL, db.readVerdict(run))

        // A non-cache-hit run already has evidence, so the copy is a no-op.
        assertTrue(db.copyCachedVerificationEvidence(run, "live-step", "live-key"))
        assertEquals(listOf("checker-$run"), query(db, "SELECT checker_run_id FROM checker_runs WHERE run_id=?", run.value))
        assertEquals(EvalVerdict.TYPE_SUCCESS_RUNTIME_FAIL, db.readVerdict(run))
    }
}
