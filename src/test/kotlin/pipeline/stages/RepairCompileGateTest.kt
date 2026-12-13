package pipeline.stages

import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import pipeline.cas.ArtifactNames
import pipeline.config.BuildSection
import pipeline.config.PathsSection
import pipeline.config.ProjectConfig
import pipeline.db.DiscardCheck
import pipeline.db.EvaluationRunRecord
import pipeline.db.SQLiteDatabaseManager
import pipeline.db.StepTrajectoryRecord
import pipeline.ports.AgentRunResult
import pipeline.ports.AgentRunner
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.ports.CheckerResult
import pipeline.ports.TestRunResult
import pipeline.util.Git
import pipeline.util.PipelineJson

/**
 * Drives the repair loop with scripted agent sessions and build results to
 * pin two behaviours: a repaired tree must build its test classes before it
 * can count as repaired, and a discarded session is saved exactly once.
 */
class RepairCompileGateTest {

    /** Changes the method body on every session, so every turn leaves edits. */
    private class BodyEditingAgent : AgentRunner {
        val prompts = mutableListOf<String>()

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
            onEvent: (suspend (AgentTranscriptEvent) -> Unit)?
        ): AgentRunResult {
            prompts += prompt
            File(cwd, MAIN).writeText(mainSource(prompts.size))
            val now = Instant.now().toString()
            return AgentRunResult(
                exitCode = 0,
                stepsCounted = 2,
                transcript = listOf(
                    AgentTranscriptEvent(now, AgentEventType.INITIAL_PROMPT, 0, content = "session ${prompts.size}"),
                    AgentTranscriptEvent(now, AgentEventType.STEP_FINISH, 2),
                ),
                timedOut = false,
            )
        }
    }

    /**
     * [compileResults] answers successive compile-gate calls (the last entry
     * repeats); [checkerCompletes] decides whether each checker pass completes.
     */
    private class ScriptedBuildRunner(
        private val compileResults: List<Boolean>,
        private val checkerCompletes: Boolean = true,
    ) : BuildRunner {
        var compileCalls = 0
        var checkerCalls = 0

        override suspend fun compile(
            worktreeDir: File, checker: CheckerConfig?, extraClasspath: List<File>
        ): BuildResult = error("repair gates on compileTests, not compile")

        override suspend fun compileTests(worktreeDir: File, checker: CheckerConfig?): BuildResult {
            val ok = compileResults[minOf(compileCalls, compileResults.size - 1)]
            compileCalls++
            return if (ok) {
                BuildResult(true, 0, "BUILD SUCCESSFUL", false)
            } else {
                BuildResult(false, 1, COMPILE_FAILURE_OUTPUT, false)
            }
        }

        override suspend fun runTests(
            worktreeDir: File, testFilter: TestCoordinate?, checker: CheckerConfig?, extraClasspath: List<File>
        ): TestRunResult = error("repair never runs tests")

        override suspend fun runChecker(
            worktreeDir: File, checkerHome: File, customQualsJar: File, processor: String,
            quals: List<Fqcn>, checkerCategory: CheckerCategory, guardrailsMode: GuardrailsMode
        ): CheckerResult {
            checkerCalls++
            val log = File(worktreeDir.parentFile, ".pipeline-logs/checker-${System.nanoTime()}.log")
            log.parentFile.mkdirs()
            log.writeText("")
            return CheckerResult(
                success = checkerCompletes,
                exitCode = if (checkerCompletes) 0 else 1,
                checkerInvoked = checkerCompletes,
                errorCount = 0,
                warningCount = 0,
                diagnostics = emptyList(),
                diagnosticsLog = log,
            )
        }
    }

    private class Fixture(val root: File, val ctx: RunContext, val input: RepairInput, val database: SQLiteDatabaseManager)

    private fun withFixture(
        name: String,
        initialLog: String = "src/main/java/Main.java:3: error: [return] incompatible types\n",
        body: suspend (Fixture) -> Unit,
    ) = runBlocking {
        val root = kotlin.io.path.createTempDirectory(name).toFile()
        val worktree = File(root, "run/repair")
        val runId = RunId("run-$name")
        try {
            worktree.mkdirs()
            Git.run(worktree, "init")
            Git.run(worktree, "config", "user.email", "test@example.com")
            Git.run(worktree, "config", "user.name", "Test")
            File(worktree, MAIN).apply {
                parentFile.mkdirs()
                writeText(mainSource(0))
            }
            Git.run(worktree, "add", "-A")
            Git.run(worktree, "commit", "--no-gpg-sign", "-q", "-m", "C-1")
            // The guard diffs against HEAD^, so the annotated baseline is its own commit.
            Git.run(worktree, "commit", "--no-gpg-sign", "-q", "--allow-empty", "-m", "annotated baseline")

            val dbFile = File(root, "data/pipeline.db")
            val database = SQLiteDatabaseManager(dbFile)
            try {
                database.recordRunStart(
                    EvaluationRunRecord(
                        runId = runId, benchmarkId = "benchmark", commitHash = "c".repeat(40),
                        repoId = "repo", repoName = "repo", gitUrl = "local", defaultBranch = "main",
                        configYaml = "{}", parentCommit = "p".repeat(40),
                        authorDate = "2026-01-01T00:00:00Z", commitMsg = "commit", sampleIndex = 0,
                        sampleTemperature = 0.0, configSnapshot = "{}",
                        guardrailsMode = GuardrailsMode.LENIENT,
                        verificationScope = VerificationScope.FULL_SUITE,
                        startedAt = Instant.now().toString(),
                    )
                )
                val ctx = RunContext(
                    config = ProjectConfig().copy(paths = PathsSection(database = dbFile.absolutePath)),
                    build = BuildSection(), sourceCompatibility = "17", targetCompatibility = "17",
                    runId = runId, sampleIndex = 0, sampleTemperature = 0.0,
                    // A missing repository dir disables contamination checks in this test.
                    repoDir = File(root, "no-repo"), casDir = File(root, "cas"),
                    worktreeDir = worktree, agentWorkspaceDir = File(root, "agent"),
                    database = database, stepId = "repair-step-1", stepNumber = 6,
                    attemptNumber = 1, stageName = StageName.REPAIR,
                )
                database.recordStep(
                    StepTrajectoryRecord(
                        stepId = ctx.stepId, runId = runId, stepNumber = 6, attemptNumber = 1,
                        stepName = "repair", success = false, startedAt = Instant.now().toString(),
                    )
                )
                val input = RepairInput(
                    target = BlindRepairTarget(CommitHash("a".repeat(40)), worktree),
                    checker = CheckerConfig(
                        customQualsJar = File(root, "quals.jar").apply { writeText("placeholder") },
                        processor = "example.Checker",
                        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
                        qualifierClassNames = listOf(Fqcn("example.Refined")),
                    ),
                    initialCheckerErrorsLog = File(root, "initial.log").apply { writeText(initialLog) },
                    annotationsPatch = File(root, "annotations.patch").apply { writeText("") },
                )
                body(Fixture(root, ctx, input, database))
            } finally {
                database.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun metrics(result: StageResult<RepairResult>) =
        PipelineJson.json.parseToJsonElement(
            File((result as StageResult.Success).bundleDir, ArtifactNames.FIXER_METRICS).readText()
        ).jsonObject

    @Test
    fun `a tree that fails the compile gate skips the checker and feeds the errors back`() = withFixture("repair-gate-retry") { f ->
        val agent = BodyEditingAgent()
        val build = ScriptedBuildRunner(compileResults = listOf(false, true))
        val result = RepairStage(agent, build).execute(f.ctx, f.input)

        assertTrue(result is StageResult.Success, "result=$result")
        assertEquals(2, agent.prompts.size)
        // Session 1's tree did not compile, so only session 2's tree was checked.
        assertEquals(1, build.checkerCalls)
        assertTrue(agent.prompts[1].contains("does not compile"))
        assertTrue(agent.prompts[1].contains("possible lossy conversion from long to int"))
        // The Gradle deprecation trace ahead of the failure is not fed back.
        assertFalse(agent.prompts[1].contains("DefaultJvmToolchainsConfigurationValidator"))

        val records = f.database.readDiscardedAttempts(f.ctx.runId)
        assertEquals(listOf(DiscardCheck.COMPILE), records.map { it.discardCheck })
        assertTrue(File(records.single().diagnosticsPath!!).readText().contains("compileGeneratedJava FAILED"))

        val metrics = metrics(result)
        assertEquals("true", metrics["final_tree_compiles"]!!.jsonPrimitive.content)
        assertEquals("testClasses", metrics["compile_gate_task"]!!.jsonPrimitive.content)
        assertFalse(File(result.bundleDir, ArtifactNames.REPAIR_COMPILE_ERRORS).exists())
    }

    @Test
    fun `a final tree that never compiles is reported even when the checker is clean`() = withFixture("repair-gate-final") { f ->
        val agent = BodyEditingAgent()
        val build = ScriptedBuildRunner(compileResults = listOf(false))
        val result = RepairStage(agent, build).execute(f.ctx, f.input)

        val turns = minOf(f.ctx.config.repair.retryTurns, f.ctx.config.agent.maxCheckerInvocations)
        assertTrue(result is StageResult.Success, "result=$result")
        assertEquals(turns, agent.prompts.size)
        // No intermediate checker run; only the final evidence pass.
        assertEquals(1, build.checkerCalls)
        val records = f.database.readDiscardedAttempts(f.ctx.runId)
        assertEquals(List(turns) { DiscardCheck.COMPILE }, records.map { it.discardCheck })
        assertEquals((1..turns).toList(), records.map { it.internalAttemptNumber })

        val metrics = metrics(result)
        assertEquals("false", metrics["final_tree_compiles"]!!.jsonPrimitive.content)
        assertEquals("0", metrics["remaining_type_errors"]!!.jsonPrimitive.content)
        val errors = File(result.bundleDir, ArtifactNames.REPAIR_COMPILE_ERRORS).readText()
        assertTrue(errors.startsWith("> Task :agrona:compileGeneratedJava FAILED"), errors)
    }

    @Test
    fun `a session whose checker pass did not complete is saved once`() = withFixture("repair-no-duplicate") { f ->
        val agent = BodyEditingAgent()
        val build = ScriptedBuildRunner(compileResults = listOf(true), checkerCompletes = false)
        val result = RepairStage(agent, build).execute(f.ctx, f.input)

        val turns = minOf(f.ctx.config.repair.retryTurns, f.ctx.config.agent.maxCheckerInvocations)
        assertTrue(result is StageResult.TransientFailure, "result=$result")
        assertEquals(turns, agent.prompts.size)
        val records = f.database.readDiscardedAttempts(f.ctx.runId)
        // One record per session: the post-loop halt does not save the last
        // session again (it used to, as a second attempt-N directory).
        assertEquals((1..turns).toList(), records.map { it.internalAttemptNumber })
        assertTrue(records.all { it.discardCheck == DiscardCheck.CHECKER })
        val savedDirs = File(f.root, "data/discarded-attempts").walkTopDown()
            .filter { it.isFile && it.name == "transcript.json" }
            .count()
        assertEquals(turns, savedDirs)
    }

    @Test
    fun `the first prompt carries the checker errors behind a long Gradle preamble`() = withFixture(
        "repair-prompt-errors",
        initialLog = buildString {
            appendLine("Specifying 'org.gradle.java.installations.auto-detect' as a project property is deprecated.")
            repeat(1500) {
                appendLine("\tat org.gradle.internal.service.DefaultServiceRegistry.find(DefaultServiceRegistry.java:$it)")
            }
            appendLine("> Task :checkerPass FAILED")
            appendLine("src/main/java/Main.java:3: error: [return] incompatible types in return.")
            appendLine("        return 0;")
            appendLine("               ^")
            appendLine("1 error")
        },
    ) { f ->
        assertTrue(f.input.initialCheckerErrorsLog.length() > RepairStage.MAX_PROMPT_ERRORS)
        val agent = BodyEditingAgent()
        RepairStage(agent, ScriptedBuildRunner(compileResults = listOf(true))).execute(f.ctx, f.input)

        assertTrue(agent.prompts[0].contains("Main.java:3: error: [return] incompatible types in return."))
        assertFalse(agent.prompts[0].contains("DefaultServiceRegistry"))
    }

    private companion object {
        const val MAIN = "src/main/java/Main.java"

        fun mainSource(value: Int) = "class Main {\n    int value() {\n        return $value;\n    }\n}\n"

        val COMPILE_FAILURE_OUTPUT = """
            Starting a Gradle Daemon
            Specifying 'org.gradle.java.installations.auto-detect' as a project property is deprecated.
            	at org.gradle.jvm.internal.services.DefaultJvmToolchainsConfigurationValidator.emitDeprecatedWarning(DefaultJvmToolchainsConfigurationValidator.java:91)
            > Task :agrona:compileJava
            > Task :agrona:compileGeneratedJava FAILED
            /work/agrona/build/generated-src/org/agrona/collections/Object2LongHashMap.java:713: error: incompatible types: possible lossy conversion from long to int
                            keys[i] = null;
                                 ^
            1 error
        """.trimIndent()
    }
}
