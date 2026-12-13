package pipeline.stages

import java.io.File
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import pipeline.cas.ArtifactNames
import pipeline.config.ApplicationSection
import pipeline.config.BuildSection
import pipeline.config.CoverageGateMode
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
import pipeline.util.Git
import pipeline.util.PipelineJson
import pipeline.validators.CoverageTarget

/**
 * The coverage gate: a placement that never reaches a method the defect diff
 * modified is off-target, no matter how checker-clean it is. It must be
 * reset and retried during application, never handed to blind repair.
 */
class ApplicationCoverageGateTest {

    private class AnnotatingAgent(private val annotatedMethod: String) : AgentRunner {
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
            val targetAnnotation = if (annotatedMethod == "target") "@example.NonNull " else ""
            val otherAnnotation = if (annotatedMethod == "other") "@example.NonNull " else ""
            source.writeText(
                """
                class Main {
                    ${targetAnnotation}String target() { return ""; }
                    ${otherAnnotation}String other() { return ""; }
                }
                """.trimIndent() + "\n"
            )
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

    private class CoverageBuildRunner : BuildRunner {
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
            val diagnostics = if (checkerCalls == 1) emptyList() else listOf(bodyErrorDiagnostic())
            val log = File(worktreeDir.parentFile, ".pipeline-logs/coverage-${checkerCalls}.log")
            log.parentFile.mkdirs()
            log.writeText("${diagnostics.size} diagnostics\n")
            return CheckerResult(
                success = true,
                exitCode = 0,
                checkerInvoked = true,
                errorCount = diagnostics.size,
                warningCount = 0,
                diagnostics = diagnostics,
                diagnosticsLog = log,
            )
        }
    }

    @Test
    fun `a placement that misses every defect target is rejected`() = runBlocking {
        val root = createTempDirectory("application-coverage-reject").toFile()
        val worktree = File(root, "worktree")
        val runId = RunId("run-coverage-reject")
        try {
            initRepo(worktree)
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
                val agent = AnnotatingAgent("other")
                val runner = CoverageBuildRunner()

                val outcome = ApplicationStage(agent, runner).execute(
                    ctx, ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                )

                assertTrue(outcome is StageResult.TransientFailure, "outcome was $outcome")
                assertEquals(ctx.config.application.retrySessions, agent.prompts.size)
                // Coverage runs before Gradle, so only the C-1 baseline checker ran.
                assertEquals(1, runner.checkerCalls)
                val records = database.readDiscardedAttempts(runId)
                assertEquals(ctx.config.application.retrySessions, records.size)
                assertTrue(records.all { it.discardCheck == DiscardCheck.COVERAGE })
                assertTrue(records.all { it.feedback!!.contains("Main.target") })
                assertTrue(
                    records.all { record ->
                        val msg = record.feedback!!
                        !msg.contains("defect", ignoreCase = true) && !msg.contains("diff", ignoreCase = true)
                    },
                    "coverage retry feedback must not mention a defect or diff",
                )
                assertEquals("", Git.statusPorcelain(worktree).trim())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a placement that reaches a defect target is accepted`() = runBlocking {
        val root = createTempDirectory("application-coverage-accept").toFile()
        val worktree = File(root, "worktree")
        val runId = RunId("run-coverage-accept")
        try {
            initRepo(worktree)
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
                val agent = AnnotatingAgent("target")
                val runner = CoverageBuildRunner()

                val outcome = ApplicationStage(agent, runner).execute(
                    ctx, ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                )

                assertTrue(outcome is StageResult.Success, "outcome was $outcome")
                assertEquals(1, agent.prompts.size)
                assertEquals(2, runner.checkerCalls)
                assertTrue(database.readDiscardedAttempts(runId).isEmpty())

                val audit = File(outcome.bundleDir!!, ArtifactNames.COVERAGE_AUDIT)
                assertTrue(audit.isFile, "missing coverage audit")
                val json = PipelineJson.json.parseToJsonElement(audit.readText()).jsonObject
                assertTrue(json.getValue("evaluated").jsonPrimitive.content.toBoolean())
                assertEquals(1, json.getValue("covered").jsonArray.size)
                assertTrue(json.getValue("uncovered").jsonArray.isEmpty())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `coverage gate off is inert even when the lattice carries targets`() = runBlocking {
        val root = createTempDirectory("application-coverage-off").toFile()
        val worktree = File(root, "worktree")
        val runId = RunId("run-coverage-off")
        try {
            initRepo(worktree)
            val dbFile = File(root, "data/pipeline.db")
            SQLiteDatabaseManager(dbFile).use { database ->
                database.recordRunStart(runRecord(runId))
                val ctx = context(
                    root, dbFile, database, worktree, runId,
                    coverageGate = CoverageGateMode.OFF,
                )
                database.recordStep(
                    StepTrajectoryRecord(
                        stepId = ctx.stepId, runId = runId, stepNumber = 4, attemptNumber = 1,
                        stepName = "application", success = false, startedAt = Instant.now().toString(),
                    )
                )
                val agent = AnnotatingAgent("other")
                val runner = CoverageBuildRunner()

                val outcome = ApplicationStage(agent, runner).execute(
                    ctx, ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                )

                assertTrue(outcome is StageResult.Success, "outcome was $outcome")
                assertEquals(1, agent.prompts.size)
                assertEquals(2, runner.checkerCalls)
                assertTrue(database.readDiscardedAttempts(runId).isEmpty())
                assertTrue(
                    !agent.prompts.single().contains("Priority coverage targets"),
                    "an off gate must not reveal locations to the application agent",
                )
                assertTrue(
                    !File(outcome.bundleDir!!, ArtifactNames.COVERAGE_AUDIT).exists(),
                    "an off gate must not write coverage evidence",
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `warn mode reveals targets but does not reject a miss`() = runBlocking {
        val root = createTempDirectory("application-coverage-warn").toFile()
        val worktree = File(root, "worktree")
        val runId = RunId("run-coverage-warn")
        try {
            initRepo(worktree)
            val dbFile = File(root, "data/pipeline.db")
            SQLiteDatabaseManager(dbFile).use { database ->
                database.recordRunStart(runRecord(runId))
                val ctx = context(
                    root, dbFile, database, worktree, runId,
                    coverageGate = CoverageGateMode.WARN,
                )
                database.recordStep(
                    StepTrajectoryRecord(
                        stepId = ctx.stepId, runId = runId, stepNumber = 4, attemptNumber = 1,
                        stepName = "application", success = false, startedAt = Instant.now().toString(),
                    )
                )
                val agent = AnnotatingAgent("other")
                val runner = CoverageBuildRunner()

                val outcome = ApplicationStage(agent, runner).execute(
                    ctx, ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice(root)),
                )

                assertTrue(outcome is StageResult.Success, "outcome was $outcome")
                val prompt = agent.prompts.single()
                assertTrue(prompt.contains("Priority coverage targets"))
                val coverageSection = prompt.substringAfter("## Priority coverage targets")
                assertTrue(
                    !coverageSection.contains("defect", ignoreCase = true) && !coverageSection.contains("diff", ignoreCase = true),
                    "coverage targets section must not mention a defect or diff",
                )
                assertEquals(2, runner.checkerCalls)
                assertTrue(database.readDiscardedAttempts(runId).isEmpty())
                val audit = File(outcome.bundleDir!!, ArtifactNames.COVERAGE_AUDIT)
                assertTrue(audit.isFile)
                val json = PipelineJson.json.parseToJsonElement(audit.readText()).jsonObject
                assertEquals(0, json.getValue("covered").jsonArray.size)
                assertEquals(1, json.getValue("uncovered").jsonArray.size)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun initRepo(worktree: File) {
        worktree.mkdirs()
        Git.run(worktree, "init")
        Git.run(worktree, "config", "user.email", "test@example.com")
        Git.run(worktree, "config", "user.name", "Test")
        File(worktree, "src/main/java/Main.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                class Main {
                    String target() { return ""; }
                    String other() { return ""; }
                }
                """.trimIndent() + "\n"
            )
        }
        Git.run(worktree, "add", "-A")
        Git.run(worktree, "commit", "--no-gpg-sign", "-q", "-m", "baseline")
    }

    private fun lattice(root: File) = SynthesizedLattice(
        customQualsJar = File(root, "quals.jar").apply { writeText("placeholder") },
        placementGuideFile = File(root, "guide.md").apply { writeText("# default\n- annotate fields\n") },
        customQualsSrcDir = File(root, "quals-src").apply { mkdirs() },
        qualifierClassNames = listOf(Fqcn("example.NonNull")),
        qualifiersCount = 1,
        processor = "example.Checker",
        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
        coverageTargets = listOf(
            CoverageTarget("src/main/java/Main.java", "Main", "target", 0)
        ),
    )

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
        coverageGate: CoverageGateMode = CoverageGateMode.ENFORCE,
    ) = RunContext(
        config = ProjectConfig().copy(
            paths = PathsSection(database = dbFile.absolutePath),
            application = ApplicationSection(coverageGate = coverageGate),
        ),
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
}

private fun bodyErrorDiagnostic() = CheckerDiagnostic(
    filePath = "src/main/java/Main.java",
    lineNumber = 9,
    columnNumber = null,
    severity = "error",
    errorCategory = "contracts.precondition",
    message = "precondition of target is not satisfied",
)
