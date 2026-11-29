package pipeline.stages

import java.io.File
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import pipeline.ports.CheckerDiagnostic
import pipeline.ports.CheckerResult
import pipeline.ports.TestRunResult
import pipeline.runners.DeclarationValidity
import pipeline.util.Git
import pipeline.util.PipelineJson

/**
 * The application handoff gate: a Checker-rejected declaration annotation must
 * be retried by the application agent, then terminate the run as
 * `invalid_annotation`. It must never reach blind repair, whose declaration
 * lock would freeze the bad annotation in place.
 */
class ApplicationDeclarationGateTest {

    private class BadAnnotationAgent : AgentRunner {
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
            onEvent: (suspend (AgentTranscriptEvent) -> Unit)?,
        ): AgentRunResult {
            prompts += prompt
            val source = File(cwd, "src/main/java/Main.java")
            source.parentFile.mkdirs()
            source.writeText("class Main { @example.NonNull String value; }\n")
            val now = Instant.now().toString()
            return AgentRunResult(
                exitCode = 0,
                stepsCounted = 1,
                transcript = listOf(
                    AgentTranscriptEvent(now, AgentEventType.INITIAL_PROMPT, 0, content = prompt),
                    AgentTranscriptEvent(now, AgentEventType.STEP_FINISH, 1),
                ),
                timedOut = false,
            )
        }
    }

    private class GateBuildRunner(
        private val annotatedDiagnostics: List<CheckerDiagnostic>,
        private val baselineDiagnostics: List<CheckerDiagnostic> = emptyList(),
    ) : BuildRunner {
        var checkerCalls = 0
            private set

        override suspend fun compile(
            worktreeDir: File,
            checker: CheckerConfig?,
            extraClasspath: List<File>,
        ): BuildResult = BuildResult(true, 0, "", false)

        override suspend fun runTests(
            worktreeDir: File,
            testFilter: TestCoordinate?,
            checker: CheckerConfig?,
            extraClasspath: List<File>,
        ): TestRunResult = TestRunResult(
            success = true,
            exitCode = 0,
            outcomes = emptyList(),
            xmlPaths = emptyList(),
            compileFailed = false,
            testsFound = 0,
            output = "",
        )

        override suspend fun runChecker(
            worktreeDir: File,
            checkerHome: File,
            customQualsJar: File,
            processor: String,
            quals: List<Fqcn>,
            checkerCategory: CheckerCategory,
            guardrailsMode: GuardrailsMode,
        ): CheckerResult {
            checkerCalls++
            val diagnostics = if (checkerCalls == 1) baselineDiagnostics else annotatedDiagnostics
            val log = File(worktreeDir.parentFile, ".pipeline-logs/gate-${checkerCalls}.log")
            log.parentFile.mkdirs()
            log.writeText(diagnostics.joinToString("\n") { "${it.filePath}:${it.lineNumber} ${it.errorCategory}" })
            return CheckerResult(
                success = true,
                exitCode = 0,
                checkerInvoked = true,
                errorCount = diagnostics.count { it.severity == "error" },
                warningCount = 0,
                diagnostics = diagnostics,
                diagnosticsLog = log,
            )
        }
    }

    private fun malformed(line: Int = 1) = CheckerDiagnostic(
        filePath = "src/main/java/Main.java",
        lineNumber = line,
        columnNumber = null,
        severity = "error",
        errorCategory = "flowexpr.parse.error",
        message = "cannot parse the expression 'result'",
    )

    private fun bodyError() = CheckerDiagnostic(
        filePath = "src/main/java/Main.java",
        lineNumber = 9,
        columnNumber = null,
        severity = "error",
        errorCategory = "contracts.precondition",
        message = "precondition of get is not satisfied",
    )

    /** A parsed annotation the Checker disproved: not malformed, but declaration-owned. */
    private fun ownedDeclarationError(line: Int = 7) = CheckerDiagnostic(
        filePath = "src/main/java/Main.java",
        lineNumber = line,
        columnNumber = null,
        severity = "error",
        errorCategory = "contracts.postcondition",
        message = "postcondition of get is not satisfied",
    )

    private fun newWorktree(root: File): File {
        val worktree = File(root, "worktree")
        worktree.mkdirs()
        Git.run(worktree, "init")
        Git.run(worktree, "config", "user.email", "test@example.com")
        Git.run(worktree, "config", "user.name", "Test")
        File(worktree, "src/main/java/Main.java").apply {
            parentFile.mkdirs()
            writeText("class Main { String value; }\n")
        }
        Git.run(worktree, "add", "-A")
        Git.run(worktree, "commit", "--no-gpg-sign", "-q", "-m", "baseline")
        return worktree
    }

    @Test
    fun `a malformed declaration is retried then terminates as invalid annotation`() = runBlocking {
        val root = createTempDirectory("application-declaration-gate").toFile()
        val worktree = File(root, "worktree")
        val runId = RunId("run-declaration-gate")
        try {
            worktree.mkdirs()
            Git.run(worktree, "init")
            Git.run(worktree, "config", "user.email", "test@example.com")
            Git.run(worktree, "config", "user.name", "Test")
            File(worktree, "src/main/java/Main.java").apply {
                parentFile.mkdirs()
                writeText("class Main { String value; }\n")
            }
            Git.run(worktree, "add", "-A")
            Git.run(worktree, "commit", "--no-gpg-sign", "-q", "-m", "baseline")

            val dbFile = File(root, "data/pipeline.db")
            SQLiteDatabaseManager(dbFile).use { database ->
                database.recordRunStart(runRecord(runId))
                val ctx = context(root, dbFile, database, worktree, runId)
                database.recordStep(
                    StepTrajectoryRecord(
                        stepId = ctx.stepId, runId = runId, stepNumber = 4, attemptNumber = 1,
                        stepName = "application", success = false, startedAt = Instant.now().toString(),
                    )
                )
                val agent = BadAnnotationAgent()
                val runner = GateBuildRunner(annotatedDiagnostics = listOf(malformed(), bodyError()))

                val error = assertFailsWith<StageTerminalException> {
                    ApplicationStage(agent, runner).execute(
                        ctx, ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                    )
                }
                assertEquals(StageTerminalException.INVALID_ANNOTATION, error.status)
                assertEquals(ctx.config.application.retrySessions, agent.prompts.size)
                assertEquals(1 + ctx.config.application.retrySessions, runner.checkerCalls)

                val records = database.readDiscardedAttempts(runId)
                assertEquals(ctx.config.application.retrySessions, records.size)
                assertTrue(records.all { it.discardCheck == DiscardCheck.DECLARATION_INVALID })
                assertTrue(records.all { it.feedback!!.contains("flowexpr.parse.error") })
                assertTrue(records.all { it.feedback!!.contains("src/main/java/Main.java:1") })
                assertTrue(records.all { !it.feedback!!.contains("429") })
                // The rejected tree is restored, not handed to the next stage.
                assertEquals("", Git.statusPorcelain(worktree).trim())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a pre-existing C-1 malformed declaration does not block a valid attempt`() = runBlocking {
        val root = createTempDirectory("application-declaration-baseline").toFile()
        val worktree = File(root, "worktree")
        val runId = RunId("run-declaration-baseline")
        try {
            worktree.mkdirs()
            Git.run(worktree, "init")
            Git.run(worktree, "config", "user.email", "test@example.com")
            Git.run(worktree, "config", "user.name", "Test")
            File(worktree, "src/main/java/Main.java").apply {
                parentFile.mkdirs()
                writeText("class Main { String value; }\n")
            }
            Git.run(worktree, "add", "-A")
            Git.run(worktree, "commit", "--no-gpg-sign", "-q", "-m", "baseline")

            val dbFile = File(root, "data/pipeline.db")
            SQLiteDatabaseManager(dbFile).use { database ->
                database.recordRunStart(runRecord(runId))
                val ctx = context(root, dbFile, database, worktree, runId)
                database.recordStep(
                    StepTrajectoryRecord(
                        stepId = ctx.stepId, runId = runId, stepNumber = 4, attemptNumber = 1,
                        stepName = "application", success = false, startedAt = Instant.now().toString(),
                    )
                )
                val agent = BadAnnotationAgent()
                val runner = GateBuildRunner(
                    baselineDiagnostics = listOf(malformed()),
                    annotatedDiagnostics = listOf(malformed(), bodyError()),
                )

                val outcome = ApplicationStage(agent, runner).execute(
                    ctx, ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                )
                assertTrue(outcome is StageResult.Success, "outcome was $outcome")
                assertEquals(1, agent.prompts.size)
                assertEquals(2, runner.checkerCalls)
                assertTrue(database.readDiscardedAttempts(runId).isEmpty())

                val annotated = outcome.data
                val validityFile = annotated.declarationValidityFile
                assertTrue(validityFile != null && validityFile.isFile)
                val evidence = PipelineJson.json.decodeFromString(
                    pipeline.runners.DeclarationValidityEvidence.serializer(), validityFile.readText(),
                )
                assertTrue(evidence.admissible)
                assertEquals(DeclarationValidity.GATE_VERSION, evidence.gateVersion)
                assertEquals(1, evidence.baselineMalformedCount)
                assertEquals(0, evidence.malformedCount)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * A declaration-owned diagnostic (the annotation parsed, the Checker
     * disproved it) is retried like a malformed one when repair is frozen: the
     * declaration lock would otherwise preserve the false claim forever.
     */
    @Test
    fun `a declaration-owned diagnostic is retried then terminates as invalid annotation when repair is frozen`() =
        runBlocking {
            val root = createTempDirectory("application-owned-frozen").toFile()
            val runId = RunId("run-declaration-owned-frozen")
            try {
                val worktree = newWorktree(root)
                val dbFile = File(root, "data/pipeline.db")
                SQLiteDatabaseManager(dbFile).use { database ->
                    database.recordRunStart(runRecord(runId))
                    val ctx = context(root, dbFile, database, worktree, runId)
                    database.recordStep(
                        StepTrajectoryRecord(
                            stepId = ctx.stepId, runId = runId, stepNumber = 4, attemptNumber = 1,
                            stepName = "application", success = false, startedAt = Instant.now().toString(),
                        )
                    )
                    assertEquals(
                        pipeline.stages.DeclarationAnnotationPolicy.FROZEN,
                        ctx.config.repair.declarationAnnotations,
                    )
                    val agent = BadAnnotationAgent()
                    val runner = GateBuildRunner(annotatedDiagnostics = listOf(ownedDeclarationError(), bodyError()))

                    val error = assertFailsWith<StageTerminalException> {
                        ApplicationStage(agent, runner).execute(
                            ctx, ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                        )
                    }
                    assertEquals(StageTerminalException.INVALID_ANNOTATION, error.status)
                    assertTrue(error.message!!.contains("repair is frozen"), error.message)
                    assertEquals(ctx.config.application.retrySessions, agent.prompts.size)
                    assertEquals(1 + ctx.config.application.retrySessions, runner.checkerCalls)

                    val records = database.readDiscardedAttempts(runId)
                    assertEquals(ctx.config.application.retrySessions, records.size)
                    assertTrue(records.all { it.discardCheck == DiscardCheck.DECLARATION_INVALID })
                    assertTrue(records.all { it.feedback!!.contains("contracts.postcondition") })
                    assertTrue(records.all { it.feedback!!.contains("src/main/java/Main.java:7") })
                    // The rejected tree is restored, not handed to the next stage.
                    assertEquals("", Git.statusPorcelain(worktree).trim())
                }
            } finally {
                root.deleteRecursively()
            }
        }

    /**
     * Under `repair.declaration_annotations = application_added`, the final
     * session hands a declaration-owned tree to repair instead of terminating:
     * repair may now remove the application-added declaration. The evidence
     * records the owned key and marks the bundle inadmissible so it is never
     * restored from cache.
     */
    @Test
    fun `the final declaration-owned attempt is accepted for repair when application-added declarations may be removed`() =
        runBlocking {
            val root = createTempDirectory("application-owned-accepted").toFile()
            val runId = RunId("run-declaration-owned-accepted")
            try {
                val worktree = newWorktree(root)
                val dbFile = File(root, "data/pipeline.db")
                SQLiteDatabaseManager(dbFile).use { database ->
                    database.recordRunStart(runRecord(runId))
                    val base = context(root, dbFile, database, worktree, runId)
                    val ctx = base.copy(
                        config = base.config.copy(
                            repair = base.config.repair.copy(
                                declarationAnnotations =
                                    pipeline.stages.DeclarationAnnotationPolicy.APPLICATION_ADDED,
                            ),
                        ),
                    )
                    database.recordStep(
                        StepTrajectoryRecord(
                            stepId = ctx.stepId, runId = runId, stepNumber = 4, attemptNumber = 1,
                            stepName = "application", success = false, startedAt = Instant.now().toString(),
                        )
                    )
                    val agent = BadAnnotationAgent()
                    val runner = GateBuildRunner(annotatedDiagnostics = listOf(ownedDeclarationError(), bodyError()))

                    val outcome = ApplicationStage(agent, runner).execute(
                        ctx, ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                    )
                    assertTrue(outcome is StageResult.Success, "outcome was $outcome")
                    assertEquals(ctx.config.application.retrySessions, agent.prompts.size)
                    assertEquals(1 + ctx.config.application.retrySessions, runner.checkerCalls)

                    // Earlier sessions were discarded; the last one is handed off.
                    val records = database.readDiscardedAttempts(runId)
                    assertEquals(ctx.config.application.retrySessions - 1, records.size)
                    assertTrue(records.all { it.discardCheck == DiscardCheck.DECLARATION_INVALID })
                    // The tree is not reset on the handoff attempt.
                    assertTrue(Git.statusPorcelain(worktree).isNotBlank(), "handed-off tree must keep its edits")

                    val annotated = outcome.data
                    val validityFile = annotated.declarationValidityFile
                    assertTrue(validityFile != null && validityFile.isFile)
                    val evidence = PipelineJson.json.decodeFromString(
                        pipeline.runners.DeclarationValidityEvidence.serializer(), validityFile.readText(),
                    )
                    assertFalse(evidence.admissible, "an owned handoff must not be reusable from cache")
                    assertEquals(0, evidence.malformedCount)
                    assertEquals(1, evidence.declarationOwnedCount)
                    assertEquals(
                        "contracts.postcondition",
                        evidence.declarationOwnedKeys.single().errorCategory,
                    )
                    assertEquals(0, evidence.baselineDeclarationOwnedCount)

                    val audit = PipelineJson.json.parseToJsonElement(annotated.astAuditFile.readText()).jsonObject
                    assertFalse(audit.getValue("declaration_admissible").jsonPrimitive.content.toBoolean())
                    assertEquals(0, audit.getValue("malformed_declarations").jsonPrimitive.content.toInt())
                    assertEquals(1, audit.getValue("declaration_owned_declarations").jsonPrimitive.content.toInt())
                    assertEquals(
                        0,
                        audit.getValue("baseline_declaration_owned_declarations").jsonPrimitive.content.toInt(),
                    )
                }
            } finally {
                root.deleteRecursively()
            }
        }

    private fun runRecord(runId: RunId) = EvaluationRunRecord(
        runId = runId,
        benchmarkId = "benchmark",
        commitHash = "c".repeat(40),
        repoId = "repo",
        repoName = "repo",
        gitUrl = "local",
        defaultBranch = "main",
        configYaml = "{}",
        parentCommit = "p".repeat(40),
        authorDate = "2026-01-01T00:00:00Z",
        commitMsg = "commit",
        sampleIndex = 0,
        sampleTemperature = 0.0,
        configSnapshot = "{}",
        guardrailsMode = GuardrailsMode.LENIENT,
        verificationScope = VerificationScope.FULL_SUITE,
        startedAt = Instant.now().toString(),
    )

    private fun context(
        root: File,
        dbFile: File,
        database: SQLiteDatabaseManager,
        worktree: File,
        runId: RunId,
    ) = RunContext(
        config = ProjectConfig().copy(paths = PathsSection(database = dbFile.absolutePath)),
        build = BuildSection(),
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = runId,
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = File(root, "no-repo"),
        casDir = File(root, "cas"),
        worktreeDir = worktree,
        agentWorkspaceDir = File(root, "agent"),
        database = database,
        stepId = "application-step-1",
        stepNumber = 4,
        attemptNumber = 1,
        stageName = StageName.APPLICATION,
    )

    private fun lattice(root: File) = SynthesizedLattice(
        customQualsJar = File(root, "quals.jar").apply { writeText("placeholder") },
        placementGuideFile = File(root, "guide.md").apply { writeText("# default\n- annotate fields\n") },
        customQualsSrcDir = File(root, "quals-src").apply { mkdirs() },
        qualifierClassNames = listOf(Fqcn("example.NonNull")),
        qualifiersCount = 1,
        processor = "example.Checker",
        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
    )
}
