package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import pipeline.config.BuildSection
import pipeline.config.PromptSection
import pipeline.config.ProjectConfig
import pipeline.config.SynthesisSection
import pipeline.db.CommitTriageUpdate
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.DatabasePort
import pipeline.runners.CheckerInitScript
import pipeline.util.FileOps
import pipeline.util.Git
import pipeline.validators.GitRepos

/**
 * The application and repair stages build their agent workspaces through
 * prepareWorkspace / prepareRepairWorkspace. These tests check what those
 * functions produce, not the helpers they call, on a linked worktree like the
 * one the pipeline uses (its `.git` is a file).
 */
class WorkspaceWiringTest {

    @Test
    fun `application workspace has the compile helper, the init script, a snapshot repository, and no agent files`() =
        withWorktree { root, worktree ->
            val workspace = root.resolve("scratch/application_ws")
            val ctx = context(root, workspace)
            prepareWorkspace(worktree, workspace, lattice(root), ctx)

            assertTrue(workspace.resolve("run-compile.sh").canExecute())
            assertTrue(workspace.resolve("run-checker.sh").canExecute())
            assertTrue(
                workspace.resolve("run-checker.sh").readText()
                    .contains("COUNT_DIR=\"\$SCRIPT_DIR/../.checker-invocations/application\""),
                "application self-checks must use a budget separate from repair",
            )
            // Both helpers are agent-side tooling, never part of the audited diff.
            assertTrue("run-checker.sh" in ApplicationStage.MIRROR_EXCLUDES)
            val mirrored = root.resolve("scratch/application_mirror").apply { mkdirs() }
            FileOps.mirrorTreeInto(workspace, mirrored, ApplicationStage.MIRROR_EXCLUDES)
            assertFalse(mirrored.resolve("run-checker.sh").exists(), "the checker helper must be excluded")
            assertFalse(mirrored.resolve("run-compile.sh").exists(), "the compile helper must be excluded")
            assertSnapshot(workspace)
            assertInitScriptBeside(workspace)

            // Retries and refreshes rebuild the workspace; it must stay a one-commit repository.
            prepareWorkspace(worktree, workspace, lattice(root), ctx)
            prepareWorkspace(worktree, workspace, lattice(root), ctx)
            assertSnapshot(workspace)
        }

    @Test
    fun `repair workspace has the checker helper, the init script, a snapshot repository, and no agent files`() =
        withWorktree { root, worktree ->
            val workspace = root.resolve("scratch/repair_ws")
            val ctx = context(root, workspace)
            prepareRepairWorkspace(worktree, workspace, lattice(root).toCheckerConfig(), ctx)

            assertTrue(workspace.resolve("run-checker.sh").canExecute())
            assertSnapshot(workspace)
            assertInitScriptBeside(workspace)

            refreshWorkspace(worktree, workspace, lattice(root).toCheckerConfig(), ctx)
            refreshWorkspace(worktree, workspace, lattice(root).toCheckerConfig(), ctx)
            assertSnapshot(workspace)
        }

    @Test
    fun `application and repair workspaces apply test view redactions without dirtying worktree on mirror-back`() =
        withDir { root ->
            val origin = root.resolve("origin").apply { mkdirs() }
            val appTestSource = """
                package demo;
                import org.junit.jupiter.api.Test;
                class AppTest {
                    /** Buggy assertion doc. */
                    @Test
                    void buggyTest() {}
                    @Test
                    void goodTest() {}
                }
            """.trimIndent() + "\n"
            GitRepos.init(
                origin,
                mapOf(
                    "src/main/java/demo/App.java" to "package demo; class App {}\n",
                    "src/test/java/demo/AppTest.java" to appTestSource,
                    "src/test/resources/golden.txt" to "buggy golden\n",
                ),
            )
            val worktree = root.resolve("worktree")
            Git.addWorktree(origin, worktree, Git.revParse(origin, "HEAD"))
            val redactions = pipeline.validators.TestViewRedactions(
                omittedFiles = setOf("src/test/resources/golden.txt"),
                strippedMethods = mapOf(
                    "src/test/java/demo/AppTest.java" to setOf(
                        pipeline.validators.RedactedMethod("AppTest", "buggyTest", 0)
                    )
                ),
            )

            // 1. Application workspace
            val appWs = root.resolve("scratch/app_ws")
            val appCtx = context(root, appWs)
            val appSnapshots = prepareWorkspace(worktree, appWs, lattice(root), appCtx, testViewRedactions = redactions)
            assertFalse(appWs.resolve("src/test/resources/golden.txt").exists())
            val appExportedTest = appWs.resolve("src/test/java/demo/AppTest.java")
            assertTrue(appExportedTest.isFile)
            assertFalse("buggyTest" in appExportedTest.readText())
            assertFalse("Buggy assertion doc" in appExportedTest.readText())
            assertTrue("goodTest" in appExportedTest.readText())
            assertFalse(appExportedTest.canWrite(), "stripped test file must be read-only in application workspace")

            // Mirror back with no agent edits: worktree must remain completely clean.
            val appUnchanged = pipeline.validators.TestViewRedactor.unchangedRedactedPaths(appWs, appSnapshots)
            FileOps.mirrorTreeInto(appWs, worktree, ApplicationStage.MIRROR_EXCLUDES + appUnchanged)
            assertEquals("", Git.statusPorcelain(worktree).trim(), "pristine worktree must not be dirtied by redaction")
            assertTrue("buggyTest" in worktree.resolve("src/test/java/demo/AppTest.java").readText())
            assertTrue(worktree.resolve("src/test/resources/golden.txt").isFile)

            // 2. Repair workspace
            val repairWs = root.resolve("scratch/repair_ws")
            val repairCtx = context(root, repairWs)
            val repairSnapshots = prepareRepairWorkspace(
                worktree, repairWs, lattice(root).toCheckerConfig(), repairCtx, testViewRedactions = redactions
            )
            assertFalse(repairWs.resolve("src/test/resources/golden.txt").exists())
            val repairExportedTest = repairWs.resolve("src/test/java/demo/AppTest.java")
            assertFalse("buggyTest" in repairExportedTest.readText())
            assertTrue("goodTest" in repairExportedTest.readText())
            assertFalse(repairExportedTest.canWrite())

            val repairUnchanged = pipeline.validators.TestViewRedactor.unchangedRedactedPaths(repairWs, repairSnapshots)
            FileOps.mirrorTreeInto(repairWs, worktree, RepairStage.MIRROR_EXCLUDES + repairUnchanged)
            assertEquals("", Git.statusPorcelain(worktree).trim())

            // Tampering with the stripped file in workspace MUST mirror back so guards catch it.
            repairExportedTest.setWritable(true, false)
            repairExportedTest.appendText("// agent tamper\n")
            val afterTamper = pipeline.validators.TestViewRedactor.unchangedRedactedPaths(repairWs, repairSnapshots)
            FileOps.mirrorTreeInto(repairWs, worktree, RepairStage.MIRROR_EXCLUDES + afterTamper)
            assertTrue(
                "AppTest.java" in Git.statusPorcelain(worktree),
                "tampered redacted test file must be mirrored back for guardrail rejection",
            )
        }

    @Test
    fun `test view redactions fork application and repair cache keys only when non-empty`() = withDir { root ->
        val ctx = context(root, root.resolve("ws"))
        val parent = CommitHash("a".repeat(40))
        val lat = lattice(root)
        val patch = root.resolve("annotations.patch").apply { writeText("") }
        val log = root.resolve("errors.log").apply { writeText("") }
        val nonEmpty = pipeline.validators.TestViewRedactions(
            strippedMethods = mapOf(
                "src/test/java/demo/AppTest.java" to setOf(
                    pipeline.validators.RedactedMethod("AppTest", "buggyTest", 0)
                )
            )
        )

        val appStage = ApplicationStage(UnusedAgentRunner, UnusedBuildRunner)
        val appDefault = appStage.computeCacheKey(ctx, ApplicationInput(ApplicationTarget(parent, root), lat))
        val appEmpty = appStage.computeCacheKey(
            ctx, ApplicationInput(ApplicationTarget(parent, root, pipeline.validators.TestViewRedactions.EMPTY), lat)
        )
        val appRedacted = appStage.computeCacheKey(ctx, ApplicationInput(ApplicationTarget(parent, root, nonEmpty), lat))
        assertEquals(appDefault, appEmpty)
        assertNotEquals(appDefault, appRedacted)

        val repairStage = RepairStage(UnusedAgentRunner, UnusedBuildRunner)
        val repDefault = repairStage.computeCacheKey(
            ctx, RepairInput(BlindRepairTarget(parent, root), lat.toCheckerConfig(), log, patch)
        )
        val repEmpty = repairStage.computeCacheKey(
            ctx,
            RepairInput(
                BlindRepairTarget(parent, root, pipeline.validators.TestViewRedactions.EMPTY),
                lat.toCheckerConfig(), log, patch,
            ),
        )
        val repRedacted = repairStage.computeCacheKey(
            ctx, RepairInput(BlindRepairTarget(parent, root, nonEmpty), lat.toCheckerConfig(), log, patch)
        )
        assertEquals(repDefault, repEmpty)
        assertNotEquals(repDefault, repRedacted)
    }

    /**
     * The flag is an ablation: the requirement must reach the agent only when
     * it is set. Pre-fix, the template stated it unconditionally.
     */
    @Test
    fun `application prompt states the non-triviality requirement only when the flag is set`() = withDir { root ->
        val template = PromptTemplates.load("application.md")
        fun render(tell: Boolean): String {
            val base = context(root, root.resolve("ws"))
            val ctx = base.copy(config = base.config.copy(prompt = PromptSection(tellNonTrivialityError = tell)))
            return applicationPrompt(template, lattice(root), ctx)
        }
        val silent = render(false)
        val told = render(true)
        assertFalse("at least one" in silent, silent)
        assertTrue("at least one" in told, told)
        assertNotEquals(silent, told)
        listOf(silent, told).forEach { prompt ->
            assertFalse(Regex("""\{\{\w+}}""").containsMatchIn(prompt), "unfilled placeholder in:\n$prompt")
        }
    }

    /**
     * The real application prompt must not tell the agent to write the guide.
     * The contract and dependent rules used to be the synthesis wording ("In
     * `placement_guide.md`, record ..."); agents then wrote that file and the
     * filesystem guard rejected the session.
     */
    @Test
    fun `application prompt never names the placement guide file at any freedom level`() = withDir { root ->
        val template = PromptTemplates.load("application.md")
        FreedomLevel.entries.forEach { level ->
            val base = context(root, root.resolve("ws"))
            val ctx = base.copy(config = base.config.copy(synthesis = SynthesisSection(freedomLevel = level)))
            val prompt = applicationPrompt(template, lattice(root), ctx)
            assertFalse("placement_guide.md" in prompt, "$level prompt names the guide file:\n$prompt")
            if (level >= FreedomLevel.LEVEL_1) assertTrue("@RequiresQualifier" in prompt, "$level lost contract rules")
        }
    }

    private fun assertSnapshot(workspace: File) {
        val git = workspace.resolve(".git")
        assertTrue(git.isDirectory, "the workspace must have its own repository, not a worktree link")
        assertEquals("1", Git.requireOk(Git.run(workspace, "rev-list", "--all", "--count"), "rev-list"))
        assertFalse(workspace.resolve("AGENTS.md").exists())
        assertFalse(workspace.resolve("module/CLAUDE.md").exists())
        val tracked = Git.requireOk(Git.run(workspace, "ls-files"), "ls-files").lines()
        assertFalse(tracked.any { it.endsWith("AGENTS.md") || it.endsWith("CLAUDE.md") }, "$tracked")
        assertTrue("src/main/java/demo/App.java" in tracked, "$tracked")
    }

    private fun assertInitScriptBeside(workspace: File) {
        val script = workspace.parentFile.resolve(".pipeline-init/checker.init.gradle")
        assertEquals(CheckerInitScript.template(), script.readText())
        assertFalse(FileOps.isWithin(script, workspace), "the init script must stay outside the workspace")
    }

    private fun lattice(root: File): SynthesizedLattice {
        val src = root.resolve("lattice/src").apply { mkdirs() }
        return SynthesizedLattice(
            customQualsJar = root.resolve("lattice/custom-quals.jar").apply { parentFile.mkdirs(); writeText("not a real jar") },
            placementGuideFile = root.resolve("lattice/placement_guide.md").apply { writeText("# Guide\n") },
            customQualsSrcDir = src,
            qualifierClassNames = listOf(Fqcn("demo.qual.Raw")),
            qualifiersCount = 1,
            processor = "org.checkerframework.common.subtyping.SubtypingChecker",
            checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
        )
    }

    private fun context(root: File, workspace: File) = RunContext(
        config = ProjectConfig(),
        build = BuildSection(),
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("workspace-wiring"),
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = root,
        casDir = root,
        worktreeDir = root,
        agentWorkspaceDir = workspace.parentFile,
        database = NoopDatabase,
    )

    /** A repository with agent files, checked out as a linked worktree. */
    private fun withWorktree(block: (File, File) -> Unit) = withDir { root ->
        val origin = root.resolve("origin").apply { mkdirs() }
        GitRepos.init(
            origin,
            mapOf(
                "src/main/java/demo/App.java" to "package demo; class App {}\n",
                "src/test/java/demo/AppTest.java" to "package demo; class AppTest {}\n",
                "AGENTS.md" to "repository agent instructions\n",
                "module/CLAUDE.md" to "nested instructions\n",
            )
        )
        val worktree = root.resolve("worktree")
        Git.addWorktree(origin, worktree, Git.revParse(origin, "HEAD"))
        assertTrue(worktree.resolve(".git").isFile, "precondition: a linked worktree")
        block(root, worktree)
    }

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("workspace-wiring").toFile()
        try {
            block(dir)
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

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
            internalAttemptNumber: Int?
        ): List<pipeline.db.DiscardedAttemptRecord> = emptyList()
    }

    private object UnusedAgentRunner : pipeline.ports.AgentRunner {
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

    private object UnusedBuildRunner : pipeline.ports.BuildRunner {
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
