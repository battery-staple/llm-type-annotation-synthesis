package pipeline.stages

import java.io.File
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.w3c.dom.Element
import mu.KotlinLogging
import pipeline.cas.ArtifactNames
import pipeline.cas.CacheKeys
import pipeline.cas.CasEngine
import pipeline.cas.StageArtifactWriter
import pipeline.db.CheckerDiagnosticRecord
import pipeline.db.CheckerRunRecord
import pipeline.db.TelemetryProjection
import pipeline.db.TestExecutionRecord
import pipeline.db.TestRunRecord
import pipeline.ports.BuildRunner
import pipeline.runners.BuildMetrics
import pipeline.runners.DeclarationValidity
import pipeline.runners.DeclarationValidityEvidence
import pipeline.ports.CheckerResult
import pipeline.ports.TestOutcome
import pipeline.ports.TestRunResult
import pipeline.ports.TestStatus
import pipeline.stages.IngestionStage.Companion.contentHashOrMissing
import pipeline.util.Git
import pipeline.validators.SourceRoots
import pipeline.util.PipelineJson

/**
 * Ground-truth verification.
 *
 * Reconstructs the repaired workspace (clean C-1 + `annotations.patch` +
 * `repair.patch`, each verified with `git apply --check` first), runs the
 * final Checker Framework pass, executes the regression test, optionally runs
 * the pre-existing suite, and assigns a terminal [EvalVerdict] using the exact
 * precedence from implementation-plan §3 (verification stage, step 5).
 *
 * This stage never updates `evaluation_runs.status`; run finalization is
 * owned by the orchestrator.
 */
class VerificationStage(private val buildRunner: BuildRunner) : PipelineStage<VerificationInput, VerificationResult> {
    override val stageName: StageName = StageName.VERIFICATION

    /** Checker and test replay are deterministic given the applied patches and scope. */
    override val isDeterministic: Boolean = true

    private val log = KotlinLogging.logger {}

    override fun computeCacheKey(ctx: RunContext, input: VerificationInput): CasKey {
        val stageInput = mapOf(
            "annotations_patch" to contentHashOrMissing(input.annotationsPatch),
            "repair_patch" to contentHashOrMissing(input.repair.repairPatch),
            "repair_final_log" to contentHashOrMissing(input.repair.finalCheckerErrorsLog),
            "repair_remaining_errors" to input.repair.remainingTypeErrors,
            // Checker reuse replaces a live run with carried repair evidence;
            // the evidence identity must be part of the key so a fresh result
            // and a stale-result fallback never share a verification bundle.
            "repair_checker_evidence" to listOf(
                input.repair.finalCheckerOnFinalTree.toString(),
                input.repair.finalCheckerInvoked.toString(),
                input.repair.finalCheckerSuccess.toString(),
                input.repair.finalCheckerTimedOut.toString(),
                input.repair.finalCheckerExitCode?.toString().orEmpty(),
                input.repair.finalCheckerWarningCount?.toString().orEmpty(),
                input.repair.finalCheckerProcessor.orEmpty(),
                input.repair.finalCheckerCategory?.name.orEmpty(),
                input.repair.finalCheckerQuals.sorted().joinToString(","),
                input.repair.finalCheckerCustomQualsJarSha.orEmpty(),
            ).joinToString("|"),
            "processor" to input.lattice.processor,
            "custom_quals_jar_sha" to contentHashOrMissing(input.lattice.customQualsJar),
            "quals" to input.lattice.qualifierClassNames.map { it.value }.sorted(),
            "checker_category" to input.lattice.checkerCategory.name.lowercase(),
            "sample_commit" to input.sample.commitHash.hash,
            "sample_parent" to input.sample.parentHash.hash,
            "test_class" to input.sample.regressionTest.testClass.value,
            "test_method" to input.sample.regressionTest.testMethod,
            "test_patch" to contentHashOrMissing(input.sample.testPatchFile),
            // An empty support artifact and a legacy bundle with no artifact
            // are applied identically; share their key instead of fragmenting
            // otherwise byte-for-byte equivalent verification results.
            "test_support" to input.sample.testSupportPatchFile.let { file ->
                if (file != null && file.isFile && file.length() > 0L) contentHashOrMissing(file) else "missing"
            },
            "verification_scope" to input.verificationScope.name.lowercase(),
            "declaration_validity" to contentHashOrMissing(input.declarationValidityFile),
        )
        val configSlice = buildConfigSlice(ctx.build) + buildTimeoutConfig(ctx) + buildStageRetryConfig(ctx) + mapOf(
            "verification_scope" to ctx.config.verification.scope.name.lowercase(),
            "verification_baseline" to ctx.config.verification.baseline,
            "guardrails_mode" to ctx.config.guardrails.mode.name.lowercase(),
            // Every Gradle call here (checker and runTests) takes the lattice's
            // processor, category and qualifiers, which stageInput already keys.
            // These project-level entries are kept only so existing keys stay valid.
            "checker_processor" to ctx.config.checker.processor,
            "checker_category" to ctx.config.checker.category.name.lowercase(),
            "checker_quals" to RETIRED_CHECKER_QUALS_KEY,
            "source_compatibility" to ctx.sourceCompatibility,
            "target_compatibility" to ctx.targetCompatibility
        )
        return CacheKeys.compute(
            ctx = ctx,
            stage = stageName,
            stageInput = stageInput,
            upstreamKeys = emptyList(),
            configSlice = configSlice,
            promptTemplate = null,
            includeSampleIdentity = !isDeterministic
        )
    }

    override suspend fun execute(ctx: RunContext, input: VerificationInput): StageResult<VerificationResult> {
        val worktree = input.worktreeDir

        // a. Fresh clean C-1 baseline, then apply both patches in order.
        log.info { "Verification ${input.sample.benchmarkId}: resetting worktree to clean C-1" }
        Git.requireOk(Git.run(worktree, "reset", "--hard", timeoutSeconds = 300), "git reset --hard (verification)")
        Git.requireOk(
            Git.run(worktree, "clean", "-fdx", timeoutSeconds = 300),
            "git clean -fdx (verification)"
        )
        applyPatchOrHalt(worktree, input.annotationsPatch, "annotations.patch")
        log.info { "Verification: annotations.patch applied" }
        applyPatchOrHalt(worktree, input.repair.repairPatch, "repair.patch")
        log.info { "Verification: repair.patch applied" }

        // Test-side patches are applied in the same order as triage (support
        // before test) and before any checker/test invocation. A patch that
        // does not apply degrades to missing evidence rather than halting.
        val supportPatchOk = applyPatchOrWarn(
            worktree, input.sample.testSupportPatchFile, ArtifactNames.TEST_SUPPORT_PATCH
        )
        val testPatchOk = supportPatchOk &&
            applyPatchOrWarn(worktree, input.sample.testPatchFile, ArtifactNames.TEST_PATCH)
        if (!testPatchOk) {
            log.warn { "Verification: test-side patches do not apply; regression evidence missing" }
        }

        val cas = CasEngine(ctx.casDir)
        val stagingDir = cas.createStagingDir(stageName)
        val writer = StageArtifactWriter(
            stageName = stageName,
            bundleDir = stagingDir,
            upstreamKeys = emptyList(),
            // Deterministic bundle: not owned by any one sample, so it must not
            // claim a sample's identity when reused across seeds.
            sampleIndex = 0,
            sampleTemperature = 0.0
        )

        // b. Final checker run (main sources only, via BuildRunner). When the
        // repair stage's last checker already ran on this exact production
        // tree and the test-side patches touch test roots only, reuse its
        // evidence (see repairCheckerReusable) instead of paying for a second
        // identical checker pass; everything downstream (telemetry row, log
        // artifact, declaration-validity gate, verdict) is unchanged.
        val metrics = BuildMetrics(ctx, buildRunner)
        val reuseRepairChecker = repairCheckerReusable(
            ctx.productionRoots, ctx.testRoots, input, supportPatchOk, testPatchOk
        )
        val checker = if (reuseRepairChecker) {
            log.info { "Verification: reusing repair final checker evidence (production sources unchanged by test patches)" }
            CheckerResult(
                success = true,
                exitCode = input.repair.finalCheckerExitCode!!,
                checkerInvoked = true,
                errorCount = input.repair.remainingTypeErrors,
                warningCount = input.repair.finalCheckerWarningCount!!,
                diagnostics = input.repair.finalCheckerDiagnostics,
                diagnosticsLog = input.repair.finalCheckerErrorsLog,
                timedOut = false
            )
        } else {
            log.info { "Verification: running final checker ${input.lattice.processor}" }
            metrics.checker(
                "final checker",
                worktreeDir = worktree,
                checkerHome = File(ctx.config.environment.checkerFrameworkHome),
                customQualsJar = input.lattice.customQualsJar,
                processor = input.lattice.processor,
                quals = input.lattice.qualifierClassNames,
                checkerCategory = input.lattice.checkerCategory,
                guardrailsMode = ctx.config.guardrails.mode
            )
        }
        val checkerLogArtifact = writer.copyIn(ArtifactNames.FINAL_CHECKER_ERRORS, checker.diagnosticsLog)
        val checkerRunId = TelemetryIds.id()
        recordCheckerTelemetry(ctx, input, checker, checkerRunId, checkerLogArtifact.absolutePath)
        if (checker.timedOut) return StageResult.TransientFailure(
            RuntimeException("Verification checker timed out"), 0, emptyList()
        )

        val checkerMissing = !checker.checkerInvoked || !checker.success
        val remainingCheckerErrors: Int? = if (checkerMissing) null else checker.errorCount

        // Defense in depth: re-apply the application handoff predicate to the
        // final tree. A cached/restored patch produced before the gate existed,
        // or a patch that bypassed it, must not be reported as a repair failure.
        val validityEvidence = input.declarationValidityFile?.let { file ->
            runCatching {
                PipelineJson.json.decodeFromString(DeclarationValidityEvidence.serializer(), file.readText())
            }.getOrNull()
        }
        if (input.declarationValidityFile != null && validityEvidence == null) return StageResult.TransientFailure(
            RuntimeException("declaration validity evidence unreadable: ${input.declarationValidityFile.absolutePath}"),
            0,
            emptyList(),
        )
        if (validityEvidence != null &&
            (validityEvidence.gateVersion != DeclarationValidity.GATE_VERSION ||
                validityEvidence.classifierRev != DeclarationValidity.CLASSIFIER_REV)
        ) {
            throw StageHaltException("declaration validity evidence version mismatch")
        }
        if (!checkerMissing && validityEvidence != null) {
            val newMalformed = DeclarationValidity.newMalformed(
                checker.diagnostics, worktree, validityEvidence.baselineMalformedKeys,
            )
            if (newMalformed.isNotEmpty()) {
                throw StageTerminalException(
                    StageTerminalException.INVALID_ANNOTATION,
                    "final tree contains ${newMalformed.size} malformed declaration annotation(s): " +
                        newMalformed.take(10).joinToString("; ") {
                            "${it.filePath}:${it.lineNumber} [${it.errorCategory}] ${it.message}"
                        },
                )
            }
            // Declaration-owned diagnostics are satisfiability failures whose
            // only fix is a declaration or annotation edit. Blind repair cannot
            // reach them, so leaving them on the final tree must not be scored
            // as a repair failure (FIXER_INCOMPLETE); it is an application defect.
            val newDeclarationOwned = DeclarationValidity.newDeclarationOwned(
                checker.diagnostics, worktree, validityEvidence.baselineDeclarationOwnedKeys,
            )
            if (newDeclarationOwned.isNotEmpty()) {
                throw StageTerminalException(
                    StageTerminalException.INVALID_ANNOTATION,
                    "final tree contains ${newDeclarationOwned.size} declaration-owned checker diagnostic(s): " +
                        newDeclarationOwned.take(10).joinToString("; ") {
                            "${it.filePath}:${it.lineNumber} [${it.errorCategory}] ${it.message}"
                        },
                )
            }
        }

        // c. Run T_reg on the tree assembled above.
        var regPassed = false
        var regEvidenceMissing = true
        var regLinkageError = false
        var regResult: TestRunResult? = null
        var regXmlName: String? = null
        var regFailedOutcomes: List<TestOutcome> = emptyList()
        var suiteFailedOutcomes: List<TestOutcome> = emptyList()
        var suiteExcludedFailedOutcomes: List<TestOutcome> = emptyList()
        if (testPatchOk) {
            log.info { "Verification: running T_reg ${input.sample.regressionTest}" }
            val result = metrics.tests("regression test", worktree, testFilter = input.sample.regressionTest, checker = input.lattice.toCheckerConfig())
            regResult = result
            val hasPassed = result.outcomes.any { it.status == TestStatus.PASSED }
            val hasFailure = result.outcomes.any { it.status == TestStatus.FAILED || it.status == TestStatus.ERROR }
            regPassed = hasPassed && !hasFailure
            // A nonzero exit is valid evidence only when the report contains
            // test failures; compile failures, timeouts and linkage errors
            // (the test never actually ran) remain incomplete.
            regLinkageError = TestPatchSupport.hasLinkageFailure(result)
            regEvidenceMissing = regressionEvidenceMissing(result) || regLinkageError
            regXmlName = snapshotXmls(writer, result, ArtifactNames.TEST_RESULTS_XML)
            recordTestTelemetry(
                ctx,
                input,
                result,
                suiteKind = "regression_test",
                xmlArtifactName = regXmlName,
                isRegressionRun = true,
                linkageFailure = regLinkageError
            )
            if (result.timedOut) return StageResult.TransientFailure(
                RuntimeException("Verification regression test timed out"), 0, emptyList()
            )
            regFailedOutcomes = result.outcomes.filter {
                it.status == TestStatus.FAILED || it.status == TestStatus.ERROR
            }
            log.info { "Verification: T_reg passed=$regPassed evidenceMissing=$regEvidenceMissing outcomes=${result.outcomes.size}" }
        } else {
            // Record the missing-evidence run shape with zero counts for forensics.
            regXmlName = writer.writeText(ArtifactNames.TEST_RESULTS_XML, "<missing>test patch did not apply; no regression run</missing>").name
        }

        // d. Pre-existing suite (full_suite only).
        var suitePassed: Boolean? = null
        var suiteReportMissing = false
        var suiteLinkageError = false
        var suiteCompileFailed = false
        var suiteExecuted = 0
        var suiteFailed = 0
        var suiteXmlName: String? = null
        if (input.verificationScope == VerificationScope.FULL_SUITE) {
            // Revert test-side patches before running the pre-existing suite so
            // patch-added tests (including inherited abstract-base methods,
            // codegen'd test copies, and @ParameterizedTest invocations) cannot
            // execute and leak into pre-existing suite failure counts.
            restorePreExistingSuiteTree(worktree, input)
            log.info { "Verification: running pre-existing suite" }
            val rawSuiteResult = metrics.tests("full suite", worktree, testFilter = null, checker = input.lattice.toCheckerConfig())
            if (rawSuiteResult.timedOut) {
                recordTestTelemetry(ctx, input, rawSuiteResult, "pre_existing_suite", null)
                return StageResult.TransientFailure(RuntimeException("Verification suite timed out"), 0, emptyList())
            }
            val isExcluded: (TestOutcome) -> Boolean = {
                isTestExcludedByConfig(it, ctx.build.excludedTests)
            }
            var presnapshottedXmlName: String? = null
            val suiteResult = resolvePreExistingSuiteWithFlakeRetry(
                ctx = ctx,
                metrics = metrics,
                worktree = worktree,
                checker = input.lattice.toCheckerConfig(),
                initial = rawSuiteResult,
                stageLabel = "verification",
                isExcluded = isExcluded,
                beforeRetry = {
                    presnapshottedXmlName = snapshotXmls(writer, rawSuiteResult, ArtifactNames.SUITE_RESULTS_XML)
                    stagingDir.resolve(presnapshottedXmlName!!)
                },
            )
            suiteCompileFailed = suiteResult.compileFailed
            val excludedSuiteOutcomes = rawSuiteResult.outcomes.filter(isExcluded)
            val filtered = suiteResult.outcomes
            suiteFailedOutcomes = filtered.filter {
                it.status == TestStatus.FAILED || it.status == TestStatus.ERROR
            }
            suiteExcludedFailedOutcomes = excludedSuiteOutcomes.filter {
                it.status == TestStatus.FAILED || it.status == TestStatus.ERROR
            }
            suiteExecuted = filtered.count { it.status != TestStatus.SKIPPED }
            suiteFailed = suiteFailedOutcomes.size
            // Apply the same evidence rule as T_reg to the pre-existing suite.
            suiteLinkageError = TestPatchSupport.hasLinkageFailure(filtered)
            suiteReportMissing = suiteEvidenceMissing(
                suiteResult,
                suiteExecuted,
                regressionTestFailed = false
            ) || suiteLinkageError
            suitePassed = if (suiteReportMissing || suiteExecuted == 0) null else suiteFailed == 0
            suiteXmlName = presnapshottedXmlName ?: snapshotXmls(writer, suiteResult, ArtifactNames.SUITE_RESULTS_XML)
            // Record telemetry on the filtered pre-existing suite outcomes.
            val adjusted = suiteResult.copy(
                outcomes = filtered,
                testsFound = filtered.size
            )
            recordTestTelemetry(
                ctx,
                input,
                adjusted,
                suiteKind = "pre_existing_suite",
                xmlArtifactName = suiteXmlName,
                reportedFailedCount = rawSuiteResult.outcomes.count {
                    it.status == TestStatus.FAILED || it.status == TestStatus.ERROR
                },
                linkageFailure = suiteLinkageError
            )
            log.info { "Verification: suite executed=$suiteExecuted failed=$suiteFailed reportMissing=$suiteReportMissing linkageError=$suiteLinkageError" }
        }

        // e. Verdict precedence (exact order). A failed task is accepted as
        // test evidence only when its report records a test failure; compile
        // failures, timeouts, and unexplained nonzero exits remain missing.
        val verdict = decideVerdict(
            checkerMissing = checkerMissing,
            regEvidenceMissing = regEvidenceMissing,
            suiteReportMissing = suiteReportMissing,
            remainingCheckerErrors = remainingCheckerErrors,
            suiteFailed = suiteFailed,
            suiteExecuted = suiteExecuted,
            regPassed = regPassed,
            scope = input.verificationScope
        )
        log.info { "Verification ${input.sample.benchmarkId}: verdict=$verdict regPassed=$regPassed suitePassed=$suitePassed remainingErrors=$remainingCheckerErrors" }

        // f. Summary artifact, telemetry already recorded above.
        val regCounts = regResult?.let { countStatuses(it.outcomes) }
        val summary = buildJsonObject {
            put("verdict", JsonPrimitive(verdict.name.lowercase()))
            put("scope", JsonPrimitive(input.verificationScope.name.lowercase()))
            put("baseline", JsonPrimitive(ctx.config.verification.baseline))
            if (regEvidenceMissing) {
                put("regression_test_passed", JsonNull)
            } else {
                put("regression_test_passed", JsonPrimitive(regPassed))
            }
            put("regression_test_evidence_present", JsonPrimitive(!regEvidenceMissing))
            put("regression_linkage_error", JsonPrimitive(regLinkageError))
            put("suite_linkage_error", JsonPrimitive(suiteLinkageError))
            // A build failure before any test ran stays verification_missing;
            // these flags say when that build failure was a compile error.
            put("regression_compile_failed", JsonPrimitive(regResult?.compileFailed ?: false))
            put("suite_compile_failed", JsonPrimitive(suiteCompileFailed))
            if (suitePassed == null) {
                put("original_tests_passed", JsonNull)
            } else {
                put("original_tests_passed", JsonPrimitive(suitePassed))
            }
            if (remainingCheckerErrors == null) {
                put("remaining_checker_errors", JsonNull)
            } else {
                put("remaining_checker_errors", JsonPrimitive(remainingCheckerErrors))
            }
            // checker_run_id is a per-execution telemetry key and is recorded
            // in checker_runs; embedding it would put a random UUID in a
            // bundle shared across seeds.
            put("checker_invoked", JsonPrimitive(checker.checkerInvoked))
            put("checker_success", JsonPrimitive(checker.success))
            put("checker_exit_code", JsonPrimitive(checker.exitCode))
            put("regression_tests_found", JsonPrimitive(regResult?.testsFound ?: 0))
            put("regression_passed_count", JsonPrimitive(regCounts?.first ?: 0))
            put("regression_failed_count", JsonPrimitive(regCounts?.second ?: 0))
            put("regression_skipped_count", JsonPrimitive(regCounts?.third ?: 0))
            put("regression_failed_tests", failedTestsJson(regFailedOutcomes))
            put("suite_executed", JsonPrimitive(suiteExecuted))
            put("suite_failed", JsonPrimitive(suiteFailed))
            put("suite_failed_tests", failedTestsJson(suiteFailedOutcomes))
            // Benchmark tests added by the fix commit that failed in the full
            // suite. They are excluded from `suiteFailed` by design, but their
            // names are the most direct evidence that the bug is not fixed.
            put("suite_excluded_test_failures", failedTestsJson(suiteExcludedFailedOutcomes))
            put("regression_xml", JsonPrimitive(regXmlName ?: ""))
            if (suiteXmlName != null) put("suite_xml", JsonPrimitive(suiteXmlName))
            put("diagnostics_log", JsonPrimitive(ArtifactNames.FINAL_CHECKER_ERRORS))
        }
        val summaryFile = writer.writeJson(ArtifactNames.VERIFICATION_SUMMARY, summary)
        val key = computeCacheKey(ctx, input)
        val manifest = writer.buildManifest(key)
        return StageResult.Success(
            data = VerificationResult(
                verdict = verdict,
                regressionTestPassed = if (regEvidenceMissing) null else regPassed,
                originalTestsPassed = suitePassed,
                remainingCheckerErrors = remainingCheckerErrors,
                testResultsXml = regXmlName?.let { stagingDir.resolve(it) },
                suiteResultsXml = suiteXmlName?.let { stagingDir.resolve(it) },
                verificationSummaryFile = summaryFile
            ),
            casKey = key,
            artifactsManifest = manifest,
            bundleDir = stagingDir
        )
    }

    override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): VerificationResult? {
        return runCatching {
            val summaryFile = bundleDir.resolve(ArtifactNames.VERIFICATION_SUMMARY)
            require(summaryFile.isFile) { "missing ${ArtifactNames.VERIFICATION_SUMMARY}" }
            val summary = PipelineJson.json.decodeFromString(
                kotlinx.serialization.json.JsonObject.serializer(),
                summaryFile.readText()
            )
            fun str(name: String): String? = summary[name]?.toString()?.trim('"')
            fun bool(name: String): Boolean? = summary[name]
                ?.takeUnless { it == JsonNull }
                ?.let { it.toString() == "true" }
            val verdict = EvalVerdict.fromStoredName(str("verdict"))
                ?: return null
            val testXml = bundleDir.resolve(ArtifactNames.TEST_RESULTS_XML).takeIf { it.isFile }
            val suiteXml = bundleDir.resolve(ArtifactNames.SUITE_RESULTS_XML).takeIf { it.isFile }
            VerificationResult(
                verdict = verdict,
                regressionTestPassed = bool("regression_test_passed"),
                originalTestsPassed = summary["original_tests_passed"]?.let {
                    if (it.toString() == "null") null else it.toString().toBooleanStrictOrNull()
                },
                remainingCheckerErrors = summary["remaining_checker_errors"]?.let {
                    if (it.toString() == "null") null else it.toString().toIntOrNull()
                },
                testResultsXml = testXml,
                suiteResultsXml = suiteXml,
                verificationSummaryFile = summaryFile
            )
        }.getOrElse {
            log.warn { "Verification: restoreCached failed: ${it.message}" }
            null
        }
    }

    // --- Helpers -----------------------------------------------------------

    private fun applyPatchOrHalt(worktree: File, patch: File, name: String) {
        require(patch.isFile) { "$name does not exist: ${patch.absolutePath}" }
        if (patch.length() == 0L || patch.readText().isBlank()) {
            log.info { "Verification: $name is empty; nothing to apply" }
            return
        }
        val check = Git.checkPatch(worktree, patch)
        if (check.exitCode != 0) {
            throw StageHaltException("$name does not apply cleanly to its declared baseline: ${check.output.take(2000)}")
        }
        val applied = Git.applyPatch(worktree, patch)
        if (applied.exitCode != 0) {
            throw StageHaltException("$name failed to apply: ${applied.output.take(2000)}")
        }
    }

    /**
     * Restores the worktree to `C-1 + annotations.patch + repair.patch` without
     * `test_support.diff` or `test_patch.diff`. Uses `git clean -fd` (not
     * `-fdx`) so ignored build directories remain warm for the full suite run.
     */
    private fun restorePreExistingSuiteTree(worktree: File, input: VerificationInput) {
        log.info { "Verification: reverting test-side patches before pre-existing suite" }
        Git.requireOk(
            Git.run(worktree, "reset", "--hard", timeoutSeconds = 300),
            "git reset --hard (verification pre-existing suite)"
        )
        Git.requireOk(
            Git.run(worktree, "clean", "-fd", timeoutSeconds = 300),
            "git clean -fd (verification pre-existing suite)"
        )
        applyPatchOrHalt(worktree, input.annotationsPatch, "annotations.patch")
        applyPatchOrHalt(worktree, input.repair.repairPatch, "repair.patch")
    }

    /** Applies a test-side artifact, tolerating a missing/empty patch as a no-op. */
    private fun applyPatchOrWarn(worktree: File, patch: File?, name: String): Boolean {
        if (patch == null || !patch.isFile) return true
        if (patch.length() == 0L) return true
        val text = patch.readText()
        if (text.isBlank() || !TestPatchSupport.hasChanges(text)) return true
        val check = Git.checkPatch(worktree, patch)
        if (check.exitCode != 0) {
            log.warn { "Verification: $name does not apply cleanly: ${check.output.take(500)}" }
            return false
        }
        return Git.applyPatch(worktree, patch).exitCode == 0
    }

    /**
     * Copies the most relevant JUnit XML into the CAS bundle immediately, so a
     * later test task cannot overwrite the report directory first. With
     * several reports, prefers one mentioning the regression class; the suite
     * XML prefers the largest report. With none, writes a wrapper file so the
     * artifact name still exists and the missing evidence is explicit.
     */
    /**
     * Snapshots every JUnit XML produced by one invocation.
     *
     * Copying only the largest file silently dropped small suites — a full-suite
     * run could report `suite_failed=1` while the bundled XML contained only a
     * passing class (cmsx-00b0d381). Multiple reports are merged into one
     * `<testsuites>` document; a single report is copied byte-for-byte.
     */
    private fun snapshotXmls(
        writer: StageArtifactWriter,
        result: TestRunResult,
        artifactName: String,
    ): String {
        val candidates = result.xmlPaths.filter { it.isFile }
        if (candidates.isEmpty()) {
            return writer.writeText(
                artifactName,
                "<missing>no JUnit XML produced by this invocation</missing>"
            ).name
        }
        if (candidates.size == 1) {
            return writer.copyIn(artifactName, candidates.first()).name
        }
        return writer.writeText(artifactName, mergeJUnitXmls(candidates)).name
    }

    private suspend fun recordCheckerTelemetry(
        ctx: RunContext,
        input: VerificationInput,
        checker: CheckerResult,
        checkerRunId: String,
        diagnosticsLogPath: String
    ) {
        val run = CheckerRunRecord(
            checkerRunId = checkerRunId,
            runId = ctx.runId,
            stepId = ctx.stepId,
            stage = "verification_final",
            attemptNumber = ctx.attemptNumber,
            processor = input.lattice.processor,
            checkerCategory = input.lattice.checkerCategory,
            quals = input.lattice.qualifierClassNames.joinToString(",") { it.value },
            exitCode = checker.exitCode,
            success = checker.success,
            checkerInvoked = checker.checkerInvoked,
            errorCount = checker.errorCount,
            warningCount = checker.warningCount,
            diagnosticsLogPath = diagnosticsLogPath,
            timedOut = checker.timedOut,
            createdAt = java.time.Instant.now(),
        )
        val checkerName = input.lattice.processor.substringAfterLast('.')
        val diagnostics = checker.diagnostics.map { diagnostic ->
            CheckerDiagnosticRecord(
                diagnosticId = TelemetryIds.id(),
                runId = ctx.runId,
                stepId = ctx.stepId,
                checkerRunId = checkerRunId,
                stage = "verification_final",
                turnIndex = null,
                severity = diagnostic.severity,
                checkerName = checkerName,
                errorCategory = diagnostic.errorCategory,
                filePath = diagnostic.filePath,
                lineNumber = diagnostic.lineNumber,
                enclosingMethod = null,
                message = diagnostic.message,
                localizationTier = null,
                isBaselineError = false
            )
        }
        ctx.database.recordStageTelemetry(TelemetryProjection(checkerRuns = listOf(run), checkerDiagnostics = diagnostics))
    }

    private suspend fun recordTestTelemetry(
        ctx: RunContext,
        input: VerificationInput,
        result: TestRunResult,
        suiteKind: String,
        xmlArtifactName: String?,
        isRegressionRun: Boolean = false,
        reportedFailedCount: Int? = null,
        linkageFailure: Boolean = false
    ) {
        val outcomes = result.outcomes
        val (passed, failed, skipped) = countStatuses(outcomes)
        val testRunId = TelemetryIds.id()
        val testRun = TestRunRecord(
            testRunId = testRunId,
            runId = ctx.runId,
            stepId = ctx.stepId,
            stage = "verification",
            suiteKind = suiteKind,
            attemptNumber = ctx.attemptNumber,
            scope = input.verificationScope,
            exitCode = result.exitCode,
            compileFailed = result.compileFailed,
            testsFound = result.testsFound,
            passedCount = passed,
            failedCount = failed,
            skippedCount = skipped,
            success = result.success,
            xmlPath = xmlArtifactName,
            timedOut = result.timedOut,
            reportedFailedCount = reportedFailedCount ?: failed,
            linkageFailure = linkageFailure
        )
        val executions = outcomes.map { outcome ->
            TestExecutionRecord(
                executionId = TelemetryIds.id(),
                runId = ctx.runId,
                stepId = ctx.stepId,
                testRunId = testRunId,
                stage = "verification",
                turnIndex = null,
                testSuite = outcome.testClass.packageName.ifBlank { outcome.testClass.value },
                testClass = outcome.testClass.value,
                testMethod = outcome.testMethod,
                isRegressionTest = isRegressionRun ||
                    (
                        outcome.testClass == input.sample.regressionTest.testClass &&
                            outcome.testMethod == input.sample.regressionTest.testMethod
                        ),
                status = outcome.status,
                durationMs = outcome.durationMs,
                failureMessage = outcome.failureMessage,
                failureType = outcome.failureType
            )
        }
        ctx.database.recordStageTelemetry(TelemetryProjection(testRuns = listOf(testRun), testExecutions = executions))
    }

    companion object {
        fun countStatuses(outcomes: List<TestOutcome>): Triple<Int, Int, Int> {
            var passed = 0
            var failed = 0
            var skipped = 0
            outcomes.forEach {
                when (it.status) {
                    TestStatus.PASSED -> passed++
                    TestStatus.FAILED, TestStatus.ERROR -> failed++
                    TestStatus.SKIPPED -> skipped++
                }
            }
            return Triple(passed, failed, skipped)
        }

        /**
         * Evidence means a parseable JUnit report with at least one executed
         * (non-skipped) test. A nonzero exit is acceptable only when the report
         * contains test failures; timeouts and compile failures remain incomplete.
         */
        fun regressionEvidenceMissing(result: TestRunResult): Boolean {
            if (result.xmlPaths.none { it.isFile }) return true
            if (result.testsFound == 0 || result.outcomes.isEmpty()) return true
            if (result.outcomes.none { it.status != TestStatus.SKIPPED }) return true
            if (result.compileFailed || result.timedOut) return true
            val hasReportedFailure = result.outcomes.any {
                it.status == TestStatus.FAILED || it.status == TestStatus.ERROR
            }
            return !result.success && !hasReportedFailure
        }

        /**
         * Suite evidence uses the filtered (non-regression) executed count so
         * the verdict and the persisted view agree: a suite run that only
         * contains the regression test has no pre-existing-suite evidence.
         */
        fun suiteEvidenceMissing(
            result: TestRunResult,
            filteredExecuted: Int,
            regressionTestFailed: Boolean = false
        ): Boolean {
            if (result.xmlPaths.none { it.isFile }) return true
            if (result.testsFound == 0) return true
            if (filteredExecuted == 0) return true
            if (result.compileFailed || result.timedOut) return true
            val hasReportedFailure = result.outcomes.any {
                it.status == TestStatus.FAILED || it.status == TestStatus.ERROR
            }
            return !result.success && !hasReportedFailure && !regressionTestFailed
        }

        /**
         * Terminal evaluation verdict. Lifecycle completion (orchestrator run
         * status) is distinct: callers set `success` when verification
         * executed, even when this returns a substantive failure verdict.
         * `verification_missing` is reserved for genuinely absent/unusable
         * evidence, never for assertion failures backed by valid reports.
         */
        /**
         * Java test methods added by the benchmark's `test_patch.diff`.
         *
         * The patch often adds several tests that encode the fixed behaviour.
         * They are bug evidence, exactly like the designated regression test,
         * and must be excluded from the "pre-existing suite" counts so a
         * type-only fix is reported as TYPE_SUCCESS_RUNTIME_FAIL rather than
         * SUITE_FAILURE.
         */
        /**
         * JUnit 5 reports parameterless tests as `name()` and parameterized
         * invocations as `name(...)[1]`, while a test patch declares the bare
         * method name. Normalizing both sides is what keeps a patch-added
         * benchmark test from being counted as a pre-existing suite failure
         * (cmsx-00b0d381: `rowsByStudent_returnsRowsOrderedByNetId()`).
         */
        internal fun normalizeTestMethodName(raw: String): String =
            normalizeSuiteTestMethodName(raw)

        internal fun isSuiteExcluded(
            outcome: TestOutcome,
            regression: TestCoordinate,
            regressionDisplayName: String?,
            patchTests: Set<TestCoordinate>,
        ): Boolean {
            val normalized = normalizeTestMethodName(outcome.testMethod)
            val isPatched = TestCoordinate(outcome.testClass, normalized) in patchTests
            val isRegression = outcome.testClass == regression.testClass &&
                (
                    normalized == normalizeTestMethodName(regression.testMethod) ||
                        (regressionDisplayName != null &&
                            normalized == normalizeTestMethodName(regressionDisplayName))
                    )
            return isPatched || isRegression
        }

        internal fun failedTestsJson(outcomes: List<TestOutcome>): JsonArray =
            JsonArray(
                outcomes.map { outcome ->
                    buildJsonObject {
                        put("class", JsonPrimitive(outcome.testClass.value))
                        put("method", JsonPrimitive(outcome.testMethod))
                        put("status", JsonPrimitive(outcome.status.name.lowercase()))
                        put("message", JsonPrimitive(outcome.failureMessage?.take(500) ?: ""))
                    }
                }
            )

        /**
         * True when the repair stage's final checker evidence can stand in for
         * verification's own checker run. Fail-closed: any doubt (stale or
         * legacy evidence, identity drift, a support patch with changes, or a
         * test patch touching anything outside test roots) means a live run.
         * Support patches are build configuration by construction and can
         * rewire the checker inputs, so any non-empty one disqualifies reuse
         * even though it never touches production sources directly.
         */
        internal fun repairCheckerReusable(
            productionRoots: List<String>,
            testRoots: List<String>,
            input: VerificationInput,
            supportPatchOk: Boolean,
            testPatchOk: Boolean,
        ): Boolean {
            val repair = input.repair
            if (!repair.finalCheckerOnFinalTree) return false
            if (!repair.finalCheckerInvoked || !repair.finalCheckerSuccess || repair.finalCheckerTimedOut) return false
            repair.finalCheckerExitCode ?: return false
            val warningCount = repair.finalCheckerWarningCount ?: return false
            if (repair.remainingTypeErrors < 0) return false
            if (repair.finalCheckerDiagnostics.count { it.severity == "error" } != repair.remainingTypeErrors) return false
            if (repair.finalCheckerDiagnostics.count { it.severity == "warning" } != warningCount) return false
            val logFile = repair.finalCheckerErrorsLog
            if (!logFile.isFile) return false
            val head = runCatching {
                logFile.inputStream().use { it.readNBytes(64).toString(Charsets.UTF_8) }
            }.getOrDefault("")
            if (head.startsWith("no checker run was performed")) return false
            val lattice = input.lattice
            if (repair.finalCheckerProcessor != lattice.processor) return false
            if (repair.finalCheckerCategory != lattice.checkerCategory) return false
            if (repair.finalCheckerQuals.sorted() != lattice.qualifierClassNames.map { it.value }.sorted()) return false
            if (repair.finalCheckerCustomQualsJarSha != contentHashOrMissing(lattice.customQualsJar)) return false
            if (!supportPatchOk || !testPatchOk) return false
            if (supportPatchHasChanges(input.sample.testSupportPatchFile)) return false
            val testPatch = input.sample.testPatchFile
            val paths = if (testPatch.isFile && testPatch.length() > 0L) {
                ManifestTriageStage.extractPatchedPaths(testPatch.readText())
            } else {
                emptyList()
            }
            return paths.all { path ->
                path.isNotBlank() &&
                    !path.startsWith("/") &&
                    path.split('/').none { it == ".." } &&
                    SourceRoots.isTestDir(path, testRoots) &&
                    !SourceRoots.isProductionPath(path, productionRoots) &&
                    !TestPatchSupport.isBuildConfigPath(path)
            }
        }

        private fun supportPatchHasChanges(file: File?): Boolean {
            if (file == null || !file.isFile || file.length() == 0L) return false
            val text = file.readText()
            return text.isNotBlank() && TestPatchSupport.hasChanges(text)
        }

        internal fun testsAddedByPatch(patchFile: File): Set<TestCoordinate> {
            if (!patchFile.isFile) return emptySet()
            val tests = linkedSetOf<TestCoordinate>()
            var currentFile: String? = null
            var pendingTestAnnotation = false
            patchFile.readLines().forEach { raw ->
                when {
                    raw.startsWith("diff --git ") -> {
                        val parts = raw.removePrefix("diff --git ").trim().split(' ')
                            .filter { it.isNotBlank() }
                        currentFile = parts.lastOrNull()?.removePrefix("b/")
                        pendingTestAnnotation = false
                    }
                    raw.startsWith("+") && !raw.startsWith("+++") -> {
                        val line = raw.removePrefix("+").trim()
                        if (line.startsWith("@Test") ||
                            line.startsWith("@ParameterizedTest") ||
                            line.startsWith("@RepeatedTest")
                        ) {
                            pendingTestAnnotation = true
                        } else if (pendingTestAnnotation) {
                            if (line.startsWith("@")) {
                                // Another annotation (for example @DisplayName)
                                // may sit between @Test and the method.
                                return@forEach
                            }
                            val method = testMethodName(line)
                            if (method != null) {
                                val className = currentFile?.let(::classNameFromTestPath)
                                if (className != null) {
                                    tests += TestCoordinate(Fqcn(className), method)
                                }
                            }
                            pendingTestAnnotation = false
                        }
                    }
                }
            }
            return tests
        }

        private fun testMethodName(line: String): String? =
            Regex(
                """^(?:(?:public|protected|private|static|final|synchronized|abstract)\s+)*""" +
                    """(?:void|[\w$.<>\[\], ?]+)\s+(\w+)\s*\("""
            ).find(line)?.groupValues?.get(1)

        internal fun classNameFromTestPath(path: String): String? {
            val normalized = path.replace('\\', '/').removePrefix("a/").removePrefix("b/")
            val relative = when {
                normalized.contains("/src/test/java/") -> normalized.substringAfter("/src/test/java/")
                normalized.startsWith("src/test/java/") -> normalized.removePrefix("src/test/java/")
                normalized.startsWith("test/") -> normalized.removePrefix("test/")
                else -> return null
            }
            val classPath = relative.removeSuffix(".java")
            if (!classPath.contains('/')) return null
            return classPath.replace('/', '.')
        }

        fun decideVerdict(
            checkerMissing: Boolean,
            regEvidenceMissing: Boolean,
            suiteReportMissing: Boolean,
            remainingCheckerErrors: Int?,
            suiteFailed: Int,
            suiteExecuted: Int,
            regPassed: Boolean,
            scope: VerificationScope
        ): EvalVerdict = when {
            checkerMissing -> EvalVerdict.VERIFICATION_MISSING
            regEvidenceMissing -> EvalVerdict.VERIFICATION_MISSING
            scope == VerificationScope.FULL_SUITE && suiteReportMissing -> EvalVerdict.VERIFICATION_MISSING
            (remainingCheckerErrors ?: 0) > 0 -> EvalVerdict.FIXER_INCOMPLETE
            scope == VerificationScope.FULL_SUITE && suiteFailed > 0 -> EvalVerdict.SUITE_FAILURE
            scope == VerificationScope.REGRESSION_ONLY && regPassed -> EvalVerdict.PARTIAL_SUCCESS_REGRESSION_ONLY
            scope == VerificationScope.FULL_SUITE && regPassed &&
                suiteExecuted > 0 && suiteFailed == 0 -> EvalVerdict.FULL_SUCCESS
            !regPassed && (scope == VerificationScope.REGRESSION_ONLY || suiteFailed == 0) -> EvalVerdict.TYPE_SUCCESS_RUNTIME_FAIL
            else -> EvalVerdict.VERIFICATION_MISSING
        }
    }
}

/**
 * Merges JUnit reports into one `<testsuites>` document.
 *
 * Kept top-level so the artifact policy is testable without constructing a
 * stage: the previous single-largest-file snapshot silently dropped failures
 * from smaller suites.
 */
internal fun mergeJUnitXmls(files: List<File>): String {
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    }
    val builder = factory.newDocumentBuilder()
    val doc = builder.newDocument()
    val root = doc.createElement("testsuites")
    doc.appendChild(root)
    files.forEach { file ->
        val parsed = runCatching { builder.parse(file) }.getOrNull() ?: return@forEach
        val parsedRoot = parsed.documentElement ?: return@forEach
        when (parsedRoot.tagName) {
            "testsuite" -> root.appendChild(doc.importNode(parsedRoot, true))
            "testsuites" -> {
                val children = parsedRoot.childNodes
                for (i in 0 until children.length) {
                    val child = children.item(i)
                    if (child is Element && child.tagName == "testsuite") {
                        root.appendChild(doc.importNode(child, true))
                    }
                }
            }
        }
    }
    // Never replace a readable report with an empty document: if every
    // candidate was malformed, keep the largest file as the best evidence.
    if (!root.hasChildNodes()) {
        return files.maxByOrNull { it.length() }?.let { runCatching { it.readText() }.getOrNull() }
            ?: "<testsuites/>"
    }
    val transformer = TransformerFactory.newInstance().newTransformer()
    transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
    transformer.setOutputProperty(OutputKeys.INDENT, "no")
    val out = StringWriter()
    transformer.transform(DOMSource(doc), StreamResult(out))
    return out.toString()
}
