package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import pipeline.config.BenchmarkManifestLoader
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.db.CommitTriageUpdate
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.DatabasePort
import pipeline.util.FileOps

/**
 * Repair agents must be able to reproduce both halves of harness compilation:
 * the cheap generated-source check during checking, and the exact aggregate
 * test-compile gate before finishing. Previously b4d9351e only discovered a
 * broken generated source after its session ended, discarding the whole turn.
 */
class AgentCompileHelperTest {

    @Test
    fun `repair workspace provides the aggregate compile-gate helper and excludes it from mirroring`() {
        val root = Files.createTempDirectory("repair-compile-helper").toFile()
        try {
            val worktree = root.resolve("worktree").also { dir ->
                dir.resolve("src/main/java").mkdirs()
                dir.resolve("src/main/java/Foo.java").writeText("class Foo {}\n")
            }
            val workspace = root.resolve("workspace")
            val build = BuildSection(
                subproject = "core",
                testCompileTask = "testClasses",
                preCheckerCompileTasks = listOf("compileGeneratedJava"),
            )
            val ctx = context(root, workspace, build)
            prepareRepairWorkspace(worktree, workspace, checker(root), ctx)

            val helper = workspace.resolve("run-compile.sh")
            assertTrue(helper.canExecute(), "repair workspace must expose an executable run-compile.sh")
            val script = helper.readText()
            assertTrue(script.startsWith("#!/usr/bin/env bash\n"), script)
            assertContains(script, "exec \"./gradlew\" :core:testClasses --init-script")
            assertFalse("checkerPass" in script, "the compile helper must not run the checker:\n$script")
            assertTrue("run-compile.sh" in RepairStage.MIRROR_EXCLUDES)

            val mirrored = root.resolve("mirrored").apply { mkdirs() }
            FileOps.mirrorTreeInto(workspace, mirrored, RepairStage.MIRROR_EXCLUDES)
            assertFalse(mirrored.resolve("run-compile.sh").exists(), "repair helper must never enter the worktree diff")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `run-checker script runs configured pre-checker compile tasks before the checker`() {
        val root = Files.createTempDirectory("run-checker-precompile").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            val build = BuildSection(
                subproject = "core",
                checkerTask = "checkerPass",
                preCheckerCompileTasks = listOf("compileGeneratedJava", "compileGeneratedJava"),
            )
            val ctx = context(root, workspace, build)
            writeRunCheckerScript(workspace, checker(root), ctx, redactDiagnostics = false)

            val script = workspace.resolve("run-checker.sh").readText()
            assertContains(script, "exec \"./gradlew\" :core:compileGeneratedJava :core:checkerPass --init-script")
            assertContains(script, "FORCE_GRADLE_FOR_PRECOMPILE=1")
            assertContains(script, "if [ \"\$FORCE_GRADLE_FOR_PRECOMPILE\" = \"0\" ]")
            assertFalse(
                ":core:compileGeneratedJava :core:compileGeneratedJava" in script,
                "duplicate pre-checker tasks must be deduplicated:\n$script",
            )
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `pre-checker compile tasks fork application and repair cache keys`() {
        val root = Files.createTempDirectory("precompile-cache-key").toFile()
        try {
            val base = context(root, root.resolve("ws"), BuildSection(subproject = "core"))
            val withPrecompile = base.copy(
                build = base.build.copy(preCheckerCompileTasks = listOf("compileGeneratedJava"))
            )
            val lat = lattice(root)
            val patch = root.resolve("annotations.patch").apply { writeText("") }
            val log = root.resolve("errors.log").apply { writeText("") }
            val parent = CommitHash("a".repeat(40))

            val application = ApplicationStage(NoopAgentRunner, NoopBuildRunner)
            val appInput = ApplicationInput(ApplicationTarget(parent, root), lat)
            assertNotEquals(
                application.computeCacheKey(base, appInput),
                application.computeCacheKey(withPrecompile, appInput),
            )

            val repair = RepairStage(NoopAgentRunner, NoopBuildRunner)
            val repairInput = RepairInput(BlindRepairTarget(parent, root), lat.toCheckerConfig(), log, patch)
            assertNotEquals(
                repair.computeCacheKey(base, repairInput),
                repair.computeCacheKey(withPrecompile, repairInput),
            )
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `manifest parses pre-checker compile tasks and Agrona entries configure generated compilation`() {
        val root = Files.createTempDirectory("manifest-precompile").toFile()
        try {
            val id = "1".repeat(40)
            val manifest = root.resolve("benchmarks.yaml")
            manifest.writeText(
                """
                benchmarks:
                  - id: "demo-one"
                    repo_url: "eval-repos/demo"
                    commit_hash: "$id"
                    parent_hash: "${"2".repeat(40)}"
                    regression_test_class: "demo.Test"
                    regression_test_method: "works"
                    build:
                      subproject: "demo"
                      pre_checker_compile_tasks: ["compileGeneratedJava", "generateSources"]
                  - id: "demo-two"
                    repo_url: "eval-repos/demo"
                    commit_hash: "${"3".repeat(40)}"
                    parent_hash: "${"4".repeat(40)}"
                    regression_test_class: "demo.Test2"
                    regression_test_method: "works"
                """.trimIndent()
            )
            val loaded = BenchmarkManifestLoader.load(manifest, ProjectConfig())
            assertEquals(listOf("compileGeneratedJava", "generateSources"), loaded[0].build.preCheckerCompileTasks)
            assertEquals(emptyList(), loaded[1].build.preCheckerCompileTasks)

            val repoEntries = BenchmarkManifestLoader.load(File("benchmarks.yaml"), ProjectConfig())
            val agronaEntries = repoEntries.filter { it.repoUrl.endsWith("/agrona") }
            assertTrue(agronaEntries.isNotEmpty(), "expected Agrona manifest entries")
            agronaEntries.forEach { entry ->
                assertTrue(
                    "compileGeneratedJava" in entry.build.preCheckerCompileTasks,
                    "Agrona entry ${entry.benchmarkId.canonical} must check generated-source compilation",
                )
            }
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    private fun lattice(root: File): SynthesizedLattice {
        val src = root.resolve("lattice/src").apply { mkdirs() }
        return SynthesizedLattice(
            customQualsJar = root.resolve("lattice/custom-quals.jar").apply {
                parentFile.mkdirs()
                writeText("not a real jar")
            },
            placementGuideFile = root.resolve("lattice/placement_guide.md").apply { writeText("# Guide\n") },
            customQualsSrcDir = src,
            qualifierClassNames = listOf(Fqcn("demo.qual.Raw")),
            qualifiersCount = 1,
            processor = "org.checkerframework.common.subtyping.SubtypingChecker",
            checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
        )
    }

    private fun checker(root: File) = CheckerConfig(
        customQualsJar = File(root, "custom-quals.jar"),
        processor = "org.checkerframework.common.subtyping.SubtypingChecker",
        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
        qualifierClassNames = listOf(Fqcn("policy.qual.RawPolicyState")),
    )

    private fun context(root: File, workspace: File, build: BuildSection) = RunContext(
        config = ProjectConfig(),
        build = build,
        sourceCompatibility = "21",
        targetCompatibility = "21",
        runId = RunId("test-run"),
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = root,
        casDir = root,
        worktreeDir = root,
        agentWorkspaceDir = workspace,
        database = NoopDatabase,
    )

    private object NoopDatabase : DatabasePort {
        override suspend fun recordRunStart(run: EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) = Unit
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun updateCommit(update: CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: pipeline.db.RetryEvent) = Unit
        override suspend fun recordSubprocess(metric: pipeline.db.SubprocessMetricRecord) = Unit
        override suspend fun recordDiscardedAttempt(record: pipeline.db.DiscardedAttemptRecord) = Unit
        override suspend fun readDiscardedAttempts(
            runId: RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?,
        ): List<pipeline.db.DiscardedAttemptRecord> = emptyList()
    }

    private object NoopAgentRunner : pipeline.ports.AgentRunner {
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
            onEvent: (suspend (AgentTranscriptEvent) -> Unit)?,
        ): pipeline.ports.AgentRunResult = error("unused")
    }

    private object NoopBuildRunner : pipeline.ports.BuildRunner {
        override suspend fun compile(
            worktreeDir: File,
            checker: CheckerConfig?,
            extraClasspath: List<File>,
        ): pipeline.ports.BuildResult = error("unused")

        override suspend fun runTests(
            worktreeDir: File,
            testFilter: TestCoordinate?,
            checker: CheckerConfig?,
            extraClasspath: List<File>,
        ): pipeline.ports.TestRunResult = error("unused")

        override suspend fun runChecker(
            worktreeDir: File,
            checkerHome: File,
            customQualsJar: File,
            processor: String,
            quals: List<Fqcn>,
            checkerCategory: CheckerCategory,
            guardrailsMode: GuardrailsMode,
        ): pipeline.ports.CheckerResult = error("unused")
    }
}
