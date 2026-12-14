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
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.runners.BuildMetrics
import pipeline.util.FileOps
import pipeline.util.Git
import pipeline.util.Hashing
import pipeline.util.PipelineJson

/** Why an unpatched-tree pre-warm failed. Used to decide retry vs discard. */
internal enum class PrewarmFailureClass {
    /** Settings discovery / Gradle configuration error: harness-side, not a property of the commit. */
    DETERMINISTIC_BUILD_CONFIG,

    /** Target source/tree does not compile: a property of the commit's parent. */
    DETERMINISTIC_COMPILE,

    /** Dependency resolution / download / host / timeout: retryable. */
    TRANSIENT_NETWORK
}

/** The winning class together with the exact signature that selected it. */
internal data class PrewarmFailure(val kind: PrewarmFailureClass, val signature: String)

/** The contiguous Gradle settings-discovery signature; two stray substrings must not pair up across the output. */
private val SETTINGS_FILE_MISSING = Regex("settings file '[^']*' does not exist")

/**
 * Ordered pre-warm failure classifier.
 *
 * Evaluation is bounded to the first 8 KiB of [output] so a late `--stacktrace`
 * frame cannot flip the verdict. Explicit deterministic configuration markers
 * win over every network keyword; `timedOut` wins first so a genuine timeout is
 * never discarded. The bare `org.gradle.api.InvalidUserDataException` is not a
 * config marker by itself (Gradle uses it for bad task names and filters), but
 * it always accompanies the settings-discovery markers below when the failure
 * is the harness settings error.
 */
internal fun classifyPrewarmFailure(
    result: BuildResult,
    output: String = result.output
): PrewarmFailure {
    val prefix = output.take(8192).lowercase()

    if (result.timedOut) return PrewarmFailure(PrewarmFailureClass.TRANSIENT_NETWORK, "timedOut")

    // 1. Explicit deterministic configuration signatures. These outrank every
    //    network marker, including the observed client-socket timeout line.
    val configMarkers = listOf(
        "is not part of the build defined by settings file",
        "must have its own settings file"
    )
    configMarkers.firstOrNull { it in prefix }?.let {
        return PrewarmFailure(PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG, it)
    }
    if (SETTINGS_FILE_MISSING.containsMatchIn(prefix)) {
        return PrewarmFailure(PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG, "settings file does not exist")
    }
    if ("timeout waiting to lock" in prefix) {
        return PrewarmFailure(PrewarmFailureClass.TRANSIENT_NETWORK, "timeout waiting to lock")
    }
    if ("could not create service of type" in prefix) {
        return PrewarmFailure(PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG, "could not create service of type")
    }

    // 2. Explicit deterministic compile signatures.
    val compileMarkers = listOf(
        "error: cannot find symbol",
        "compilation failed",
        "compilejava failed",
        "unsupported class file major version"
    )
    compileMarkers.firstOrNull { it in prefix }?.let {
        return PrewarmFailure(PrewarmFailureClass.DETERMINISTIC_COMPILE, it)
    }

    // 3. Narrow network signatures. The client-socket timeout is listed
    //    explicitly because it was observed alongside the settings error in
    //    the field logs; on its own it is a genuine retryable timeout.
    val networkMarkers = listOf(
        "timed out waiting for finished message from client socket connection",
        "could not resolve all files for configuration",
        "could not download",
        "could not get resource",
        "connection refused",
        "connection reset",
        "unknownhost",
        "network is unreachable",
        "read timed out",
        "temporary failure"
    )
    networkMarkers.firstOrNull { it in prefix }?.let {
        return PrewarmFailure(PrewarmFailureClass.TRANSIENT_NETWORK, it)
    }

    // 4. Demoted legacy fallback. Deliberately excludes the bare "connection"
    //    substring: a stray client-side word must not make a deterministic
    //    failure retryable.
    val fallbackTransientPatterns = listOf(
        "could not resolve",
        "unknownhost",
        "timed out",
        "read timed out",
        "temporary failure",
        "network is unreachable",
        "connection refused",
        "connection reset"
    )
    fallbackTransientPatterns.firstOrNull { it in prefix }?.let {
        return PrewarmFailure(PrewarmFailureClass.TRANSIENT_NETWORK, it)
    }

    // 5. Fail closed: unknown output is deterministic.
    return PrewarmFailure(PrewarmFailureClass.DETERMINISTIC_COMPILE, "unclassified")
}

/**
 * Workspace ingestion and Gradle cache pre-warming.
 *
 * Allocates an ephemeral worktree at clean C-1 from a bare mirror, records
 * ingestion metadata on the `commits` row, and pre-warms the Gradle cache by
 * compiling the unpatched tree. Network/repository outages surface as
 * [StageResult.TransientFailure]; an unpatched tree that does not compile is a
 * deterministic [StageResult.Discard] (`build_broken_unpatched`).
 *
 * The returned [IngestionWorktree] carries absolute worktree handles for the
 * orchestrator, but the CAS bundle stores only the commit hashes: the
 * worktree path is run-scoped and is re-materialized from those hashes on a
 * cache hit, so it must not leak into the shared bundle.
 */
class IngestionStage(private val buildRunner: BuildRunner) : PipelineStage<IngestionInput, IngestionWorktree> {
    override val stageName: StageName = StageName.INGESTION

    /** Git worktree allocation and Gradle pre-warm depend only on commit ids and config. */
    override val isDeterministic: Boolean = true

    private val log = KotlinLogging.logger {}

    override fun computeCacheKey(ctx: RunContext, input: IngestionInput): CasKey {
        val cwd = File(System.getProperty("user.dir"))
        val stageInput = mapOf(
            "repo_identity" to repoIdentity(input.repoUrl, cwd),
            "commit" to input.commitHash.hash,
            "parent" to input.parentHash.hash
        )
        val configSlice = buildConfigSlice(ctx.build) + buildTimeoutConfig(ctx) + buildStageRetryConfig(ctx) + mapOf(
            "source_compatibility" to ctx.sourceCompatibility,
            "target_compatibility" to ctx.targetCompatibility,
            "benchmark_id" to input.benchmarkId.canonical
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

    override suspend fun execute(ctx: RunContext, input: IngestionInput): StageResult<IngestionWorktree> {
        val repoName = repoBaseName(input.repoUrl)
        val evalReposDir = ctx.config.paths.evalRepos()
        log.info { "Ingestion: ensuring mirror for repo=$repoName commit=${input.commitHash} parent=${input.parentHash}" }

        val mirror = try {
            input.mirror ?: Git.ensureMirror(input.repoUrl, evalReposDir, repoName)
        } catch (t: Throwable) {
            log.warn { "Ingestion: mirror fetch failed (transient): ${t.message}" }
            return StageResult.TransientFailure(
                error = RuntimeException("Mirror fetch failed for ${input.repoUrl}: ${t.message}", t),
                stageTurnsTaken = 0,
                transcript = emptyList()
            )
        }

        try {
            Git.addWorktree(mirror, ctx.worktreeDir, input.parentHash.hash, File(ctx.build.wrapperExecutable).name)
        } catch (t: Throwable) {
            log.warn { "Ingestion: worktree allocation failed (transient): ${t.message}" }
            return StageResult.TransientFailure(
                error = RuntimeException("Worktree allocation failed at parent ${input.parentHash}: ${t.message}", t),
                stageTurnsTaken = 0,
                transcript = emptyList()
            )
        }
        log.info { "Ingestion: worktree allocated at parent=${input.parentHash}" }

        val metadata = try {
            Git.metadata(mirror, input.commitHash.hash)
        } catch (t: Throwable) {
            log.warn { "Ingestion: commit metadata read failed (transient): ${t.message}" }
            return StageResult.TransientFailure(
                error = RuntimeException("Cannot read metadata for commit ${input.commitHash}: ${t.message}", t),
                stageTurnsTaken = 0,
                transcript = emptyList()
            )
        }

        ctx.database.updateCommit(
            CommitTriageUpdate(
                commitHash = input.commitHash.hash,
                triageStatus = "pending",
                authorDate = metadata.authorDate,
                commitMsg = metadata.message
            )
        )

        log.info { "Ingestion: pre-warming Gradle cache via ${ctx.build.compileTask}" }
        val prewarm = try {
            BuildMetrics(ctx, buildRunner).compile("pre-warm", ctx.worktreeDir)
        } catch (t: Throwable) {
            log.warn { "Ingestion: pre-warm threw (transient): ${t.message}" }
            return StageResult.TransientFailure(
                error = RuntimeException("Pre-warm compile threw: ${t.message}", t),
                stageTurnsTaken = 0,
                transcript = emptyList()
            )
        }
        log.info { "Ingestion: pre-warm exit=${prewarm.exitCode} success=${prewarm.success}" }

        if (!prewarm.success) {
            val failure = classifyPrewarmFailure(prewarm)
            val marker = "[class=${failure.kind.name} signature=\"${failure.signature}\"]"
            return when (failure.kind) {
                PrewarmFailureClass.TRANSIENT_NETWORK -> {
                    log.warn { "Ingestion: pre-warm failed with network/transient signature $marker; retryable" }
                    StageResult.TransientFailure(
                        error = RuntimeException("$marker Transient pre-warm failure: ${prewarm.output.take(2000)}"),
                        stageTurnsTaken = 0,
                        transcript = emptyList()
                    )
                }
                PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG -> {
                    // A harness/settings error is not a property of the commit:
                    // leave the row at the pending value written above and write
                    // no build_broken_unpatched metadata. The marker is still
                    // persisted in step_trajectories.compiler_diagnostics via
                    // the discard details, so the verdict stays auditable.
                    log.info { "Ingestion: Gradle configuration failure $marker" }
                    StageResult.Discard(
                        reason = DiscardReason.BUILD_BROKEN_UNPATCHED,
                        details = "$marker Gradle configuration failure: ${prewarm.output.take(2000)}"
                    )
                }
                PrewarmFailureClass.DETERMINISTIC_COMPILE -> {
                    log.info { "Ingestion: unpatched C-1 does not compile; discarding as build_broken_unpatched $marker" }
                    ctx.database.updateCommit(
                        CommitTriageUpdate(
                            commitHash = input.commitHash.hash,
                            // BUILD_BROKEN_UNPATCHED.dbTriageStatus is null by design;
                            // keep this literal rather than changing the enum, which
                            // would alter the meaning of existing rows.
                            triageStatus = "discarded_build_broken",
                            discardReason = DiscardReason.BUILD_BROKEN_UNPATCHED.name.lowercase(),
                            compilerErrorLog = "$marker ${prewarm.output.take(8000)}"
                        )
                    )
                    StageResult.Discard(
                        reason = DiscardReason.BUILD_BROKEN_UNPATCHED,
                        details = "$marker Unpatched parent ${input.parentHash} does not compile: ${prewarm.output.take(2000)}"
                    )
                }
            }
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
        writer.writeJson(
            ArtifactNames.WORKTREE_INFO,
            buildJsonObject {
                put("commit", JsonPrimitive(input.commitHash.hash))
                put("parent", JsonPrimitive(input.parentHash.hash))
            }
        )
        val key = computeCacheKey(ctx, input)
        val manifest = writer.buildManifest(key)
        log.info { "Ingestion: success commit=${input.commitHash} parent=${input.parentHash} artifacts=${manifest.artifacts.size}" }
        return StageResult.Success(
            data = IngestionWorktree(
                commitHash = input.commitHash,
                parentHash = input.parentHash,
                worktreeDir = ctx.worktreeDir,
                repoDir = ctx.worktreeDir
            ),
            casKey = key,
            artifactsManifest = manifest,
            bundleDir = stagingDir
        )
    }

    /**
     * Rebuilds the typed output from a published bundle. The cached bundle
     * cannot resurrect the original ephemeral worktree path, so both
     * [IngestionWorktree.worktreeDir] and [IngestionWorktree.repoDir] point at
     * the bundle directory; the orchestrator re-materializes the real worktree
     * from the stored commit hashes before handing the value to triage.
     */
    override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): IngestionWorktree? {
        return runCatching {
            val infoFile = bundleDir.resolve(ArtifactNames.WORKTREE_INFO)
            require(infoFile.isFile) { "missing ${ArtifactNames.WORKTREE_INFO}" }
            val obj = PipelineJson.json.decodeFromString(
                kotlinx.serialization.json.JsonObject.serializer(),
                infoFile.readText()
            )
            val commit = obj.getValue("commit").toString().trim('"')
            val parent = obj.getValue("parent").toString().trim('"')
            IngestionWorktree(
                commitHash = CommitHash(commit),
                parentHash = CommitHash(parent),
                worktreeDir = bundleDir,
                repoDir = bundleDir
            )
        }.getOrElse {
            log.warn { "Ingestion: restoreCached failed: ${it.message}" }
            null
        }
    }

    companion object {
        /** Basename of a repo URL or local path, minus a trailing `.git`. */
        fun repoBaseName(repoUrl: String): String {
            val trimmed = repoUrl.trimEnd('/')
            val last = trimmed.substringAfterLast('/').substringAfterLast('\\')
            return last.removeSuffix(".git").ifBlank { "repo" }
        }

        /**
         * Normalized repo identity for cache keys. Never an absolute path:
         * project-relative when the repo path sits under [cwd], otherwise the
         * repo basename. Remote URLs use their trailing path segment.
         */
        fun repoIdentity(repoUrl: String, cwd: File): String {
            if ("://" in repoUrl) return repoBaseName(repoUrl)
            val noSuffix = repoUrl.removeSuffix(".git")
            val file = File(noSuffix)
            val abs = if (file.isAbsolute) file else cwd.resolve(noSuffix)
            return if (FileOps.isWithin(abs, cwd)) {
                abs.canonicalFile.relativeTo(cwd.canonicalFile).invariantSeparatorsPath
            } else {
                abs.name.ifBlank { "repo" }
            }
        }

        // Kept for source compatibility; new callers should use classifyPrewarmFailure.
        @Deprecated("Use classifyPrewarmFailure; keyword-only transient detection is no longer sound")
        fun isTransientOutput(output: String): Boolean =
            classifyPrewarmFailure(BuildResult(false, 1, output)).kind == PrewarmFailureClass.TRANSIENT_NETWORK

        /** Content hash helper kept local so cache keys hash file bytes, never paths. */
        fun contentHashOrMissing(file: File?): String =
            if (file != null && file.isFile) runCatching { Hashing.sha256(file) }.getOrDefault("missing")
            else "missing"
    }
}
