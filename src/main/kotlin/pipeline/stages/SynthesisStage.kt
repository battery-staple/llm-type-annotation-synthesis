package pipeline.stages

import mu.KotlinLogging
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import pipeline.cas.ArtifactNames
import pipeline.cas.CacheKeys
import pipeline.cas.CasEngine
import pipeline.cas.StageArtifactWriter
import pipeline.cas.createJarFromDirectory
import pipeline.config.CoverageGateMode
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.GuardTemplateCatalog
import pipeline.db.CompilationEventRecord
import pipeline.db.DiscardCheck
import pipeline.db.QualifierRecord
import pipeline.db.SynthesisRunRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.AgentRunner
import pipeline.ports.DatabasePort
import pipeline.ports.JavacCompiler
import pipeline.util.FileOps
import pipeline.util.Hashing
import pipeline.util.PipelineJson
import pipeline.validators.CoverageTargetsFile
import pipeline.validators.PlacementCoverage

private val logger = KotlinLogging.logger {}

/**
 * Flushes a stage's accumulated telemetry exactly once, whatever path execute()
 * takes: success, discard, transient failure, halt, or any thrown exception.
 *
 * Callers pass a projection carrying stage-specific data; the invocation rows
 * are always (re)derived from the accumulated transcript so no caller can
 * accidentally record them twice. When neither the projection nor the
 * transcript has anything to persist, the write is skipped entirely.
 */
internal class StageTelemetryRecorder(
    private val ctx: RunContext,
    private val stage: StageName,
    private val model: String,
    private val transcript: List<AgentTranscriptEvent> = emptyList(),
    private val database: DatabasePort = ctx.database,
) {
    private var recorded = false

    suspend fun record(projection: TelemetryProjection = TelemetryProjection()) {
        if (recorded) return
        val invocations = AgentTelemetry.llmInvocations(ctx, stage, transcript, model)
        val checkerUse = AgentTelemetry.checkerUse(ctx, stage, transcript)
        if (invocations.isEmpty() && projection == TelemetryProjection() &&
            checkerUse.none { it.helperRuns + it.byHandRuns > 0 }
        ) return
        // record() is invoked from the stage's finally block. On cancellation the
        // first suspension inside recordStageTelemetry would otherwise throw
        // before the write, losing the accumulated invocations. Match the run
        // finalization pattern and make the flush cancellation-immune.
        withContext(NonCancellable) {
            database.recordStageTelemetry(projection.copy(llmInvocations = invocations, agentCheckerUse = checkerUse))
        }
        // Only a successful write counts as recorded, so the caller's finally
        // path can retry if this write fails. The transaction rolls back on
        // failure, so a retry cannot produce a duplicate row.
        recorded = true
    }
}

/**
 * Hands the sum of `AgentRunResult.unmeteredSteps` from a stage to the orchestrator's
 * step record. `StageResult` has no field for it, so this keyed side channel is
 * drained immediately after execute() returns; the key includes run and step so
 * concurrent stage attempts cannot mix their counts.
 */
internal object StageUnmeteredSteps {
    private val values = ConcurrentHashMap<String, Int>()

    private fun key(runId: RunId, stepId: String): String = "${runId.value}::$stepId"

    fun add(runId: RunId, stepId: String, steps: Int) {
        if (steps <= 0) return
        values.merge(key(runId, stepId), steps, Int::plus)
    }

    fun drain(runId: RunId, stepId: String): Int =
        values.remove(key(runId, stepId)) ?: 0
}

/**
 * Type lattice synthesis stage (Level 0: pure marker qualifier hierarchy, zero helpers).
 *
 * Depends on [pipeline.validators] only through the shared [StageSupport] helpers
 * ([QualifierValidator], [QualifierDiscovery], [PlacementGuideParser]); it does not
 * call the AST guards. The checker/Agent harnesses are injected through ports.
 */
class SynthesisStage(
    private val agentRunner: AgentRunner,
    private val javac: JavacCompiler,
    private val startupRetryConfig: AgentStartupRetryConfig = AgentStartupRetryConfig(),
) : PipelineStage<SynthesisInput, SynthesizedLattice> {

    override val stageName: StageName = StageName.SYNTHESIS

    override fun computeCacheKey(ctx: RunContext, input: SynthesisInput): CasKey {
        val bug = input.bugContext
        val template = runCatching { PromptTemplates.load("synthesis.md") }.getOrDefault("")
        val abstractTemplate = if (ctx.config.synthesis.twoStepAbstraction) {
            runCatching { PromptTemplates.load("synthesis_abstract.md") }.getOrDefault("")
        } else {
            ""
        }
        val policy = ctx.config.effectiveFreedomPolicy()
        val stageInput = mapOf(
            "benchmark_id" to bug.benchmarkId.canonical,
            "commit" to bug.commitHash.toString(),
            "parent" to bug.parentHash.toString(),
            "commit_diff_sha" to Hashing.sha256(bug.commitDiff),
            "description_sha" to Hashing.sha256(bug.bugDescription),
        )
        val configSlice = buildStageRetryConfig(ctx) + mapOf(
            "freedom_level" to policy.promptVariables().getValue("freedom_level"),
            "policy_fingerprint" to policy.fingerprint(),
            "allowed_checkers" to allowedCheckersName(ctx.config.synthesis.allowedCheckers),
            "builtin_checker" to ctx.config.synthesis.builtinChecker,
            "model_synthesis" to ctx.config.model.synthesisModel,
            "checker_processor" to ctx.config.checker.processor,
            "checker_category" to checkerCategoryName(ctx.config.checker.category),
            "checker_quals" to RETIRED_CHECKER_QUALS_KEY,
            "agent_steps_synthesis" to ctx.config.agent.steps.synthesis,
            "agent_timeout_ms" to ctx.config.agent.timeoutMs,
            "internet_access" to ctx.config.repair.internetAccess,
            "retry_sessions_synthesis" to ctx.config.synthesis.retrySessions,
            "two_step_abstraction" to ctx.config.synthesis.twoStepAbstraction,
        ) + coverageCacheSlice(ctx)
        val combinedTemplate = if (abstractTemplate.isEmpty()) template else "$abstractTemplate\n---\n$template"
        return CacheKeys.compute(ctx, stageName, stageInput, emptyList(), configSlice, combinedTemplate, includeSampleIdentity = !isDeterministic)
    }

    /**
     * Coverage-aware cache slice. When the gate is off the slice is empty, so
     * the synthesis key is exactly the pre-coverage key; an off run neither
     * derives targets nor forks an otherwise identical bundle.
     */
    private fun coverageCacheSlice(ctx: RunContext): Map<String, Any> =
        if (ctx.config.application.coverageGate == CoverageGateMode.OFF) {
            emptyMap()
        } else {
            mapOf("coverage_targets_version" to CoverageTargetsFile.CURRENT_VERSION)
        }

    override suspend fun execute(ctx: RunContext, input: SynthesisInput): StageResult<SynthesizedLattice> {
        val state = SynthesisTelemetryState()
        val recorder = StageTelemetryRecorder(
            ctx, StageName.SYNTHESIS, ctx.config.model.synthesisModel, state.fullTranscript
        )
        return try {
            executeImpl(ctx, input, state, recorder)
        } finally {
            StageUnmeteredSteps.add(ctx.runId, ctx.stepId, state.unmeteredSteps)
            // Covers transient failures, halts and any thrown exception. On
            // success executeImpl has already recorded, so this is a no-op.
            recorder.record(state.projection())
        }
    }

    private suspend fun executeImpl(
        ctx: RunContext,
        input: SynthesisInput,
        state: SynthesisTelemetryState,
        recorder: StageTelemetryRecorder,
    ): StageResult<SynthesizedLattice> {
        val startedMs = System.currentTimeMillis()
        val key = computeCacheKey(ctx, input)
        val template = runCatching { PromptTemplates.load("synthesis.md") }.getOrElse {
            return StageResult.TransientFailure(
                RuntimeException("synthesis prompt template missing: ${it.message}", it),
                0,
                emptyList(),
            )
        }
        val stagingDir = CasEngine(ctx.casDir).createStagingDir(stageName)
        val writer = StageArtifactWriter(
            stageName,
            stagingDir,
            sampleIndex = ctx.sampleIndex,
            sampleTemperature = ctx.sampleTemperature,
        )

        val workspace = ctx.agentWorkspaceDir.resolve("synthesis_${ctx.runId}")
        FileOps.deleteRecursively(workspace)
        workspace.mkdirs()
        val sourcesWorkspace = workspace.resolve(ArtifactNames.CUSTOM_QUALS_SRC_DIR)
        sourcesWorkspace.mkdirs()
        val agentLibs = workspace.resolve(".agent-libs")
        Files.createDirectories(agentLibs.toPath())
        val checkerQualJar = File(ctx.config.environment.checkerFrameworkHome, "checker/dist/checker-qual.jar")
        if (checkerQualJar.isFile) {
            Files.copy(
                checkerQualJar.toPath(),
                agentLibs.resolve("checker-qual.jar").toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.COPY_ATTRIBUTES,
            )
        } else {
            logger.warn { "checker-qual.jar not found at ${checkerQualJar.absolutePath}; agent compiles without it on the classpath" }
        }
        val environment = buildMap {
            if (checkerQualJar.isFile) put("CHECKER_QUAL_JAR", agentRunner.layout.agentPath(workspace, agentLibs.resolve("checker-qual.jar")))
            if (!ctx.config.repair.internetAccess) put("PIPELINE_AGENT_NO_NETWORK", "1")
        }

        val bug = input.bugContext
        // Deterministic, harness-owned coverage targets: the members the
        // defect-fix diff modified. Application uses them to reject an
        // off-target placement; repair never sees them.
        val coverageMode = ctx.config.application.coverageGate
        val coverageTargets = deriveCoverageTargets(coverageMode, bug.commitDiff, ctx.repoDir, bug.parentHash)
        if (coverageMode != CoverageGateMode.OFF) {
            logger.info { "synthesis coverage targets derived: ${coverageTargets.size}" }
        }
        val fullTranscript = state.fullTranscript
        val compilationEvents = state.compilationEvents
        var stepsTaken = 0
        val timeoutSeconds = ctx.config.agent.timeoutMs / 1000

        val bugInputSection = if (ctx.config.synthesis.twoStepAbstraction) {
            val abstractTemplate = runCatching { PromptTemplates.load("synthesis_abstract.md") }.getOrElse {
                return StageResult.TransientFailure(
                    RuntimeException("synthesis abstraction prompt template missing: ${it.message}", it),
                    stepsTaken,
                    fullTranscript.toList(),
                )
            }
            val abstractPrompt = PromptTemplates.renderStrict(
                abstractTemplate,
                mapOf(
                    "benchmark_id" to bug.benchmarkId.canonical,
                    "commit_hash" to bug.commitHash.toString(),
                    "parent_hash" to bug.parentHash.toString(),
                    "description" to bug.bugDescription,
                    "commit_diff" to bug.commitDiff,
                ),
            )
            val abstractWorkspace = ctx.agentWorkspaceDir.resolve("synthesis_abstract_${ctx.runId}")
            FileOps.deleteRecursively(abstractWorkspace)
            abstractWorkspace.mkdirs()
            val abstractOutcome = try {
                runAgentWithStartupRetry(
                    ctx = ctx,
                    stage = StageName.SYNTHESIS,
                    agentRunner = agentRunner,
                    prompt = abstractPrompt,
                    cwd = abstractWorkspace,
                    agentRole = "synthesis-abstractor",
                    model = ctx.config.model.synthesisModel,
                    maxSteps = minOf(ctx.config.agent.steps.synthesis, 10),
                    timeoutSeconds = timeoutSeconds,
                    seed = ctx.sampleIndex.toLong(),
                    temperature = ctx.sampleTemperature,
                    environment = if (!ctx.config.repair.internetAccess) mapOf("PIPELINE_AGENT_NO_NETWORK" to "1") else emptyMap(),
                    retryConfig = startupRetryConfig,
                )
            } finally {
                // Cleaned up below after reading bug_abstraction.md
            }
            stepsTaken += abstractOutcome.result.stepsCounted
            state.unmeteredSteps += abstractOutcome.unmeteredSteps
            fullTranscript += abstractOutcome.transcript
            abstractOutcome.startupFailure?.let { failure ->
                FileOps.deleteRecursively(abstractWorkspace)
                if (abstractOutcome.transientExhausted) {
                    return StageResult.TransientFailure(
                        RuntimeException(failure),
                        stepsTaken,
                        fullTranscript.toList(),
                    )
                }
                throw StageHaltException(failure)
            }
            val abstractionFile = abstractWorkspace.resolve("bug_abstraction.md")
            val abstractedText = when {
                abstractionFile.isFile -> abstractionFile.readText().trim()
                else -> abstractOutcome.transcript
                    .lastOrNull { it.eventType == AgentEventType.MESSAGE && !it.content.isNullOrBlank() }
                    ?.content?.trim()
                    .orEmpty()
            }.ifBlank {
                logger.warn { "synthesis-abstractor produced empty bug_abstraction.md; falling back to benchmark description" }
                bug.bugDescription
            }
            FileOps.deleteRecursively(abstractWorkspace)
            writer.writeText("bug_abstraction.md", abstractedText)
            buildString {
                appendLine("## Abstract bug-class invariant")
                appendLine()
                appendLine(abstractedText)
                appendLine()
                append("Design the checker strategy and placement guide strictly for this general bug class. ")
                append("Do NOT name any concrete repository class, method, variable, file, or test in your output.")
            }
        } else {
            buildString {
                appendLine("## Production diff (parent vs fixed commit, production paths only)")
                appendLine()
                appendLine("```diff")
                appendLine(bug.commitDiff)
                appendLine("```")
                appendLine()
                appendLine("Read the diff only to understand the *kind* of confusion generically (for example,")
                appendLine("two identifiers of the same carrier type that must never be conflated). Do NOT name")
                append("any concrete repository class, method, variable, file, or test in your output.")
            }
        }

        val builtinChecker = BuiltinCheckerCatalog.require(ctx.config.synthesis.builtinChecker)
        val policy = ctx.config.effectiveFreedomPolicy()
        val policyVars = policy.promptVariables()
        val builtinQualifierWarning = noEnabledBuiltinQualifierWarning(builtinChecker.qualifierNames, policy)
        val basePrompt = PromptTemplates.renderStrict(
            template,
            mapOf(
                "builtin_checker_policy_warning" to builtinQualifierWarning,
                "benchmark_id" to bug.benchmarkId.canonical,
                "commit_hash" to bug.commitHash.toString(),
                "parent_hash" to bug.parentHash.toString(),
                "description" to bug.bugDescription,
                "bug_input_section" to bugInputSection,
                "allowed_checkers" to allowedCheckersName(ctx.config.synthesis.allowedCheckers),
                "custom_processor" to ctx.config.checker.processor,
                "builtin_checker" to builtinChecker.processor,
                "builtin_checker_name" to builtinChecker.displayName,
                "polymorphic_rules" to policyVars.getValue("polymorphic_rules"),
            ) + policyVars,
        ) + polymorphicRulesSection(policy) + guardTemplateRulesSection(policy) + boundaryRulesSection(policy)

        var attempt = 0
        var prompt = basePrompt
        var lastProblems: List<String> = listOf("synthesis agent has not run yet")
        val projectPackages = ProjectPackages.atCommit(ctx.repoDir, bug.parentHash.hash)
        if (projectPackages == null) {
            logger.warn { "could not read project packages at ${bug.parentHash}; qualifier package check skipped" }
        }
        var accepted = false
        var acceptedDecision: SynthesisDecision? = null
        val decisionPolicy = SynthesisDecisionPolicy(
            allowedCheckers = ctx.config.synthesis.allowedCheckers,
            customProcessor = ctx.config.checker.processor,
            builtinProcessor = builtinChecker.processor,
        )
        while (attempt < ctx.config.synthesis.retrySessions && !accepted) {
            attempt++
            val attemptStartedMs = System.currentTimeMillis()
            val startupOutcome = runAgentWithStartupRetry(
                ctx = ctx,
                stage = StageName.SYNTHESIS,
                agentRunner = agentRunner,
                prompt = prompt,
                cwd = workspace,
                agentRole = "synthesis-agent",
                model = ctx.config.model.synthesisModel,
                maxSteps = ctx.config.agent.steps.synthesis,
                timeoutSeconds = timeoutSeconds,
                seed = ctx.sampleIndex.toLong(),
                temperature = ctx.sampleTemperature,
                environment = environment,
                retryConfig = startupRetryConfig,
            )
            val runResult = startupOutcome.result
            stepsTaken += runResult.stepsCounted
            state.unmeteredSteps += startupOutcome.unmeteredSteps
            fullTranscript += startupOutcome.transcript
            startupOutcome.startupFailure?.let { failure ->
                DiscardedAttemptRecorder.record(
                    ctx, StageName.SYNTHESIS, attempt, attemptStartedMs, prompt,
                    startupOutcome.transcript, runResult, ctx.config.agent.steps.synthesis,
                    DiscardCheck.OTHER, failure,
                    patchOmittedReason = "agent failed to start; no workspace artifacts were produced",
                )
                if (startupOutcome.transientExhausted) {
                    return StageResult.TransientFailure(
                        RuntimeException(failure),
                        stepsTaken,
                        fullTranscript.toList(),
                    )
                }
                throw StageHaltException(failure)
            }
            try {
                haltIfBenchmarkRepoDirty(ctx, "synthesis")
            } catch (t: Throwable) {
                DiscardedAttemptRecorder.record(
                    ctx, StageName.SYNTHESIS, attempt, attemptStartedMs, prompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.synthesis,
                    DiscardCheck.OTHER, t.message,
                    patchOmittedReason = "benchmark checkout contamination detected; workspace artifacts were discarded",
                    diagnostics = t.stackTraceToString(),
                )
                throw t
            }
            // The harness owns helper source: parse the declarative selection,
            // emit CertifiedGuards.java, and include it in this attempt's jar.
            val guardProblems = stageCertifiedGuards(workspace, sourcesWorkspace, policy, state)
            val decisionResult = runCatching {
                SynthesisDecisionParser.parse(workspace.resolve(SynthesisDecision.FILE_NAME))
            }
            val decision = decisionResult.getOrNull()
            val decisionProblems = buildList {
                decisionResult.exceptionOrNull()?.let { add(it.message ?: "invalid synthesis decision") }
                decision?.let { addAll(SynthesisDecisionValidator.validate(it, decisionPolicy)) }
            }
            val problems = buildList {
                agentFailureMessage(runResult)?.let { add(it) }
                addAll(guardProblems)
                addAll(
                    validateAttempt(
                        workspace,
                        sourcesWorkspace,
                        checkerQualJar,
                        stagingDir,
                        attempt,
                        ctx,
                        compilationEvents,
                        decision,
                        decisionProblems,
                    )
                )
                if (projectPackages != null) {
                    val qualifierPackages = QualifierDiscovery.discover(sourcesWorkspace)
                        .map { it.packageName }.filter { it.isNotBlank() }.toSet()
                    addAll(ProjectPackages.collisions(qualifierPackages, projectPackages))
                }
            }
            if (problems.isEmpty()) {
                accepted = true
                acceptedDecision = decision
                lastProblems = emptyList()
            } else {
                lastProblems = problems
                logger.warn { "synthesis attempt $attempt failed validation: ${problems.joinToString("; ")}" }
                val feedback =
                    "\n\n## Corrective feedback (attempt $attempt failed validation; workspace files persist, fix them in place):\n" +
                        problems.joinToString("\n") { "- $it" }
                // The rejected session saw the previous prompt; the corrective
                // feedback is stored separately in the record's `feedback` field.
                val rejectedPrompt = prompt
                prompt = basePrompt + feedback
                val check = when {
                    problems.any { it.startsWith("javac compilation failed") || it.startsWith("javac invocation failed") } ->
                        DiscardCheck.COMPILE
                    problems.any { it.contains("checker canary", ignoreCase = true) } -> DiscardCheck.CHECKER
                    else -> DiscardCheck.OTHER
                }
                DiscardedAttemptRecorder.record(
                    ctx, StageName.SYNTHESIS, attempt, attemptStartedMs, rejectedPrompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.synthesis,
                    check, feedback,
                    patchOmittedReason = "synthesis writes into a non-Git workspace; qualifier sources, " +
                        "placement guide and decision file remain there and are not a worktree diff",
                    diagnostics = buildString {
                        append(problems.joinToString("\n"))
                        compilationEvents.filter { it.turnIndex == attempt }
                            .forEach { append("\n${it.stage} exit=${it.exitCode}:\n${it.diagnosticsText.orEmpty()}") }
                    },
                )
            }
        }
        if (!accepted) {
            return StageResult.TransientFailure(
                RuntimeException("synthesis failed after $attempt agent sessions: ${lastProblems.joinToString("; ")}"),
                stepsTaken,
                fullTranscript.toList(),
            )
        }
        val decision = acceptedDecision
            ?: return StageResult.TransientFailure(
                RuntimeException("synthesis accepted without a parsed strategy decision"),
                stepsTaken,
                fullTranscript.toList(),
            )

        val discovered = if (decision.checkerCategory == CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY) {
            QualifierDiscovery.typeUseQualifiers(sourcesWorkspace)
        } else {
            emptyList()
        }
        if (decision.checkerCategory == CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY && discovered.isEmpty()) {
            return StageResult.TransientFailure(
                RuntimeException("custom_qualifier_hierarchy decision was accepted without TYPE_USE qualifiers"),
                stepsTaken,
                fullTranscript.toList(),
            )
        }
        val processor = decision.processor
        val category = decision.checkerCategory
        val qualifierNames = discovered.map { it.fqcn }
        if (category == CheckerCategory.BUILTIN_CHECKER) {
            val stagingJar = stagingDir.resolve(ArtifactNames.CUSTOM_QUALS_JAR)
            val emptySrc = workspace.resolve(".empty-quals-src")
            emptySrc.mkdirs()
            createJarFromDirectory(emptySrc, stagingJar)
        }

        val guideFile = workspace.resolve(ArtifactNames.PLACEMENT_GUIDE)
        val guide = PlacementGuideParser.parse(guideFile.readText())
        val helpersCount = QualifierValidator.helperCount(sourcesWorkspace, policy)
        val templateHelpersCount = QualifierValidator.certifiedHelperCount(sourcesWorkspace, policy)

        val stagingJar = stagingDir.resolve(ArtifactNames.CUSTOM_QUALS_JAR)
        val stagedSrc = stagingDir.resolve(ArtifactNames.CUSTOM_QUALS_SRC_DIR)
        if (sourcesWorkspace.isDirectory && sourcesWorkspace.walkTopDown().any { it.isFile }) {
            FileOps.copyTree(sourcesWorkspace, stagedSrc)
        } else {
            stagedSrc.mkdirs()
        }
        writer.registerDirectory(ArtifactNames.CUSTOM_QUALS_SRC_DIR)
        val stagedGuide = writer.copyIn(ArtifactNames.PLACEMENT_GUIDE, guideFile)
        val stagedCoverageTargets = if (coverageMode == CoverageGateMode.OFF) {
            null
        } else {
            writer.writeText(
                ArtifactNames.COVERAGE_TARGETS,
                PipelineJson.json.encodeToString(
                    CoverageTargetsFile.serializer(),
                    CoverageTargetsFile(
                        version = CoverageTargetsFile.CURRENT_VERSION,
                        targets = coverageTargets,
                    ),
                ),
            )
        }
        writer.copyIn(ArtifactNames.SYNTHESIS_DECISION, workspace.resolve(SynthesisDecision.FILE_NAME))
        writer.register(ArtifactNames.CUSTOM_QUALS_JAR, stagingJar)

        val durationMs = System.currentTimeMillis() - startedMs
        val (promptTokens, completionTokens, totalTokens) = tokenSums(fullTranscript)
        val transcriptFile = writer.writeText(
            ArtifactNames.SYNTHESIS_TRANSCRIPT,
            PipelineJson.json.encodeToString(ListSerializer(AgentTranscriptEvent.serializer()), fullTranscript),
        )
        val metricsFile = writer.writeText(
            ArtifactNames.SYNTHESIS_METRICS,
            PipelineJson.json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("attempts", JsonPrimitive(attempt))
                    put("duration_ms", JsonPrimitive(durationMs))
                    put("prompt_tokens", JsonPrimitive(promptTokens))
                    put("completion_tokens", JsonPrimitive(completionTokens))
                    put("total_tokens", JsonPrimitive(totalTokens))
                    put("policy_fingerprint", JsonPrimitive(policy.fingerprint()))
                    put("turns", JsonPrimitive(fullTranscript.maxOfOrNull { it.turnIndex } ?: 0))
                    put("agent_steps", JsonPrimitive(stepsTaken))
                    put("qualifiers_count", JsonPrimitive(qualifierNames.size))
                    put("helpers_count", JsonPrimitive(helpersCount))
                    if (coverageMode != CoverageGateMode.OFF) {
                        put("coverage_targets_count", JsonPrimitive(coverageTargets.size))
                    }
                    if (policy.enabled("certified_guard_templates")) {
                        put("template_helpers_count", JsonPrimitive(templateHelpersCount))
                        put("guard_template_digest", JsonPrimitive(GuardTemplateCatalog.digest()))
                        state.certifiedHelpersDigest?.let {
                            put("certified_helpers_digest", JsonPrimitive(it))
                        }
                    }
                },
            ),
        )
        writer.writeText(
            SYNTHESIS_METADATA,
            PipelineJson.json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("processor", JsonPrimitive(processor))
                    put("checker_category", JsonPrimitive(checkerCategoryName(category)))
                    put("allowed_checkers", JsonPrimitive(allowedCheckersName(ctx.config.synthesis.allowedCheckers)))
                    put("fallback_occurred", JsonPrimitive(false))
                    put("policy_fingerprint", JsonPrimitive(policy.fingerprint()))
                    put(
                        "decision",
                        buildJsonObject {
                            put("checker_category", JsonPrimitive(checkerCategoryName(category)))
                            put("processor", JsonPrimitive(processor))
                            put("rationale", JsonPrimitive(decision.rationale))
                            put("source", JsonPrimitive("agent"))
                        },
                    )
                    put(
                        "qualifier_class_names",
                        JsonArray(qualifierNames.map { JsonPrimitive(it.value) }),
                    )
                    put("qualifiers_count", JsonPrimitive(qualifierNames.size))
                    put("helpers_count", JsonPrimitive(helpersCount))
                    if (coverageMode != CoverageGateMode.OFF) {
                        put("coverage_targets_count", JsonPrimitive(coverageTargets.size))
                    }
                    if (policy.enabled("certified_guard_templates")) {
                        put("template_helpers_count", JsonPrimitive(templateHelpersCount))
                        put("guard_template_digest", JsonPrimitive(GuardTemplateCatalog.digest()))
                        state.certifiedHelpersDigest?.let {
                            put("certified_helpers_digest", JsonPrimitive(it))
                        }
                    }
                    put("policy_rule_count", JsonPrimitive(guide.totalRules))
                    put(
                        "rule_counts_by_category",
                        buildJsonObject {
                            guide.countsByCategory.forEach { (ruleCategory, count) ->
                                put(ruleCategory.name.lowercase(), JsonPrimitive(count))
                            }
                        },
                    )
                },
            ),
        )
        val manifest = writer.buildManifest(key)

        val qualifierInfos = if (category == CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY) discovered else emptyList()
        val projection = TelemetryProjection(
            synthesisRun = SynthesisRunRecord(
                TelemetryIds.id(),
                ctx.runId,
                ctx.stepId,
                attempt,
                stagingJar.absolutePath,
                stagedGuide.absolutePath,
                qualifierNames.size,
                helpersCount,
                guide.totalRules,
                processor,
                category,
                transcriptFile.absolutePath,
                metricsFile.absolutePath,
                decisionSource = "agent",
                decisionRationale = decision.rationale.take(2000),
                fallbackOccurred = false,
            ),
            qualifiers = qualifierInfos.map { info ->
                QualifierRecord(
                    TelemetryIds.id(),
                    ctx.runId,
                    ctx.stepId,
                    "@${info.simpleName}",
                    info.targetType,
                    info.subtypesOf.joinToString(",").takeIf { it.isNotEmpty() },
                    info.isTop,
                    info.isBottom,
                )
            },
            compilationEvents = compilationEvents.toList(),
            agentTurns = AgentTelemetry.turns(ctx, StageName.SYNTHESIS, fullTranscript),
        )
        recorder.record(projection)

        logger.info {
            "synthesis complete: processor=$processor category=${checkerCategoryName(category)} " +
                "qualifiers=${qualifierNames.size} rules=${guide.totalRules} attempts=$attempt"
        }
        return StageResult.Success(
            SynthesizedLattice(
                stagingJar,
                stagedGuide,
                stagedSrc,
                qualifierNames,
                qualifierNames.size,
                processor,
                category,
                helpersCount = helpersCount,
                policyRuleCount = guide.totalRules,
                ruleCountsByCategory = guide.countsByCategory,
                coverageTargetsFile = stagedCoverageTargets,
                coverageTargets = coverageTargets,
            ),
            key,
            manifest,
            stagingDir,
        )
    }

    /**
     * Turns the agent's declarative guard decision into harness-owned source.
     *
     * The agent must not write helper code: anything under `harness/` is removed
     * before emission, and a valid selection is re-emitted byte-for-byte by the
     * catalog. A malformed or absent decision yields no generated helper.
     */
    private fun stageCertifiedGuards(
        workspace: File,
        sourcesWorkspace: File,
        policy: EffectiveFreedomPolicy,
        state: SynthesisTelemetryState,
    ): List<String> {
        if (!policy.enabled("certified_guard_templates")) return emptyList()
        state.certifiedHelpersDigest = null
        val harnessDir = sourcesWorkspace.resolve("harness")
        FileOps.deleteRecursively(harnessDir)
        val parsed = runCatching { GuardDecisionParser.parse(workspace.resolve(GuardDecision.FILE_NAME), policy) }
        val failure = parsed.exceptionOrNull()
        if (failure != null) {
            return listOf("${GuardDecision.FILE_NAME} parse error: ${failure.message}")
        }
        val decision = parsed.getOrNull() ?: return emptyList()
        val problems = GuardDecisionValidator.validate(decision)
        if (problems.isNotEmpty()) return problems
        val guard = decision.guard ?: return emptyList()
        val source = runCatching {
            GuardTemplateCatalog.emitJava(guard.templateId, guard.literalArguments)
        }.getOrElse {
            return listOf("guard template emission failed: ${it.message}")
        }
        val generated = sourcesWorkspace.resolve(GuardTemplateCatalog.GENERATED_SOURCE_PATH)
        generated.parentFile.mkdirs()
        generated.writeText(source)
        state.certifiedHelpersDigest = GuardTemplateCatalog.sourceDigest(source)
        return emptyList()
    }

    /**
     * Validates one agent attempt against the explicit strategy decision.
     *
     * A custom decision requires valid TYPE_USE qualifier sources and compiles
     * them into the staging bundle jar. A built-in decision requires no custom
     * sources; the empty marker jar is created after acceptance. A missing or
     * malformed decision is always a retryable problem, never a fallback.
     */
    private fun validateAttempt(
        workspace: File,
        sourcesWorkspace: File,
        checkerQualJar: File,
        stagingDir: File,
        attempt: Int,
        ctx: RunContext,
        compilationEvents: MutableList<CompilationEventRecord>,
        decision: SynthesisDecision?,
        decisionProblems: List<String>,
    ): List<String> {
        val problems = mutableListOf<String>()
        problems += decisionProblems
        val policy = ctx.config.effectiveFreedomPolicy()
        val javaFiles = if (sourcesWorkspace.isDirectory) {
            sourcesWorkspace.walkTopDown().filter { it.isFile && it.extension == "java" }.toList()
        } else {
            emptyList()
        }
        when (decision?.checkerCategory) {
            CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY -> {
                if (javaFiles.isEmpty()) {
                    problems += "custom_qualifier_hierarchy decision requires at least one Java source " +
                        "under custom_quals_src/"
                } else {
                    problems += QualifierValidator.validatePureMarkerSources(sourcesWorkspace, policy)
                    problems += QualifierValidator.validateCertifiedHelpers(sourcesWorkspace, policy)
                    problems += QualifierValidator.validateTypeUseLattice(sourcesWorkspace, policy)
                    val stagingJar = stagingDir.resolve(ArtifactNames.CUSTOM_QUALS_JAR)
                    val classpath = if (checkerQualJar.isFile) listOf(checkerQualJar) else emptyList()
                    val result = runCatching { javac.compileAndPackageJar(javaFiles, stagingJar, classpath) }.getOrElse { error ->
                        compilationEvents += CompilationEventRecord(
                            TelemetryIds.id(),
                            ctx.runId,
                            ctx.stepId,
                            null,
                            "synthesis",
                            attempt,
                            1,
                            "javac invocation threw: ${error.message}".take(4000),
                            sessionIndex = attempt,
                        )
                        problems += "javac invocation failed: ${error.message}"
                        null
                    }
                    if (result != null) {
                        compilationEvents += CompilationEventRecord(
                            TelemetryIds.id(),
                            ctx.runId,
                            ctx.stepId,
                            null,
                            "synthesis",
                            attempt,
                            result.exitCode,
                            result.diagnostics.joinToString("\n") { diagnostic ->
                                "${diagnostic.kind}:${diagnostic.lineNumber}:${diagnostic.columnNumber}: ${diagnostic.message}"
                            }.take(4000),
                            sessionIndex = attempt,
                        )
                        if (!result.success) {
                            problems += "javac compilation failed: " +
                                result.diagnostics.joinToString("; ") { it.message }.take(2000)
                        } else {
                            // The jar compiles, but the Checker may still crash while
                            // building its hierarchy (e.g. a root without @SubtypeOf({})).
                            // Run a harness-side canary before accepting the attempt.
                            val qualifierInfos = QualifierDiscovery.typeUseQualifiers(sourcesWorkspace)
                            val qualifiers = qualifierInfos.map { it.fqcn }
                            val canary = runCatching {
                                CheckerCanary.run(
                                    checkerHome = File(ctx.config.environment.checkerFrameworkHome),
                                    customQualsJar = stagingJar,
                                    checkerQualJar = checkerQualJar,
                                    processor = decision?.processor ?: ctx.config.checker.processor,
                                    qualifiers = qualifiers,
                                    javaHome = ctx.config.environment.javaHome,
                                )
                            }.getOrElse { error ->
                                CheckerCanaryResult(
                                    invoked = false,
                                    exitCode = -1,
                                    output = "",
                                    problem = "checker canary could not start: invocation threw: ${error.message}",
                                    harnessFailure = true,
                                )
                            }
                            compilationEvents += CompilationEventRecord(
                                TelemetryIds.id(),
                                ctx.runId,
                                ctx.stepId,
                                null,
                                "synthesis_canary",
                                attempt,
                                canary.exitCode,
                                buildString {
                                    append("checker canary invoked=${canary.invoked} exit=${canary.exitCode} ")
                                    append("processor=${decision?.processor ?: ctx.config.checker.processor}")
                                    append("\nquals=${qualifiers.joinToString(",") { it.value }}")
                                    if (canary.problem != null) append("\nproblem=${canary.problem}")
                                    else append("\n${canary.output.take(1500)}")
                                }.take(4000),
                                sessionIndex = attempt,
                            )
                            if (canary.harnessFailure) {
                                // A broken canary harness is deterministic for every
                                // custom-hierarchy sample in the batch. Re-prompting the
                                // agent (and the orchestrator's stage retries) cannot fix
                                // the environment, so halt the run with an actionable error.
                                val message = "checker canary harness failure: ${canary.problem ?: canary.output.take(500)}"
                                logger.error { message }
                                throw StageHaltException(message)
                            }
                            canary.problem?.let { problems += it }

                            val contractEnabled = listOf(
                                "requires_qualifier", "ensures_qualifier", "ensures_qualifier_if",
                            ).any(policy::enabled)
                            if (contractEnabled) {
                                // `isTop` is the explicit @SubtypeOf({}) root; `isBottom`
                                // is a structural leaf (has parents, no children), which
                                // is the correct bottom for a @SubtypeOf hierarchy.
                                // validateTypeUseLattice already rejects zero or multiple
                                // roots/bottoms, so singleOrNull keeps this guard aligned
                                // with its "exactly one" requirement and never picks an
                                // arbitrary qualifier.
                                val root = qualifierInfos.singleOrNull { it.isTop }
                                val bottom = qualifierInfos.singleOrNull { it.isBottom }
                                if (root == null || bottom == null) {
                                    problems += "contract canary needs exactly one root and one bottom qualifier"
                                } else {
                                    val contractCanary = runCatching {
                                        CheckerCanary.runContractsCanary(
                                            checkerHome = File(ctx.config.environment.checkerFrameworkHome),
                                            customQualsJar = stagingJar,
                                            checkerQualJar = checkerQualJar,
                                            processor = decision?.processor ?: ctx.config.checker.processor,
                                            qualifiers = qualifiers,
                                            rootQualifier = root.fqcn,
                                            bottomQualifier = bottom.fqcn,
                                            javaHome = ctx.config.environment.javaHome,
                                        )
                                    }.getOrElse { error ->
                                        CheckerCanaryResult(
                                            invoked = false,
                                            exitCode = -1,
                                            output = "",
                                            problem = "contract canary could not start: invocation threw: ${error.message}",
                                            harnessFailure = true,
                                        )
                                    }
                                    compilationEvents += CompilationEventRecord(
                                        TelemetryIds.id(),
                                        ctx.runId,
                                        ctx.stepId,
                                        null,
                                        "synthesis_contract_canary",
                                        attempt,
                                        contractCanary.exitCode,
                                        buildString {
                                            append("contract canary invoked=${contractCanary.invoked} ")
                                            append("exit=${contractCanary.exitCode}")
                                            if (contractCanary.problem != null) append("\nproblem=${contractCanary.problem}")
                                            else append("\n${contractCanary.output.take(1500)}")
                                        }.take(4000),
                                        sessionIndex = attempt,
                                    )
                                    if (contractCanary.harnessFailure) {
                                        val message = "contract canary harness failure: " +
                                            (contractCanary.problem ?: contractCanary.output.take(500))
                                        logger.error { message }
                                        throw StageHaltException(message)
                                    }
                                    contractCanary.problem?.let { problems += it }
                                }
                            }

                            // A declarative poly qualifier can compile yet be silently
                            // ignored by Checker if it is not advertised in -Aquals or if
                            // the processor does not support its target. Run a behavioral
                            // canary whenever the feature is enabled and the custom arm
                            // compiled successfully; never reuse the ordinary canary's
                            // `exitCode != 0` rule here.
                            if (policy.enabled("polymorphic_qualifiers")) {
                                val polyQualifiers = qualifierInfos.filter { it.isPolymorphic }
                                if (polyQualifiers.isNotEmpty()) {
                                    val root = qualifierInfos.singleOrNull { it.isTop }
                                    val bottom = qualifierInfos.singleOrNull { it.isBottom }
                                    if (root == null || bottom == null) {
                                        problems += "polymorphism canary needs exactly one root and one bottom qualifier"
                                    } else {
                                        val polyCanary = runCatching {
                                            CheckerCanary.runPolymorphismCanary(
                                                checkerHome = File(ctx.config.environment.checkerFrameworkHome),
                                                customQualsJar = stagingJar,
                                                checkerQualJar = checkerQualJar,
                                                processor = decision?.processor ?: ctx.config.checker.processor,
                                                qualifiers = qualifiers,
                                                polyQualifier = polyQualifiers.first().fqcn,
                                                rootQualifier = root.fqcn,
                                                bottomQualifier = bottom.fqcn,
                                                javaHome = ctx.config.environment.javaHome,
                                            )
                                        }.getOrElse { error ->
                                            CheckerCanaryResult(
                                                invoked = false,
                                                exitCode = -1,
                                                output = "",
                                                problem = "polymorphism canary could not start: invocation threw: ${error.message}",
                                                harnessFailure = true,
                                            )
                                        }
                                        compilationEvents += CompilationEventRecord(
                                            TelemetryIds.id(),
                                            ctx.runId,
                                            ctx.stepId,
                                            null,
                                            "synthesis_polymorphism_canary",
                                            attempt,
                                            polyCanary.exitCode,
                                            buildString {
                                                append("polymorphism canary invoked=${polyCanary.invoked} ")
                                                append("exit=${polyCanary.exitCode}")
                                                append("\nquals=${qualifiers.joinToString(",") { it.value }}")
                                                if (polyCanary.problem != null) append("\nproblem=${polyCanary.problem}")
                                                else append("\n${polyCanary.output.take(1500)}")
                                            }.take(4000),
                                            sessionIndex = attempt,
                                        )
                                        if (polyCanary.harnessFailure) {
                                            val message = "polymorphism canary harness failure: " +
                                                (polyCanary.problem ?: polyCanary.output.take(500))
                                            logger.error { message }
                                            throw StageHaltException(message)
                                        }
                                        polyCanary.problem?.let { problems += it }
                                    }
                                }
                            }

                            // Level 4: prove that purity annotations are actually
                            // enforced by the pinned Checker Framework before a
                            // certified helper jar is accepted. This is a liveness
                            // check; helper correctness comes from the template digest.
                            if (policy.enabled("certified_guard_templates")) {
                                val purityCanary = runCatching {
                                    CheckerCanary.runPurityCanary(
                                        checkerHome = File(ctx.config.environment.checkerFrameworkHome),
                                        checkerQualJar = checkerQualJar,
                                        javaHome = ctx.config.environment.javaHome,
                                    )
                                }.getOrElse { error ->
                                    CheckerCanaryResult(
                                        invoked = false,
                                        exitCode = -1,
                                        output = "",
                                        problem = "purity canary could not start: invocation threw: ${error.message}",
                                        harnessFailure = true,
                                    )
                                }
                                compilationEvents += CompilationEventRecord(
                                    TelemetryIds.id(),
                                    ctx.runId,
                                    ctx.stepId,
                                    null,
                                    "synthesis_purity_canary",
                                    attempt,
                                    purityCanary.exitCode,
                                    buildString {
                                        append("purity canary invoked=${purityCanary.invoked} ")
                                        append("exit=${purityCanary.exitCode}")
                                        if (purityCanary.problem != null) append("\nproblem=${purityCanary.problem}")
                                        else append("\n${purityCanary.output.take(1500)}")
                                    }.take(4000),
                                    sessionIndex = attempt,
                                )
                                if (purityCanary.harnessFailure) {
                                    val message = "purity canary harness failure: " +
                                        (purityCanary.problem ?: purityCanary.output.take(500))
                                    logger.error { message }
                                    throw StageHaltException(message)
                                }
                                purityCanary.problem?.let { problems += it }
                            }
                        }
                    }
                }
            }

            CheckerCategory.BUILTIN_CHECKER -> {
                if (javaFiles.isNotEmpty()) {
                    problems += "builtin_checker decision must not include custom qualifier sources; " +
                        "remove the ${javaFiles.size} Java file(s) under custom_quals_src/"
                }
            }

            null -> Unit // The missing/invalid decision is already reported above.
        }
        val guideFile = workspace.resolve(ArtifactNames.PLACEMENT_GUIDE)
        if (!guideFile.isFile) {
            problems += "placement_guide.md is missing from the workspace root"
        } else {
            val guide = runCatching { PlacementGuideParser.parse(guideFile.readText()) }.getOrElse {
                problems += "placement guide parse error: ${it.message}"
                null
            }
            if (guide != null) problems += PlacementGuideParser.validateStructure(guide)
        }
        return problems
    }

    override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): SynthesizedLattice? {
        val jar = bundleDir.resolve(ArtifactNames.CUSTOM_QUALS_JAR)
        val guide = bundleDir.resolve(ArtifactNames.PLACEMENT_GUIDE)
        val src = bundleDir.resolve(ArtifactNames.CUSTOM_QUALS_SRC_DIR)
        val metaFile = bundleDir.resolve(SYNTHESIS_METADATA)
        if (!jar.isFile || !guide.isFile || !src.exists() || !metaFile.isFile) return null
        return runCatching {
            val meta = PipelineJson.json.parseToJsonElement(metaFile.readText()).jsonObject
            val processor = meta.getValue("processor").jsonPrimitive.content
            val category = if (meta.getValue("checker_category").jsonPrimitive.content == "builtin_checker") {
                CheckerCategory.BUILTIN_CHECKER
            } else {
                CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY
            }
            val quals = meta.getValue("qualifier_class_names").jsonArray.map { Fqcn(it.jsonPrimitive.content) }
            val ruleCounts = meta["rule_counts_by_category"]?.jsonObject?.entries?.associate { (name, value) ->
                RuleCategory.valueOf(name.uppercase()) to value.jsonPrimitive.content.toInt()
            } ?: emptyMap()
            val coverageFile = bundleDir.resolve(ArtifactNames.COVERAGE_TARGETS).takeIf { it.isFile }
            val coverageTargets = coverageFile?.let { file ->
                runCatching {
                    val decoded = PipelineJson.json.decodeFromString(
                        CoverageTargetsFile.serializer(),
                        file.readText(),
                    )
                    if (decoded.version == CoverageTargetsFile.CURRENT_VERSION) decoded.targets else emptyList()
                }.getOrDefault(emptyList())
            } ?: emptyList()
            SynthesizedLattice(
                jar,
                guide,
                src,
                quals,
                meta["qualifiers_count"]?.jsonPrimitive?.content?.toInt() ?: quals.size,
                processor,
                category,
                helpersCount = meta["helpers_count"]?.jsonPrimitive?.content?.toInt() ?: 0,
                policyRuleCount = meta["policy_rule_count"]?.jsonPrimitive?.content?.toInt() ?: 0,
                ruleCountsByCategory = ruleCounts,
                coverageTargetsFile = coverageFile,
                coverageTargets = coverageTargets,
            )
        }.getOrNull()
    }

    companion object {
        const val SYNTHESIS_METADATA = "synthesis_metadata.json"
    }
}

/** Telemetry accumulated across synthesis attempts, flushed once by [StageTelemetryRecorder]. */
private class SynthesisTelemetryState {
    val fullTranscript = mutableListOf<AgentTranscriptEvent>()
    val compilationEvents = mutableListOf<CompilationEventRecord>()
    var unmeteredSteps: Int = 0
    var certifiedHelpersDigest: String? = null

    fun projection(): TelemetryProjection = TelemetryProjection(
        compilationEvents = compilationEvents.toList(),
    )
}

internal fun allowedCheckersName(allowed: AllowedCheckers): String = when (allowed) {
    AllowedCheckers.ALL -> "all"
    AllowedCheckers.CUSTOM_ONLY -> "custom_only"
    AllowedCheckers.BUILTIN_ONLY -> "builtin_only"
}

internal fun checkerCategoryName(category: CheckerCategory): String = when (category) {
    CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY -> "custom_qualifier_hierarchy"
    CheckerCategory.BUILTIN_CHECKER -> "builtin_checker"
}

/**
 * Warns when selecting the configured built-in checker would leave the agent with
 * no legal annotations, e.g. the Value Checker while its dependent-qualifier
 * capability is disabled. The application stage reports the empty set later;
 * synthesis should not advertise a choice that cannot work.
 */
internal fun noEnabledBuiltinQualifierWarning(
    catalogNames: Collection<String>,
    policy: EffectiveFreedomPolicy,
): String {
    if (catalogNames.isEmpty()) return ""
    val visible = BuiltinCheckerCatalog.visibleQualifierNames(catalogNames, policy)
    return if (visible.isEmpty()) {
        "\nWARNING: the configured built-in checker's annotations are all disabled by the " +
            "freedom policy. Selecting `builtin_checker` would leave no legal annotations " +
            "for the placement guide.\n"
    } else {
        ""
    }
}

internal fun tokenSums(transcript: List<AgentTranscriptEvent>): Triple<Int, Int, Int> {
    var prompt = 0
    var completion = 0
    var total = 0
    transcript.forEach { event ->
        val usage = event.tokenUsage ?: return@forEach
        prompt += usage.promptTokens
        completion += usage.completionTokens
        total += usage.totalTokens
    }
    return Triple(prompt, completion, total)
}

/**
 * Packages the project declares at a given commit.
 *
 * A package belongs to exactly one module, so a qualifier placed in a package
 * that a module project also owns stays invisible to that module even with
 * `--add-reads` (a split package). Synthesis rejects such lattices. The scan
 * reads `package` declarations of every committed `.java` file at the commit,
 * not paths, because source-root layouts vary; packages that exist only in
 * generated sources are not seen.
 */
internal object ProjectPackages {
    private val declaration = Regex("""^\s*package\s+([A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*)\s*;""")

    /** Returns null when the packages cannot be read (the check is then skipped). */
    fun atCommit(repoDir: File, commit: String): Set<String>? {
        val result = pipeline.util.Git.run(
            repoDir, "grep", "-h", "-I", "-E",
            "-e", "^[[:space:]]*package[[:space:]]+[A-Za-z_\$][A-Za-z0-9_\$.]*[[:space:]]*;",
            commit, "--", "*.java",
        )
        // git grep exits 1 when nothing matches, which is a valid empty result.
        if (result.exitCode != 0 && result.exitCode != 1) return null
        return parse(result.stdout)
    }

    fun parse(grepOutput: String): Set<String> =
        grepOutput.lineSequence().mapNotNull { declaration.find(it)?.groupValues?.get(1) }.toSet()

    /** Problems for qualifier packages that the project also declares. */
    fun collisions(qualifierPackages: Set<String>, projectPackages: Set<String>): List<String> =
        qualifierPackages.intersect(projectPackages).sorted().map { pkg ->
            "qualifier package `$pkg` is also a package of the project; a package belongs to one " +
                "module, so the project could not read the qualifiers. Move the qualifiers to a " +
                "package the project does not declare."
        }
}

/**
 * Deterministic, harness-owned coverage target derivation: extracts the members
 * modified by [productionDiff] at [parentHash]. Shared between [SynthesisStage]
 * and transferred-lattice target binding in [pipeline.PipelineOrchestrator].
 */
internal fun deriveCoverageTargets(
    coverageMode: CoverageGateMode,
    productionDiff: String,
    repoDir: File,
    parentHash: CommitHash,
): List<pipeline.validators.CoverageTarget> {
    if (coverageMode == CoverageGateMode.OFF) return emptyList()
    return runCatching {
        PlacementCoverage.deriveTargets(productionDiff) { path ->
            val read = pipeline.util.Git.run(repoDir, "show", "${parentHash.hash}:$path")
            if (read.exitCode == 0) read.stdout else null
        }
    }.onFailure {
        logger.warn { "coverage target derivation failed: ${it.message}" }
    }.getOrDefault(emptyList())
}

/**
 * Serializes [targets] in the exact [CoverageTargetsFile] JSON format expected
 * by [ApplicationStage] and its CAS cache key.
 */
internal fun writeCoverageTargetsFile(
    destFile: File,
    targets: List<pipeline.validators.CoverageTarget>,
): File {
    destFile.parentFile?.mkdirs()
    destFile.writeText(
        PipelineJson.json.encodeToString(
            CoverageTargetsFile.serializer(),
            CoverageTargetsFile(
                version = CoverageTargetsFile.CURRENT_VERSION,
                targets = targets,
            ),
        )
    )
    return destFile
}

