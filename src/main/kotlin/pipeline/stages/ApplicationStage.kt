package pipeline.stages

import mu.KotlinLogging
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import pipeline.cas.ArtifactNames
import pipeline.cas.CacheKeys
import pipeline.config.CoverageGateMode
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureCatalog
import pipeline.cas.CasEngine
import pipeline.cas.ChangedPath
import pipeline.cas.PatchManager
import pipeline.cas.StageArtifactWriter
import pipeline.db.AnnotationPlacementRecord
import pipeline.db.CheckerDiagnosticRecord
import pipeline.db.CheckerRunRecord
import pipeline.db.DiscardCheck
import pipeline.db.GuardrailEventRecord
import pipeline.db.TelemetryProjection
import pipeline.db.TestExecutionRecord
import pipeline.db.TestRunRecord
import pipeline.ports.AgentLayout
import pipeline.ports.AgentRunner
import pipeline.ports.BuildRunner
import pipeline.ports.DatabasePort
import pipeline.ports.TestStatus
import pipeline.runners.BuildMetrics
import pipeline.runners.CheckerDiagnosticKey
import pipeline.runners.DeclarationValidity
import pipeline.runners.DeclarationValidityEvidence
import pipeline.runners.qualifiedTask
import pipeline.util.FileOps
import pipeline.util.Git
import pipeline.util.GradleOutputExcerpt
import pipeline.util.Hashing
import pipeline.util.PipelineJson
import pipeline.validators.AstGuard
import pipeline.validators.CoverageEvaluation
import pipeline.validators.CoverageTarget
import pipeline.validators.FilesystemGuard
import pipeline.validators.GuardrailViolationView
import pipeline.validators.PlacementCoverage
import pipeline.validators.TestViewRedactions
import pipeline.validators.TestViewRedactor

private val logger = KotlinLogging.logger {}

/**
 * Semantic type application stage: the agent grounds the declarative placement guide
 * in the clean C-1 tree. Every agent turn is audited with [FilesystemGuard] and
 * [AstGuard]; rejected edits are rolled back and the agent is re-prompted.
 */
class ApplicationStage(
    private val agentRunner: AgentRunner,
    private val buildRunner: BuildRunner,
    private val startupRetryConfig: AgentStartupRetryConfig = AgentStartupRetryConfig(),
) : PipelineStage<ApplicationInput, AnnotatedRepo> {

    override val stageName: StageName = StageName.APPLICATION

    override fun computeCacheKey(ctx: RunContext, input: ApplicationInput): CasKey {
        val lattice = input.lattice
        val template = runCatching { PromptTemplates.load("application.md") }.getOrDefault("")
        val policy = ctx.config.effectiveFreedomPolicy()
        val coverageMode = ctx.config.application.coverageGate
        val redactions = input.target.testViewRedactions
        val stageInput = mapOf(
            "parent" to input.target.parentHash.toString(),
            "lattice_jar_sha" to fileShaOrMissing(lattice.customQualsJar),
            "placement_guide_sha" to fileShaOrMissing(lattice.placementGuideFile),
            "qualifiers" to lattice.qualifierClassNames.map { it.value }.sorted(),
            "processor" to lattice.processor,
            "checker_category" to checkerCategoryName(lattice.checkerCategory),
        ) + if (coverageMode == CoverageGateMode.OFF) {
            // Off is the pre-coverage pipeline: no target hash, no mode, so an
            // existing application bundle remains reusable and the stage is
            // byte-for-byte the behavior it had before the gate existed.
            emptyMap()
        } else {
            mapOf(
                "coverage_targets_sha" to (lattice.coverageTargetsFile?.let { fileShaOrMissing(it) } ?: "missing"),
            )
        } + if (redactions.isEmpty) {
            emptyMap()
        } else {
            mapOf("test_view_redactions_sha" to redactions.fingerprint())
        }
        val preCheckerCompileTasks = ctx.build.preCheckerCompileTasks
        val configSlice = buildStageRetryConfig(ctx) + mapOf(
            "model_application" to ctx.config.model.applicationModel,
            "agent_steps_application" to ctx.config.agent.steps.application,
            "agent_timeout_ms" to ctx.config.agent.timeoutMs,
            "tell_non_triviality_error" to ctx.config.prompt.tellNonTrivialityError,
            "checker_processor" to ctx.config.checker.processor,
            "checker_category" to checkerCategoryName(ctx.config.checker.category),
            "checker_quals" to RETIRED_CHECKER_QUALS_KEY,
            "build_timeout_ms" to ctx.config.agent.timeoutMs,
            "guardrails_mode" to ctx.config.guardrails.mode.name.lowercase(),
            "production_roots" to ctx.productionRoots.sorted(),
            "test_roots" to ctx.testRoots.sorted(),
            "retry_sessions_application" to ctx.config.application.retrySessions,
            "freedom_policy" to policy.fingerprint(),
            "dependent_qualifiers" to BuiltinCheckerCatalog.enabledDependentQualifierNames(policy).sorted(),
            // The handoff gate changes which patches are admissible. A bundle
            // produced before the gate must never be restored as if it passed.
            "declaration_gate_version" to DeclarationValidity.GATE_VERSION,
            "declaration_classifier_rev" to DeclarationValidity.CLASSIFIER_REV,
            // Whether repair may remove application-added declarations decides
            // whether a declaration-owned bundle is accepted on the last session.
            "declaration_annotations" to ctx.config.repair.declarationAnnotations.name.lowercase(),
            "max_checker_invocations" to ctx.config.agent.maxCheckerInvocations,
            "restrict_imports" to ctx.config.application.restrictImports,
            // How a failed build is cut down for retry feedback.
            "feedback_excerpt" to "from_failure",
        ) + if (coverageMode == CoverageGateMode.OFF) {
            emptyMap()
        } else {
            mapOf("coverage_gate" to coverageMode.name.lowercase())
        } + if (ctx.build.excludedTests.isNotEmpty()) {
            mapOf("excluded_tests" to ctx.build.excludedTests)
        } else {
            emptyMap()
        } + if (preCheckerCompileTasks.isNotEmpty()) {
            mapOf("pre_checker_compile_tasks" to preCheckerCompileTasks)
        } else {
            emptyMap()
        }
        return CacheKeys.compute(ctx, stageName, stageInput, emptyList(), configSlice, template, includeSampleIdentity = !isDeterministic)
    }

    override suspend fun execute(ctx: RunContext, input: ApplicationInput): StageResult<AnnotatedRepo> {
        val state = ApplicationTelemetryState()
        val recorder = StageTelemetryRecorder(
            ctx, StageName.APPLICATION, ctx.config.model.applicationModel, state.fullTranscript
        )
        return try {
            executeImpl(ctx, input, state, recorder)
        } finally {
            StageUnmeteredSteps.add(ctx.runId, ctx.stepId, state.unmeteredSteps)
            // Failure paths (including halts and thrown exceptions) reach here;
            // success already recorded through the same recorder.
            recorder.record(state.projection(ctx))
        }
    }

    private suspend fun executeImpl(
        ctx: RunContext,
        input: ApplicationInput,
        state: ApplicationTelemetryState,
        recorder: StageTelemetryRecorder,
    ): StageResult<AnnotatedRepo> {
        val key = computeCacheKey(ctx, input)
        val template = runCatching { PromptTemplates.load("application.md") }.getOrElse {
            return StageResult.TransientFailure(
                RuntimeException("application prompt template missing: ${it.message}", it),
                0,
                emptyList(),
            )
        }
        val lattice = input.lattice
        val worktree = input.target.worktreeDir
        resetWorktree(worktree)

        val stagingDir = CasEngine(ctx.casDir).createStagingDir(stageName)
        val writer = StageArtifactWriter(
            stageName,
            stagingDir,
            sampleIndex = ctx.sampleIndex,
            sampleTemperature = ctx.sampleTemperature,
        )
        val workspace = ctx.agentWorkspaceDir.resolve("application_${ctx.runId}")
        val redactions = input.target.testViewRedactions
        var redactedSnapshots = prepareWorkspace(worktree, workspace, lattice, ctx, agentRunner.layout, redactions)

        // Establish the declaration-defect baseline on pristine C-1 before any
        // agent edit. Without it, a repository that already contains a malformed
        // contract would be misattributed to the agent, and the reverse mistake
        // (subtracting with stage-absolute paths) would silently disable the gate.
        val metrics = BuildMetrics(ctx, buildRunner)
        val baselineChecker = metrics.checker(
            "application baseline",
            worktree,
            File(ctx.config.environment.checkerFrameworkHome),
            lattice.customQualsJar,
            lattice.processor,
            lattice.qualifierClassNames,
            lattice.checkerCategory,
            ctx.config.guardrails.mode,
        )
        if (!baselineChecker.checkerInvoked || !baselineChecker.success) {
            return StageResult.TransientFailure(
                RuntimeException(
                    "application baseline checker did not complete on pristine C-1 " +
                        "(invoked=${baselineChecker.checkerInvoked}, success=${baselineChecker.success}); " +
                        "cannot distinguish pre-existing declaration defects from agent output",
                ),
                0,
                emptyList(),
            )
        }
        val baselineMalformed = DeclarationValidity.malformed(baselineChecker.diagnostics, worktree)
        val baselineOwned = DeclarationValidity.declarationOwned(baselineChecker.diagnostics, worktree)
        // Both baselines feed the fingerprint: a handoff bundle is only
        // interchangeable when it was admitted against the same C-1 defects.
        val baselineFingerprint = DeclarationValidity.fingerprint(baselineMalformed + baselineOwned)
        writer.copyIn(ArtifactNames.APPLICATION_BASELINE_ERRORS, baselineChecker.diagnosticsLog)

        val policy = ctx.config.effectiveFreedomPolicy()
        val builtin = builtinCheckerOf(lattice)
        val basePrompt = applicationPrompt(template, lattice, ctx)

        val fullTranscript = state.fullTranscript
        val guardrailEvents = state.guardrailEvents
        val checkerRuns = state.checkerRuns
        val checkerDiagnostics = state.checkerDiagnostics
        var stepsTaken = 0
        var feedback = ""
        var attempt = 0
        var accepted = false
        var successChanged: List<ChangedPath> = emptyList()
        // Non-empty only when the most recent attempt was rejected for a
        // malformed declaration. Exhaustion then terminates the run as
        // `invalid_annotation` instead of pumping the tree into blind repair.
        var lastMalformed: List<CheckerDiagnosticKey> = emptyList()
        // Non-empty only when the most recent attempt produced a
        // declaration-owned diagnostic (a parsed annotation the Checker
        // disproved). Frozen repair cannot remove it, so exhaustion either
        // terminates the run or, under APPLICATION_ADDED, hands the tree off.
        var lastOwned: List<CheckerDiagnosticKey> = emptyList()
        var lastCoverageEvaluation: CoverageEvaluation? = null
        // The same simple-name set feeds the placement scanner, the coverage
        // gate, and the prompt.
        val qualifierSimpleNames = if (builtin != null) {
            builtin.qualifierNames.map { it.substringAfterLast('.') }.toSet()
        } else {
            lattice.qualifierClassNames.map { it.simpleName }.toSet()
        }
        val timeoutSeconds = ctx.config.agent.timeoutMs / 1000
        while (attempt < ctx.config.application.retrySessions && !accepted) {
            attempt++
            lastMalformed = emptyList()
            lastOwned = emptyList()
            val attemptStartedMs = System.currentTimeMillis()
            val effectivePrompt = if (feedback.isEmpty()) {
                basePrompt
            } else {
                basePrompt + "\n\n## Feedback from previous attempt (the tree was reset to clean C-1; re-apply annotations from scratch):\n$feedback"
            }
            val startupOutcome = runAgentWithStartupRetry(
                ctx = ctx,
                stage = StageName.APPLICATION,
                agentRunner = agentRunner,
                prompt = effectivePrompt,
                cwd = workspace,
                agentRole = "application-agent",
                model = ctx.config.model.applicationModel,
                maxSteps = ctx.config.agent.steps.application,
                timeoutSeconds = timeoutSeconds,
                seed = ctx.sampleIndex.toLong(),
                temperature = ctx.sampleTemperature,
                environment = emptyMap(),
                retryConfig = startupRetryConfig,
            )
            val runResult = startupOutcome.result
            stepsTaken += runResult.stepsCounted
            state.unmeteredSteps += startupOutcome.unmeteredSteps
            fullTranscript += startupOutcome.transcript
            startupOutcome.startupFailure?.let { failure ->
                DiscardedAttemptRecorder.record(
                    ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                    startupOutcome.transcript, runResult, ctx.config.agent.steps.application,
                    DiscardCheck.OTHER, failure,
                    patchOmittedReason = "agent failed to start; no edits were produced",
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
                haltIfBenchmarkRepoDirty(ctx, "application")
            } catch (t: Throwable) {
                DiscardedAttemptRecorder.record(
                    ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.application,
                    DiscardCheck.OTHER, t.message,
                    patch = DiscardedAttemptRecorder.patchOrNull(worktree),
                    diagnostics = t.stackTraceToString(),
                )
                throw t
            }

            val unchangedRedacted = TestViewRedactor.unchangedRedactedPaths(workspace, redactedSnapshots)
            FileOps.mirrorTreeInto(workspace, worktree, MIRROR_EXCLUDES + unchangedRedacted)
            val changed = PatchManager(worktree).changedPaths()
            if (changed.isEmpty()) {
                feedback = "No file changes were detected in the worktree. Apply type annotations and qualifier imports; an empty patch is not acceptable." +
                    (agentFailureMessage(runResult)?.let { "\n$it" } ?: "")
                DiscardedAttemptRecorder.record(
                    ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.application,
                    DiscardCheck.NO_CHANGES, feedback,
                    patchOmittedReason = "no file changes were detected in the worktree",
                    diagnostics = agentFailureMessage(runResult),
                )
                continue
            }
            val pathAudit = FilesystemGuard.audit(
                worktree, changed, StageName.APPLICATION, true, true,
                ctx.productionRoots, ctx.testRoots
            )
            val astAudit = AstGuard.validate(
                worktree, changed, lattice, true, policy,
                restrictImports = ctx.config.application.restrictImports
            )
            if (!pathAudit.valid || !astAudit.valid) {
                appendViolationEvents(ctx, guardrailEvents, attempt, "filesystem_guard", pathAudit.violations)
                appendViolationEvents(ctx, guardrailEvents, attempt, "ast_gate", astAudit.violations)
                val violations = violationTexts(pathAudit.violations) + violationTexts(astAudit.violations)
                feedback = "Guardrails rejected the edits:\n" + violations.joinToString("\n").take(8000)
                // Capture the rejected patch and transcript BEFORE the reset below.
                DiscardedAttemptRecorder.record(
                    ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.application,
                    DiscardCheck.GUARDRAILS, feedback,
                    patch = DiscardedAttemptRecorder.patchOrNull(worktree),
                    diagnostics = violations.joinToString("\n"),
                )
                resetWorktree(worktree)
                redactedSnapshots = prepareWorkspace(worktree, workspace, lattice, ctx, agentRunner.layout, redactions)
                continue
            }
            // Coverage gate: the placement must reach a method the defect diff
            // modified. It runs before Gradle because an off-target placement
            // cannot be rescued by compiling it.
            val coverageMode = ctx.config.application.coverageGate
            val coverage = if (lattice.coverageTargets.isNotEmpty() && coverageMode != CoverageGateMode.OFF) {
                PlacementCoverage.evaluate(
                    worktree,
                    changed.map { it.path },
                    lattice.coverageTargets,
                    qualifierSimpleNames,
                )
            } else {
                null
            }
            lastCoverageEvaluation = coverage
            if (coverage != null && !coverage.passed) {
                val uncovered = coverage.uncovered.take(10).joinToString("\n") { "- ${it.display}" }
                if (coverageMode == CoverageGateMode.ENFORCE) {
                    feedback = "The placement did not annotate any of the required coverage target members. " +
                        "The tree was reset; re-apply the placement guide so at least one " +
                        "of these members carries a qualifier:\n$uncovered"
                    DiscardedAttemptRecorder.record(
                        ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                        runResult.transcript, runResult, ctx.config.agent.steps.application,
                        DiscardCheck.COVERAGE, feedback,
                        patch = DiscardedAttemptRecorder.patchOrNull(worktree),
                        diagnostics = coverage.targets.joinToString("\n") { it.display },
                    )
                    resetWorktree(worktree)
                    redactedSnapshots = prepareWorkspace(worktree, workspace, lattice, ctx, agentRunner.layout, redactions)
                    continue
                }
                logger.warn {
                    "application coverage gate (${coverageMode.name.lowercase()}): " +
                        "${coverage.uncovered.size}/${coverage.targets.size} defect-flow targets uncovered"
                }
            }
            val compile = metrics.compile("application compile", worktree, lattice.toCheckerConfig())
            if (!compile.success) {
                feedback = "Compilation of the annotated tree failed:\n" + GradleOutputExcerpt.failure(compile.output, 8000)
                DiscardedAttemptRecorder.record(
                    ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.application,
                    DiscardCheck.COMPILE, feedback,
                    patch = DiscardedAttemptRecorder.patchOrNull(worktree),
                    diagnostics = compile.output,
                )
                resetWorktree(worktree)
                redactedSnapshots = prepareWorkspace(worktree, workspace, lattice, ctx, agentRunner.layout, redactions)
                continue
            }
            val rawTests = metrics.tests("pre-existing suite", worktree, null, lattice.toCheckerConfig())
            val tests = resolvePreExistingSuiteWithFlakeRetry(
                ctx = ctx,
                metrics = metrics,
                worktree = worktree,
                checker = lattice.toCheckerConfig(),
                initial = rawTests,
                stageLabel = "application",
                isExcluded = { isTestExcludedByConfig(it, ctx.build.excludedTests) },
            )
            val runId = TelemetryIds.id()
            state.testRun = TestRunRecord(
                runId,
                ctx.runId,
                ctx.stepId,
                "application",
                "pre_existing_suite",
                attempt,
                ctx.config.verification.scope,
                tests.exitCode,
                tests.compileFailed,
                tests.testsFound,
                tests.outcomes.count { it.status == TestStatus.PASSED },
                tests.outcomes.count { it.status == TestStatus.FAILED },
                tests.outcomes.count { it.status == TestStatus.SKIPPED },
                tests.success,
                tests.xmlPaths.firstOrNull()?.absolutePath,
                tests.timedOut,
                tests.outcomes.count { it.status == TestStatus.FAILED || it.status == TestStatus.ERROR },
            )
            state.testExecutions = tests.outcomes.map { outcome ->
                TestExecutionRecord(
                    TelemetryIds.id(),
                    ctx.runId,
                    ctx.stepId,
                    runId,
                    "application",
                    null,
                    outcome.testClass.value,
                    outcome.testClass.value,
                    outcome.testMethod,
                    false,
                    outcome.status,
                    outcome.durationMs,
                    outcome.failureMessage,
                )
            }
            val failingTests = tests.outcomes.filter { it.status == TestStatus.FAILED || it.status == TestStatus.ERROR }
            if (!tests.timedOut && !tests.compileFailed && failingTests.isNotEmpty()) {
                val haltMessage = "existing tests fail on annotated tree"
                DiscardedAttemptRecorder.record(
                    ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.application,
                    DiscardCheck.TESTS, haltMessage,
                    patch = DiscardedAttemptRecorder.patchOrNull(worktree),
                    diagnostics = buildString {
                        append(tests.output)
                        failingTests.forEach { outcome ->
                            append("\n${outcome.testClass.value}.${outcome.testMethod}: ")
                            append(outcome.failureMessage ?: outcome.status)
                        }
                    },
                )
                throw StageHaltException(haltMessage)
            }
            if (!tests.success) {
                feedback = "Test execution failed to produce a report:\n" + GradleOutputExcerpt.failure(tests.output, 8000)
                DiscardedAttemptRecorder.record(
                    ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.application,
                    DiscardCheck.TESTS, feedback,
                    patch = DiscardedAttemptRecorder.patchOrNull(worktree),
                    diagnostics = tests.output,
                )
                resetWorktree(worktree)
                redactedSnapshots = prepareWorkspace(worktree, workspace, lattice, ctx, agentRunner.layout, redactions)
                continue
            }
            val checker = metrics.checker(
                "application checker",
                worktree,
                File(ctx.config.environment.checkerFrameworkHome),
                lattice.customQualsJar,
                lattice.processor,
                lattice.qualifierClassNames,
                lattice.checkerCategory,
                ctx.config.guardrails.mode,
            )
            val checkerRunId = TelemetryIds.id()
            checkerRuns += CheckerRunRecord(
                checkerRunId,
                ctx.runId,
                ctx.stepId,
                "application_initial",
                attempt,
                lattice.processor,
                lattice.checkerCategory,
                lattice.qualifierClassNames.joinToString(",") { it.value },
                checker.exitCode,
                checker.success,
                checker.checkerInvoked,
                checker.errorCount,
                checker.warningCount,
                checker.diagnosticsLog.absolutePath,
                checker.timedOut,
                createdAt = java.time.Instant.now(),
            )
            checkerDiagnostics += checker.diagnostics.map { diagnostic ->
                CheckerDiagnosticRecord(
                    TelemetryIds.id(),
                    ctx.runId,
                    ctx.stepId,
                    checkerRunId,
                    "application_initial",
                    null,
                    diagnostic.severity,
                    lattice.processor.substringAfterLast('.'),
                    diagnostic.errorCategory,
                    diagnostic.filePath,
                    diagnostic.lineNumber,
                    null,
                    diagnostic.message,
                    null,
                    false,
                )
            }
            if (!checker.checkerInvoked || !checker.success) {
                val checkerLog = runCatching { checker.diagnosticsLog.readText() }.getOrDefault("")
                feedback = "The selected checker pass did not complete (invoked=${checker.checkerInvoked}, success=${checker.success}). " +
                    "Fix the annotated tree so the checker post-pass runs:\n" +
                    checkerLog.take(8000)
                DiscardedAttemptRecorder.record(
                    ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.application,
                    DiscardCheck.CHECKER, feedback,
                    patch = DiscardedAttemptRecorder.patchOrNull(worktree),
                    diagnostics = checkerLog + "\n" + checker.diagnostics.joinToString("\n") { it.message },
                )
                resetWorktree(worktree)
                redactedSnapshots = prepareWorkspace(worktree, workspace, lattice, ctx, agentRunner.layout, redactions)
                continue
            }
            // Declaration admissibility gate. The Checker is the oracle: an
            // annotation whose expression it cannot parse (or whose placement
            // it rejects) is Application's defect, not a body repair target.
            // The declaration-owned tier is the same idea one step weaker: the
            // annotation parsed, but the Checker disproved it, and only a
            // declaration edit can remove the claim repair cannot satisfy.
            val malformed = DeclarationValidity.newMalformed(checker.diagnostics, worktree, baselineMalformed)
            val owned = DeclarationValidity.newDeclarationOwned(checker.diagnostics, worktree, baselineOwned)
            if (malformed.isNotEmpty() || owned.isNotEmpty()) {
                lastMalformed = malformed
                lastOwned = owned
                feedback = DeclarationValidity.feedback(malformed, owned)
                // Under frozen repair the declaration lock would preserve the
                // offending annotation forever, so the run fails instead. Under
                // APPLICATION_ADDED, the final session hands the tree to repair:
                // retrying cannot help when the body is what does not satisfy
                // the contract, and repair may now delete the declaration.
                val handOffOwned = malformed.isEmpty() &&
                    owned.isNotEmpty() &&
                    attempt >= ctx.config.application.retrySessions &&
                    ctx.config.repair.declarationAnnotations == DeclarationAnnotationPolicy.APPLICATION_ADDED
                if (!handOffOwned) {
                    DiscardedAttemptRecorder.record(
                        ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                        runResult.transcript, runResult, ctx.config.agent.steps.application,
                        DiscardCheck.DECLARATION_INVALID, feedback,
                        patch = DiscardedAttemptRecorder.patchOrNull(worktree),
                        diagnostics = (malformed + owned).distinct().joinToString("\n") {
                            "${it.filePath}:${it.lineNumber} [${it.errorCategory}] ${it.message}"
                        },
                    )
                    resetWorktree(worktree)
                    redactedSnapshots = prepareWorkspace(worktree, workspace, lattice, ctx, agentRunner.layout, redactions)
                    continue
                }
                successChanged = changed
                accepted = true
                break
            }
            if (checker.errorCount == 0) {
                val haltMessage = "trivial application: selected checker reported zero errors"
                DiscardedAttemptRecorder.record(
                    ctx, StageName.APPLICATION, attempt, attemptStartedMs, effectivePrompt,
                    runResult.transcript, runResult, ctx.config.agent.steps.application,
                    DiscardCheck.CHECKER, haltMessage,
                    patch = DiscardedAttemptRecorder.patchOrNull(worktree),
                    diagnostics = checker.diagnostics.joinToString("\n") { it.message },
                )
                throw StageHaltException(haltMessage)
            }
            successChanged = changed
            accepted = true
        }
        if (!accepted) {
            if (lastMalformed.isNotEmpty()) {
                throw StageTerminalException(
                    StageTerminalException.INVALID_ANNOTATION,
                    "application emitted malformed declaration annotations after $attempt session(s): " +
                        lastMalformed.take(10).joinToString("; ") {
                            "${it.filePath}:${it.lineNumber} [${it.errorCategory}] ${it.message}"
                        },
                )
            }
            if (lastOwned.isNotEmpty()) {
                val remedy = if (ctx.config.repair.declarationAnnotations == DeclarationAnnotationPolicy.FROZEN) {
                    "repair is frozen (`repair.declaration_annotations = frozen`), so it cannot remove " +
                        "or weaken the offending declaration annotation"
                } else {
                    "the tree was never accepted for handoff"
                }
                throw StageTerminalException(
                    StageTerminalException.INVALID_ANNOTATION,
                    "application left declaration-owned diagnostics after $attempt session(s); " +
                        "$remedy: " +
                        lastOwned.take(10).joinToString("; ") {
                            "${it.filePath}:${it.lineNumber} [${it.errorCategory}] ${it.message}"
                        },
                )
            }
            return StageResult.TransientFailure(
                RuntimeException("application failed after $attempt agent sessions: ${feedback.take(2000)}"),
                stepsTaken,
                fullTranscript.toList(),
            )
        }

        val patchFile = PatchManager(worktree).writePatch(stagingDir.resolve(ArtifactNames.ANNOTATIONS_PATCH))
        writer.register(ArtifactNames.ANNOTATIONS_PATCH, patchFile)
        val lastChecker = checkerRuns.last()
        // An accepted-with-owned handoff is deliberately not admissible: its
        // declarations are repair's to remove, so a cached bundle must not be
        // replayed as if the checker had accepted the annotations.
        val admissible = lastMalformed.isEmpty() && lastOwned.isEmpty()
        val declarationEvidence = DeclarationValidityEvidence(
            gateVersion = DeclarationValidity.GATE_VERSION,
            classifierRev = DeclarationValidity.CLASSIFIER_REV,
            admissible = admissible,
            baselineFingerprint = baselineFingerprint,
            baselineMalformedKeys = baselineMalformed,
            malformedKeys = lastMalformed,
            baselineDeclarationOwnedKeys = baselineOwned,
            declarationOwnedKeys = lastOwned,
        )
        val declarationValidityFile = writer.writeText(
            ArtifactNames.DECLARATION_VALIDITY,
            PipelineJson.json.encodeToString(DeclarationValidityEvidence.serializer(), declarationEvidence),
        )
        val auditJson = buildJsonObject {
            put("valid", JsonPrimitive(true))
            put(
                "files",
                JsonArray(successChanged.map { JsonPrimitive(it.path) }),
            )
            put("violations", JsonArray(emptyList<JsonPrimitive>()))
            put("checker_error_count", JsonPrimitive(lastChecker.errorCount))
            put("declaration_admissible", JsonPrimitive(admissible))
            put("declaration_gate_version", JsonPrimitive(DeclarationValidity.GATE_VERSION))
            put("declaration_classifier_rev", JsonPrimitive(DeclarationValidity.CLASSIFIER_REV))
            put("baseline_malformed_declarations", JsonPrimitive(baselineMalformed.size))
            put("baseline_declaration_owned_declarations", JsonPrimitive(baselineOwned.size))
            put("malformed_declarations", JsonPrimitive(lastMalformed.size))
            put("declaration_owned_declarations", JsonPrimitive(lastOwned.size))
            put(
                "checker_run",
                buildJsonObject {
                    put("processor", JsonPrimitive(lastChecker.processor))
                    put("checker_invoked", JsonPrimitive(lastChecker.checkerInvoked))
                    put("success", JsonPrimitive(lastChecker.success))
                    put("error_count", JsonPrimitive(lastChecker.errorCount))
                    put("warning_count", JsonPrimitive(lastChecker.warningCount))
                },
            )
        }
        val auditFile = writer.writeText(
            ArtifactNames.AST_AUDIT,
            PipelineJson.json.encodeToString(JsonObject.serializer(), auditJson),
        )
        val initialLog = writer.copyIn(
            ArtifactNames.INITIAL_CHECKER_ERRORS,
            File(checkerRuns.last().diagnosticsLogPath ?: error("missing checker diagnostics log")),
        )
        val transcriptFile = writer.writeText(
            ArtifactNames.APPLICATION_TRANSCRIPT,
            PipelineJson.json.encodeToString(ListSerializer(AgentTranscriptEvent.serializer()), fullTranscript),
        )
        if (ctx.config.application.coverageGate != CoverageGateMode.OFF) {
            val coverageAuditFile = writer.writeJson(
                ArtifactNames.COVERAGE_AUDIT,
                buildJsonObject {
                    put("gate", JsonPrimitive(ctx.config.application.coverageGate.name.lowercase()))
                    put("attempt", JsonPrimitive(attempt))
                    put("evaluated", JsonPrimitive(lastCoverageEvaluation != null))
                    put("targets", coverageTargetsJson(lattice.coverageTargets))
                    put("covered", coverageTargetsJson(lastCoverageEvaluation?.covered ?: emptyList()))
                    put("uncovered", coverageTargetsJson(lastCoverageEvaluation?.uncovered ?: emptyList()))
                },
            )
            logger.info {
                "application coverage audit: targets=${lattice.coverageTargets.size} " +
                    "covered=${lastCoverageEvaluation?.covered?.size ?: 0} " +
                    "evaluated=${lastCoverageEvaluation != null} file=${coverageAuditFile.name}"
            }
        }
        val manifest = writer.buildManifest(key)

        val projection = TelemetryProjection(
            agentTurns = AgentTelemetry.turns(ctx, StageName.APPLICATION, fullTranscript),
            annotationPlacements = AnnotationScanner.scan(worktree, qualifierSimpleNames).map { placement ->
                AnnotationPlacementRecord(
                    TelemetryIds.id(),
                    ctx.runId,
                    ctx.stepId,
                    placement.filePath,
                    placement.lineNumber,
                    placement.symbol,
                    placement.qualifier,
                    null,
                )
            },
            guardrailEvents = guardrailEvents.toList(),
            checkerRuns = checkerRuns.toList(),
            checkerDiagnostics = checkerDiagnostics.toList(),
            testRuns = listOfNotNull(state.testRun),
            testExecutions = state.testExecutions,
        )
        recorder.record(projection)

        logger.info {
            "application complete: files=${successChanged.size} initial_errors=${lastChecker.errorCount} " +
                "baseline_malformed=${baselineMalformed.size} baseline_owned=${baselineOwned.size} " +
                "declaration_owned=${lastOwned.size} admissible=$admissible " +
                "transcript=${transcriptFile.name} attempts=$attempt"
        }
        return StageResult.Success(
            AnnotatedRepo(
                patchFile,
                auditFile,
                initialLog,
                lastChecker.errorCount,
                isTrivial = false,
                declarationValidityFile = declarationValidityFile,
            ),
            key,
            manifest,
            stagingDir,
        )
    }

    override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): AnnotatedRepo? {
        val patch = bundleDir.resolve(ArtifactNames.ANNOTATIONS_PATCH)
        val audit = bundleDir.resolve(ArtifactNames.AST_AUDIT)
        val log = bundleDir.resolve(ArtifactNames.INITIAL_CHECKER_ERRORS)
        val validity = bundleDir.resolve(ArtifactNames.DECLARATION_VALIDITY)
        if (!patch.isFile || !audit.isFile || !log.isFile || !validity.isFile) return null
        val evidence = runCatching {
            PipelineJson.json.decodeFromString(DeclarationValidityEvidence.serializer(), validity.readText())
        }.getOrNull() ?: return null
        // A bundle without matching handoff evidence must never be restored:
        // it may predate the gate, or come from a different classifier revision.
        if (!evidence.admissible ||
            evidence.gateVersion != DeclarationValidity.GATE_VERSION ||
            evidence.classifierRev != DeclarationValidity.CLASSIFIER_REV
        ) {
            return null
        }
        return runCatching {
            val errorCount = PipelineJson.json.parseToJsonElement(audit.readText())
                .jsonObject.getValue("checker_error_count").jsonPrimitive.content.toInt()
            AnnotatedRepo(
                patch, audit, log, errorCount, isTrivial = false,
                declarationValidityFile = validity,
            )
        }.getOrNull()
    }

    companion object {
        // The pipeline-owned Gradle settings stub is git-ignored and must not
        // be copied into agent workspaces. Name-based exclusion also hides a
        // real settings.gradle, which is acceptable: agents only edit source.
        val MIRROR_EXCLUDES = setOf(
            ".agent-libs", "run-compile.sh", "run-checker.sh", Git.GRADLE_SETTINGS_STUB,
        )
    }
}

/** Simple-name spelling shared by the prompt and its focused tests. */
internal fun simpleAnnotationNames(names: Collection<String>): String =
    names.map { "@" + it.substringAfterLast('.') }.sorted().joinToString(", ")

/**
 * Framework annotations whose feature is not enabled at the current policy level.
 * Enabled or required lattice hints stay off this list, so the prompt does not
 * contradict the `package-info.java` defaulting annotations it explicitly permits.
 * Features that opt out of policy lists contribute neither hints nor allowances,
 * keeping later-phase annotations out of the forbidden list as well.
 */
internal fun forbiddenAnnotationNames(policy: EffectiveFreedomPolicy): Set<String> {
    val listed = FeatureCatalog.listedInPrompts()
    val all = listed.flatMap { it.nameHints }.toSet()
    // Required features stay legal even when an unusually high threshold puts
    // them above the ceiling: the lattice validator still requires them.
    val allowed = listed
        .filter { policy.enabled(it.id) || it.required }
        .flatMap { it.nameHints }.toSet()
    return all - allowed
}

/**
 * A checker whose every qualifier is policy-disabled (for example the Value
 * Checker at L0) has nothing legal to apply. Surface that as a prompt warning
 * instead of silently presenting an empty "Available qualifiers" list.
 */
internal fun noEnabledQualifiersWarning(names: Collection<String>): String = if (names.isEmpty()) {
    "\nWARNING: the freedom policy enables no annotations for the selected checker. " +
        "There are no legal annotations to add; do not invent qualifier names or " +
        "change executable code. Leave the annotations unchanged instead.\n"
} else {
    ""
}

/** The built-in checker [lattice] selects, or null for a synthesized qualifier hierarchy. */
internal fun builtinCheckerOf(lattice: SynthesizedLattice) =
    if (lattice.checkerCategory == CheckerCategory.BUILTIN_CHECKER) BuiltinCheckerCatalog.get(lattice.processor) else null

/** The application prompt for [lattice], rendered from the `application.md` [template]. */
internal fun applicationPrompt(template: String, lattice: SynthesizedLattice, ctx: RunContext): String {
    val policy = ctx.config.effectiveFreedomPolicy()
    val builtin = builtinCheckerOf(lattice)
    // Union of the catalog/synthesized qualifiers and the dependent
    // qualifiers currently enabled by the policy. Disabled dependent names
    // are removed even when the catalog lists them, so prompts, guard and
    // cache keys all agree on what the agent may use.
    val qualifierNames = BuiltinCheckerCatalog.visibleQualifierNames(
        builtin?.qualifierNames ?: lattice.qualifierClassNames.map { it.value },
        policy,
    )
    val importPrefixes = (builtin?.let { setOf(it.importPrefix) }
        ?: QualifierDiscovery.packagePrefixes(lattice.customQualsSrcDir)
            .ifEmpty { setOf("org.checkerframework") }) +
        qualifierNames.map { it.substringBeforeLast('.') }.toSet()
    val checkerModeNote = (if (builtin != null) {
        "The selected checker is the built-in ${builtin.displayName} (`${builtin.processor}`). " +
            "Apply that checker's annotations, listed below, according to the placement guide; " +
            "do not invent custom qualifier names."
    } else {
        "The selected checker uses a synthesized marker qualifier hierarchy. Use only the qualifiers listed below."
    }) + noEnabledQualifiersWarning(qualifierNames)
    val freedomVars = policy.applicationPromptVariables()
    val enabledContracts = BuiltinCheckerCatalog.enabledContractAnnotationNames(policy)
    val enabledDependent = BuiltinCheckerCatalog.enabledDependentQualifierNames(policy)
    return PromptTemplates.renderStrict(
        template,
        mapOf(
            "placement_guide" to lattice.placementGuideFile.readText(),
            "qualifier_names" to qualifierNames.joinToString(", "),
            "qualifier_import_prefixes" to importPrefixes.joinToString(", "),
            "checker_mode_note" to checkerModeNote,
            "custom_quals_jar_path" to ".agent-libs/custom-quals.jar",
            "max_checker_invocations" to ctx.config.agent.maxCheckerInvocations.toString(),
            "non_triviality_requirement" to nonTrivialityRequirement(ctx.config.prompt.tellNonTrivialityError),
            "production_roots" to pipeline.validators.SourceRoots.display(ctx.productionRoots),
            "production_globs" to pipeline.validators.SourceRoots.displayGlobs(ctx.productionRoots),
            "test_roots" to pipeline.validators.SourceRoots.display(ctx.testRoots),
            "test_globs" to pipeline.validators.SourceRoots.displayGlobs(ctx.testRoots),
            "capabilities_enabled" to freedomVars.getValue("capabilities_enabled"),
            "capabilities_disabled" to freedomVars.getValue("capabilities_disabled"),
            "restrictions_enforced" to freedomVars.getValue("restrictions_enforced"),
            "restrictions_lifted" to freedomVars.getValue("restrictions_lifted"),
            "lattice_rules" to freedomVars.getValue("lattice_rules"),
            "contract_rules" to freedomVars.getValue("contract_rules"),
            "dependent_qualifier_rules" to freedomVars.getValue("dependent_qualifier_rules"),
            "source_shape_rule" to freedomVars.getValue("source_shape_rule"),
            "enabled_contract_names" to simpleAnnotationNames(enabledContracts).ifEmpty { "none" },
            "enabled_dependent_qualifier_names" to simpleAnnotationNames(enabledDependent).ifEmpty { "none" },
            "forbidden_annotation_names" to simpleAnnotationNames(forbiddenAnnotationNames(policy)).ifEmpty { "none" },
            "polymorphic_rules" to freedomVars.getValue("polymorphic_rules"),
        ) + applicationMutationRules(policy),
    ) + polymorphicRulesSection(policy) + guardTemplateRulesSection(policy) + boundaryRulesSection(policy) +
        coverageTargetsSection(lattice.coverageTargets, ctx.config.application.coverageGate)
}

/**
 * Lists the coverage-target members for Application without revealing that
 * they were derived from the defect-fix diff. Repair never receives this text.
 * The section is omitted when the gate is off or no targets could be derived.
 */
internal fun coverageTargetsSection(targets: List<CoverageTarget>, mode: CoverageGateMode): String {
    if (mode == CoverageGateMode.OFF || targets.isEmpty()) return ""
    val enforcement = if (mode == CoverageGateMode.ENFORCE) {
        "At least one of them must receive a qualifier; otherwise the placement\n" +
            "is rejected and the tree is reset."
    } else {
        "A miss is recorded in the coverage audit but does not reset the tree."
    }
    val list = targets.take(12).joinToString("\n") { "- `${it.display}`" }
    return "\n\n## Priority coverage targets\n\n" +
        "Ensure the placement policy covers these members in scope. " +
        enforcement + "\n\n" + list + "\n"
}

internal fun coverageTargetsJson(targets: List<CoverageTarget>): JsonArray =
    JsonArray(
        targets.map { target ->
            buildJsonObject {
                put("file", JsonPrimitive(target.filePath))
                put("type", JsonPrimitive(target.typeName))
                put("member", JsonPrimitive(target.memberName))
                put("parameter_count", JsonPrimitive(target.parameterCount))
                put("parameter_types", JsonArray(target.parameterTypes.map { JsonPrimitive(it) }))
            }
        }
    )

/**
 * The application prompt states the non-triviality requirement only when
 * `prompt.tell_non_triviality_error` is set: whether knowing it biases the
 * agent toward ill-fitting types is the ablation that flag measures. The stage
 * enforces the requirement either way.
 */
internal fun nonTrivialityRequirement(tell: Boolean): String =
    if (tell) {
        "- A sound annotation set must constrain real flows: after your edits the\n" +
            "  selected checker must still reject at least one value flow through a\n" +
            "  declaration you annotated. If it accepts every flow, the annotations\n" +
            "  are vacuous.\n"
    } else {
        ""
    }

internal fun fileShaOrMissing(file: File): String =
    if (file.isFile) Hashing.sha256(file) else "missing"

internal fun resetWorktree(worktree: File) {
    val reset = Git.run(worktree, "reset", "--hard")
    if (reset.exitCode != 0) throw RuntimeException("git reset --hard failed: ${reset.output.takeLast(2000)}")
    val clean = Git.run(worktree, "clean", "-fdx")
    if (clean.exitCode != 0) throw RuntimeException("git clean -fdx failed: ${clean.output.takeLast(2000)}")
}

internal fun prepareWorkspace(
    worktree: File,
    workspace: File,
    lattice: SynthesizedLattice,
    ctx: RunContext,
    layout: AgentLayout = AgentLayout.HOST,
    testViewRedactions: TestViewRedactions = TestViewRedactions.EMPTY,
): Map<String, String> {
    FileOps.exportSanitized(
        worktree, workspace, excludeTests = false,
        testRoots = ctx.testRoots,
        excludedRelativePaths = testViewRedactions.omittedFiles,
    )
    val redactedSnapshots = TestViewRedactor.applyToWorkspace(workspace, testViewRedactions)
    val agentLibs = workspace.resolve(".agent-libs")
    Files.createDirectories(agentLibs.toPath())
    if (lattice.customQualsJar.isFile) {
        Files.copy(
            lattice.customQualsJar.toPath(),
            agentLibs.resolve("custom-quals.jar").toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.COPY_ATTRIBUTES,
        )
    }
    val checkerQualJar = File(ctx.config.environment.checkerFrameworkHome, "checker/dist/checker-qual.jar")
    if (checkerQualJar.isFile) {
        Files.copy(
            checkerQualJar.toPath(),
            agentLibs.resolve("checker-qual.jar").toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.COPY_ATTRIBUTES,
        )
    }
    writeRunCompileScript(workspace, lattice.toCheckerConfig(), ctx, layout)
    writeCheckerInitScript(workspace)
    // Application may self-check before finishing; it has its own invocation
    // budget so repair cannot be starved by application self-checks.
    writeRunCheckerScript(workspace, lattice.toCheckerConfig(), ctx, layout, counterSubdir = "application")
    Git.initSnapshot(workspace)
    return redactedSnapshots
}

/**
 * Compile helper shared by the application and repair agents. It compiles the
 * requested Gradle tasks through the harness init script, so the qualifier jar
 * and checker-qual are on the classpath exactly as in the harness compile. It
 * never runs the checker or the tests. Application uses it for placement sanity
 * (checker output is separately budget-limited through `run-checker.sh`);
 * repair uses the harness compile-gate task so generated/test-source breakage
 * is visible inside the session instead of only after it ends.
 */
internal fun writeRunCompileScript(
    workspace: File,
    checker: CheckerConfig,
    ctx: RunContext,
    layout: AgentLayout = AgentLayout.HOST,
    tasks: List<String> = listOf(ctx.build.compileTask, "compileTestJava"),
    role: String = "Application",
) {
    val helper = workspace.resolve("run-compile.sh")
    val qualifiedTasks = tasks
        .distinct()
        .joinToString(" ") { qualifiedTask(ctx.build, it) }
    helper.writeText(
        """
        #!/usr/bin/env bash
        # $role compile helper: compiles the configured source set(s) with the qualifier
        # jar on the classpath. Does not run the checker or tests. Not part of the audited diff.
        set -u
        SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
        cd "${'$'}SCRIPT_DIR"
        $HARNESS_ENV_PLACEHOLDER
        exec "${ctx.build.wrapperExecutable}" $qualifiedTasks --init-script "${layout.initScript}" --console=plain --build-cache -Dorg.gradle.daemon.idletimeout=180000${agentGradleArgs(layout)}
        """.trimIndent().replace(HARNESS_ENV_PLACEHOLDER, harnessEnvExports(checker, ctx, layout)),
    )
    helper.setExecutable(true)
}

/** Records one guardrail event per violation with its real category and location. */
internal fun appendViolationEvents(
    ctx: RunContext,
    out: MutableList<GuardrailEventRecord>,
    turnIndex: Int,
    guardType: String,
    violations: List<GuardrailViolationView>,
) {
    violations.forEach { violation ->
        out += GuardrailEventRecord(
            TelemetryIds.id(),
            ctx.runId,
            ctx.stepId,
            "application",
            turnIndex,
            guardType,
            violation.category,
            true,
            violation.filePath,
            violation.toString().take(2000),
            violation.message.take(4000),
            sessionIndex = turnIndex,
        )
    }
}

internal fun violationTexts(violations: List<*>): List<String> = violations.map { it.toString() }

/**
 * Persists the telemetry accumulated by an application attempt that did not reach
 * the success path: agent turns, LLM invocations, and any guardrail/checker/test
 * telemetry gathered so far. [StageTelemetryRecorder] derives the invocation rows
 * from per-call transcript events and guarantees a single write.
 *
 * The stage's own failure paths use the same recorder from [ApplicationStage.execute]'s
 * finally block; this entry point is kept for callers that already hold a transcript
 * (and for the focused unit test of the failure projection).
 */
internal suspend fun recordApplicationFailureTelemetry(
    database: DatabasePort,
    ctx: RunContext,
    fullTranscript: List<AgentTranscriptEvent>,
    guardrailEvents: List<GuardrailEventRecord> = emptyList(),
    checkerRuns: List<CheckerRunRecord> = emptyList(),
    checkerDiagnostics: List<CheckerDiagnosticRecord> = emptyList(),
    testRun: TestRunRecord? = null,
    testExecutions: List<TestExecutionRecord> = emptyList(),
) {
    val projection = ApplicationTelemetryState().apply {
        this.fullTranscript.addAll(fullTranscript)
        this.guardrailEvents.addAll(guardrailEvents)
        this.checkerRuns.addAll(checkerRuns)
        this.checkerDiagnostics.addAll(checkerDiagnostics)
        this.testRun = testRun
        this.testExecutions = testExecutions
    }.projection(ctx)

    StageTelemetryRecorder(
        ctx,
        StageName.APPLICATION,
        ctx.config.model.applicationModel,
        fullTranscript,
        database,
    ).record(projection)
}

/** Telemetry accumulated across application attempts, flushed once by [StageTelemetryRecorder]. */
private class ApplicationTelemetryState {
    val fullTranscript = mutableListOf<AgentTranscriptEvent>()
    val guardrailEvents = mutableListOf<GuardrailEventRecord>()
    val checkerRuns = mutableListOf<CheckerRunRecord>()
    val checkerDiagnostics = mutableListOf<CheckerDiagnosticRecord>()
    var testRun: TestRunRecord? = null
    var testExecutions: List<TestExecutionRecord> = emptyList()
    var unmeteredSteps: Int = 0

    fun projection(ctx: RunContext): TelemetryProjection = TelemetryProjection(
        agentTurns = AgentTelemetry.turns(ctx, StageName.APPLICATION, fullTranscript),
        guardrailEvents = guardrailEvents.toList(),
        checkerRuns = checkerRuns.toList(),
        checkerDiagnostics = checkerDiagnostics.toList(),
        testRuns = listOfNotNull(testRun),
        testExecutions = testExecutions,
    )
}
