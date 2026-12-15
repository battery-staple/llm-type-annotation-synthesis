package pipeline.stages

import java.io.File
import kotlinx.serialization.builtins.ListSerializer
import mu.KotlinLogging
import pipeline.cas.CacheKeys
import pipeline.cas.CasEngine
import pipeline.cas.StageArtifactWriter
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
            // The abstractor is blind to the benchmark identity, commit hashes,
            // and the human bug description; only the production diff is given.
            val prompt = PromptTemplates.renderStrict(
                template,
                mapOf(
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
                val outcome = runAgentWithStartupRetry(
                    ctx = ctx,
                    stage = StageName.ABSTRACTION,
                    agentRunner = agentRunner,
                    prompt = prompt,
                    cwd = workspace,
                    agentRole = "synthesis-abstractor",
                    model = ctx.config.model.synthesisModel,
                    maxSteps = minOf(ctx.config.agent.steps.synthesis, MAX_ABSTRACTION_STEPS),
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
                val abstractedText = when {
                    abstractionFile.isFile -> abstractionFile.readText().trim()
                    else -> outcome.transcript
                        .lastOrNull { it.eventType == AgentEventType.MESSAGE && !it.content.isNullOrBlank() }
                        ?.content?.trim()
                        .orEmpty()
                }.ifBlank {
                    // Never fall back to bug.bugDescription: that is benchmark
                    // metadata, and SynthesisStage is deliberately blind to it.
                    logger.warn { "synthesis-abstractor produced empty $ARTIFACT_NAME" }
                    return StageResult.TransientFailure(
                        RuntimeException("synthesis-abstractor produced empty $ARTIFACT_NAME"),
                        stepsTaken,
                        fullTranscript.toList(),
                    )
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
        const val TEMPLATE_NAME = "synthesis_abstract.md"
        const val ARTIFACT_NAME = "bug_abstraction.md"
        const val TRANSCRIPT_ARTIFACT_NAME = "abstraction_transcript.json"
        const val MAX_ABSTRACTION_STEPS = 10
    }
}
