package pipeline.stages

import java.io.File
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import mu.KotlinLogging
import pipeline.cas.ArtifactNames
import pipeline.cas.CasEngine
import pipeline.cas.StageArtifactWriter
import pipeline.db.CommitTriageUpdate
import pipeline.db.TelemetryProjection
import pipeline.db.TestExecutionRecord
import pipeline.db.TestRunRecord
import pipeline.ports.BuildRunner
import pipeline.runners.BuildMetrics
import pipeline.ports.TestRunResult
import pipeline.ports.TestStatus
import pipeline.util.FileOps
import pipeline.util.Git
import pipeline.util.Hashing
import pipeline.util.PipelineJson

/**
 * Shared deterministic C-1 / C verification and CAS artifact writer for both
 * [ManifestTriageStage] and [AutomatedTriageStage].
 */
internal object TriageVerifier {
    private val log = KotlinLogging.logger {}

    data class VerificationRequest(
        val benchmarkId: BenchmarkId,
        val worktree: IngestionWorktree,
        val regressionTest: TestCoordinate,
        val testPatchFile: File? = null,
        /** Build/config subset of the commit diff; derived from [commitDiff] when absent. */
        val testSupportPatch: String? = null,
        /** Full C-1..C diff, when the caller already computed it (crawler mode). */
        val commitDiff: String? = null,
        val cacheKey: CasKey,
        val sourceProvenance: TriageMode,
        val sampleIndex: Int,
        val sampleTemperature: Double,
        val extraMetadata: Map<String, JsonPrimitive> = emptyMap(),
        val transcript: List<AgentTranscriptEvent> = emptyList()
    )

    suspend fun verify(
        ctx: RunContext,
        buildRunner: BuildRunner,
        req: VerificationRequest
    ): StageResult<VerifiedSample> {
        val repoAnchor = req.worktree.repoDir
        // Both patch artifacts come from the same full C-1..C diff so their
        // paths can never overlap: build/config hunks go to the support patch,
        // test hunks to the test patch, production hunks to the control diff.
        val commitDiff = fullCommitDiff(req)
        val split = commitDiff?.let { TestPatchSupport.split(it, ctx.testRoots) }
        val supportPatch = req.testSupportPatch ?: split?.supportPatch.orEmpty()
        val productionPatch = split?.productionPatch.orEmpty()
        val triageRoot = ctx.worktreeDir.parentFile.resolve("triage_${ctx.runId}")
        val c1Sandbox = triageRoot.resolve("c1")
        val cSandbox = triageRoot.resolve("c")
        val controlSandbox = triageRoot.resolve("production_control")

        FileOps.deleteRecursively(c1Sandbox)
        FileOps.deleteRecursively(cSandbox)
        FileOps.deleteRecursively(controlSandbox)
        log.info { "Triage ${req.benchmarkId}: materializing C-1 sandbox for ${req.regressionTest}" }
        try {
            Git.addWorktree(repoAnchor, c1Sandbox, req.worktree.parentHash.hash, File(ctx.build.wrapperExecutable).name)
        } catch (t: Throwable) {
            return discardFromVerification(
                ctx, req, null, supportPatch, DiscardReason.FIXED_COMMIT_UNAVAILABLE,
                "Cannot materialize C-1 sandbox: ${t.message}"
            )
        }

        try {
            val patchBytes: ByteArray = if (req.testPatchFile != null) {
                req.testPatchFile.readBytes()
            } else {
                val generated = split?.testPatch?.takeIf { it.isNotBlank() }
                    ?: runCatching {
                        val specs = pipeline.validators.SourceRoots.gitPathspecs(ctx.testRoots)
                        Git.diffBetween(
                            repoAnchor,
                            req.worktree.parentHash.hash,
                            req.worktree.commitHash.hash,
                            listOf("--") + specs
                        )
                    }.getOrElse {
                        return discardFromVerification(
                            ctx, req, null, supportPatch, DiscardReason.NO_TEST_FOUND,
                            "Cannot derive test patch from ${req.worktree.parentHash}..${req.worktree.commitHash}: ${it.message}"
                        )
                    }
                generated.toByteArray(Charsets.UTF_8)
            }
            if (patchBytes.isEmpty() || String(patchBytes, Charsets.UTF_8).isBlank()) {
                return discardFromVerification(
                    ctx, req, null, supportPatch, DiscardReason.NO_TEST_FOUND,
                    "Test patch is empty; no regression test found"
                )
            }
            val patchText = String(patchBytes, Charsets.UTF_8)

            val audit = ManifestTriageStage.auditTestPatch(patchText, ctx.testRoots)
            if (!audit.valid) {
                log.warn { "Triage ${req.benchmarkId}: invalid test patch: ${audit.reason}" }
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.INVALID_TEST_PATCH,
                    audit.reason, pathAudit = "rejected: ${audit.reason}"
                )
            }
            if (supportPatch.isNotBlank()) {
                val supportAudit = ManifestTriageStage.auditTestSupportPatch(supportPatch)
                if (!supportAudit.valid) {
                    log.warn { "Triage ${req.benchmarkId}: invalid support patch: ${supportAudit.reason}" }
                    return discardFromVerification(
                        ctx, req, patchBytes, supportPatch, DiscardReason.INVALID_TEST_SUPPORT_PATCH,
                        supportAudit.reason, pathAudit = "rejected: ${supportAudit.reason}"
                    )
                }
            }

            log.info { "Triage ${req.benchmarkId}: compiling unpatched C-1 sandbox" }
            val metrics = BuildMetrics(ctx, buildRunner)
            val c1Build = metrics.compile("C-1 compile", c1Sandbox)
            if (!c1Build.success) {
                if (c1Build.timedOut) return StageResult.TransientFailure(
                    RuntimeException("C-1 compile timed out: ${c1Build.output.take(2000)}"), 0, req.transcript
                )
                ctx.database.updateCommit(
                    CommitTriageUpdate(
                        commitHash = req.worktree.commitHash.hash,
                        triageStatus = "discarded_build_broken",
                        discardReason = DiscardReason.BUILD_BROKEN_UNPATCHED.wireName,
                        compilerErrorLog = c1Build.output.take(8000)
                    )
                )
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.BUILD_BROKEN_UNPATCHED,
                    "Unpatched C-1 does not compile: ${c1Build.output.take(2000)}",
                    c1BuildStatus = "build_broken_unpatched"
                )
            }

            // Apply both patches symmetrically: build/config first, then test
            // source. Triage and verification must see the same tree shape.
            val supportFailure = applyPatchText(c1Sandbox, "support", supportPatch)
            if (supportFailure != null) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.INVALID_TEST_SUPPORT_PATCH,
                    "Test support patch does not apply to C-1: ${supportFailure.take(2000)}"
                )
            }
            val testFailure = applyPatchText(c1Sandbox, "test", patchText)
            if (testFailure != null) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.INVALID_TEST_PATCH,
                    "Test patch does not apply to C-1: ${testFailure.take(2000)}"
                )
            }

            log.info { "Triage ${req.benchmarkId}: running T_reg on C-1 (expecting runtime failure)" }
            val c1Result = metrics.tests("C-1 regression test", c1Sandbox, testFilter = req.regressionTest)
            recordTriageTestTelemetry(ctx, req, c1Result, suiteKind = "regression_test", xmlPath = null)
            if (c1Result.timedOut) return StageResult.TransientFailure(
                RuntimeException("C-1 regression test timed out: ${c1Result.output.take(2000)}"), 0, req.transcript
            )
            // A linkage/initialization error means T_reg never ran: it is not
            // evidence that the bug reproduced, so the benchmark is unusable.
            if (TestPatchSupport.hasLinkageFailure(c1Result)) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.UNUSABLE_REGRESSION_ENVIRONMENT,
                    "T_reg on C-1 failed with a linkage/initialization error: ${linkageDetail(c1Result)}",
                    c1BuildStatus = "ok", c1TestStatus = "linkage_error"
                )
            }
            if (c1Result.compileFailed) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.TEST_COMPILATION_FAILURE,
                    "Test patch does not compile on C-1: ${c1Result.output.take(2000)}",
                    c1BuildStatus = "ok", c1TestStatus = "test_compilation_failure"
                )
            }
            if (c1Result.testsFound == 0) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.NO_TEST_FOUND,
                    "No tests found for ${req.regressionTest} on C-1",
                    c1BuildStatus = "ok", c1TestStatus = "no_test_found"
                )
            }
            val c1Failed = c1Result.outcomes.any { it.status == TestStatus.FAILED || it.status == TestStatus.ERROR }
            val c1Passed = c1Result.outcomes.any { it.status == TestStatus.PASSED }
            if (!c1Failed) {
                val status = if (c1Passed) "test_passes_unpatched" else "skipped_only"
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.TEST_PASSES_UNPATCHED,
                    "T_reg does not fail on C-1 (status=$status)",
                    c1BuildStatus = "ok", c1TestStatus = status
                )
            }

            log.info { "Triage ${req.benchmarkId}: materializing C sandbox; T_reg must pass" }
            try {
                Git.addWorktree(repoAnchor, cSandbox, req.worktree.commitHash.hash, File(ctx.build.wrapperExecutable).name)
            } catch (t: Throwable) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.FIXED_COMMIT_UNAVAILABLE,
                    "Cannot materialize C sandbox: ${t.message}",
                    c1BuildStatus = "ok", c1TestStatus = "failed_as_expected"
                )
            }
            // A manifest-supplied test patch may add a regression test that the
            // upstream commit does not contain. The derived patch is already in
            // C, but an explicit one must be materialized here as well, or the
            // fixed-commit run would never find the test.
            if (req.testPatchFile != null) {
                val fixedPatchFailure = applyTestPatchToFixedCommit(cSandbox, patchText, patchBytes)
                if (fixedPatchFailure != null) {
                    return discardFromVerification(
                        ctx, req, patchBytes, supportPatch, DiscardReason.INVALID_TEST_PATCH,
                        "Test patch does not apply to C: ${fixedPatchFailure.take(2000)}",
                        c1BuildStatus = "ok", c1TestStatus = "failed_as_expected", cTestStatus = "patch_apply_failed"
                    )
                }
            }
            val cResult = metrics.tests("C regression test", cSandbox, testFilter = req.regressionTest)
            recordTriageTestTelemetry(ctx, req, cResult, suiteKind = "regression_test", xmlPath = null)
            if (cResult.timedOut) return StageResult.TransientFailure(
                RuntimeException("C regression test timed out: ${cResult.output.take(2000)}"), 0, req.transcript
            )
            val cPassed = cResult.outcomes.any { it.status == TestStatus.PASSED }
            val cFailed = cResult.outcomes.any { it.status == TestStatus.FAILED || it.status == TestStatus.ERROR }
            val cStatus = when {
                TestPatchSupport.hasLinkageFailure(cResult) -> "linkage_error"
                cResult.compileFailed -> "compile_failed"
                cResult.testsFound == 0 -> "no_test_found"
                cResult.exitCode != 0 -> "gradle_failed"
                cPassed && !cFailed -> "passed"
                else -> "failed"
            }
            if (TestPatchSupport.hasLinkageFailure(cResult)) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.UNUSABLE_REGRESSION_ENVIRONMENT,
                    "T_reg on C failed with a linkage/initialization error: ${linkageDetail(cResult)}",
                    c1BuildStatus = "ok", c1TestStatus = "failed_as_expected", cTestStatus = cStatus
                )
            }
            if (!(cPassed && !cFailed && cResult.exitCode == 0)) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.REGRESSION_DOES_NOT_PASS_ON_FIXED_COMMIT,
                    "T_reg does not pass on C (status=$cStatus)",
                    c1BuildStatus = "ok", c1TestStatus = "failed_as_expected", cTestStatus = cStatus
                )
            }

            // Positive control: C-1 must pass T_reg once the support patch,
            // test patch, and C's production-only changes are all present.
            // A failure here means the benchmark's regression environment is
            // not reproducible from the pieces the pipeline hands downstream.
            log.info { "Triage ${req.benchmarkId}: running positive control on C-1 + support + test + production diff" }
            try {
                Git.addWorktree(repoAnchor, controlSandbox, req.worktree.parentHash.hash, File(ctx.build.wrapperExecutable).name)
            } catch (t: Throwable) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.UNUSABLE_REGRESSION_ENVIRONMENT,
                    "Cannot materialize positive-control sandbox: ${t.message}",
                    c1BuildStatus = "ok", c1TestStatus = "failed_as_expected", cTestStatus = "passed"
                )
            }
            val controlFailures = listOfNotNull(
                applyPatchText(controlSandbox, "support", supportPatch)?.let { "support: $it" },
                applyPatchText(controlSandbox, "test", patchText)?.let { "test: $it" },
                applyPatchText(controlSandbox, "production", productionPatch)?.let { "production: $it" },
            )
            if (controlFailures.isNotEmpty()) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.UNUSABLE_REGRESSION_ENVIRONMENT,
                    "Positive control patches do not apply to C-1: ${controlFailures.joinToString("; ").take(2000)}",
                    c1BuildStatus = "ok", c1TestStatus = "failed_as_expected", cTestStatus = "passed",
                    controlTestStatus = "patch_apply_failed"
                )
            }
            val controlResult = metrics.tests("positive control", controlSandbox, testFilter = req.regressionTest)
            recordTriageTestTelemetry(ctx, req, controlResult, suiteKind = "positive_control", xmlPath = null)
            if (controlResult.timedOut) return StageResult.TransientFailure(
                RuntimeException("Positive control timed out: ${controlResult.output.take(2000)}"), 0, req.transcript
            )
            val controlPassed = controlResult.outcomes.any { it.status == TestStatus.PASSED } &&
                controlResult.outcomes.none { it.status == TestStatus.FAILED || it.status == TestStatus.ERROR } &&
                !controlResult.compileFailed && controlResult.exitCode == 0
            val controlStatus = when {
                TestPatchSupport.hasLinkageFailure(controlResult) -> "linkage_error"
                controlResult.compileFailed -> "compile_failed"
                controlResult.testsFound == 0 -> "no_test_found"
                controlPassed -> "passed"
                else -> "failed"
            }
            if (!controlPassed) {
                return discardFromVerification(
                    ctx, req, patchBytes, supportPatch, DiscardReason.UNUSABLE_REGRESSION_ENVIRONMENT,
                    "Positive control does not pass (status=$controlStatus): ${controlResult.output.take(2000)}",
                    c1BuildStatus = "ok", c1TestStatus = "failed_as_expected", cTestStatus = "passed",
                    controlTestStatus = controlStatus
                )
            }

            val cas = CasEngine(ctx.casDir)
            val stagingDir = cas.createStagingDir(StageName.TRIAGE)
            val writer = StageArtifactWriter(
                stageName = StageName.TRIAGE,
                bundleDir = stagingDir,
                upstreamKeys = emptyList(),
                sampleIndex = req.sampleIndex,
                sampleTemperature = req.sampleTemperature
            )
            writeTriageTranscript(writer, req.transcript)
            writer.writeBytes(ArtifactNames.TEST_PATCH, patchBytes)
            val patchFileRef = stagingDir.resolve(ArtifactNames.TEST_PATCH)
            val supportFileRef = writer.writeText(ArtifactNames.TEST_SUPPORT_PATCH, supportPatch)
            commitDiff?.let { writer.writeText(ArtifactNames.COMMIT_DIFF, it) }
            writer.writeJson(
                ArtifactNames.TRIAGE_METADATA,
                buildJsonObject {
                    put("benchmark_id", JsonPrimitive(req.benchmarkId.canonical))
                    put("c1_commit", JsonPrimitive(req.worktree.parentHash.hash))
                    put("c_commit", JsonPrimitive(req.worktree.commitHash.hash))
                    put("test_patch_path", JsonPrimitive(req.testPatchFile?.name ?: "generated"))
                    put("path_audit_result", JsonPrimitive("accepted"))
                    put("c1_build_status", JsonPrimitive("ok"))
                    put("c1_test_status", JsonPrimitive("failed_as_expected"))
                    put("c_test_status", JsonPrimitive("passed"))
                    put("positive_control_status", JsonPrimitive("passed"))
                    put("support_patch_sha", JsonPrimitive(Hashing.sha256Bytes(supportPatch.toByteArray(Charsets.UTF_8))))
                    commitDiff?.let { put("commit_diff_lines", JsonPrimitive(it.lineSequence().count())) }
                    put("regression_test_class", JsonPrimitive(req.regressionTest.testClass.value))
                    put("regression_test_method", JsonPrimitive(req.regressionTest.testMethod))
                    put("source_provenance", JsonPrimitive(req.sourceProvenance.name.lowercase()))
                    req.extraMetadata.forEach { (k, v) -> put(k, v) }
                }
            )
            val manifest = writer.buildManifest(req.cacheKey)
            ctx.database.updateCommit(
                CommitTriageUpdate(
                    commitHash = req.worktree.commitHash.hash,
                    triageStatus = "verified",
                    regressionTestsFound = 1,
                    testMethodsExtracted = 1,
                    regressionTestClass = req.regressionTest.testClass.value,
                    regressionTestMethod = req.regressionTest.testMethod,
                )
            )
            log.info { "Triage ${req.benchmarkId}: verified (T_reg fails on C-1, passes on C)" }
            return StageResult.Success(
                data = VerifiedSample(
                    benchmarkId = req.benchmarkId,
                    commitHash = req.worktree.commitHash,
                    parentHash = req.worktree.parentHash,
                    regressionTest = req.regressionTest,
                    testPatchFile = patchFileRef,
                    testSupportPatchFile = supportFileRef
                ),
                casKey = req.cacheKey,
                artifactsManifest = manifest,
                bundleDir = stagingDir
            )
        } finally {
            runCatching { Git.removeWorktree(repoAnchor, c1Sandbox) }
                .onFailure { log.warn(it) { "Triage ${req.benchmarkId}: cannot remove C-1 sandbox $c1Sandbox" } }
            runCatching { Git.removeWorktree(repoAnchor, cSandbox) }
                .onFailure { log.warn(it) { "Triage ${req.benchmarkId}: cannot remove C sandbox $cSandbox" } }
            runCatching { Git.removeWorktree(repoAnchor, controlSandbox) }
                .onFailure { log.warn(it) { "Triage ${req.benchmarkId}: cannot remove control sandbox $controlSandbox" } }
            log.info { "Triage ${req.benchmarkId}: sandboxes cleaned" }
        }
    }

    /** Full C-1..C diff (all paths), recomputed only when the caller has no copy. */
    private fun fullCommitDiff(req: VerificationRequest): String? {
        req.commitDiff?.let { return it }
        return runCatching {
            Git.diffBetween(req.worktree.repoDir, req.worktree.parentHash.hash, req.worktree.commitHash.hash)
        }.getOrElse {
            log.warn { "Triage ${req.benchmarkId}: cannot record full commit diff: ${it.message}" }
            null
        }
    }

    private suspend fun discardFromVerification(
        ctx: RunContext,
        req: VerificationRequest,
        patchBytes: ByteArray?,
        testSupportPatch: String,
        reason: DiscardReason,
        details: String,
        pathAudit: String = "accepted",
        c1BuildStatus: String? = null,
        c1TestStatus: String? = null,
        cTestStatus: String? = null,
        controlTestStatus: String? = null
    ): StageResult.Discard = discard(
        ctx = ctx,
        benchmarkId = req.benchmarkId,
        commitHash = req.worktree.commitHash,
        parentHash = req.worktree.parentHash,
        cacheKey = req.cacheKey,
        reason = reason,
        details = details,
        sourceProvenance = req.sourceProvenance,
        sampleIndex = req.sampleIndex,
        sampleTemperature = req.sampleTemperature,
        patchBytes = patchBytes,
        testSupportPatch = testSupportPatch,
        commitDiff = fullCommitDiff(req),
        transcript = req.transcript,
        extraMetadata = buildMap {
            put("test_patch_path", JsonPrimitive(req.testPatchFile?.name ?: "generated"))
            put("path_audit_result", JsonPrimitive(pathAudit))
            if (c1BuildStatus != null) put("c1_build_status", JsonPrimitive(c1BuildStatus))
            if (c1TestStatus != null) put("c1_test_status", JsonPrimitive(c1TestStatus))
            if (cTestStatus != null) put("c_test_status", JsonPrimitive(cTestStatus))
            if (controlTestStatus != null) put("positive_control_status", JsonPrimitive(controlTestStatus))
            put("regression_test_class", JsonPrimitive(req.regressionTest.testClass.value))
            put("regression_test_method", JsonPrimitive(req.regressionTest.testMethod))
            putAll(req.extraMetadata)
        }
    )

    /** Applies a textual patch to a sandbox; returns the failure output, or null on success. */
    private fun applyPatchText(dir: File, label: String, text: String): String? {
        if (text.isBlank() || !TestPatchSupport.hasChanges(text)) return null
        val file = dir.resolve("triage_$label.patch").also { it.writeText(text) }
        val result = Git.applyPatch(dir, file)
        file.delete()
        return if (result.exitCode == 0) null else result.output
    }

    /**
     * Materializes an explicit test patch in the fixed-commit sandbox. The
     * derived test patch is already part of C, but a manifest-supplied patch
     * may add a regression test that the upstream commit never had. A patch
     * that is already present is a no-op, so an explicit patch may also
     * restate a test change the commit itself contains.
     */
    private fun applyTestPatchToFixedCommit(dir: File, text: String, bytes: ByteArray): String? {
        if (text.isBlank() || !TestPatchSupport.hasChanges(text)) return null
        val file = dir.resolve("triage_fixed_test.patch").also { it.writeBytes(bytes) }
        return try {
            val forward = Git.checkPatch(dir, file)
            if (forward.exitCode == 0) {
                val applied = Git.applyPatch(dir, file)
                if (applied.exitCode == 0) null else applied.output
            } else {
                val reverse = Git.run(
                    dir, "apply", "--reverse", "--check", "--whitespace=nowarn",
                    file.absolutePath, timeoutSeconds = 120
                )
                if (reverse.exitCode == 0) null else forward.output
            }
        } finally {
            file.delete()
        }
    }

    /** Short, human-readable reason for a linkage/initialization discard. */
    private fun linkageDetail(result: pipeline.ports.TestRunResult): String =
        result.outcomes.firstOrNull { TestPatchSupport.isLinkageFailure(it.failureMessage) }
            ?.failureMessage?.take(400)
            ?: result.output.lineSequence().firstOrNull { TestPatchSupport.isLinkageFailure(it) }?.take(400)
            ?: "linkage/initialization error in test output"

    private fun writeTriageTranscript(writer: StageArtifactWriter, transcript: List<AgentTranscriptEvent>) {
        if (transcript.isEmpty()) return
        writer.writeText(
            ArtifactNames.TRIAGE_TRANSCRIPT,
            PipelineJson.json.encodeToString(ListSerializer(AgentTranscriptEvent.serializer()), transcript),
        )
    }

    suspend fun discard(
        ctx: RunContext,
        benchmarkId: BenchmarkId,
        commitHash: CommitHash,
        parentHash: CommitHash,
        cacheKey: CasKey,
        reason: DiscardReason,
        details: String,
        sourceProvenance: TriageMode,
        sampleIndex: Int = ctx.sampleIndex,
        sampleTemperature: Double = ctx.sampleTemperature,
        patchBytes: ByteArray? = null,
        testSupportPatch: String? = null,
        commitDiff: String? = null,
        extraMetadata: Map<String, JsonPrimitive> = emptyMap(),
        transcript: List<AgentTranscriptEvent> = emptyList()
    ): StageResult.Discard {
        if (reason.dbTriageStatus != null) {
            ctx.database.updateCommit(
                CommitTriageUpdate(
                    commitHash = commitHash.hash,
                    triageStatus = reason.dbTriageStatus,
                    discardReason = reason.wireName
                )
            )
        }
        val stagingDir = CasEngine(ctx.casDir).createStagingDir(StageName.TRIAGE)
        val writer = StageArtifactWriter(
            stageName = StageName.TRIAGE,
            bundleDir = stagingDir,
            upstreamKeys = emptyList(),
            sampleIndex = sampleIndex,
            sampleTemperature = sampleTemperature
        )
        writeTriageTranscript(writer, transcript)
        if (patchBytes != null) {
            writer.writeBytes(ArtifactNames.TEST_PATCH, patchBytes)
        }
        if (testSupportPatch != null) {
            writer.writeText(ArtifactNames.TEST_SUPPORT_PATCH, testSupportPatch)
        }
        if (commitDiff != null) {
            writer.writeText(ArtifactNames.COMMIT_DIFF, commitDiff)
        }
        writer.writeJson(
            ArtifactNames.TRIAGE_METADATA,
            buildJsonObject {
                put("benchmark_id", JsonPrimitive(benchmarkId.canonical))
                put("c1_commit", JsonPrimitive(parentHash.hash))
                put("c_commit", JsonPrimitive(commitHash.hash))
                put("source_provenance", JsonPrimitive(sourceProvenance.name.lowercase()))
                put("discard_reason", JsonPrimitive(reason.wireName))
                put("details", JsonPrimitive(details.take(2000)))
                extraMetadata.forEach { (k, v) -> put(k, v) }
            }
        )
        val manifest = writer.buildManifest(cacheKey, success = false)
        log.info { "Triage $benchmarkId: discard $reason: $details" }
        return StageResult.Discard(
            reason = reason,
            details = details,
            artifactsManifest = manifest,
            bundleDir = stagingDir
        )
    }

    fun restoreCached(bundleDir: File, @Suppress("UNUSED_PARAMETER") manifest: ArtifactsManifest): VerifiedSample? {
        return runCatching {
            val patchFile = bundleDir.resolve(ArtifactNames.TEST_PATCH)
            require(patchFile.isFile) { "missing ${ArtifactNames.TEST_PATCH}" }
            val metaFile = bundleDir.resolve(ArtifactNames.TRIAGE_METADATA)
            require(metaFile.isFile) { "missing ${ArtifactNames.TRIAGE_METADATA}" }
            val meta = PipelineJson.json.decodeFromString(JsonObject.serializer(), metaFile.readText())
            fun field(name: String): String = meta.getValue(name).toString().trim('"')
            VerifiedSample(
                benchmarkId = BenchmarkId.parse(field("benchmark_id")),
                commitHash = CommitHash(field("c_commit")),
                parentHash = CommitHash(field("c1_commit")),
                regressionTest = TestCoordinate(
                    testClass = Fqcn(field("regression_test_class")),
                    testMethod = field("regression_test_method")
                ),
                testPatchFile = patchFile,
                // Legacy bundles predate the support artifact; treating it as
                // absent is equivalent to an empty support patch.
                testSupportPatchFile = bundleDir.resolve(ArtifactNames.TEST_SUPPORT_PATCH).takeIf { it.isFile }
            )
        }.getOrElse {
            log.warn { "Triage: restoreCached failed: ${it.message}" }
            null
        }
    }

    private suspend fun recordTriageTestTelemetry(
        ctx: RunContext,
        req: VerificationRequest,
        result: TestRunResult,
        suiteKind: String,
        xmlPath: String?
    ) {
        val (passed, failed, skipped) = ManifestTriageStage.countOutcomes(result.outcomes)
        val testRunId = TelemetryIds.id()
        val testRun = TestRunRecord(
            testRunId = testRunId,
            runId = ctx.runId,
            stepId = ctx.stepId,
            stage = "triage",
            suiteKind = suiteKind,
            attemptNumber = ctx.attemptNumber,
            scope = VerificationScope.REGRESSION_ONLY,
            exitCode = result.exitCode,
            compileFailed = result.compileFailed,
            testsFound = result.testsFound,
            passedCount = passed,
            failedCount = failed,
            skippedCount = skipped,
            success = result.success,
            xmlPath = xmlPath,
            timedOut = result.timedOut,
            reportedFailedCount = failed
        )
        val executions = result.outcomes.map { outcome ->
            TestExecutionRecord(
                executionId = TelemetryIds.id(),
                runId = ctx.runId,
                stepId = ctx.stepId,
                testRunId = testRunId,
                stage = "triage",
                turnIndex = null,
                testSuite = outcome.testClass.packageName.ifBlank { outcome.testClass.value },
                testClass = outcome.testClass.value,
                testMethod = outcome.testMethod,
                isRegressionTest = outcome.testClass == req.regressionTest.testClass &&
                    outcome.testMethod == req.regressionTest.testMethod,
                status = outcome.status,
                durationMs = outcome.durationMs,
                failureMessage = outcome.failureMessage,
                failureType = outcome.failureType
            )
        }
        ctx.database.recordStageTelemetry(TelemetryProjection(testRuns = listOf(testRun), testExecutions = executions))
    }
}
