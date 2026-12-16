package pipeline

import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import mu.KotlinLogging
import pipeline.cas.CasEngine
import pipeline.config.BuildSection
import pipeline.config.CoverageGateMode
import pipeline.config.ProjectConfig
import pipeline.db.CommitTriageUpdate
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.SynthesisRunRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.DatabasePort
import pipeline.stages.*
import pipeline.stages.BenchmarkCheckoutGuard
import pipeline.util.CommitMetadata
import pipeline.util.Env
import pipeline.util.Git
import pipeline.util.Hashing
import pipeline.util.PipelineJson
import pipeline.util.RuntimeCleanup
import pipeline.util.TranscriptStreams

private val logger = KotlinLogging.logger {}

data class PipelineRunOutcome(
    val runId: RunId,
    val result: VerificationResult,
    val discarded: Boolean = false,
    val haltMessage: String? = null,
    /**
     * Stage after which `--stop-after` ended the run. The completed prefix is
     * a success, but no verdict was evaluated, so [result] is an
     * incomplete/verification-missing summary.
     */
    val stoppedAfter: StageName? = null,
    val limitSkipped: Boolean = false,
    /** Preflight reason code when the repository is outside the supported envelope. */
    val unsupportedReason: String? = null,
    val benchmarkId: String? = null,
    val familyId: String? = null,
    val latticeSourceBenchmarkId: String? = null
)

data class FamilyGeneralizationOutcome(
    val family: BenchmarkFamily,
    val batchId: String,
    val sourceOutcome: PipelineRunOutcome,
    val targetOutcomes: List<PipelineRunOutcome>
)

/**
 * Sequential MVP orchestrator. One sample at a time; every stage attempt gets its
 * own step_id, and successful bundles are published atomically to the Merkle CAS.
 */
class PipelineOrchestrator(
    private val ingestion: PipelineStage<IngestionInput, IngestionWorktree>,
    private val triage: PipelineStage<ManifestTriageInput, VerifiedSample>,
    private val synthesis: PipelineStage<SynthesisInput, SynthesizedLattice>,
    private val application: PipelineStage<ApplicationInput, AnnotatedRepo>,
    private val repair: PipelineStage<RepairInput, RepairResult>,
    private val verification: PipelineStage<VerificationInput, VerificationResult>,
    private val cas: CasEngine,
    private val database: DatabasePort,
    private val config: ProjectConfig,
    private val automatedTriage: PipelineStage<AutomatedTriageInput, VerifiedSample>? = null,
    private val abstraction: PipelineStage<AbstractionInput, BugAbstraction>? = null,
    /**
     * When set, the run stops once this stage succeeds and every later stage
     * is skipped. `null` (or [StageName.VERIFICATION]) runs the full pipeline.
     * Discards and halts still take precedence over the stop point.
     */
    private val stopAfter: StageName? = null,
    /** Where live (in-progress) agent transcripts are streamed for the run viewer. */
    private val transcriptStreamRoot: File = TranscriptStreams.defaultRoot(),
    private val transcriptStreamMaxAge: Duration = Duration.ofDays(14),
    /** Build-integration preflight between ingestion and triage; skipped when null or disabled. */
    private val preflight: PipelineStage<PreflightInput, PreflightReport>? = null
) {
    init {
        TranscriptStreams.sweep(transcriptStreamRoot, transcriptStreamMaxAge)
    }

    /** Preflight is opt-in (`pipeline run --preflight` or `preflight.enabled`). */
    private val preflightEnabled: Boolean get() = preflight != null && config.preflight.enabled

    private fun step(stage: StageName): Int = stepNumber(stage, preflightEnabled)

    suspend fun crawlAndRun(target: pipeline.config.CrawlerRepoTarget, sampleSeed: Int): List<PipelineRunOutcome> {
        val autoTriage = automatedTriage
            ?: throw IllegalStateException("AutomatedTriageStage is required for crawler mode")
        val evalRepos = config.paths.evalRepos()
        val repoName = File(target.repoUrl).name.removeSuffix(".git")
        val mirror = Git.ensureMirror(target.repoUrl, evalRepos, repoName)
        val startRef = if (runCatching { Git.revParse(mirror, target.defaultBranch) }.isSuccess) {
            target.defaultBranch
        } else {
            logger.warn { "Crawler: defaultBranch '${target.defaultBranch}' not found in mirror; falling back to HEAD" }
            "HEAD"
        }
        val commits = Git.listCommits(mirror, startRef, config.triage.depth)
        val batchId = UUID.randomUUID().toString()
        val checkoutDir = File(target.repoUrl)
        BenchmarkCheckoutGuard.reset(checkoutDir, contaminationScopeFor(checkoutDir))
        // Root commits have no C-1 and are excluded before scheduling.
        commits.filter { it.parents.isEmpty() }.forEach { meta ->
            logger.info { "Crawler: skipping root commit ${meta.hash.take(8)} (no parent)" }
        }
        val schedulable = crawlerTriageCandidates(commits)
        val gate = DownstreamGate.limited(config.triage.limit)
        val entries = schedulable.map { meta ->
            val firstParent = meta.parents.first()
            val commitHash = CommitHash(meta.hash)
            val parentHash = CommitHash(firstParent)
            BenchmarkEntry(
                benchmarkId = BenchmarkId.of(target.benchmarkId.canonical, commitHash),
                repoUrl = target.repoUrl,
                commitHash = commitHash,
                parentHash = parentHash,
                regressionTest = TestCoordinate(Fqcn("crawler.Pending"), "pending"),
                description = meta.message,
                repoIdentity = target.repoIdentity,
                defaultBranch = target.defaultBranch,
                build = target.build,
                sourceCompatibility = target.sourceCompatibility,
                targetCompatibility = target.targetCompatibility,
                productionRoots = target.productionRoots,
                testRoots = target.testRoots,
                preflightTestClass = target.preflightTestClass?.let { Fqcn(it) }
            ) to meta
        }
        val results = BatchScheduler(config.triage.jobs).run(entries) { (entry, meta) ->
            runSingleSampleCrawler(entry, meta, sampleSeed, autoTriage, batchId, mirror, gate)
        }
        return results.map { item -> when (item) {
            is BatchItem.Completed -> item.value
            is BatchItem.Failed -> {
                logger.error(item.error) { "Crawler commit task failed" }
                val id = RunId(UUID.randomUUID().toString())
                PipelineRunOutcome(id, incompleteResult(id, item.error.message ?: "commit task failed"), haltMessage = item.error.message)
            }
        } }
    }

    suspend fun runSingleSample(
        entry: BenchmarkEntry,
        sampleSeed: Int,
        batchId: String? = null,
        resolvedMirror: File? = null,
        familyId: String? = null,
        transferredLattice: TransferredLattice? = null,
        onLatticeSynthesized: ((TransferredLattice) -> Unit)? = null
    ): PipelineRunOutcome {
        val (runId, worktreeBase, baseCtx) = initRunContext(
            entry = entry,
            sampleSeed = sampleSeed,
            batchId = batchId,
            familyId = familyId,
            transferredLattice = transferredLattice
        )
        try {
            val outcome = withRunHandling(runId) {
                val worktree = stageOrDiscard(
                    baseCtx, 1, ingestion,
                    IngestionInput(entry.benchmarkId, entry.repoUrl, entry.commitHash, entry.parentHash, resolvedMirror)
                ) ?: return@withRunHandling finishDiscarded(runId, "triage preconditions failed during ingestion")
                stopIfDue(runId, StageName.INGESTION)?.let { return@withRunHandling it }
                runPreflight(runId, baseCtx, entry, worktree, worktreeBase, listOf(entry.regressionTest.testClass), resolvedMirror)
                    ?.let { return@withRunHandling it }
                if (preflightEnabled) stopIfDue(runId, StageName.PREFLIGHT)?.let { return@withRunHandling it }
                val sample = stageOrDiscard(
                    baseCtx, step(StageName.TRIAGE), triage,
                    ManifestTriageInput(entry.benchmarkId, worktree, entry.regressionTest, entry.testPatchFile)
                ) ?: return@withRunHandling finishDiscarded(runId, "triage discarded the sample")

                runDownstreamStages(
                    runId = runId,
                    entry = entry,
                    sample = sample,
                    baseCtx = baseCtx,
                    worktreeBase = worktreeBase,
                    resolvedMirror = resolvedMirror,
                    transferredLattice = transferredLattice,
                    onLatticeSynthesized = onLatticeSynthesized
                )
            }.copy(
                benchmarkId = entry.benchmarkId.canonical,
                familyId = familyId,
                latticeSourceBenchmarkId = transferredLattice?.sourceBenchmarkId?.canonical
            )
            cleanupCompletedRun(outcome, entry, worktreeBase, resolvedMirror)
            return outcome
        } finally {
            // Also covers the rethrow after transient-retry exhaustion, where
            // cleanupCompletedRun is never reached. Files stay for forensics.
            unregisterRetainedRunWorktrees(runId, worktreeBase, resolveRunMirror(entry, resolvedMirror))
        }
    }

    private suspend fun runSingleSampleCrawler(
        entry: BenchmarkEntry,
        meta: CommitMetadata,
        sampleSeed: Int,
        autoTriage: PipelineStage<AutomatedTriageInput, VerifiedSample>,
        batchId: String,
        mirror: File,
        gate: DownstreamGate
    ): PipelineRunOutcome {
        val (runId, worktreeBase, baseCtx) = initRunContext(entry, sampleSeed, batchId)
        try {
            val outcome = withRunHandling(runId) {
                if (meta.parents.size != 1) {
                    database.updateCommit(
                        CommitTriageUpdate(
                            commitHash = entry.commitHash.hash,
                            triageStatus = DiscardReason.MERGE_COMMIT.dbTriageStatus,
                            discardReason = DiscardReason.MERGE_COMMIT.wireName
                        )
                    )
                    return@withRunHandling finishDiscarded(runId, "merge commit (${meta.parents.size} parents) skipped")
                }
                val worktree = stageOrDiscard(baseCtx, 1, ingestion, IngestionInput(entry.benchmarkId, entry.repoUrl, entry.commitHash, entry.parentHash, mirror))
                    ?: return@withRunHandling finishDiscarded(runId, "triage preconditions failed during ingestion")
                stopIfDue(runId, StageName.INGESTION)?.let { return@withRunHandling it }
                runPreflight(runId, baseCtx, entry, worktree, worktreeBase, emptyList(), mirror)
                    ?.let { return@withRunHandling it }
                if (preflightEnabled) stopIfDue(runId, StageName.PREFLIGHT)?.let { return@withRunHandling it }
                val sample = stageOrDiscard(
                    baseCtx, step(StageName.TRIAGE), autoTriage,
                    AutomatedTriageInput(entry.benchmarkId, worktree, meta)
                ) ?: return@withRunHandling finishDiscarded(runId, "automated triage discarded the sample")

                val verifiedEntry = entry.copy(regressionTest = sample.regressionTest)
                runDownstreamStages(runId, verifiedEntry, sample, baseCtx, worktreeBase, mirror, gate)
            }
            cleanupCompletedRun(outcome, entry, worktreeBase, mirror)
            return outcome
        } finally {
            unregisterRetainedRunWorktrees(runId, worktreeBase, resolveRunMirror(entry, mirror))
        }
    }

    /** Resolves the run's mirror once, so cleanup and its `finally` arm agree. */
    private fun resolveRunMirror(entry: BenchmarkEntry, resolvedMirror: File? = null): File? =
        resolvedMirror ?: run {
            val name = File(entry.repoUrl).name.removeSuffix(".git")
            Git.mirrorPath(config.paths.evalRepos(), name).takeIf { it.exists() }
        }

    /** The five worktree destinations a run may materialize under [worktreeBase]. */
    private fun forRunWorktrees(worktreeBase: File, action: (File) -> Unit) {
        listOf("ingestion", "preflight", "application", "repair", "verification").forEach { name ->
            action(worktreeBase.resolve(name))
        }
    }

    private fun cleanupCompletedRun(
        outcome: PipelineRunOutcome,
        entry: BenchmarkEntry,
        worktreeBase: File,
        resolvedMirror: File? = null
    ) {
        if (outcome.haltMessage != null || outcome.discarded || outcome.stoppedAfter != null) return
        // Unsupported runs are cleaned up too: their evidence is the preflight
        // bundle in the CAS, and corpus runs would otherwise keep one worktree
        // set per rejected repository.
        if (!outcome.limitSkipped && outcome.unsupportedReason == null &&
            outcome.result.verdict == EvalVerdict.VERIFICATION_MISSING) return
        runCatching {
            val mirror = resolveRunMirror(entry, resolvedMirror)
            var worktreesUnregistered = true
            forRunWorktrees(worktreeBase) { worktree ->
                if (worktree.exists() && mirror == null) {
                    worktreesUnregistered = false
                    logger.warn { "Cannot unregister ${worktree.path}; no existing Git mirror is available" }
                } else if (mirror != null) {
                    // Unregister even when the directory is already gone: a stale
                    // registration would otherwise survive a completed run and block
                    // a later add at this path (Git.removeWorktree handles both cases).
                    runCatching { Git.removeWorktree(mirror, worktree) }
                        .onFailure {
                            worktreesUnregistered = false
                            logger.warn(it) { "Could not unregister run worktree ${worktree.path}" }
                        }
                }
            }
            if (worktreesUnregistered) RuntimeCleanup.deleteTree(worktreeBase)
            val scratchRoot = Env.get("PIPELINE_SCRATCH_DIR")?.let(::File)
                ?: File(System.getProperty("java.io.tmpdir"), "pipeline-scratch")
            RuntimeCleanup.deleteTree(scratchRoot.resolve("run_${outcome.runId}"))
        }.onFailure { logger.warn(it) { "Best-effort cleanup failed for run ${outcome.runId}" } }
    }

    /**
     * Registration-only cleanup for outcomes that keep their worktree files
     * (discards, halts, `--stop-after`, and transient-retry exhaustion). Runs
     * from the `finally` around `withRunHandling`, so even the rethrow path is
     * covered. Never throws and never deletes retained files or artifacts.
     */
    private fun unregisterRetainedRunWorktrees(runId: RunId, worktreeBase: File, mirror: File?) {
        if (mirror == null) {
            logger.warn { "Cannot unregister retained worktrees for run $runId; no existing Git mirror is available" }
            return
        }
        runCatching {
            forRunWorktrees(worktreeBase) { worktree ->
                runCatching { Git.unregisterWorktreeOnly(mirror, worktree) }
                    .onFailure { logger.warn(it) { "Could not unregister retained run worktree ${worktree.path}" } }
            }
        }.onFailure { logger.warn(it) { "Best-effort retained-worktree cleanup failed for run $runId" } }
    }

    private suspend fun withRunHandling(
        runId: RunId,
        block: suspend () -> PipelineRunOutcome
    ): PipelineRunOutcome = try {
        block()
    } catch (terminal: StageTerminalException) {
        logger.error(terminal) { "Run $runId terminated as ${terminal.status}" }
        database.finishRun(runId, terminal.status)
        PipelineRunOutcome(
            runId,
            incompleteResult(runId, terminal.message ?: terminal.status, outcomeKind = terminal.status),
        )
    } catch (halt: StageHaltException) {
        logger.error(halt) { "Run $runId halted" }
        database.finishRun(runId, "failed")
        PipelineRunOutcome(runId, incompleteResult(runId, halt.message ?: "stage halted"), haltMessage = halt.message)
    } catch (t: Throwable) {
        logger.error(t) { "Run $runId failed" }
        runCatching { database.finishRun(runId, "failed") }
        throw t
    }

    private suspend fun initRunContext(
        entry: BenchmarkEntry,
        sampleSeed: Int,
        batchId: String? = null,
        familyId: String? = null,
        transferredLattice: TransferredLattice? = null
    ): Triple<RunId, File, RunContext> {
        val runId = RunId(UUID.randomUUID().toString())
        val startedAt = Instant.now().toString()
        val worktreeBase = File(".worktrees/run_$runId")
        // Agent workspaces MUST live outside the project repository. OpenCode
        // resolves tool cwd to the enclosing Git root, so a workspace under
        // .scratch/ would let agents write into the project root and break
        // both blindness isolation and per-stage validation.
        val scratchRoot = Env.get("PIPELINE_SCRATCH_DIR")?.let { File(it) }
            ?: File(System.getProperty("java.io.tmpdir"), "pipeline-scratch")
        scratchRoot.mkdirs()
        val scratchBase = scratchRoot.resolve("run_$runId").apply { mkdirs() }
        val repoDir = File(entry.repoUrl)
        // Guard state is shared by every run on this checkout. Crawler mode resets
        // it once at the batch top level (see crawlAndRun); single-sample mode relies
        // on a fresh JVM. Resetting per run here would clear poison detected by a
        // concurrent run sharing this checkout.
        val metadata = runCatching { Git.metadata(resolveMetadataRepo(entry), entry.commitHash.hash) }
            .getOrElse { CommitMetadata("", emptyList(), "", "") }
        val computedRepoId = repoId(entry.repoIdentity)

        database.recordRunStart(
            EvaluationRunRecord(
                runId = runId,
                benchmarkId = entry.benchmarkId.canonical,
                commitHash = entry.commitHash.hash,
                repoId = computedRepoId,
                repoName = entry.benchmarkId.canonical,
                gitUrl = entry.repoIdentity,
                defaultBranch = entry.defaultBranch,
                configYaml = readConfigText(),
                parentCommit = entry.parentHash.hash,
                authorDate = metadata.authorDate,
                commitMsg = metadata.message,
                sampleIndex = sampleSeed,
                sampleTemperature = config.sample.temperature,
                configSnapshot = PipelineJson.compact.encodeToString(ProjectConfig.serializer(), config),
                guardrailsMode = config.guardrails.mode,
                verificationScope = config.verification.scope,
                startedAt = startedAt,
                batchId = batchId,
                familyId = familyId,
                latticeSourceRunId = transferredLattice?.sourceRunId?.value,
                latticeSourceBenchmarkId = transferredLattice?.sourceBenchmarkId?.canonical
            )
        )

        val baseCtx = RunContext(
            config = config,
            build = entry.build,
            sourceCompatibility = entry.sourceCompatibility,
            targetCompatibility = entry.targetCompatibility,
            runId = runId,
            repoId = computedRepoId,
            sampleIndex = sampleSeed,
            sampleTemperature = config.sample.temperature,
            repoDir = repoDir,
            casDir = File(config.cache.stagesDir),
            worktreeDir = worktreeBase.resolve("ingestion"),
            agentWorkspaceDir = scratchBase,
            database = database,
            productionRoots = entry.productionRoots,
            testRoots = entry.testRoots,
            contaminationScope = contaminationScopeFor(repoDir)
        )
        return Triple(runId, worktreeBase, baseCtx)
    }

    private suspend fun runDownstreamStages(
        runId: RunId,
        entry: BenchmarkEntry,
        sample: VerifiedSample,
        baseCtx: RunContext,
        worktreeBase: File,
        resolvedMirror: File? = null,
        downstreamGate: DownstreamGate = DownstreamGate.AllowAll,
        transferredLattice: TransferredLattice? = null,
        onLatticeSynthesized: ((TransferredLattice) -> Unit)? = null
    ): PipelineRunOutcome {
        // Triage is the first boundary: every downstream stage starts from a
        // verified sample, so a stop requested here must also skip the
        // production-diff work below.
        stopIfDue(runId, StageName.TRIAGE)?.let { return it }

        if (!downstreamGate.admit()) {
            database.finishRun(runId, "triage_only")
            logger.info { "Run $runId triage succeeded; downstream limit reached" }
            return PipelineRunOutcome(
                runId = runId,
                result = incompleteResult(runId, "verified sample retained after downstream limit"),
                limitSkipped = true
            )
        }

        val productionDiff = productionDiff(entry)
        val bugContext = entry.toBugContext(commitDiff = productionDiff)
        val bugAbstraction = if (transferredLattice == null && config.synthesis.twoStepAbstraction && abstraction != null) {
            val abstractionStepNumber = step(StageName.ABSTRACTION)
            val abstracted = requireStage(baseCtx, abstractionStepNumber, abstraction, AbstractionInput(bugContext))
            stopIfDue(runId, StageName.ABSTRACTION)?.let { return it }
            abstracted.invariantText
        } else {
            null
        }
        val synthesisStepNumber = step(StageName.SYNTHESIS)
        val lattice = if (transferredLattice == null) {
            val synthesisInput = SynthesisInput(bugContext, bugAbstraction = bugAbstraction)
            val synthCasKey = synthesis.computeCacheKey(
                baseCtx.copy(stepNumber = synthesisStepNumber, stageName = StageName.SYNTHESIS),
                synthesisInput
            )
            val synthesized = requireStage(baseCtx, synthesisStepNumber, synthesis, synthesisInput)
            onLatticeSynthesized?.invoke(
                TransferredLattice(
                    lattice = synthesized,
                    sourceRunId = runId,
                    sourceBenchmarkId = entry.benchmarkId,
                    sourceSynthesisCasKey = synthCasKey
                )
            )
            synthesized
        } else {
            bindTransferredLattice(
                runId = runId,
                stepNumber = synthesisStepNumber,
                entry = entry,
                baseCtx = baseCtx,
                productionDiff = productionDiff,
                transferred = transferredLattice
            )
        }
        stopIfDue(runId, StageName.SYNTHESIS)?.let { return it }

        val applicationWorktree = worktreeBase.resolve("application")
        materializeC1(entry, applicationWorktree, resolvedMirror)
        val testViewRedactions = pipeline.validators.TestViewRedactor.derive(
            testPatchFile = sample.testPatchFile,
            c1Root = applicationWorktree,
            testRoots = baseCtx.testRoots,
        )
        if (!testViewRedactions.isEmpty) {
            val methodCount = testViewRedactions.strippedMethods.values.sumOf { it.size }
            logger.info {
                "Run $runId: hiding C-1 test_patch-modified tests from agent views " +
                    "(omitted_files=${testViewRedactions.omittedFiles.size}, stripped_methods=$methodCount)"
            }
        }
        val annotated = requireStage(
            baseCtx, step(StageName.APPLICATION), application,
            ApplicationInput(ApplicationTarget(sample.parentHash, applicationWorktree, testViewRedactions), lattice)
        )
        stopIfDue(runId, StageName.APPLICATION)?.let { return it }

        val repairWorktree = worktreeBase.resolve("repair")
        materializeC1(entry, repairWorktree, resolvedMirror)
        val patchCheck = Git.checkPatch(repairWorktree, annotated.annotationsPatch)
        if (patchCheck.exitCode != 0) {
            throw StageHaltException("annotations.patch does not apply cleanly to clean C-1: ${patchCheck.output.take(2000)}")
        }
        val apply = Git.applyPatch(repairWorktree, annotated.annotationsPatch)
        if (apply.exitCode != 0) {
            throw StageHaltException("failed to apply annotations.patch to repair baseline: ${apply.output.take(2000)}")
        }
        val repaired = requireStage(
            baseCtx, step(StageName.REPAIR), repair,
            RepairInput(
                BlindRepairTarget(sample.parentHash, repairWorktree, testViewRedactions),
                lattice.toCheckerConfig(),
                annotated.initialCheckerErrorsLog,
                annotated.annotationsPatch
            )
        )
        stopIfDue(runId, StageName.REPAIR)?.let { return it }

        val verificationWorktree = worktreeBase.resolve("verification")
        materializeC1(entry, verificationWorktree, resolvedMirror)
        val result = requireStage(
            baseCtx, step(StageName.VERIFICATION), verification,
            VerificationInput(
                sample,
                repaired,
                lattice,
                annotated.annotationsPatch,
                verificationWorktree,
                config.verification.scope,
                annotated.declarationValidityFile
            )
        )

        database.finishRun(runId, "success")
        database.recordVerdict(runId, result.verdict)
        logger.info { "Run $runId completed with verdict ${result.verdict}" }
        return PipelineRunOutcome(runId, result)
    }

    /**
     * Binds a lattice synthesized on another benchmark to [entry]:
     * - re-derives coverage targets from [entry]'s own production diff at C-1
     *   so Application's coverage gate and CAS cache key target this bug rather
     *   than the source bug;
     * - records a transferred `synthesis` step trajectory (`cacheHit = true`,
     *   zero LLM tokens) and `synthesis_runs` metadata row for observability.
     */
    private suspend fun bindTransferredLattice(
        runId: RunId,
        stepNumber: Int,
        entry: BenchmarkEntry,
        baseCtx: RunContext,
        productionDiff: String,
        transferred: TransferredLattice
    ): SynthesizedLattice {
        val coverageMode = config.application.coverageGate
        val targetCoverageTargets = deriveCoverageTargets(
            coverageMode = coverageMode,
            productionDiff = productionDiff,
            repoDir = resolveMetadataRepo(entry),
            parentHash = entry.parentHash
        )
        val targetCoverageFile = if (coverageMode == CoverageGateMode.OFF) {
            null
        } else {
            writeCoverageTargetsFile(
                baseCtx.agentWorkspaceDir.resolve("transferred-lattice/coverage_targets.json"),
                targetCoverageTargets
            )
        }
        val bound = transferred.lattice.copy(
            coverageTargetsFile = targetCoverageFile,
            coverageTargets = targetCoverageTargets
        )
        val now = Instant.now().toString()
        val stepId = UUID.randomUUID().toString()
        database.recordStep(
            StepTrajectoryRecord(
                stepId = stepId,
                runId = runId,
                stepNumber = stepNumber,
                attemptNumber = 1,
                stepName = StageName.SYNTHESIS.identifier,
                casKey = transferred.sourceSynthesisCasKey?.toString(),
                cacheHit = true,
                success = true,
                startedAt = now,
                completedAt = now
            )
        )
        database.recordStageTelemetry(
            TelemetryProjection(
                synthesisRun = SynthesisRunRecord(
                    synthesisRunId = UUID.randomUUID().toString(),
                    runId = runId,
                    stepId = stepId,
                    attemptNumber = 1,
                    customQualsJarPath = bound.customQualsJar.absolutePath,
                    placementGuidePath = bound.placementGuideFile.absolutePath,
                    qualifierCount = bound.qualifiersCount,
                    helpersCount = bound.helpersCount,
                    policyRuleCount = bound.policyRuleCount,
                    processor = bound.processor,
                    checkerCategory = bound.checkerCategory,
                    transcriptPath = null,
                    metricsPath = null,
                    decisionSource = "transferred",
                    decisionRationale = "Transferred lattice from ${transferred.sourceBenchmarkId.canonical} (run ${transferred.sourceRunId.value})",
                    fallbackOccurred = false
                )
            )
        )
        logger.info {
            "Run $runId using transferred lattice from ${transferred.sourceBenchmarkId.canonical} " +
                "(sourceRun=${transferred.sourceRunId.value}, coverageTargets=${targetCoverageTargets.size})"
        }
        return bound
    }

    /**
     * Runs preflight on clean C-1 and records its outcome. Returns the run's
     * final outcome when the repository is unsupported, and null to continue.
     */
    private suspend fun runPreflight(
        runId: RunId,
        baseCtx: RunContext,
        entry: BenchmarkEntry,
        worktree: IngestionWorktree,
        worktreeBase: File,
        testClassCandidates: List<Fqcn>,
        resolvedMirror: File? = null
    ): PipelineRunOutcome? {
        val stage = preflight?.takeIf { preflightEnabled } ?: return null
        // P8 needs the same two patches triage will use. Derive them from the
        // commit before any LLM stage runs; both are content-hashed by the
        // preflight cache key.
        val fullDiff = runCatching {
            Git.diffBetween(resolveMetadataRepo(entry), entry.parentHash.hash, entry.commitHash.hash)
        }.getOrDefault("")
        val split = TestPatchSupport.split(fullDiff, baseCtx.testRoots)
        val testPatchFile = entry.testPatchFile ?: split.testPatch.takeIf { it.isNotBlank() }?.let {
            worktreeBase.resolve("preflight_test.patch").also { file -> file.writeText(it) }
        }
        val input = PreflightInput(
            benchmarkId = entry.benchmarkId,
            ingestion = worktree,
            mirror = resolveMirror(entry, resolvedMirror),
            worktreeDir = worktreeBase.resolve("preflight"),
            configuredSourceLevel = entry.sourceCompatibility,
            testClasses = listOfNotNull(entry.preflightTestClass) + testClassCandidates,
            regressionTest = entry.regressionTest.takeUnless { it.testClass.value == "crawler.Pending" },
            testPatchFile = testPatchFile,
            testSupportPatch = split.supportPatch
        )
        val key = stage.computeCacheKey(baseCtx.copy(stepNumber = step(StageName.PREFLIGHT), stageName = StageName.PREFLIGHT), input)
        val cacheHit = config.cache.enabled && cas.lookup(StageName.PREFLIGHT, key) != null
        val report = requireStage(baseCtx, step(StageName.PREFLIGHT), stage, input)
        database.recordPreflight(
            pipeline.db.PreflightResultRecord(
                preflightId = UUID.randomUUID().toString(),
                runId = runId,
                benchmarkId = entry.benchmarkId.canonical,
                commitHash = entry.commitHash.hash,
                parentCommit = entry.parentHash.hash,
                report = report,
                cacheHit = cacheHit,
                logPath = cas.stageDir(StageName.PREFLIGHT).resolve(report.cacheKey)
                    .resolve(PreflightStage.LOGS_DIR).path
            )
        )
        if (report.passed) return null
        database.finishRun(runId, UNSUPPORTED_STATUS)
        val message = "unsupported: ${report.failedCheck} ${report.reasonCode}: ${report.message.take(500)}"
        logger.info { "Run $runId $message" }
        return PipelineRunOutcome(runId, incompleteResult(runId, message), unsupportedReason = report.reasonCode)
    }

    private suspend fun finishDiscarded(runId: RunId, message: String): PipelineRunOutcome {
        database.finishRun(runId, "failed")
        return PipelineRunOutcome(runId, incompleteResult(runId, message), discarded = true, haltMessage = message)
    }

    /**
     * Ends the run when [completed] is the requested `--stop-after` stage.
     *
     * A stopped run is not a failure: the requested prefix succeeded, and the
     * `evaluation_runs` lifecycle status records where it stopped
     * (`stopped_after_triage`, ...). No verdict is recorded, because nothing
     * was evaluated; the incomplete summary carries the stop point instead.
     */
    private suspend fun stopIfDue(runId: RunId, completed: StageName): PipelineRunOutcome? {
        if (!stopsAfter(completed, stopAfter)) return null
        database.finishRun(runId, stoppedRunStatus(completed))
        logger.info { "Run $runId stopped after ${completed.identifier} (--stop-after)" }
        return PipelineRunOutcome(
            runId = runId,
            result = incompleteResult(runId, "stopped after ${completed.identifier}"),
            stoppedAfter = completed
        )
    }

    private suspend fun <I, O> requireStage(
        baseCtx: RunContext,
        stepNumber: Int,
        stage: PipelineStage<I, O>,
        input: I
    ): O = stageOrDiscard(baseCtx, stepNumber, stage, input)
        ?: throw StageHaltException("Stage ${stage.stageName.identifier} discarded unexpectedly")

    private suspend fun <I, O> stageOrDiscard(
        baseCtx: RunContext,
        stepNumber: Int,
        stage: PipelineStage<I, O>,
        input: I
    ): O? {
        val cacheKey = stage.computeCacheKey(
            baseCtx.copy(stepNumber = stepNumber, stageName = stage.stageName),
            input
        )

        if (config.cache.enabled) {
            val cached = cas.lookup(stage.stageName, cacheKey, includeDiscards = true)
            if (cached != null && !cached.manifest.success) {
                val stepId = UUID.randomUUID().toString()
                database.recordStep(
                    StepTrajectoryRecord(
                        stepId = stepId, runId = baseCtx.runId, stepNumber = stepNumber, attemptNumber = 1,
                        stepName = stage.stageName.identifier, casKey = cacheKey.toString(), cacheHit = true,
                        success = false,
                        artifactsManifest = PipelineJson.compact.encodeToString(
                            ArtifactsManifest.serializer(), cached.manifest
                        ),
                        startedAt = Instant.now().toString(), completedAt = Instant.now().toString()
                    )
                )
                logger.info { "CAS HIT (cached deterministic discard) for ${stage.stageName.identifier} key=$cacheKey" }
                return null
            }
            if (cached != null) {
                val stepId = UUID.randomUUID().toString()
                val data = stage.restoreCached(cached.dir, cached.manifest)
                if (data != null) {
                    val restored: O = if (stage.stageName == StageName.INGESTION && input is IngestionInput) {
                        @Suppress("UNCHECKED_CAST")
                        restoreIngestionWorktree(input, baseCtx.worktreeDir, baseCtx.build) as O
                    } else {
                        data
                    }
                    val ctx = baseCtx.copy(
                        stepId = stepId, stepNumber = stepNumber, attemptNumber = 1, stageName = stage.stageName
                    )
                    database.recordStep(
                        StepTrajectoryRecord(
                            stepId = stepId,
                            runId = ctx.runId,
                            stepNumber = stepNumber,
                            attemptNumber = 1,
                            stepName = stage.stageName.identifier,
                            casKey = cacheKey.toString(),
                            cacheHit = true,
                            success = true,
                            artifactsManifest = PipelineJson.compact.encodeToString(
                                ArtifactsManifest.serializer(), cached.manifest
                            ),
                            startedAt = Instant.now().toString(),
                            completedAt = Instant.now().toString()
                        )
                    )
                    logger.info { "CAS HIT for ${stage.stageName.identifier} key=$cacheKey" }
                    // Verification evidence is produced by stage.execute(), which a
                    // cache hit skips. Re-key the origin run's evidence so the
                    // verdict view sees a real result instead of "missing".
                    if (stage.stageName == StageName.VERIFICATION) {
                        val copied = database.copyCachedVerificationEvidence(
                            ctx.runId, stepId, cacheKey.toString()
                        )
                        if (!copied) {
                            logger.warn {
                                "Cached verification for ${ctx.runId} has no evidence to copy " +
                                    "(cas_key=$cacheKey); verdict may remain verification_missing"
                            }
                        }
                    }
                    if (restored is VerifiedSample) database.updateCommit(CommitTriageUpdate(
                        commitHash = restored.commitHash.hash, testPatch = restored.testPatchFile.absolutePath
                    ))
                    return restored
                }
                logger.warn { "CAS bundle ${cached.dir} could not be restored for ${stage.stageName.identifier}; re-executing" }
            }
        }

        val maxTransientAttempts = config.stage.attempts
        val backoffBaseMs = config.stage.backoffMs
        var attempt = 1
        while (true) {
            val stepId = UUID.randomUUID().toString()
            val started = Instant.now().toString()
            val ctx = baseCtx.copy(
                stepId = stepId,
                stepNumber = stepNumber,
                attemptNumber = attempt,
                stageName = stage.stageName
            )
            database.recordStep(
                StepTrajectoryRecord(
                    stepId = stepId, runId = ctx.runId, stepNumber = stepNumber, attemptNumber = attempt,
                    stepName = stage.stageName.identifier, casKey = cacheKey.toString(), cacheHit = false,
                    success = false, startedAt = started
                )
            )
            val liveTranscript = TranscriptStreams.forStep(transcriptStreamRoot, ctx.runId.value, stepId)
            var unmeteredSteps = 0
            val outcome = withContext(
                liveTranscript + MDCContext(
                    mapOf(
                        "run_id" to ctx.runId.value,
                        "benchmark_id" to "",
                        "sample_index" to ctx.sampleIndex.toString(),
                        "stage_name" to stage.stageName.identifier,
                        "turn_index" to "-",
                        "cas_key" to cacheKey.toString()
                    )
                )
            ) {
                try {
                    stage.execute(ctx, input)
                } catch (t: Throwable) {
                    // A stage that throws (halt, canary, unexpected failure) never
                    // reaches the StageResult branches below, so persist the
                    // drained count on this path too — telemetry exceptions must
                    // not mask the stage's own failure.
                    unmeteredSteps = StageUnmeteredSteps.drain(ctx.runId, stepId)
                    // Terminal outcomes must still close their step row: the run
                    // is deliberately not `running`, so stale-run reconciliation
                    // will never revisit it.
                    if (unmeteredSteps > 0 || t is StageTerminalException) {
                        runCatching {
                            database.recordStep(
                                StepTrajectoryRecord(
                                    stepId = stepId, runId = ctx.runId, stepNumber = stepNumber,
                                    attemptNumber = attempt, stepName = stage.stageName.identifier,
                                    casKey = cacheKey.toString(), cacheHit = false, success = false,
                                    compilerDiagnostics = (t as? StageTerminalException)?.message,
                                    unmeteredSteps = unmeteredSteps,
                                    startedAt = started, completedAt = Instant.now().toString()
                                )
                            )
                        }.onFailure { logger.warn(it) { "Failed to persist terminal step for ${stage.stageName.identifier}" } }
                    }
                    throw t
                } finally {
                    // Stages sum AgentRunResult.unmeteredSteps over their agent
                    // sessions; drain it here for every outcome, including throws.
                    if (unmeteredSteps == 0) {
                        unmeteredSteps = StageUnmeteredSteps.drain(ctx.runId, stepId)
                    }
                }
            }

            when (outcome) {
                is StageResult.Success -> {
                    val bundle = outcome.bundleDir
                        ?: cas.stageDir(stage.stageName).resolve(outcome.casKey.toString())
                    val publishedDir = if (outcome.bundleDir != null) {
                        cas.publish(stage.stageName, outcome.casKey, bundle, outcome.artifactsManifest)
                    } else {
                        bundle
                    }
                    database.recordStep(
                        StepTrajectoryRecord(
                            stepId = stepId, runId = ctx.runId, stepNumber = stepNumber, attemptNumber = attempt,
                            stepName = stage.stageName.identifier, casKey = outcome.casKey.toString(), cacheHit = false,
                            success = true,
                            artifactsManifest = PipelineJson.compact.encodeToString(
                                ArtifactsManifest.serializer(), outcome.artifactsManifest
                            ),
                            unmeteredSteps = unmeteredSteps,
                            startedAt = started, completedAt = Instant.now().toString()
                        )
                    )
                    // Durable transcript is now in the published bundle; drop the live copy.
                    liveTranscript.delete()
                    logger.info { "Stage ${stage.stageName.identifier} succeeded (attempt $attempt) key=${outcome.casKey}" }
                    val relocated = relocateArtifacts(outcome.data, publishedDir)
                    if (relocated is VerifiedSample) database.updateCommit(CommitTriageUpdate(
                        commitHash = relocated.commitHash.hash, testPatch = relocated.testPatchFile.absolutePath
                    ))
                    return relocated
                }
                is StageResult.Discard -> {
                    if (outcome.artifactsManifest != null && outcome.bundleDir != null) {
                        runCatching {
                            cas.publish(stage.stageName, cacheKey, outcome.bundleDir, outcome.artifactsManifest)
                        }.onFailure { logger.warn(it) { "Failed to publish discard bundle for ${stage.stageName.identifier}" } }
                    }
                    database.recordStep(
                        StepTrajectoryRecord(
                            stepId = stepId, runId = ctx.runId, stepNumber = stepNumber, attemptNumber = attempt,
                            stepName = stage.stageName.identifier, casKey = cacheKey.toString(), cacheHit = false,
                            success = false,
                            artifactsManifest = outcome.artifactsManifest?.let {
                                PipelineJson.compact.encodeToString(ArtifactsManifest.serializer(), it)
                            },
                            compilerDiagnostics = outcome.details,
                            unmeteredSteps = unmeteredSteps,
                            startedAt = started, completedAt = Instant.now().toString()
                        )
                    )
                    logger.warn { "Stage ${stage.stageName.identifier} discarded: ${outcome.reason} - ${outcome.details}" }
                    return null
                }
                is StageResult.TransientFailure -> {
                    database.recordStep(
                        StepTrajectoryRecord(
                            stepId = stepId, runId = ctx.runId, stepNumber = stepNumber, attemptNumber = attempt,
                            stepName = stage.stageName.identifier, casKey = cacheKey.toString(), cacheHit = false,
                            success = false,
                            compilerDiagnostics = outcome.error.message,
                            agentTranscript = outcome.transcript,
                            unmeteredSteps = unmeteredSteps,
                            startedAt = started, completedAt = Instant.now().toString()
                        )
                    )
                    if (outcome.transcript.isNotEmpty()) liveTranscript.delete()
                    logger.warn(outcome.error) {
                        "Transient failure in ${stage.stageName.identifier} (attempt $attempt/$maxTransientAttempts)"
                    }
                    val willRetry = attempt < maxTransientAttempts
                    val delayMs = if (willRetry) (backoffBaseMs shl attempt) else 0L
                    database.recordRetry(pipeline.db.RetryEvent(
                        retryId = UUID.randomUUID().toString(), runId = ctx.runId.value, stepId = stepId,
                        stage = stage.stageName.identifier, attemptNumber = attempt, maxAttempts = maxTransientAttempts,
                        willRetry = willRetry, delayMs = delayMs,
                        errorClass = outcome.error.javaClass.simpleName,
                        errorMessage = (outcome.error.message ?: outcome.error.toString()).take(1000)
                    ))
                    if (!willRetry) throw outcome.error
                    delay(delayMs)
                    attempt++
                }
            }
        }
    }

    /**
     * Stage outputs point at their staging bundle while executing. After the
     * atomic CAS publish that directory is renamed, so artifact paths must be
     * rebased onto the published bundle before downstream stages use them.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T> relocateArtifacts(data: T, dir: File): T = when (data) {
        is VerifiedSample -> data.copy(
            testPatchFile = dir.resolve(pipeline.cas.ArtifactNames.TEST_PATCH),
            testSupportPatchFile = data.testSupportPatchFile?.let {
                dir.resolve(pipeline.cas.ArtifactNames.TEST_SUPPORT_PATCH)
            },
        ) as T
        is SynthesizedLattice -> data.copy(
            customQualsJar = dir.resolve(pipeline.cas.ArtifactNames.CUSTOM_QUALS_JAR),
            placementGuideFile = dir.resolve(pipeline.cas.ArtifactNames.PLACEMENT_GUIDE),
            customQualsSrcDir = dir.resolve(pipeline.cas.ArtifactNames.CUSTOM_QUALS_SRC_DIR),
            coverageTargetsFile = data.coverageTargetsFile?.let {
                dir.resolve(pipeline.cas.ArtifactNames.COVERAGE_TARGETS)
            }
        ) as T
        is AnnotatedRepo -> data.copy(
            annotationsPatch = dir.resolve(pipeline.cas.ArtifactNames.ANNOTATIONS_PATCH),
            astAuditFile = dir.resolve(pipeline.cas.ArtifactNames.AST_AUDIT),
            initialCheckerErrorsLog = dir.resolve(pipeline.cas.ArtifactNames.INITIAL_CHECKER_ERRORS),
            declarationValidityFile = data.declarationValidityFile?.let {
                dir.resolve(pipeline.cas.ArtifactNames.DECLARATION_VALIDITY)
            }
        ) as T
        is RepairResult -> data.copy(
            repairPatch = dir.resolve(pipeline.cas.ArtifactNames.REPAIR_PATCH),
            finalCheckerErrorsLog = dir.resolve(pipeline.cas.ArtifactNames.FINAL_CHECKER_ERRORS),
            antiCheatAuditFile = dir.resolve(pipeline.cas.ArtifactNames.ANTI_CHEAT_AUDIT),
            guardrailEventsFile = dir.resolve(pipeline.cas.ArtifactNames.GUARDRAIL_EVENTS)
        ) as T
        is VerificationResult -> data.copy(
            testResultsXml = data.testResultsXml?.let { dir.resolve(pipeline.cas.ArtifactNames.TEST_RESULTS_XML) },
            suiteResultsXml = data.suiteResultsXml?.let { dir.resolve(pipeline.cas.ArtifactNames.SUITE_RESULTS_XML) },
            verificationSummaryFile = dir.resolve(pipeline.cas.ArtifactNames.VERIFICATION_SUMMARY)
        ) as T
        else -> data
    }

    private fun restoreIngestionWorktree(input: IngestionInput, destination: File, build: BuildSection): IngestionWorktree {
        val evalRepos = config.paths.evalRepos()
        val repoName = File(input.repoUrl).name.removeSuffix(".git")
        val mirror = input.mirror ?: Git.ensureMirror(input.repoUrl, evalRepos, repoName)
        Git.addWorktree(mirror, destination, input.parentHash.hash, File(build.wrapperExecutable).name)
        return IngestionWorktree(input.commitHash, input.parentHash, destination, mirror)
    }

    private fun materializeC1(entry: BenchmarkEntry, destination: File, resolvedMirror: File? = null) {
        Git.addWorktree(resolveMirror(entry, resolvedMirror), destination, entry.parentHash.hash, File(entry.build.wrapperExecutable).name)
    }

    private fun resolveMirror(entry: BenchmarkEntry, resolvedMirror: File?): File =
        resolvedMirror ?: Git.ensureMirror(
            entry.repoUrl, config.paths.evalRepos(), File(entry.repoUrl).name.removeSuffix(".git")
        )

    private fun productionDiff(entry: BenchmarkEntry): String {
        val repo = resolveMetadataRepo(entry)
        val diff = Git.diffBetween(repo, entry.parentHash.hash, entry.commitHash.hash)
        return filterProductionDiff(diff, entry.testRoots)
    }

    private fun resolveMetadataRepo(entry: BenchmarkEntry): File {
        val local = File(entry.repoUrl)
        if (local.exists()) return local
        val evalRepos = config.paths.evalRepos()
        val mirror = Git.mirrorPath(evalRepos, File(entry.repoUrl).name.removeSuffix(".git"))
        return if (mirror.exists()) mirror else local
    }

    private fun repoId(url: String): String = "repo-" + Hashing.sha256(url).take(12)

    private fun readConfigText(): String =
        runCatching { config.sourceFile.readText() }.getOrDefault("")

    private fun incompleteResult(
        runId: RunId,
        message: String,
        outcomeKind: String = "verification_missing",
    ): VerificationResult {
        val summary = File(".worktrees/run_$runId/incomplete_summary.json")
        val json = buildJsonObject {
            put("run_id", JsonPrimitive(runId.value))
            put("verdict", JsonPrimitive(EvalVerdict.VERIFICATION_MISSING.name.lowercase()))
            put("outcome_kind", JsonPrimitive(outcomeKind))
            put("message", JsonPrimitive(message))
            put("limit_skipped", JsonPrimitive(message.contains("downstream limit")))
            put("triage_only", JsonPrimitive(message.contains("downstream limit")))
            put("completed_at", JsonPrimitive(Instant.now().toString()))
        }
        summary.parentFile.mkdirs()
        summary.writeText(PipelineJson.json.encodeToString(JsonElement.serializer(), json))
        return VerificationResult(
            verdict = EvalVerdict.VERIFICATION_MISSING,
            regressionTestPassed = null,
            originalTestsPassed = null,
            remainingCheckerErrors = null,
            testResultsXml = null,
            suiteResultsXml = null,
            verificationSummaryFile = summary
        )
    }

    companion object {
        /**
         * True when the run should end after [completed] finishes.
         *
         * `--stop-after verification` is the full pipeline, so it is never a
         * stop; this keeps the default value behavior-identical to no flag.
         */
        internal fun stopsAfter(completed: StageName, stopAfter: StageName?): Boolean =
            stopAfter != null && completed == stopAfter && completed != StageName.VERIFICATION

        /**
         * `evaluation_runs.status` for a run that stopped after [stage]. The
         * plan's status set has no "stopped" value, so the stop point is
         * encoded in the label itself.
         */
        internal fun stoppedRunStatus(stage: StageName): String = "stopped_after_${stage.identifier}"

        /**
         * Crawler budget accounting: only commits that reached and passed
         * triage consume `triage.limit`. Discards never do, and a run stopped
         * after ingestion never got that far. Runs stopped at triage or later
         * did pass triage.
         */
        internal fun countsAsVerified(outcome: PipelineRunOutcome): Boolean =
            !outcome.discarded && outcome.unsupportedReason == null &&
                outcome.stoppedAfter != StageName.INGESTION && outcome.stoppedAfter != StageName.PREFLIGHT

        /**
         * Step number of [stage]. Without preflight the numbers are the original
         * six (ingestion 1 ... verification 6); with it, preflight is step 2 and
         * every later stage moves up by one.
         */
        internal fun stepNumber(stage: StageName, preflightEnabled: Boolean): Int {
            val position = stage.ordinal + 1
            return if (preflightEnabled || stage.ordinal < StageName.PREFLIGHT.ordinal) position else position - 1
        }

        /** `evaluation_runs.status` of a run whose repository failed preflight. */
        const val UNSUPPORTED_STATUS = "unsupported"

        /**
         * Keeps only the diff blocks that touch at least one production path.
         *
         * Test-blindness fails closed: a block whose paths cannot be parsed is
         * dropped, and every parsed path is checked with the full test signal
         * ([pipeline.validators.SourceRoots.isTestPath]), including the legacy
         * `*Test.java` filename fallback. Directory-only checks would let a
         * test file under a production root leak into the synthesis prompt.
         */
        internal fun filterProductionDiff(
            diff: String,
            testRoots: List<String>
        ): String =
            diff.split(Regex("(?=diff --git )"))
                .filter { block ->
                    if (block.isBlank()) return@filter false
                    val paths = pipeline.validators.FilesystemGuard.auditPatchPaths(block)
                    if (paths.isEmpty()) {
                        logger.warn { "productionDiff: dropping diff block with no parseable paths" }
                        return@filter false
                    }
                    paths.any { !pipeline.validators.SourceRoots.isTestPath(it, testRoots) }
                }
                .joinToString("\n")
    }
}

/**
 * Runs all manifest [entries] in parallel via [BatchScheduler] bounded by [jobs].
 *
 * Pre-resets [BenchmarkCheckoutGuard] and pre-ensures one Git mirror per distinct
 * repository before scheduling any concurrent work, and constructs per-entry
 * orchestrators upfront so one-time initialization (such as transcript sweeping)
 * finishes before any live run begins.
 */
internal suspend fun runManifestBatch(
    entries: List<BenchmarkEntry>,
    sampleSeed: Int,
    jobs: Int,
    evalReposDir: File,
    orchestratorFor: (BenchmarkEntry) -> PipelineOrchestrator,
    ensureMirror: (repoUrl: String, evalReposDir: File, repoName: String) -> File = Git::ensureMirror
): List<PipelineRunOutcome> {
    if (entries.isEmpty()) return emptyList()
    val batchId = UUID.randomUUID().toString()

    entries.map { File(it.repoUrl) }
        .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        .forEach { checkoutDir ->
            BenchmarkCheckoutGuard.reset(checkoutDir, contaminationScopeFor(checkoutDir))
        }

    val mirrorsByRepo = entries.map { it.repoUrl }.distinct().associateWith { repoUrl ->
        val repoName = File(repoUrl).name.removeSuffix(".git")
        ensureMirror(repoUrl, evalReposDir, repoName)
    }

    val prepared = entries.map { entry -> entry to orchestratorFor(entry) }

    val results = BatchScheduler(jobs).run(prepared) { (entry, orchestrator) ->
        orchestrator.runSingleSample(
            entry = entry,
            sampleSeed = sampleSeed,
            batchId = batchId,
            resolvedMirror = mirrorsByRepo.getValue(entry.repoUrl)
        )
    }
    return results.mapIndexed { index, item ->
        when (item) {
            is BatchItem.Completed -> item.value
            is BatchItem.Failed -> {
                val entry = entries[index]
                logger.error(item.error) { "Manifest benchmark '${entry.benchmarkId.canonical}' failed" }
                val id = RunId(UUID.randomUUID().toString())
                PipelineRunOutcome(
                    runId = id,
                    result = VerificationResult(
                        verdict = EvalVerdict.VERIFICATION_MISSING,
                        regressionTestPassed = null,
                        originalTestsPassed = null,
                        remainingCheckerErrors = null,
                        testResultsXml = null,
                        suiteResultsXml = null,
                        verificationSummaryFile = File("verification-missing-$id.md")
                    ),
                    haltMessage = item.error.message
                )
            }
        }
    }
}

/**
 * Runs a lattice-generalizability experiment for a single [family].
 * Delegates to [runFamiliesGeneralization].
 */
internal suspend fun runFamilyGeneralization(
    family: BenchmarkFamily,
    sampleSeed: Int,
    jobs: Int,
    evalReposDir: File,
    orchestratorFor: (BenchmarkEntry) -> PipelineOrchestrator,
    stopAfter: StageName? = null,
    ensureMirror: (repoUrl: String, evalReposDir: File, repoName: String) -> File = Git::ensureMirror
): FamilyGeneralizationOutcome =
    runFamiliesGeneralization(
        families = listOf(family),
        sampleSeed = sampleSeed,
        jobs = jobs,
        evalReposDir = evalReposDir,
        orchestratorFor = orchestratorFor,
        stopAfter = stopAfter,
        ensureMirror = ensureMirror
    ).single()

/**
 * Runs lattice-generalizability experiments for all [families] concurrently:
 * - Pre-resets [BenchmarkCheckoutGuard], pre-ensures one Git mirror per distinct
 *   repository, and constructs per-member orchestrators upfront across all families
 *   before any concurrent run begins.
 * - Shares a single `Semaphore(jobs)` permit pool across all families (sources and
 *   targets alike) so `--jobs` bounds total concurrent benchmark runs globally
 *   without deadlocking (waiting for a family's synthesized lattice never holds a
 *   permit).
 * - All families in one invocation share a single `batchId` so they can be viewed
 *   together as one batch in the database and viewer, while each run retains its
 *   `familyId` for per-family grouping and filtering.
 */
internal suspend fun runFamiliesGeneralization(
    families: List<BenchmarkFamily>,
    sampleSeed: Int,
    jobs: Int,
    evalReposDir: File,
    orchestratorFor: (BenchmarkEntry) -> PipelineOrchestrator,
    stopAfter: StageName? = null,
    ensureMirror: (repoUrl: String, evalReposDir: File, repoName: String) -> File = Git::ensureMirror
): List<FamilyGeneralizationOutcome> = coroutineScope {
    require(jobs >= 1) { "jobs must be at least 1" }
    if (families.isEmpty()) return@coroutineScope emptyList()

    val batchId = UUID.randomUUID().toString()
    val allEntries = families.flatMap { it.benchmarks }

    allEntries.map { File(it.repoUrl) }
        .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        .forEach { checkoutDir ->
            BenchmarkCheckoutGuard.reset(checkoutDir, contaminationScopeFor(checkoutDir))
        }

    val mirrorsByRepo = allEntries.map { it.repoUrl }.distinct().associateWith { repoUrl ->
        val repoName = File(repoUrl).name.removeSuffix(".git")
        ensureMirror(repoUrl, evalReposDir, repoName)
    }

    val preparedFamilies = families.map { family ->
        Triple(
            family,
            orchestratorFor(family.sourceBenchmark),
            family.targetBenchmarks.map { it to orchestratorFor(it) }
        )
    }

    val permits = Semaphore(jobs)
    val stopBeforeTargets = stopAfter != null && stopAfter.ordinal <= StageName.SYNTHESIS.ordinal

    preparedFamilies.map { (family, sourceOrchestrator, targetOrchestrators) ->
        async {
            val sourceEntry = family.sourceBenchmark
            val targetEntries = family.targetBenchmarks
            val latticeDeferred = CompletableDeferred<TransferredLattice?>()

            val sourceJob = async {
                try {
                    permits.withPermit {
                        withContext(Dispatchers.IO) {
                            sourceOrchestrator.runSingleSample(
                                entry = sourceEntry,
                                sampleSeed = sampleSeed,
                                batchId = batchId,
                                resolvedMirror = mirrorsByRepo.getValue(sourceEntry.repoUrl),
                                familyId = family.id,
                                onLatticeSynthesized = { transferred -> latticeDeferred.complete(transferred) }
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    latticeDeferred.complete(null)
                    throw cancelled
                } catch (failure: Throwable) {
                    latticeDeferred.complete(null)
                    logger.error(failure) {
                        "Family '${family.id}' source benchmark '${sourceEntry.benchmarkId.canonical}' failed"
                    }
                    val id = RunId(UUID.randomUUID().toString())
                    PipelineRunOutcome(
                        runId = id,
                        result = VerificationResult(
                            verdict = EvalVerdict.VERIFICATION_MISSING,
                            regressionTestPassed = null,
                            originalTestsPassed = null,
                            remainingCheckerErrors = null,
                            testResultsXml = null,
                            suiteResultsXml = null,
                            verificationSummaryFile = File("verification-missing-$id.md")
                        ),
                        haltMessage = failure.message,
                        benchmarkId = sourceEntry.benchmarkId.canonical,
                        familyId = family.id
                    )
                } finally {
                    if (!latticeDeferred.isCompleted) {
                        latticeDeferred.complete(null)
                    }
                }
            }

            val transferredLattice = latticeDeferred.await()
            val targetOutcomes = if (transferredLattice == null || stopBeforeTargets) {
                if (transferredLattice == null) {
                    logger.warn {
                        "Family '${family.id}': source benchmark '${sourceEntry.benchmarkId.canonical}' " +
                            "did not produce a lattice; skipping ${targetEntries.size} target benchmark(s)"
                    }
                }
                emptyList()
            } else {
                targetOrchestrators.map { (targetEntry, orchestrator) ->
                    async {
                        try {
                            permits.withPermit {
                                withContext(Dispatchers.IO) {
                                    orchestrator.runSingleSample(
                                        entry = targetEntry,
                                        sampleSeed = sampleSeed,
                                        batchId = batchId,
                                        resolvedMirror = mirrorsByRepo.getValue(targetEntry.repoUrl),
                                        familyId = family.id,
                                        transferredLattice = transferredLattice
                                    )
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            logger.error(failure) {
                                "Family '${family.id}' target benchmark '${targetEntry.benchmarkId.canonical}' failed"
                            }
                            val id = RunId(UUID.randomUUID().toString())
                            PipelineRunOutcome(
                                runId = id,
                                result = VerificationResult(
                                    verdict = EvalVerdict.VERIFICATION_MISSING,
                                    regressionTestPassed = null,
                                    originalTestsPassed = null,
                                    remainingCheckerErrors = null,
                                    testResultsXml = null,
                                    suiteResultsXml = null,
                                    verificationSummaryFile = File("verification-missing-$id.md")
                                ),
                                haltMessage = failure.message,
                                benchmarkId = targetEntry.benchmarkId.canonical,
                                familyId = family.id,
                                latticeSourceBenchmarkId = transferredLattice.sourceBenchmarkId.canonical
                            )
                        }
                    }
                }.awaitAll()
            }

            val sourceOutcome = sourceJob.await()
            FamilyGeneralizationOutcome(
                family = family,
                batchId = batchId,
                sourceOutcome = sourceOutcome,
                targetOutcomes = targetOutcomes
            )
        }
    }.awaitAll()
}



