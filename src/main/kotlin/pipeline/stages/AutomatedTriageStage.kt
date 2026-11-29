package pipeline.stages

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import mu.KotlinLogging
import pipeline.cas.CacheKeys
import pipeline.db.CommitTriageUpdate
import pipeline.db.TelemetryProjection
import pipeline.ports.BuildRunner
import pipeline.ports.SingleShotLlmClient
import pipeline.ports.SingleShotLlmException
import pipeline.util.Git
import pipeline.util.Hashing

/**
 * Automated commit-crawler triage stage (design plan §7.4).
 *
 * Classifies a single commit via [SingleShotLlmClient] using `prompts/triage.md`
 * and the full `git diff C-1..C`, then delegates to [TriageVerifier] to enforce
 * the deterministic C-1/C regression-test invariant before emitting [VerifiedSample].
 * The full diff is persisted as `commit.diff` in the triage CAS bundle, so the
 * viewer shows every changed path rather than only the regression test patch.
 */
class AutomatedTriageStage(
    private val llmClient: SingleShotLlmClient,
    private val buildRunner: BuildRunner
) : PipelineStage<AutomatedTriageInput, VerifiedSample> {
    override val stageName: StageName = StageName.TRIAGE

    /** LLM classifier output is sample-dependent (temperature/seed/model). */
    override val isDeterministic: Boolean = false

    private val log = KotlinLogging.logger {}

    override fun computeCacheKey(ctx: RunContext, input: AutomatedTriageInput): CasKey {
        val template = PromptTemplates.load("triage.md")
        // Hash the derived support patch bytes so a change in build/config
        // cannot be served from a stale triage bundle.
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
            "mode" to TriageMode.CRAWLER.name.lowercase(),
            "test_support" to Hashing.sha256Bytes(supportPatch.toByteArray(Charsets.UTF_8))
        )
        val configSlice = mapOf(
            "triage_mode" to ctx.config.triage.mode.name.lowercase(),
            "triage_model" to ctx.config.model.triageModel,
            "bugfix_threshold" to ctx.config.triage.bugfixThreshold.toString(),
            "verification_test_task" to ctx.build.testTask,
            "verification_scope" to ctx.config.verification.scope.name.lowercase(),
            "triage_classifier_profile" to "no-tools-v1",
            "production_roots" to ctx.productionRoots.sorted(),
            "test_roots" to ctx.testRoots.sorted()
        ) + buildTimeoutConfig(ctx) + buildStageRetryConfig(ctx)
        return CacheKeys.compute(
            ctx = ctx,
            stage = stageName,
            stageInput = stageInput,
            upstreamKeys = emptyList(),
            configSlice = configSlice,
            promptTemplate = template,
            includeSampleIdentity = !isDeterministic
        )
    }

    override suspend fun execute(ctx: RunContext, input: AutomatedTriageInput): StageResult<VerifiedSample> {
        val key = computeCacheKey(ctx, input)
        val commitHash = input.worktree.commitHash
        val parentHash = input.worktree.parentHash

        // The cache key commits to the derived support bytes, so every discard
        // bundle must carry the same artifact as a verified bundle.
        fun supportPatchOf(diff: String): String = TestPatchSupport.split(diff, ctx.testRoots).supportPatch

        if (input.commitMetadata.parents.size != 1) {
            return TriageVerifier.discard(
                ctx = ctx,
                benchmarkId = input.benchmarkId,
                commitHash = commitHash,
                parentHash = parentHash,
                cacheKey = key,
                reason = DiscardReason.MERGE_COMMIT,
                details = "Commit ${commitHash.abbreviated} has ${input.commitMetadata.parents.size} parents (not a single-parent commit)",
                sourceProvenance = TriageMode.CRAWLER,
                testSupportPatch = runCatching {
                    supportPatchOf(Git.diffBetween(input.worktree.repoDir, parentHash.hash, commitHash.hash))
                }.getOrDefault("")
            )
        }

        val fullDiff = try {
            Git.diffBetween(input.worktree.repoDir, parentHash.hash, commitHash.hash)
        } catch (t: Throwable) {
            return StageResult.TransientFailure(
                error = RuntimeException("Failed to compute diff ${parentHash.abbreviated}..${commitHash.abbreviated}: ${t.message}", t),
                stageTurnsTaken = 0,
                transcript = emptyList()
            )
        }

        val diffLines = fullDiff.lineSequence().count()
        if (diffLines > MAX_DIFF_LINES) {
            return TriageVerifier.discard(
                ctx = ctx,
                benchmarkId = input.benchmarkId,
                commitHash = commitHash,
                parentHash = parentHash,
                cacheKey = key,
                reason = DiscardReason.DIFF_TOO_LARGE,
                details = "Commit diff is $diffLines lines (exceeds $MAX_DIFF_LINES line limit)",
                sourceProvenance = TriageMode.CRAWLER,
                commitDiff = fullDiff,
                testSupportPatch = supportPatchOf(fullDiff)
            )
        }

        val template = PromptTemplates.load("triage.md")
        val prompt = buildString {
            append(template)
            append("\n\n## Commit\n")
            append("Commit: ${commitHash.hash}\n")
            append("Parent: ${parentHash.hash}\n\n")
            append("### Commit Message\n")
            append(input.commitMetadata.message)
            append("\n\n### Commit Diff\n```diff\n")
            append(fullDiff)
            append("\n```\n")
        }

        log.info { "Triage ${input.benchmarkId}: classifying ${commitHash.abbreviated} with ${ctx.config.model.triageModel}" }
        val model = ctx.config.model.triageModel
        // Capture the call outcome first; telemetry is written once, outside the
        // try block, so a failing telemetry write cannot be mistaken for another
        // LLM failure and produce a second row.
        val call = runCatching {
            llmClient.classifyCommit(
                prompt = prompt,
                model = model,
                temperature = ctx.sampleTemperature
            )
        }
        val response = call.getOrNull()
        val thrown = call.exceptionOrNull()
        // runCatching also captures CancellationException; a cancelled pipeline
        // must not write telemetry or report a retryable triage failure.
        if (thrown is CancellationException) throw thrown
        when {
            response != null -> recordTriageInvocation(ctx, model, response.usage, response.transcript, response.latencyMs)
            thrown is SingleShotLlmException -> recordTriageInvocation(ctx, model, thrown.usage, thrown.transcript, 0L)
            else -> recordTriageInvocation(ctx, model, TokenUsage(), emptyList(), 0L)
        }
        if (response == null) {
            val error = if (thrown is SingleShotLlmException) {
                SingleShotLlmException(
                    "LLM triage classification failed for ${commitHash.abbreviated}: ${thrown.message}",
                    thrown.cause,
                    thrown.transcript,
                    thrown.reason,
                    usage = thrown.usage
                )
            } else {
                RuntimeException("LLM triage classification failed for ${commitHash.abbreviated}: ${thrown?.message}", thrown)
            }
            val exceptionTranscript = (thrown as? SingleShotLlmException)?.transcript
            val stageTurnsTaken = if (exceptionTranscript != null) {
                exceptionTranscript.count { it.eventType == AgentEventType.STEP_START }
            } else {
                1
            }
            return StageResult.TransientFailure(
                error = error,
                stageTurnsTaken = stageTurnsTaken,
                transcript = exceptionTranscript ?: emptyList()
            )
        }

        val classification = response.value
        val transcript = response.transcript
        ctx.database.updateCommit(
            CommitTriageUpdate(
                commitHash = commitHash.hash,
                classification = classification.category,
                bugfixScore = classification.bugfixScore
            )
        )

        val threshold = ctx.config.triage.bugfixThreshold
        val acceptedAsBugfix = classification.isBugfix && classification.bugfixScore >= threshold
        val extraMeta = mapOf(
            "bugfix_score" to JsonPrimitive(classification.bugfixScore),
            "llm_classification" to JsonPrimitive(classification.category.name.lowercase()),
            "llm_rationale" to JsonPrimitive(classification.rationale.take(1000))
        )

        if (!acceptedAsBugfix) {
            return TriageVerifier.discard(
                ctx = ctx,
                benchmarkId = input.benchmarkId,
                commitHash = commitHash,
                parentHash = parentHash,
                cacheKey = key,
                reason = DiscardReason.NOT_BUGFIX,
                details = "Classified as non-bugfix (isBugfix=${classification.isBugfix}, score=${classification.bugfixScore}, threshold=$threshold): ${classification.rationale}",
                sourceProvenance = TriageMode.CRAWLER,
                commitDiff = fullDiff,
                testSupportPatch = supportPatchOf(fullDiff),
                extraMetadata = extraMeta,
                transcript = transcript
            )
        }

        val regressionTest = classification.regressionTest
            ?: return TriageVerifier.discard(
                ctx = ctx,
                benchmarkId = input.benchmarkId,
                commitHash = commitHash,
                parentHash = parentHash,
                cacheKey = key,
                reason = DiscardReason.NO_TEST_FOUND,
                details = "LLM classified commit as bugfix (score=${classification.bugfixScore}) but identified no regressionTest: ${classification.rationale}",
                sourceProvenance = TriageMode.CRAWLER,
                commitDiff = fullDiff,
                testSupportPatch = supportPatchOf(fullDiff),
                extraMetadata = extraMeta,
                transcript = transcript
            )

        return TriageVerifier.verify(
            ctx = ctx,
            buildRunner = buildRunner,
            req = TriageVerifier.VerificationRequest(
                benchmarkId = input.benchmarkId,
                worktree = input.worktree,
                regressionTest = regressionTest,
                testPatchFile = null,
                commitDiff = fullDiff,
                cacheKey = key,
                sourceProvenance = TriageMode.CRAWLER,
                sampleIndex = ctx.sampleIndex,
                sampleTemperature = ctx.sampleTemperature,
                extraMetadata = extraMeta,
                transcript = transcript
            )
        )
    }

    /**
     * One classifier call is one LLM invocation. The single-shot client already
     * aggregates token usage across the call's steps, so the usage object (on
     * both the success and the failure path) is the row's source of truth.
     * Per-step latency recorded by the runner wins over the client's whole-call
     * measurement; the latter is the fallback for older/fake transcripts.
     */
    private suspend fun recordTriageInvocation(
        ctx: RunContext,
        model: String,
        usage: TokenUsage,
        transcript: List<AgentTranscriptEvent>,
        fallbackLatencyMs: Long
    ) {
        val stepLatencyMs = transcript
            .filter { it.eventType == AgentEventType.STEP_FINISH }
            .mapNotNull { it.latencyMs }
            .sum()
        val latencyMs = stepLatencyMs.takeIf { it > 0 } ?: fallbackLatencyMs
        ctx.database.recordStageTelemetry(
            TelemetryProjection(
                llmInvocations = listOf(
                    AgentTelemetry.invocationFromUsage(ctx, StageName.TRIAGE, model, usage, latencyMs)
                )
            )
        )
    }

    override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): VerifiedSample? =
        TriageVerifier.restoreCached(bundleDir, manifest)

    companion object {
        const val MAX_DIFF_LINES: Int = 20_000
    }
}
