package pipeline.stages

import java.io.File
import kotlinx.serialization.builtins.ListSerializer
import mu.KotlinLogging
import pipeline.cas.CacheKeys
import pipeline.cas.CasEngine
import pipeline.cas.StageArtifactWriter
import pipeline.db.DiscardCheck
import pipeline.ports.AgentRunResult
import pipeline.ports.AgentRunner
import pipeline.util.FileOps
import pipeline.util.Hashing
import pipeline.util.PipelineJson

private val logger = KotlinLogging.logger {}

/**
 * Information-bottleneck abstraction stage executed before [SynthesisStage].
 *
 * Reads the production diff and distills a short, repository-agnostic bug-class
 * invariant (`bug_abstraction.md`) so that [SynthesisStage] never sees the raw
 * diff and cannot overfit qualifier lattices or placement guides to a single
 * method signature or incidental helper.
 */
class AbstractionStage(
    private val agentRunner: AgentRunner,
    private val startupRetryConfig: AgentStartupRetryConfig = AgentStartupRetryConfig(),
) : PipelineStage<AbstractionInput, BugAbstraction> {

    override val stageName: StageName = StageName.ABSTRACTION

    override fun computeCacheKey(ctx: RunContext, input: AbstractionInput): CasKey {
        val bug = input.bugContext
        val template = runCatching { PromptTemplates.load(TEMPLATE_NAME) }.getOrDefault("")
        val stageInput = mapOf(
            "benchmark_id" to bug.benchmarkId.canonical,
            "commit" to bug.commitHash.toString(),
            "parent" to bug.parentHash.toString(),
            "commit_diff_sha" to Hashing.sha256(bug.commitDiff),
            "description_sha" to Hashing.sha256(bug.bugDescription),
        )
        val configSlice = buildStageRetryConfig(ctx) + mapOf(
            "model_synthesis" to ctx.config.model.synthesisModel,
            "agent_steps_abstraction" to minOf(ctx.config.agent.steps.synthesis, MAX_ABSTRACTION_STEPS),
            "agent_timeout_ms" to ctx.config.agent.timeoutMs,
            "internet_access" to ctx.config.repair.internetAccess,
        )
        return CacheKeys.compute(
            ctx,
            stageName,
            stageInput,
            emptyList(),
            configSlice,
            template,
            includeSampleIdentity = !isDeterministic,
        )
    }

    override suspend fun execute(ctx: RunContext, input: AbstractionInput): StageResult<BugAbstraction> {
        val fullTranscript = mutableListOf<AgentTranscriptEvent>()
        var unmeteredSteps = 0
        val recorder = StageTelemetryRecorder(
            ctx, StageName.ABSTRACTION, ctx.config.model.synthesisModel, fullTranscript
        )
        return try {
            val key = computeCacheKey(ctx, input)
            val template = runCatching { PromptTemplates.load(TEMPLATE_NAME) }.getOrElse {
                return StageResult.TransientFailure(
                    RuntimeException("abstraction prompt template missing: ${it.message}", it),
                    0,
                    emptyList(),
                )
            }
            val bug = input.bugContext
            val prompt = PromptTemplates.renderStrict(
                template,
                mapOf(
                    "benchmark_id" to bug.benchmarkId.canonical,
                    "commit_hash" to bug.commitHash.toString(),
                    "parent_hash" to bug.parentHash.toString(),
                    "description" to bug.bugDescription,
                    "commit_diff" to bug.commitDiff,
                ),
            )
            val workspace = ctx.agentWorkspaceDir.resolve("abstraction_${ctx.runId}")
            FileOps.deleteRecursively(workspace)
            workspace.mkdirs()
            val stagingDir = CasEngine(ctx.casDir).createStagingDir(stageName)
            val writer = StageArtifactWriter(
                stageName,
                stagingDir,
                sampleIndex = ctx.sampleIndex,
                sampleTemperature = ctx.sampleTemperature,
            )
            try {
                val maxSteps = minOf(ctx.config.agent.steps.synthesis, MAX_ABSTRACTION_STEPS)
                val attemptStartedMs = System.currentTimeMillis()
                val outcome = runAgentWithStartupRetry(
                    ctx = ctx,
                    stage = StageName.ABSTRACTION,
                    agentRunner = agentRunner,
                    prompt = prompt,
                    cwd = workspace,
                    agentRole = "synthesis-abstractor",
                    model = ctx.config.model.synthesisModel,
                    maxSteps = maxSteps,
                    timeoutSeconds = ctx.config.agent.timeoutMs / 1000,
                    seed = ctx.sampleIndex.toLong(),
                    temperature = ctx.sampleTemperature,
                    environment = if (!ctx.config.repair.internetAccess) mapOf("PIPELINE_AGENT_NO_NETWORK" to "1") else emptyMap(),
                    retryConfig = startupRetryConfig,
                )
                val stepsTaken = outcome.result.stepsCounted
                unmeteredSteps += outcome.unmeteredSteps
                fullTranscript += outcome.transcript
                outcome.startupFailure?.let { failure ->
                    if (outcome.transientExhausted) {
                        return StageResult.TransientFailure(
                            RuntimeException(failure),
                            stepsTaken,
                            fullTranscript.toList(),
                        )
                    }
                    throw StageHaltException(failure)
                }
                val abstractionFile = workspace.resolve(ARTIFACT_NAME)
                val fileText = if (abstractionFile.isFile) abstractionFile.readText().trim() else null
                // The fallbacks below are only sound for a session that ended
                // normally. After a timeout, a step-cap kill or a non-zero exit
                // (a provider error, say) the last transcript message is stderr
                // or a half-finished thought, and the description fallback
                // would hide the failure. Without the artifact such a session
                // fails the stage instead, uncached, so a rerun repeats it.
                val sessionFailure = abstractionSessionFailure(outcome.result)
                if (fileText.isNullOrEmpty() && sessionFailure != null) {
                    val message = "abstraction agent $sessionFailure without writing $ARTIFACT_NAME"
                    DiscardedAttemptRecorder.record(
                        ctx, StageName.ABSTRACTION, 1, attemptStartedMs, prompt,
                        outcome.transcript, outcome.result, maxSteps,
                        DiscardCheck.OTHER, message,
                        patchOmittedReason = "abstraction writes into a scratch workspace, not a worktree",
                    )
                    recorder.record(
                        pipeline.db.TelemetryProjection(
                            agentTurns = AgentTelemetry.turns(ctx, StageName.ABSTRACTION, fullTranscript),
                        ),
                    )
                    FileOps.deleteRecursively(stagingDir)
                    return StageResult.TransientFailure(
                        RuntimeException(message),
                        stepsTaken,
                        fullTranscript.toList(),
                    )
                }
                val lastMessage = outcome.transcript
                    .lastOrNull { it.eventType == AgentEventType.MESSAGE && !it.content.isNullOrBlank() }
                    ?.content?.trim()
                    .orEmpty()
                val abstractedText = (fileText ?: lastMessage).ifBlank {
                    logger.warn { "synthesis-abstractor produced empty $ARTIFACT_NAME; falling back to benchmark description" }
                    bug.bugDescription
                }
                writer.writeText(ARTIFACT_NAME, abstractedText)
                writer.writeText(
                    TRANSCRIPT_ARTIFACT_NAME,
                    PipelineJson.json.encodeToString(ListSerializer(AgentTranscriptEvent.serializer()), fullTranscript),
                )
                val manifest = writer.buildManifest(key)
                recorder.record(
                    pipeline.db.TelemetryProjection(
                        agentTurns = AgentTelemetry.turns(ctx, StageName.ABSTRACTION, fullTranscript),
                    ),
                )
                StageResult.Success(
                    BugAbstraction(abstractedText),
                    key,
                    manifest,
                    stagingDir,
                )
            } finally {
                FileOps.deleteRecursively(workspace)
            }
        } finally {
            StageUnmeteredSteps.add(ctx.runId, ctx.stepId, unmeteredSteps)
            recorder.record()
        }
    }

    override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): BugAbstraction? {
        val file = bundleDir.resolve(ARTIFACT_NAME)
        if (!file.isFile) return null
        val text = file.readText().trim()
        return if (text.isBlank()) null else BugAbstraction(text)
    }

    companion object {
        /**
         * Why an abstraction session did not end normally, or null when it did.
         * The step cap is checked before the exit code because a capped session
         * is killed (exit 130 or 137) and the exit code alone would misname it.
         */
        internal fun abstractionSessionFailure(result: AgentRunResult): String? = when {
            result.timedOut -> "timed out"
            result.stepCapped -> "hit its step cap"
            result.exitCode != 0 -> "exited with code ${result.exitCode}"
            else -> null
        }

        const val TEMPLATE_NAME = "synthesis_abstract.md"
        const val ARTIFACT_NAME = "bug_abstraction.md"
        const val TRANSCRIPT_ARTIFACT_NAME = "abstraction_transcript.json"
        const val MAX_ABSTRACTION_STEPS = 10
    }
}
