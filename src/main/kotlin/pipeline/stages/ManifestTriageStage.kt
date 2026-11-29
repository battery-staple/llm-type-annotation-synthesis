package pipeline.stages

import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import mu.KotlinLogging
import pipeline.cas.ArtifactNames
import pipeline.cas.CacheKeys
import pipeline.cas.CasEngine
import pipeline.cas.StageArtifactWriter
import pipeline.db.CommitTriageUpdate
import pipeline.db.TelemetryProjection
import pipeline.db.TestExecutionRecord
import pipeline.db.TestRunRecord
import pipeline.ports.BuildRunner
import pipeline.ports.TestOutcome
import pipeline.ports.TestRunResult
import pipeline.ports.TestStatus
import pipeline.stages.IngestionStage.Companion.contentHashOrMissing
import pipeline.util.FileOps
import pipeline.util.Git
import pipeline.util.Hashing
import pipeline.util.PipelineJson

/**
 * Curated benchmark verification and triage (manifest mode, MVP).
 *
 * Materializes two disposable sandboxes (clean C-1 and fixed C), audits the
 * test patch so it only touches the benchmark's configured test-root paths,
 * requires the regression test to fail at runtime on C-1 and pass on C, then
 * emits a [VerifiedSample] plus `triage_metadata.json`.
 *
 * Patch auditing reuses the shared [pipeline.validators.SourceRoots] rules and
 * mirrors implementation-plan §4.2: absolute paths, `..` traversal, and any
 * path outside the configured test roots are rejected. The orchestrator's
 * `FilesystemGuard.auditPatchPaths` performs the same path extraction for
 * staged agent diffs.
 *
 * Both sandboxes are removed in a `finally` block so no T_reg classes, JUnit
 * XML, or Gradle reports can leak into synthesis, application, or repair.
 */
class ManifestTriageStage(private val buildRunner: BuildRunner) : PipelineStage<ManifestTriageInput, VerifiedSample> {
    override val stageName: StageName = StageName.TRIAGE

    /** Patch audit and C-1/C test replay are deterministic; no agent or sampling. */
    override val isDeterministic: Boolean = true

    private val log = KotlinLogging.logger {}

    override fun computeCacheKey(ctx: RunContext, input: ManifestTriageInput): CasKey {
        val patchHash = if (input.testPatchFile != null) contentHashOrMissing(input.testPatchFile) else "generated"
        // The support patch is derived from the commit, so its bytes (never a
        // path) are part of the key: a rebuild that changes build configuration
        // must not reuse an older triage bundle.
        val supportPatch = runCatching {
            TestPatchSupport.split(
                Git.diffBetween(input.worktree.repoDir, input.worktree.parentHash.hash, input.worktree.commitHash.hash),
                ctx.testRoots,
            ).supportPatch
        }.getOrDefault("")
        val stageInput = mapOf(
            "benchmark_id" to input.benchmarkId.canonical,
            "commit" to input.worktree.commitHash.hash,
            "parent" to input.worktree.parentHash.hash,
            "test_class" to input.regressionTest.testClass.value,
            "test_method" to input.regressionTest.testMethod,
            "test_patch" to patchHash,
            "test_support" to Hashing.sha256Bytes(supportPatch.toByteArray(Charsets.UTF_8))
        )
        val configSlice = buildConfigSlice(ctx.build) + buildTimeoutConfig(ctx) + buildStageRetryConfig(ctx) + mapOf(
            "verification_scope" to ctx.config.verification.scope.name.lowercase(),
            "production_roots" to ctx.productionRoots.sorted(),
            "test_roots" to ctx.testRoots.sorted()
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

    override suspend fun execute(ctx: RunContext, input: ManifestTriageInput): StageResult<VerifiedSample> =
        TriageVerifier.verify(
            ctx = ctx,
            buildRunner = buildRunner,
            req = TriageVerifier.VerificationRequest(
                benchmarkId = input.benchmarkId,
                worktree = input.worktree,
                regressionTest = input.regressionTest,
                testPatchFile = input.testPatchFile,
                cacheKey = computeCacheKey(ctx, input),
                sourceProvenance = TriageMode.MANIFEST,
                sampleIndex = 0,
                sampleTemperature = 0.0
            )
        )

    override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): VerifiedSample? =
        TriageVerifier.restoreCached(bundleDir, manifest)

    data class PatchAudit(val valid: Boolean, val reason: String)

    companion object {
        /**
         * Legacy entry point: audits against the default `src/test` root,
         * exactly like a benchmark that omits the roots configuration.
         */
        fun auditTestPatch(patchText: String): PatchAudit =
            auditTestPatch(patchText, pipeline.validators.SourceRoots.DEFAULT_TEST_ROOTS)

        /**
         * Every touched path must live under a configured test root; absolute
         * paths, `..` traversal, and non-test paths are rejected. Test roots
         * are repository-root anchored for single-segment roots (CMSX `test`),
         * so production directories named `test` are not accepted.
         */
        fun auditTestPatch(
            patchText: String,
            testRoots: List<String>
        ): PatchAudit {
            val paths = extractPatchedPaths(patchText)
            if (paths.isEmpty()) return PatchAudit(false, "test patch touches no files")
            paths.forEach { path ->
                if (path.startsWith("/")) return PatchAudit(false, "absolute path rejected: $path")
                if (path.split('/').any { it == ".." }) return PatchAudit(false, "path traversal rejected: $path")
                if (!pipeline.validators.SourceRoots.isTestDir(path, testRoots)) {
                    return PatchAudit(
                        false,
                        "non-test path rejected (must match test roots ${pipeline.validators.SourceRoots.display(testRoots)}): $path"
                    )
                }
            }
            return PatchAudit(true, "accepted (${paths.size} test path(s))")
        }

        /**
         * Narrow allowlist for the support patch: only build-system/config
         * paths may appear. Absolute paths, traversal, and every source path
         * (production or test) are rejected. This audit is deliberately
         * independent of [auditTestPatch] so neither patch can smuggle the
         * other's content past a shared, weaker rule.
         */
        fun auditTestSupportPatch(patchText: String): PatchAudit {
            val paths = extractPatchedPaths(patchText)
            if (paths.isEmpty()) return PatchAudit(false, "support patch touches no files")
            paths.forEach { path ->
                if (path.startsWith("/") || Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(path)) {
                    return PatchAudit(false, "absolute path rejected: $path")
                }
                if (path.split('/').any { it == ".." }) {
                    return PatchAudit(false, "path traversal rejected: $path")
                }
                if (!TestPatchSupport.isBuildConfigPath(path)) {
                    return PatchAudit(false, "non-build/config path rejected (source files are not allowed in the support patch): $path")
                }
            }
            return PatchAudit(true, "accepted (${paths.size} build/config path(s))")
        }

        /** A quoted token is a single Git path even when it contains spaces. */
        private val diffPathToken = Regex("""("(?:\\.|[^"\\])*"|\S+)""")

        /** Decodes Git's C-style quoted path (octal escapes included). */
        private fun unquoteGitPath(token: String): String {
            if (token.length < 2 || !token.startsWith("\"") || !token.endsWith("\"")) return token
            val body = token.substring(1, token.length - 1)
            val out = StringBuilder()
            var i = 0
            while (i < body.length) {
                val c = body[i++]
                if (c != '\\') {
                    out.append(c)
                    continue
                }
                if (i >= body.length) break
                when (val escaped = body[i++]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    '\\' -> out.append('\\')
                    '"' -> out.append('"')
                    in '0'..'7' -> {
                        val octal = StringBuilder().append(escaped)
                        while (i < body.length && octal.length < 3 && body[i] in '0'..'7') {
                            octal.append(body[i++])
                        }
                        out.append(octal.toString().toInt(8).toChar())
                    }
                    else -> out.append(escaped)
                }
            }
            return out.toString()
        }

        private fun pathTokens(text: String): List<String> =
            diffPathToken.findAll(text).map { unquoteGitPath(it.groupValues[1]) }.toList()

        /** Extracts candidate touched paths from unified-diff headers. */
        fun extractPatchedPaths(patchText: String): List<String> {
            val paths = mutableListOf<String>()
            patchText.lineSequence().forEach { raw ->
                val line = raw.trimEnd()
                when {
                    line.startsWith("diff --git ") -> {
                        val parts = pathTokens(line.removePrefix("diff --git "))
                        if (parts.size >= 2) {
                            val a = parts[parts.size - 2].removePrefix("a/")
                            val b = parts[parts.size - 1].removePrefix("b/")
                            paths += a
                            if (b != a) paths += b
                        }
                    }
                    line.startsWith("--- ") -> {
                        val p = pathTokens(line.removePrefix("--- ")).firstOrNull().orEmpty()
                        if (p.isNotEmpty() && p != "/dev/null") paths += p.removePrefix("a/")
                    }
                    line.startsWith("+++ ") -> {
                        val p = pathTokens(line.removePrefix("+++ ")).firstOrNull().orEmpty()
                        if (p.isNotEmpty() && p != "/dev/null") paths += p.removePrefix("b/")
                    }
                    line.startsWith("rename from ") -> paths += unquoteGitPath(line.removePrefix("rename from ").trim())
                    line.startsWith("rename to ") -> paths += unquoteGitPath(line.removePrefix("rename to ").trim())
                }
            }
            return paths.filter { it.isNotEmpty() && it != "/dev/null" }.distinct()
        }

        fun countOutcomes(outcomes: List<TestOutcome>): Triple<Int, Int, Int> {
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

        /** Content hash helper (paths must never enter cache keys). */
        fun patchHash(bytes: ByteArray): String = Hashing.sha256Bytes(bytes)
    }
}
