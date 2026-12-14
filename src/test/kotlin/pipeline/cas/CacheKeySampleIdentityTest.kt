package pipeline.cas

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.ports.AgentRunner
import pipeline.ports.AgentRunResult
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.ports.CheckerResult
import pipeline.ports.DatabasePort
import pipeline.ports.JavacCompiler
import pipeline.ports.JavacResult
import pipeline.ports.TestRunResult
import pipeline.stages.ApplicationInput
import pipeline.stages.ApplicationStage
import pipeline.stages.ApplicationTarget
import pipeline.stages.AutomatedTriageStage
import pipeline.stages.BenchmarkId
import pipeline.stages.BlindRepairTarget
import pipeline.stages.BugContext
import pipeline.stages.CastPolicy
import pipeline.stages.CheckerCategory
import pipeline.stages.CheckerConfig
import pipeline.stages.CommitHash
import pipeline.stages.EvalVerdict
import pipeline.stages.Fqcn
import pipeline.stages.FreedomLevel
import pipeline.stages.GuardrailsMode
import pipeline.stages.IngestionInput
import pipeline.stages.IngestionStage
import pipeline.stages.IngestionWorktree
import pipeline.stages.ManifestTriageInput
import pipeline.stages.ManifestTriageStage
import pipeline.stages.RepairInput
import pipeline.stages.RepairResult
import pipeline.stages.RepairStage
import pipeline.stages.RunContext
import pipeline.stages.RunId
import pipeline.stages.StageName
import pipeline.stages.SynthesisInput
import pipeline.stages.SynthesisStage
import pipeline.stages.SynthesizedLattice
import pipeline.stages.TestCoordinate
import pipeline.stages.VerificationInput
import pipeline.stages.VerificationScope
import pipeline.stages.VerificationStage
import pipeline.stages.VerifiedSample

/**
 * Cache keys must not be partitioned by sample identity for deterministic
 * stages, and must be for LLM-backed ones.
 */
class CacheKeySampleIdentityTest {

    private val commit = CommitHash("a".repeat(40))
    private val parent = CommitHash("b".repeat(40))
    private val benchmarkId = BenchmarkId("demo", "aaaaaaa")
    private val missingFile = File("/nonexistent/cache-key-test")

    private fun context(
        sampleIndex: Int,
        temperature: Double = 0.7,
        build: BuildSection = BuildSection(),
        config: ProjectConfig = ProjectConfig()
    ) = RunContext(
        config = config,
        build = build,
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("run-$sampleIndex"),
        sampleIndex = sampleIndex,
        sampleTemperature = temperature,
        repoDir = File("/nonexistent/repo"),
        casDir = File("/nonexistent/cas"),
        worktreeDir = File("/nonexistent/worktree"),
        agentWorkspaceDir = File("/nonexistent/agent"),
        database = noopDatabase
    )

    private val noopRunner = object : BuildRunner {
        override suspend fun compile(worktreeDir: File, checker: pipeline.stages.CheckerConfig?, extraClasspath: List<File>): BuildResult =
            error("build port must not be used for cache-key computation")

        override suspend fun runTests(
            worktreeDir: File,
            testFilter: TestCoordinate?,
            checker: pipeline.stages.CheckerConfig?,
            extraClasspath: List<File>
        ): TestRunResult = error("build port must not be used for cache-key computation")

        override suspend fun runChecker(
            worktreeDir: File,
            checkerHome: File,
            customQualsJar: File,
            processor: String,
            quals: List<Fqcn>,
            checkerCategory: CheckerCategory,
            guardrailsMode: GuardrailsMode
        ): CheckerResult = error("build port must not be used for cache-key computation")
    }

    private val noopAgent = object : AgentRunner {
        override suspend fun runAgent(
            prompt: String,
            cwd: File,
            agentRole: String,
            model: String,
            maxSteps: Int,
            timeoutSeconds: Long,
            seed: Long,
            temperature: Double,
            environment: Map<String, String>,
            onEvent: (suspend (pipeline.stages.AgentTranscriptEvent) -> Unit)?
        ): AgentRunResult = error("agent port must not be used for cache-key computation")
    }

    private val noopJavac = object : JavacCompiler {
        override fun compileAndPackageJar(sourceFiles: List<File>, outputJar: File, classpath: List<File>): JavacResult =
            error("javac port must not be used for cache-key computation")
    }

    private fun lattice(jar: File = missingFile) = SynthesizedLattice(
        customQualsJar = jar,
        placementGuideFile = missingFile,
        customQualsSrcDir = missingFile,
        qualifierClassNames = listOf(Fqcn("demo.qual.Demo")),
        qualifiersCount = 1,
        processor = "demo.qual.DemoChecker",
        checkerCategory = CheckerCategory.BUILTIN_CHECKER
    )

    private fun verificationInput(
        lattice: SynthesizedLattice = lattice(),
        scope: VerificationScope = VerificationScope.REGRESSION_ONLY
    ) = VerificationInput(
        sample = VerifiedSample(
            benchmarkId, commit, parent,
            TestCoordinate(Fqcn("demo.RegressionTest"), "testBug"),
            missingFile
        ),
        repair = RepairResult(missingFile, missingFile, missingFile, missingFile, remainingTypeErrors = 0),
        lattice = lattice,
        annotationsPatch = missingFile,
        worktreeDir = File("/nonexistent/verification"),
        verificationScope = scope
    )

    private val noopLlmClient = object : pipeline.ports.SingleShotLlmClient {
        override suspend fun classifyCommit(
            prompt: String,
            model: String,
            temperature: Double
        ): pipeline.ports.SingleShotLlmResponse<pipeline.ports.TriageClassification> =
            error("llm client must not be used for cache-key computation")
    }

    @Test
    fun `deterministic stages declare themselves deterministic`() {
        assertTrue(IngestionStage(noopRunner).isDeterministic)
        assertTrue(ManifestTriageStage(noopRunner).isDeterministic)
        assertTrue(VerificationStage(noopRunner).isDeterministic)
        assertFalse(SynthesisStage(noopAgent, noopJavac).isDeterministic)
        assertFalse(ApplicationStage(noopAgent, noopRunner).isDeterministic)
        assertFalse(RepairStage(noopAgent, noopRunner).isDeterministic)
        assertFalse(AutomatedTriageStage(noopLlmClient, noopRunner).isDeterministic)
    }

    @Test
    fun `ingestion key ignores sample identity`() {
        val stage = IngestionStage(noopRunner)
        val input = IngestionInput(benchmarkId, "/nonexistent/repo", commit, parent)

        assertEquals(
            stage.computeCacheKey(context(sampleIndex = 0), input),
            stage.computeCacheKey(context(sampleIndex = 3, temperature = 0.1), input)
        )
    }

    @Test
    fun `ingestion key ignores worktree path and the settings stub`() {
        val stage = IngestionStage(noopRunner)
        val input = IngestionInput(benchmarkId, "/nonexistent/repo", commit, parent)
        val first = Files.createTempDirectory("cache-key-worktree-a").toFile()
        val second = Files.createTempDirectory("cache-key-worktree-b").toFile()
        try {
            val ctxA = context(sampleIndex = 0).copy(worktreeDir = first)
            val ctxB = context(sampleIndex = 0).copy(worktreeDir = second)
            assertEquals(stage.computeCacheKey(ctxA, input), stage.computeCacheKey(ctxB, input))

            File(first, "settings.gradle").writeText("rootProject.name = 'stub'\n")
            assertEquals(stage.computeCacheKey(ctxA, input), stage.computeCacheKey(ctxA, input))
            assertEquals(stage.computeCacheKey(ctxA, input), stage.computeCacheKey(ctxB, input))
        } finally {
            first.deleteRecursively()
            second.deleteRecursively()
        }
    }

    @Test
    fun `manifest triage key ignores sample identity`() {
        val stage = ManifestTriageStage(noopRunner)
        val input = ManifestTriageInput(
            benchmarkId = benchmarkId,
            worktree = IngestionWorktree(commit, parent, File("/nonexistent/worktree")),
            regressionTest = TestCoordinate(Fqcn("demo.RegressionTest"), "testBug")
        )

        assertEquals(
            stage.computeCacheKey(context(sampleIndex = 0), input),
            stage.computeCacheKey(context(sampleIndex = 7, temperature = 1.0), input)
        )
    }

    @Test
    fun `verification key ignores sample identity`() {
        val stage = VerificationStage(noopRunner)
        val input = verificationInput()

        assertEquals(
            stage.computeCacheKey(context(sampleIndex = 0), input),
            stage.computeCacheKey(context(sampleIndex = 5, temperature = 0.2), input)
        )
    }

    @Test
    fun `verification key covers custom qualifier jar bytes`() {
        val stage = VerificationStage(noopRunner)
        val jarA = File.createTempFile("quals-a", ".jar").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        val jarB = File.createTempFile("quals-b", ".jar").apply {
            writeBytes(byteArrayOf(1, 2, 4))
            deleteOnExit()
        }

        assertNotEquals(
            stage.computeCacheKey(context(sampleIndex = 0), verificationInput(lattice(jarA))),
            stage.computeCacheKey(context(sampleIndex = 0), verificationInput(lattice(jarB)))
        )
    }

    @Test
    fun `verification key covers support patch bytes`() {
        val stage = VerificationStage(noopRunner)
        fun withSupport(text: String): VerificationInput {
            val file = File.createTempFile("support-key", ".diff").apply { writeText(text) }
            val input = verificationInput()
            return input.copy(sample = input.sample.copy(testSupportPatchFile = file))
        }
        assertNotEquals(
            stage.computeCacheKey(context(0), withSupport("+one\n")),
            stage.computeCacheKey(context(0), withSupport("+two\n"))
        )
    }

    @Test
    fun `manifest triage key covers derived support patch bytes`() {
        val stage = ManifestTriageStage(noopRunner)
        fun repoWithBuildVersion(version: String): Pair<File, Pair<String, String>> {
            val dir = Files.createTempDirectory("support-triage-key").toFile()
            pipeline.validators.GitRepos.init(
                dir,
                mapOf("build.gradle" to "version = 1\n", "src/test/java/DemoTest.java" to "class DemoTest {}\n"),
            )
            val parent = pipeline.util.Git.revParse(dir, "HEAD")
            File(dir, "build.gradle").writeText("version = $version\n")
            pipeline.validators.GitRepos.runGit(dir, "add", "-A")
            pipeline.validators.GitRepos.runGit(dir, "commit", "--no-gpg-sign", "-q", "-m", "fix")
            return dir to (parent to pipeline.util.Git.revParse(dir, "HEAD"))
        }
        fun keyFor(dir: File, hashes: Pair<String, String>) = stage.computeCacheKey(
            context(0),
            ManifestTriageInput(
                benchmarkId = benchmarkId,
                worktree = IngestionWorktree(CommitHash(hashes.second), CommitHash(hashes.first), dir),
                regressionTest = TestCoordinate(Fqcn("demo.RegressionTest"), "testBug"),
            )
        )
        val first = repoWithBuildVersion("2")
        val second = repoWithBuildVersion("3")
        try {
            assertNotEquals(keyFor(first.first, first.second), keyFor(second.first, second.second))
        } finally {
            first.first.deleteRecursively()
            second.first.deleteRecursively()
        }
    }

    @Test
    fun `deterministic keys cover every build setting the runner reads`() {
        val ingestion = IngestionStage(noopRunner)
        val triage = ManifestTriageStage(noopRunner)
        val verification = VerificationStage(noopRunner)
        val ingestionInput = IngestionInput(benchmarkId, "/nonexistent/repo", commit, parent)
        val triageInput = ManifestTriageInput(
            benchmarkId = benchmarkId,
            worktree = IngestionWorktree(commit, parent, File("/nonexistent/worktree")),
            regressionTest = TestCoordinate(Fqcn("demo.RegressionTest"), "testBug")
        )
        val verificationStageInput = verificationInput()

        fun keys(build: BuildSection) = listOf(
            ingestion.computeCacheKey(context(sampleIndex = 0, build = build), ingestionInput),
            triage.computeCacheKey(context(sampleIndex = 0, build = build), triageInput),
            verification.computeCacheKey(context(sampleIndex = 0, build = build), verificationStageInput)
        )

        val baseline = keys(BuildSection())
        val variants = listOf(
            BuildSection(tool = "maven"),
            BuildSection(wrapperExecutable = "./gradlew-custom"),
            BuildSection(subproject = "module"),
            BuildSection(compileTask = "buildJava"),
            BuildSection(testTask = "check"),
            BuildSection(checkerTask = "customCheckerPass")
        )
        variants.forEach { variant ->
            assertNotEquals(keys(variant), baseline, "build change must fork the key: $variant")
        }
    }

    @Test
    fun `runner timeouts fork stage cache keys`() {
        val input = IngestionInput(benchmarkId, "/nonexistent/repo", commit, parent)
        val stage = IngestionStage(noopRunner)
        val defaultKey = stage.computeCacheKey(context(0), input)
        val changedTimeout = ProjectConfig().copy(agent = ProjectConfig().agent.copy(timeoutMs = 900_000))
        assertNotEquals(defaultKey, stage.computeCacheKey(context(0, config = changedTimeout), input))

        val synthesis = SynthesisStage(noopAgent, noopJavac)
        val bugInput = SynthesisInput(BugContext(benchmarkId, commit, parent, "", "demo bug"))
        val internetEnabled = ProjectConfig().copy(repair = ProjectConfig().repair.copy(internetAccess = true))
        assertNotEquals(
            synthesis.computeCacheKey(context(0), bugInput),
            synthesis.computeCacheKey(context(0, config = internetEnabled), bugInput)
        )
    }

    @Test
    fun `agent stages keep sample identity in the key`() {
        val synthesis = SynthesisStage(noopAgent, noopJavac)
        val bug = BugContext(benchmarkId, commit, parent, "", "demo bug")

        assertNotEquals(
            synthesis.computeCacheKey(context(sampleIndex = 0), SynthesisInput(bug)),
            synthesis.computeCacheKey(context(sampleIndex = 1), SynthesisInput(bug))
        )

        val repair = RepairStage(noopAgent, noopRunner)
        val repairInput = RepairInput(
            target = BlindRepairTarget(parent, File("/nonexistent/repair")),
            checker = CheckerConfig(missingFile, "demo.qual.DemoChecker", CheckerCategory.BUILTIN_CHECKER, listOf(Fqcn("demo.qual.Demo"))),
            initialCheckerErrorsLog = missingFile,
            annotationsPatch = missingFile
        )
        assertNotEquals(
            repair.computeCacheKey(context(sampleIndex = 0), repairInput),
            repair.computeCacheKey(context(sampleIndex = 1), repairInput)
        )

        val application = ApplicationStage(noopAgent, noopRunner)
        val appInput = ApplicationInput(ApplicationTarget(parent, File("/nonexistent/application")), lattice())
        assertNotEquals(
            application.computeCacheKey(context(sampleIndex = 0), appInput),
            application.computeCacheKey(context(sampleIndex = 1), appInput)
        )
    }

    @Test
    fun `freedom policy forks application and repair cache keys`() {
        val base = ProjectConfig()
        val lifted = base.copy(
            synthesis = base.synthesis.copy(
                featureLevels = mapOf("requires_qualifier" to "level0"),
            ),
        )
        val dependentOn = base.copy(synthesis = base.synthesis.copy(freedomLevel = FreedomLevel.LEVEL_2))

        val application = ApplicationStage(noopAgent, noopRunner)
        val appInput = ApplicationInput(ApplicationTarget(parent, File("/nonexistent/application")), lattice())
        val appBase = application.computeCacheKey(context(0, config = base), appInput)
        assertNotEquals(appBase, application.computeCacheKey(context(0, config = lifted), appInput))
        assertNotEquals(appBase, application.computeCacheKey(context(0, config = dependentOn), appInput))

        val repair = RepairStage(noopAgent, noopRunner)
        val repairInput = RepairInput(
            target = BlindRepairTarget(parent, File("/nonexistent/repair")),
            checker = CheckerConfig(
                missingFile, "demo.qual.DemoChecker", CheckerCategory.BUILTIN_CHECKER,
                listOf(Fqcn("demo.qual.Demo")),
            ),
            initialCheckerErrorsLog = missingFile,
            annotationsPatch = missingFile,
        )
        val repairBase = repair.computeCacheKey(context(0, config = base), repairInput)
        assertNotEquals(repairBase, repair.computeCacheKey(context(0, config = lifted), repairInput))
        assertNotEquals(repairBase, repair.computeCacheKey(context(0, config = dependentOn), repairInput))
    }

    @Test
    fun `cast policy forks repair cache key`() {
        val base = ProjectConfig()
        val allowed = base.copy(repair = base.repair.copy(castPolicy = CastPolicy.ALLOWED))
        val repair = RepairStage(noopAgent, noopRunner)
        val repairInput = RepairInput(
            target = BlindRepairTarget(parent, File("/nonexistent/repair")),
            checker = CheckerConfig(
                missingFile, "demo.qual.DemoChecker", CheckerCategory.BUILTIN_CHECKER,
                listOf(Fqcn("demo.qual.Demo")),
            ),
            initialCheckerErrorsLog = missingFile,
            annotationsPatch = missingFile,
        )
        assertNotEquals(
            repair.computeCacheKey(context(0, config = base), repairInput),
            repair.computeCacheKey(context(0, config = allowed), repairInput),
        )
    }

    @Test
    fun `diagnostic redaction forks repair cache key`() {
        val base = ProjectConfig()
        val unredacted = base.copy(repair = base.repair.copy(redactDiagnostics = false))
        val repair = RepairStage(noopAgent, noopRunner)
        val repairInput = RepairInput(
            target = BlindRepairTarget(parent, File("/nonexistent/repair")),
            checker = CheckerConfig(
                missingFile, "demo.qual.DemoChecker", CheckerCategory.BUILTIN_CHECKER,
                listOf(Fqcn("demo.qual.Demo")),
            ),
            initialCheckerErrorsLog = missingFile,
            annotationsPatch = missingFile,
        )
        assertNotEquals(
            repair.computeCacheKey(context(0, config = base), repairInput),
            repair.computeCacheKey(context(0, config = unredacted), repairInput),
        )
    }

    @Test
    fun `restrictImports forks application cache key`() {
        val base = ProjectConfig()
        val restricted = base.copy(application = base.application.copy(restrictImports = true))
        val application = ApplicationStage(noopAgent, noopRunner)
        val appInput = ApplicationInput(ApplicationTarget(parent, File("/nonexistent/application")), lattice())
        assertNotEquals(
            application.computeCacheKey(context(0, config = base), appInput),
            application.computeCacheKey(context(0, config = restricted), appInput),
        )
    }

    @Test
    fun `key primitive honours includeSampleIdentity`() {
        val fields = mapOf("example" to 1)
        val withSeed0 = CacheKeys.compute(context(sampleIndex = 0), StageName.SYNTHESIS, fields, emptyList(), emptyMap(), null)
        val withSeed1 = CacheKeys.compute(context(sampleIndex = 1), StageName.SYNTHESIS, fields, emptyList(), emptyMap(), null)
        assertNotEquals(withSeed0, withSeed1)

        val withoutSeed0 = CacheKeys.compute(
            context(sampleIndex = 0), StageName.SYNTHESIS, fields, emptyList(), emptyMap(), null,
            includeSampleIdentity = false
        )
        val withoutSeed1 = CacheKeys.compute(
            context(sampleIndex = 1), StageName.SYNTHESIS, fields, emptyList(), emptyMap(), null,
            includeSampleIdentity = false
        )
        assertEquals(withoutSeed0, withoutSeed1)
    }

    private val noopDatabase = object : DatabasePort {
        override suspend fun recordRunStart(run: pipeline.db.EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: pipeline.db.StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: pipeline.db.TelemetryProjection) = Unit
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun updateCommit(update: pipeline.db.CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: pipeline.db.RetryEvent) = Unit
        override suspend fun recordSubprocess(metric: pipeline.db.SubprocessMetricRecord) = Unit
        override suspend fun recordDiscardedAttempt(record: pipeline.db.DiscardedAttemptRecord) = Unit
        override suspend fun readDiscardedAttempts(
            runId: pipeline.stages.RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?
        ): List<pipeline.db.DiscardedAttemptRecord> = emptyList()
    }
}
