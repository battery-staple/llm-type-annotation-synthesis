package pipeline

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import mu.KotlinLogging
import pipeline.cas.CasEngine
import pipeline.config.BenchmarkManifestLoader
import pipeline.config.ModelSection
import pipeline.config.ProjectConfig
import pipeline.db.SQLiteDatabaseManager
import pipeline.config.ExecutionBackendKind
import pipeline.ports.ExecutionBackend
import pipeline.runners.CoroutineOpenCodeRunner
import pipeline.runners.DockerAgentSandbox
import pipeline.runners.DockerBackend
import pipeline.runners.ExecutionBackends
import pipeline.runners.LocalBackend
import pipeline.runners.GradleBuildRunner
import pipeline.runners.JavacRunner
import pipeline.runners.OpenCodeDb
import pipeline.runners.OpenCodeSingleShotLlmClient
import pipeline.stages.ApplicationStage
import pipeline.stages.AutomatedTriageStage
import pipeline.stages.BenchmarkEntry
import pipeline.stages.IngestionStage
import pipeline.stages.ManifestTriageStage
import pipeline.stages.PreflightStage
import pipeline.stages.RepairStage
import pipeline.stages.StageName
import pipeline.stages.SynthesisStage
import pipeline.stages.VerificationStage
import pipeline.util.Env
import pipeline.util.FileOps
import pipeline.util.Git
import pipeline.util.RuntimeCleanup

private val logger = KotlinLogging.logger {}

/** Canonical stage ids accepted by `--stop-after`, in pipeline order. */
internal val STAGE_IDS: List<String> = StageName.entries.map { it.identifier }

/**
 * Resolves a `--stop-after` value into a stage.
 *
 * Throws [IllegalArgumentException] for an unknown value so the CLI can report
 * the accepted stages through its normal usage error instead of a stack trace.
 */
internal fun parseStopAfter(raw: String): StageName =
    StageName.entries.firstOrNull { it.identifier == raw.trim().lowercase() }
        ?: throw IllegalArgumentException(
            "unknown --stop-after stage '${raw.trim()}'; expected one of: ${STAGE_IDS.joinToString(", ")}"
        )

private fun loadConfig(path: String): ProjectConfig {
    val file = File(path)
    Env.loadFor(file)
    return ProjectConfig.load(file)
}

private fun database(config: ProjectConfig): SQLiteDatabaseManager =
    SQLiteDatabaseManager(config.paths.databaseFile())

private fun checkRepoClean(benchmarkRepo: File) {
    if (benchmarkRepo.isDirectory && Git.isRepository(benchmarkRepo)) {
        val dirty = Git.statusPorcelain(benchmarkRepo)
        require(dirty.isBlank()) {
            "Benchmark repository ${benchmarkRepo.path} is dirty; revert or commit changes before running so " +
                "agent contamination is detectable:\n$dirty"
        }
    }
}

/**
 * Preflight never lets Gradle download a toolchain, so a missing JDK is
 * `jdk_unavailable` on the host as it will be in a container.
 */
internal const val NO_TOOLCHAIN_DOWNLOAD = "-Porg.gradle.java.installations.auto-download=false"

/**
 * Preflight never reads or writes Gradle's build cache, so its checks always
 * execute for real: P7 must measure a suite that ran, not one restored from
 * an earlier build on this machine. Other stages enable the build cache
 * (GradleBuildRunner adds `--build-cache` unless this flag is present);
 * test execution and checkerPass are excluded per-task via `cacheIf=false`
 * in the harness init scripts, so only compile-type tasks restore.
 */
internal const val NO_BUILD_CACHE = "--no-build-cache"

/** Every argument preflight adds to its Gradle invocations. */
internal val PREFLIGHT_GRADLE_ARGS = listOf(NO_TOOLCHAIN_DOWNLOAD, NO_BUILD_CACHE)

/** Gradle runners for one build configuration, sharing one build semaphore and one backend. */
internal class Runners(
    config: ProjectConfig,
    section: pipeline.config.BuildSection,
    source: String,
    target: String,
    backend: ExecutionBackend = LocalBackend(),
    builds: Semaphore = Semaphore(config.concurrency.builds)
) {
    val build = GradleBuildRunner(config, section, source, target, builds, backend = backend)
    val preflight = GradleBuildRunner(config, section, source, target, builds, PREFLIGHT_GRADLE_ARGS, backend)
}

/** Parses a `--backend` value. */
internal fun parseBackend(raw: String): ExecutionBackendKind =
    ExecutionBackendKind.entries.firstOrNull { it.identifier == raw.trim().lowercase() }
        ?: throw UsageError("invalid --backend '$raw'; expected one of: ${ExecutionBackendKind.entries.joinToString { it.identifier }}")

/**
 * Applies a `--backend` override, then creates the backend. Docker mode runs
 * its startup checks here, before any run is created, and records the image ID
 * in the returned configuration.
 */
internal fun withBackend(config: ProjectConfig, override: String?): Pair<ProjectConfig, ExecutionBackend> {
    val chosen = override?.let { config.copy(execution = config.execution.copy(backend = parseBackend(it))) } ?: config
    return ExecutionBackends.create(chosen)
}

private fun buildOrchestrator(
    config: ProjectConfig,
    runners: Runners,
    db: SQLiteDatabaseManager,
    cas: CasEngine,
    stopAfter: StageName? = null,
    agentSandbox: DockerAgentSandbox? = null,
    agentRunner: CoroutineOpenCodeRunner? = null,
    javac: JavacRunner = JavacRunner()
): PipelineOrchestrator {
    val buildRunner = runners.build
    val resolvedAgentRunner = agentRunner ?: run {
        val openCodeDb = OpenCodeDb.prepare()
        CoroutineOpenCodeRunner(
            databasePath = openCodeDb?.absolutePath,
            concurrency = Semaphore(config.concurrency.agents),
            sandbox = agentSandbox
        )
    }
    return PipelineOrchestrator(
        ingestion = IngestionStage(buildRunner),
        triage = ManifestTriageStage(buildRunner),
        synthesis = SynthesisStage(resolvedAgentRunner, javac),
        application = ApplicationStage(resolvedAgentRunner, buildRunner),
        repair = RepairStage(resolvedAgentRunner, buildRunner),
        verification = VerificationStage(buildRunner),
        cas = cas,
        database = db,
        config = config,
        automatedTriage = AutomatedTriageStage(OpenCodeSingleShotLlmClient(agentRunner = resolvedAgentRunner), buildRunner),
        stopAfter = stopAfter,
        preflight = PreflightStage(runners.preflight, javac)
    )
}

class InitCommand : CliktCommand(name = "init", help = "Initialize the SQLite database and pre-warm shared Git/Gradle caches") {
    private val configPath by option("--config", help = "Path to project_config.yaml").required()
    private val skipPrewarm by option("--skip-prewarm", help = "Only initialize the database").flag()
    private val backendOption by option("--backend", help = "Override execution.backend (local | docker)")

    override fun run() = runBlocking {
        val loaded = loadConfig(configPath)
        val (config, backend) = if (skipPrewarm) loaded to LocalBackend() else withBackend(loaded, backendOption)
        database(config).use { db ->
            echo("Initialized database ${config.paths.databaseFile().path}")
            if (!skipPrewarm) {
                val manifestFile = File(config.triage.manifestFile)
                if (!manifestFile.isFile) {
                    echo("Benchmark manifest ${manifestFile.path} not found; skipping pre-warm")
                    return@use
                }
                val entries = BenchmarkManifestLoader.load(manifestFile, config)
                val evalRepos = config.paths.evalRepos()
                entries.forEach { entry ->
                    val buildRunner = GradleBuildRunner(
                        config, entry.build, entry.sourceCompatibility, entry.targetCompatibility,
                        Semaphore(config.concurrency.builds), backend = backend
                    )
                    val repoName = File(entry.repoUrl).name.removeSuffix(".git")
                    val mirror = Git.ensureMirror(entry.repoUrl, evalRepos, repoName)
                    val dir = File(".worktrees/init/${entry.benchmarkId.canonical}")
                    try {
                        Git.addWorktree(mirror, dir, entry.parentHash.hash, File(entry.build.wrapperExecutable).name)
                        val build = buildRunner.compile(dir)
                        echo("Pre-warm ${entry.benchmarkId.canonical}: ${if (build.success) "ok" else "compile failed"}")
                    } finally {
                        Git.removeWorktree(mirror, dir)
                    }
                }
            }
        }
    }
}

internal fun validateRunSelection(
    benchmark: String?,
    allBenchmarks: Boolean,
    jobs: Int?,
    mode: pipeline.stages.TriageMode,
    latticeFrom: String? = null
) {
    if (benchmark != null && allBenchmarks) {
        throw UsageError("Specify either --benchmark or --all, not both")
    }
    if (benchmark == null && !allBenchmarks) {
        throw UsageError("Must specify either --benchmark or --all")
    }
    if (allBenchmarks && mode != pipeline.stages.TriageMode.MANIFEST) {
        throw UsageError("--all is only available in manifest mode")
    }
    if (jobs != null && mode != pipeline.stages.TriageMode.CRAWLER && !allBenchmarks) {
        throw UsageError("--jobs is only available in crawler mode or with --all")
    }
    if (latticeFrom != null) {
        if (mode != pipeline.stages.TriageMode.MANIFEST) {
            throw UsageError("--lattice-from is only available in manifest mode")
        }
        if (allBenchmarks) {
            throw UsageError("--lattice-from cannot be combined with --all; use `pipeline generalize` for family runs")
        }
    }
}

internal fun validateGeneralizeSelection(
    family: String?,
    allFamilies: Boolean,
    sourceOverride: String?
) {
    if (family != null && allFamilies) {
        throw UsageError("Specify either --family or --all-families, not both")
    }
    if (family == null && !allFamilies) {
        throw UsageError("Must specify either --family or --all-families")
    }
    if (sourceOverride != null && allFamilies) {
        throw UsageError("--source can only be used with --family, not --all-families")
    }
}

class RunCommand : CliktCommand(name = "run", help = "Run the end-to-end pipeline for curated benchmark(s) or crawl a repository") {
    private val configPath by option("--config", help = "Path to project_config.yaml").required()
    private val benchmark by option("--benchmark", help = "Benchmark id from benchmarks.yaml (or repo id in crawler mode)")
    private val allBenchmarks by option("--all", help = "Run all benchmarks in the manifest in parallel (manifest mode only)").flag()
    private val latticeFrom by option(
        "--lattice-from",
        help = "Synthesize a lattice from this benchmark id (reusing CAS cache if present) and transfer it to --benchmark (manifest mode only)"
    )
    private val seed by option("--seed", help = "Deterministic sample seed / sample index").int().default(0)
    private val model by option("--model", help = "Override the configured model for every stage")
    private val triageMode by option("--triage-mode", help = "Override triage.mode (manifest | crawler)")
    private val depth by option("--depth", help = "Override triage.depth (number of commits to crawl in crawler mode)").int()
    private val limit by option("--limit", help = "Override triage.limit (maximum verified samples sent to downstream stages)").int()
    private val jobs by option("--jobs", help = "Override triage.jobs (concurrent crawler commits or --all manifest benchmarks; must be >= 1)").int()
    private val agentJobs by option("--agent-jobs", help = "Maximum concurrent agent/LLM calls (must be >= 1)").int()
    private val buildJobs by option("--build-jobs", help = "Maximum concurrent Gradle invocations (must be >= 1)").int()
    private val backendOption by option("--backend", help = "Override execution.backend (local | docker)")
    private val preflight by option(
        "--preflight",
        help = "Also run the build-integration preflight between ingestion and triage " +
            "(off by default; same as preflight.enabled: true)"
    ).flag()
    private val stopAfter by option(
        "--stop-after",
        help = "Stop once this stage succeeds and skip every later stage. " +
            "Completed stages stay cached, so a later run resumes from their bundles. " +
            "Values: ${STAGE_IDS.joinToString("|")} (default: run the whole pipeline)"
    )

    override fun run() = runBlocking {
        val stopAfterStage = stopAfter?.let { raw ->
            try {
                parseStopAfter(raw)
            } catch (invalid: IllegalArgumentException) {
                throw UsageError(invalid.message ?: "invalid --stop-after value '$raw'")
            }
        }
        val loaded = loadConfig(configPath)
        val overridden = loaded.let { c ->
            var updated = model?.let { chosen ->
                c.copy(
                    model = ModelSection(
                        default = chosen,
                        triage = chosen,
                        synthesis = chosen,
                        application = chosen,
                        repair = chosen
                    )
                )
            } ?: c
            if (jobs != null && jobs!! < 1) throw UsageError("--jobs must be at least 1")
            if (agentJobs != null && agentJobs!! < 1) throw UsageError("--agent-jobs must be at least 1")
            if (buildJobs != null && buildJobs!! < 1) throw UsageError("--build-jobs must be at least 1")
            val resolvedMode = triageMode?.let { raw ->
                when (raw.lowercase()) {
                    "manifest" -> pipeline.stages.TriageMode.MANIFEST
                    "crawler" -> pipeline.stages.TriageMode.CRAWLER
                    else -> throw UsageError("Invalid --triage-mode '$raw'; expected 'manifest' or 'crawler'")
                }
            } ?: updated.triage.mode
            validateRunSelection(benchmark, allBenchmarks, jobs, resolvedMode, latticeFrom)
            if (triageMode != null || depth != null || limit != null || jobs != null) {
                updated = updated.copy(
                    triage = updated.triage.copy(
                        mode = resolvedMode,
                        depth = depth ?: updated.triage.depth,
                        limit = limit ?: updated.triage.limit,
                        jobs = jobs ?: updated.triage.jobs
                    )
                )
            }
            if (agentJobs != null || buildJobs != null) updated = updated.copy(concurrency = updated.concurrency.copy(
                agents = agentJobs ?: updated.concurrency.agents, builds = buildJobs ?: updated.concurrency.builds
            ))
            if (preflight) updated = updated.copy(preflight = updated.preflight.copy(enabled = true))
            updated
        }
        requirePreflightForStop(stopAfterStage, overridden.preflight.enabled)
        val (config, backend) = withBackend(overridden, backendOption)
        // Docker mode runs every agent session in a container too; its checks
        // (OpenCode version, egress proxy) run here, before any run is created.
        val agentSandbox = (backend as? DockerBackend)?.let { DockerAgentSandbox.create(config, it) }
        val cas = CasEngine(File(config.cache.stagesDir), config.cache.enabled)
        database(config).use { db ->
            // Sequential MVP: a run still marked running is stale.
            db.markStaleRunningRuns()
            // Ctrl+C skips finishRun; record the interruption so the viewer
            // stops showing this process's runs as live. No-op on normal exit.
            Runtime.getRuntime().addShutdownHook(Thread({
                runCatching { db.markOwnRunsInterrupted() }
                    .onFailure { System.err.println("Could not mark interrupted runs: $it") }
            }, "mark-runs-interrupted"))
            if (config.triage.mode == pipeline.stages.TriageMode.CRAWLER) {
                val selectedBenchmark = requireNotNull(benchmark)
                val crawlerFile = File(config.triage.reposFile)
                val targets = pipeline.config.CrawlerManifestLoader.load(crawlerFile, config)
                val target = pipeline.config.CrawlerManifestLoader.resolve(targets, selectedBenchmark)
                    ?: error("Repo '$selectedBenchmark' not found in ${crawlerFile.path}; known ids: ${targets.joinToString { it.benchmarkId.canonical }}")
                checkRepoClean(File(target.repoUrl))
                val runners = Runners(config, target.build, target.sourceCompatibility, target.targetCompatibility, backend)
                val orchestrator = buildOrchestrator(config, runners, db, cas, stopAfterStage, agentSandbox)
                val outcomes = orchestrator.crawlAndRun(target, seed)
                outcomes.forEach { printOutcome(it) }
            } else {
                val manifestFile = File(config.triage.manifestFile)
                val entries = BenchmarkManifestLoader.load(manifestFile, config)
                if (allBenchmarks) {
                    require(entries.isNotEmpty()) { "No benchmarks found in ${manifestFile.path}" }
                    entries.map { File(it.repoUrl) }
                        .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                        .forEach { checkRepoClean(it) }
                    val sharedBuilds = Semaphore(config.concurrency.builds)
                    val openCodeDb = OpenCodeDb.prepare()
                    val sharedAgentRunner = CoroutineOpenCodeRunner(
                        databasePath = openCodeDb?.absolutePath,
                        concurrency = Semaphore(config.concurrency.agents),
                        sandbox = agentSandbox
                    )
                    val sharedJavac = JavacRunner()
                    val outcomes = runManifestBatch(
                        entries = entries,
                        sampleSeed = seed,
                        jobs = config.triage.jobs,
                        evalReposDir = config.paths.evalRepos(),
                        orchestratorFor = { entry ->
                            val runners = Runners(
                                config, entry.build, entry.sourceCompatibility, entry.targetCompatibility,
                                backend, sharedBuilds
                            )
                            buildOrchestrator(
                                config, runners, db, cas, stopAfterStage, agentSandbox,
                                agentRunner = sharedAgentRunner, javac = sharedJavac
                            )
                        }
                    )
                    outcomes.forEach { printOutcome(it) }
                } else {
                    val selectedBenchmark = requireNotNull(benchmark)
                    val entry = BenchmarkManifestLoader.resolve(entries, selectedBenchmark)
                        ?: error("Benchmark '$selectedBenchmark' not found in ${manifestFile.path}; known ids: ${entries.joinToString { it.benchmarkId.canonical }}")
                    val sourceId = latticeFrom
                    if (sourceId != null) {
                        val sourceEntry = BenchmarkManifestLoader.resolve(entries, sourceId)
                            ?: error("Source benchmark '$sourceId' not found in ${manifestFile.path}; known ids: ${entries.joinToString { it.benchmarkId.canonical }}")
                        listOf(File(sourceEntry.repoUrl), File(entry.repoUrl))
                            .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                            .forEach { checkRepoClean(it) }
                        val sharedBuilds = Semaphore(config.concurrency.builds)
                        val openCodeDb = OpenCodeDb.prepare()
                        val sharedAgentRunner = CoroutineOpenCodeRunner(
                            databasePath = openCodeDb?.absolutePath,
                            concurrency = Semaphore(config.concurrency.agents),
                            sandbox = agentSandbox
                        )
                        val sharedJavac = JavacRunner()
                        var capturedLattice: pipeline.stages.TransferredLattice? = null
                        val sourceRunners = Runners(
                            config, sourceEntry.build, sourceEntry.sourceCompatibility, sourceEntry.targetCompatibility,
                            backend, sharedBuilds
                        )
                        val sourceOrchestrator = buildOrchestrator(
                            config, sourceRunners, db, cas, StageName.SYNTHESIS, agentSandbox,
                            agentRunner = sharedAgentRunner, javac = sharedJavac
                        )
                        val sourceOutcome = sourceOrchestrator.runSingleSample(
                            entry = sourceEntry,
                            sampleSeed = seed,
                            onLatticeSynthesized = { transferred -> capturedLattice = transferred }
                        )
                        printOutcome(sourceOutcome)
                        val transferred = capturedLattice
                        if (transferred == null) {
                            echo("Source benchmark '${sourceEntry.benchmarkId.canonical}' did not synthesize a lattice; skipping target '${entry.benchmarkId.canonical}'.")
                        } else {
                            val targetRunners = Runners(
                                config, entry.build, entry.sourceCompatibility, entry.targetCompatibility,
                                backend, sharedBuilds
                            )
                            val targetOrchestrator = buildOrchestrator(
                                config, targetRunners, db, cas, stopAfterStage, agentSandbox,
                                agentRunner = sharedAgentRunner, javac = sharedJavac
                            )
                            val targetOutcome = targetOrchestrator.runSingleSample(
                                entry = entry,
                                sampleSeed = seed,
                                transferredLattice = transferred
                            )
                            printOutcome(targetOutcome)
                        }
                    } else {
                        checkRepoClean(File(entry.repoUrl))
                        val runners = Runners(config, entry.build, entry.sourceCompatibility, entry.targetCompatibility, backend)
                        val orchestrator = buildOrchestrator(config, runners, db, cas, stopAfterStage, agentSandbox)
                        val outcome = orchestrator.runSingleSample(entry, seed)
                        printOutcome(outcome)
                    }
                }
            }
        }
    }
}

class GeneralizeCommand : CliktCommand(
    name = "generalize",
    help = "Test lattice generalizability across a benchmark family (synthesize on one source bug, evaluate all family members)"
) {
    private val configPath by option("--config", help = "Path to project_config.yaml").required()
    private val family by option("--family", help = "Family id from the `families:` section of benchmarks.yaml")
    private val allFamilies by option("--all-families", help = "Run every family declared in benchmarks.yaml").flag()
    private val sourceOverride by option(
        "--source",
        help = "Override the family's source_benchmark for this run (must be a member of --family)"
    )
    private val seed by option("--seed", help = "Deterministic sample seed / sample index").int().default(0)
    private val model by option("--model", help = "Override the configured model for every stage")
    private val jobs by option("--jobs", help = "Maximum concurrent family members (must be >= 1)").int()
    private val agentJobs by option("--agent-jobs", help = "Maximum concurrent agent/LLM calls (must be >= 1)").int()
    private val buildJobs by option("--build-jobs", help = "Maximum concurrent Gradle invocations (must be >= 1)").int()
    private val backendOption by option("--backend", help = "Override execution.backend (local | docker)")
    private val preflight by option(
        "--preflight",
        help = "Also run the build-integration preflight between ingestion and triage"
    ).flag()
    private val stopAfter by option(
        "--stop-after",
        help = "Stop once this stage succeeds and skip every later stage. Values: ${STAGE_IDS.joinToString("|")}"
    )

    override fun run() = runBlocking {
        validateGeneralizeSelection(family, allFamilies, sourceOverride)
        val stopAfterStage = stopAfter?.let { raw ->
            try {
                parseStopAfter(raw)
            } catch (invalid: IllegalArgumentException) {
                throw UsageError(invalid.message ?: "invalid --stop-after value '$raw'")
            }
        }
        val loaded = loadConfig(configPath)
        val overridden = loaded.let { c ->
            var updated = model?.let { chosen ->
                c.copy(
                    model = ModelSection(
                        default = chosen,
                        triage = chosen,
                        synthesis = chosen,
                        application = chosen,
                        repair = chosen
                    )
                )
            } ?: c
            if (jobs != null && jobs!! < 1) throw UsageError("--jobs must be at least 1")
            if (agentJobs != null && agentJobs!! < 1) throw UsageError("--agent-jobs must be at least 1")
            if (buildJobs != null && buildJobs!! < 1) throw UsageError("--build-jobs must be at least 1")
            if (jobs != null) {
                updated = updated.copy(triage = updated.triage.copy(jobs = jobs!!))
            }
            if (agentJobs != null || buildJobs != null) {
                updated = updated.copy(
                    concurrency = updated.concurrency.copy(
                        agents = agentJobs ?: updated.concurrency.agents,
                        builds = buildJobs ?: updated.concurrency.builds
                    )
                )
            }
            if (preflight) updated = updated.copy(preflight = updated.preflight.copy(enabled = true))
            updated
        }
        requirePreflightForStop(stopAfterStage, overridden.preflight.enabled)

        val manifestFile = File(overridden.triage.manifestFile)
        val entries = BenchmarkManifestLoader.load(manifestFile, overridden)
        val allDeclaredFamilies = BenchmarkManifestLoader.loadFamilies(manifestFile, entries)
        val selectedFamilies = if (allFamilies) {
            require(allDeclaredFamilies.isNotEmpty()) { "No families declared in ${manifestFile.path}" }
            allDeclaredFamilies
        } else {
            val famId = requireNotNull(family)
            val resolved = BenchmarkManifestLoader.resolveFamily(allDeclaredFamilies, famId)
                ?: throw UsageError(
                    "Family '$famId' not found in ${manifestFile.path}; known families: " +
                        allDeclaredFamilies.joinToString { it.id }
                )
            val effective = sourceOverride?.let { rawSource ->
                val overrideEntry = BenchmarkManifestLoader.resolve(resolved.benchmarks, rawSource)
                    ?: throw UsageError(
                        "--source '$rawSource' is not a member of family '${resolved.id}'; members: " +
                            resolved.benchmarks.joinToString { it.benchmarkId.canonical }
                    )
                resolved.copy(sourceBenchmark = overrideEntry)
            } ?: resolved
            listOf(effective)
        }

        selectedFamilies.flatMap { it.benchmarks }
            .map { File(it.repoUrl) }
            .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
            .forEach { checkRepoClean(it) }

        val (config, backend) = withBackend(overridden, backendOption)
        val agentSandbox = (backend as? DockerBackend)?.let { DockerAgentSandbox.create(config, it) }
        val cas = CasEngine(File(config.cache.stagesDir), config.cache.enabled)
        database(config).use { db ->
            db.markStaleRunningRuns()
            Runtime.getRuntime().addShutdownHook(Thread({
                runCatching { db.markOwnRunsInterrupted() }
                    .onFailure { System.err.println("Could not mark interrupted runs: $it") }
            }, "mark-runs-interrupted"))

            val sharedBuilds = Semaphore(config.concurrency.builds)
            val openCodeDb = OpenCodeDb.prepare()
            val sharedAgentRunner = CoroutineOpenCodeRunner(
                databasePath = openCodeDb?.absolutePath,
                concurrency = Semaphore(config.concurrency.agents),
                sandbox = agentSandbox
            )
            val sharedJavac = JavacRunner()

            val familyOutcomes = selectedFamilies.map { fam ->
                runFamilyGeneralization(
                    family = fam,
                    sampleSeed = seed,
                    jobs = config.triage.jobs,
                    evalReposDir = config.paths.evalRepos(),
                    stopAfter = stopAfterStage,
                    orchestratorFor = { entry ->
                        val runners = Runners(
                            config, entry.build, entry.sourceCompatibility, entry.targetCompatibility,
                            backend, sharedBuilds
                        )
                        buildOrchestrator(
                            config, runners, db, cas, stopAfterStage, agentSandbox,
                            agentRunner = sharedAgentRunner, javac = sharedJavac
                        )
                    }
                )
            }
            familyOutcomes.forEach { famOutcome ->
                printOutcome(famOutcome.sourceOutcome)
                famOutcome.targetOutcomes.forEach { printOutcome(it) }
                printFamilySummary(famOutcome)
            }
        }
    }
}

class VerifyBenchmarkCommand : CliktCommand(name = "verify-benchmark", help = "Verify a benchmark manifest entry end-to-end") {
    private val configPath by option("--config", help = "Path to project_config.yaml").required()
    private val benchmark by option("--benchmark", help = "Benchmark id from benchmarks.yaml").required()
    private val seed by option("--seed", help = "Deterministic sample seed / sample index").int().default(0)

    override fun run() {
        // Same execution path; the command exists for CLI parity with the plan.
        RunCommand().main(listOf("--config", configPath, "--benchmark", benchmark, "--seed", seed.toString()))
    }
}

/** `--stop-after preflight` names a stage that only runs when preflight is enabled. */
internal fun requirePreflightForStop(stopAfter: StageName?, preflightEnabled: Boolean) {
    if (stopAfter == StageName.PREFLIGHT && !preflightEnabled) {
        throw UsageError("--stop-after preflight requires --preflight (or preflight.enabled: true)")
    }
}

internal fun lifecycleStatus(outcome: PipelineRunOutcome): String = when {
    outcome.limitSkipped -> "triage_only"
    outcome.unsupportedReason != null -> PipelineOrchestrator.UNSUPPORTED_STATUS
    outcome.stoppedAfter != null -> "stopped"
    outcome.discarded -> "discarded"
    outcome.haltMessage != null -> "failed"
    else -> "success"
}

private fun printOutcome(outcome: PipelineRunOutcome) {
    val r = outcome.result
    // Lifecycle status (orchestration completed) is distinct from the
    // evaluation verdict (what the repaired code actually achieved).
    val lifecycle = lifecycleStatus(outcome)
    println("")
    println("run_id:                    ${outcome.runId}")
    if (outcome.benchmarkId != null) println("benchmark_id:              ${outcome.benchmarkId}")
    if (outcome.familyId != null) println("family_id:                 ${outcome.familyId}")
    if (outcome.latticeSourceBenchmarkId != null) {
        println("lattice_source_benchmark:  ${outcome.latticeSourceBenchmarkId}")
    }
    println("lifecycle_status:          $lifecycle")
    if (outcome.stoppedAfter != null) {
        println("stopped_after:             ${outcome.stoppedAfter.identifier}")
    }
    if (outcome.unsupportedReason != null) {
        println("unsupported_reason:        ${outcome.unsupportedReason}")
    }
    if (!outcome.limitSkipped) println("evaluation_verdict:        ${r.verdict.name.lowercase()}")
    println("regression_test_passed:    ${r.regressionTestPassed ?: "unknown"}")
    println("original_tests_passed:     ${r.originalTestsPassed ?: "unknown"}")
    println("remaining_checker_errors:  ${r.remainingCheckerErrors ?: "unknown"}")
    println("test_results_xml:          ${r.testResultsXml?.path ?: "-"}")
    println("suite_results_xml:         ${r.suiteResultsXml?.path ?: "-"}")
    println("summary:                   ${r.verificationSummaryFile.path}")
    if (outcome.haltMessage != null) println("note:                      ${outcome.haltMessage}")
}

private fun printFamilySummary(outcome: FamilyGeneralizationOutcome) {
    val fam = outcome.family
    val srcId = fam.sourceBenchmark.benchmarkId.canonical
    val srcLifecycle = lifecycleStatus(outcome.sourceOutcome)
    val srcVerdict = outcome.sourceOutcome.result.verdict.name.lowercase()
    println("")
    println("=== Family: ${fam.id} (source: $srcId, batch: ${outcome.batchId}) ===")
    println("  [source] %-42s lifecycle=%-10s verdict=%s".format(srcId, srcLifecycle, srcVerdict))
    outcome.targetOutcomes.forEach { target ->
        val tid = target.benchmarkId ?: target.runId.value
        val tLifecycle = lifecycleStatus(target)
        val tVerdict = target.result.verdict.name.lowercase()
        println("  [target] %-42s lifecycle=%-10s verdict=%s".format(tid, tLifecycle, tVerdict))
    }
    val totalTargets = fam.targetBenchmarks.size
    val fullSuccessTargets = outcome.targetOutcomes.count {
        lifecycleStatus(it) == "success" && it.result.verdict == pipeline.stages.EvalVerdict.FULL_SUCCESS
    }
    val regressionPassTargets = outcome.targetOutcomes.count {
        lifecycleStatus(it) == "success" && it.result.regressionTestPassed == true
    }
    println("  transfer full_success: $fullSuccessTargets/$totalTargets (regression_passed: $regressionPassTargets/$totalTargets)")
}

/**
 * Repairs verdicts already recorded for cache-hit verification runs. The fix
 * for new runs lives in PipelineOrchestrator; this command backfills databases
 * written before that fix without re-running the pipeline.
 */
class BackfillCachedVerificationCommand : CliktCommand(
    name = "backfill-cached-verification",
    help = "Copy verification evidence onto runs whose verification stage was a CAS cache hit"
) {
    private val configPath by option("--config", help = "Path to project_config.yaml").required()

    override fun run() = runBlocking {
        val config = loadConfig(configPath)
        database(config).use { db ->
            val pending = db.pendingCachedVerificationCopies()
            var copied = 0
            pending.forEach { (runId, stepId, casKey) ->
                if (db.copyCachedVerificationEvidence(runId, stepId, casKey)) {
                    copied++
                } else {
                    echo("WARN $runId: no origin evidence for cas_key=$casKey")
                }
            }
            echo("Backfilled $copied of ${pending.size} cached verification run(s)")
        }
    }
}

class PipelineCli : CliktCommand(name = "pipeline") {
    override fun run() {
        println("Use one of: init, run, generalize, verify-benchmark, preflight, backfill-cached-verification")
    }
}

fun main(args: Array<String>) {
    RuntimeCleanup.startup()
    PipelineCli()
        .subcommands(
            InitCommand(), RunCommand(), GeneralizeCommand(), VerifyBenchmarkCommand(), PreflightCommand(),
            BackfillCachedVerificationCommand()
        )
        .main(args)
}
