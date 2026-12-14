package pipeline.stages

import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.config.ApplicationSection
import pipeline.config.BuildSection
import pipeline.config.CoverageGateMode
import pipeline.config.PathsSection
import pipeline.config.ProjectConfig
import pipeline.config.RepairSection
import pipeline.config.SynthesisSection
import pipeline.db.CommitTriageUpdate
import pipeline.db.DiscardedAttemptRecord
import pipeline.db.EvaluationRunRecord
import pipeline.db.RetryEvent
import pipeline.db.StepTrajectoryRecord
import pipeline.db.SubprocessMetricRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.AgentRunResult
import pipeline.ports.AgentRunner
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.ports.CheckerDiagnostic
import pipeline.ports.CheckerResult
import pipeline.ports.DatabasePort
import pipeline.ports.JavacCompiler
import pipeline.ports.JavacResult
import pipeline.ports.TestRunResult
import pipeline.util.Git

class StartupRetryTest {

    private class RecordingDatabase : DatabasePort {
        val retries = mutableListOf<RetryEvent>()
        val discarded = mutableListOf<DiscardedAttemptRecord>()
        val projections = mutableListOf<TelemetryProjection>()

        override suspend fun recordRunStart(run: EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) {
            projections += projection
        }
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun updateCommit(update: CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: RetryEvent) {
            retries += event
        }
        override suspend fun recordSubprocess(metric: SubprocessMetricRecord) = Unit
        override suspend fun recordDiscardedAttempt(record: DiscardedAttemptRecord) {
            discarded += record
        }
        override suspend fun readDiscardedAttempts(
            runId: RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?,
        ): List<DiscardedAttemptRecord> = discarded
    }

    private class ScriptedStartupAgent(
        private val failureTranscripts: MutableList<String>,
        private val onSuccess: (File) -> Unit,
    ) : AgentRunner {
        var calls = 0
            private set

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
            calls++
            val now = Instant.now().toString()
            if (failureTranscripts.isNotEmpty()) {
                val err = failureTranscripts.removeAt(0)
                return AgentRunResult(
                    exitCode = 1,
                    stepsCounted = 0,
                    transcript = listOf(
                        AgentTranscriptEvent(now, AgentEventType.INITIAL_PROMPT, 0, content = prompt),
                        AgentTranscriptEvent(now, AgentEventType.MESSAGE, 1, content = err),
                    ),
                    timedOut = false,
                )
            }
            onSuccess(cwd)
            return AgentRunResult(
                exitCode = 0,
                stepsCounted = 1,
                transcript = listOf(
                    AgentTranscriptEvent(now, AgentEventType.INITIAL_PROMPT, 0, content = prompt),
                    AgentTranscriptEvent(now, AgentEventType.MESSAGE, 1, content = "ok"),
                    AgentTranscriptEvent(now, AgentEventType.STEP_FINISH, 1),
                ),
                timedOut = false,
            )
        }
    }

    private fun noRouteMessage() =
        """{"type":"error","error":{"name":"provider.no-route","message":"Model unavailable: opencode-go/minimax-m2.7"}}"""

    private fun initGitRepo(dir: File, body: String, secondCommit: Boolean = false) {
        dir.mkdirs()
        Git.run(dir, "init")
        Git.run(dir, "config", "user.email", "test@example.com")
        Git.run(dir, "config", "user.name", "Test")
        File(dir, "src/main/java/Main.java").apply {
            parentFile.mkdirs()
            writeText(body)
        }
        Git.run(dir, "add", "-A")
        Git.run(dir, "commit", "--no-gpg-sign", "-q", "-m", "baseline")
        if (secondCommit) {
            Git.run(dir, "commit", "--no-gpg-sign", "-q", "--allow-empty", "-m", "annotated baseline")
        }
    }

    @Test
    fun `synthesis retries transient provider no-route startup failures without burning retry sessions`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("startup-retry-synth").toFile()
        try {
            val repo = root.resolve("repo")
            initGitRepo(repo, "class Main {}\n")
            val db = RecordingDatabase()
            val ctx = RunContext(
                config = ProjectConfig().copy(
                    paths = PathsSection(database = root.resolve("db.sqlite").absolutePath),
                    synthesis = SynthesisSection(
                        allowedCheckers = AllowedCheckers.BUILTIN_ONLY,
                        retrySessions = 1,
                    ),
                ),
                build = BuildSection(),
                sourceCompatibility = "17",
                targetCompatibility = "17",
                runId = RunId("startup-synth"),
                sampleIndex = 0,
                sampleTemperature = 0.0,
                repoDir = repo,
                casDir = root.resolve("cas"),
                worktreeDir = repo,
                agentWorkspaceDir = root.resolve("agent"),
                database = db,
                stepId = "step-synth",
            )
            val agent = ScriptedStartupAgent(
                mutableListOf(noRouteMessage(), "stderr:\nModel unavailable: opencode-go/minimax-m2.7")
            ) { cwd ->
                cwd.resolve(SynthesisDecision.FILE_NAME).writeText(
                    """{"checker_category":"builtin_checker","processor":"${BuiltinCheckerCatalog.nullness.processor}","rationale":"ok"}"""
                )
                cwd.resolve("placement_guide.md").writeText(
                    """
                    # Default
                    - Use default conservatively.
                    # Source
                    - Mark values at origin.
                    # Sink
                    - Mark values at sinks.
                    # Sanitizer
                    - Mark validated checks.
                    # Semantics
                    - Preserve semantics.
                    """.trimIndent()
                )
            }
            val javac = object : JavacCompiler {
                override fun compileAndPackageJar(
                    sourceFiles: List<File>,
                    outputJar: File,
                    classpath: List<File>,
                ): JavacResult = JavacResult(true, 0, emptyList())
            }
            val stage = SynthesisStage(
                agent,
                javac,
                AgentStartupRetryConfig(maxRetries = 3, backoffBaseMs = 0L),
            )
            val bug = BugContext(
                BenchmarkId("demo", "aaaaaaaa"),
                CommitHash("a".repeat(40)),
                CommitHash("b".repeat(40)),
                "",
                "demo bug",
            )

            val result = stage.execute(ctx, SynthesisInput(bug))

            assertIs<StageResult.Success<SynthesizedLattice>>(result)
            assertEquals(3, agent.calls)
            assertEquals(2, db.retries.size)
            assertTrue(db.retries.all { it.willRetry && it.errorClass == "AgentStartupTransientFailure" })
            assertEquals(0, db.discarded.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `application retries transient startup failures and succeeds without burning retry sessions`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("startup-retry-app").toFile()
        try {
            val worktree = root.resolve("worktree")
            initGitRepo(worktree, "class Main {\n    String target() { return \"\"; }\n}\n")
            val db = RecordingDatabase()
            val ctx = RunContext(
                config = ProjectConfig().copy(
                    paths = PathsSection(database = root.resolve("db.sqlite").absolutePath),
                    application = ApplicationSection(retrySessions = 1, coverageGate = CoverageGateMode.OFF),
                ),
                build = BuildSection(),
                sourceCompatibility = "17",
                targetCompatibility = "17",
                runId = RunId("startup-app"),
                sampleIndex = 0,
                sampleTemperature = 0.0,
                repoDir = root.resolve("no-repo"),
                casDir = root.resolve("cas"),
                worktreeDir = worktree,
                agentWorkspaceDir = root.resolve("agent"),
                database = db,
                stepId = "step-app",
                stageName = StageName.APPLICATION,
            )
            val agent = ScriptedStartupAgent(
                mutableListOf(noRouteMessage(), "stderr:\n503 Service Unavailable")
            ) { cwd ->
                val source = File(cwd, "src/main/java/Main.java")
                source.parentFile.mkdirs()
                source.writeText("class Main {\n    @example.NonNull String target() { return \"\"; }\n}\n")
            }
            var checkerCalls = 0
            val build = object : BuildRunner {
                override suspend fun compile(worktreeDir: File, checker: CheckerConfig?, extraClasspath: List<File>) =
                    BuildResult(true, 0, "")

                override suspend fun runTests(
                    worktreeDir: File,
                    testFilter: TestCoordinate?,
                    checker: CheckerConfig?,
                    extraClasspath: List<File>,
                ) = TestRunResult(true, 0, emptyList(), emptyList(), false, 0, "")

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
                    val log = File(worktreeDir.parentFile, ".pipeline-logs/app-$checkerCalls.log")
                    log.parentFile.mkdirs()
                    log.writeText("")
                    val diags = if (checkerCalls == 1) emptyList() else listOf(
                        CheckerDiagnostic("src/main/java/Main.java", 2, null, "error", "contracts.precondition", "err")
                    )
                    return CheckerResult(true, 0, true, diags.size, 0, diags, log)
                }
            }
            val lattice = SynthesizedLattice(
                customQualsJar = root.resolve("quals.jar").apply { writeText("x") },
                placementGuideFile = root.resolve("guide.md").apply { writeText("# default\n") },
                customQualsSrcDir = root.resolve("quals").apply { mkdirs() },
                qualifierClassNames = listOf(Fqcn("example.NonNull")),
                qualifiersCount = 1,
                processor = "example.Checker",
                checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
            )
            val stage = ApplicationStage(
                agent,
                build,
                AgentStartupRetryConfig(maxRetries = 3, backoffBaseMs = 0L),
            )

            val result = stage.execute(
                ctx,
                ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice),
            )

            assertIs<StageResult.Success<AnnotatedRepo>>(result)
            assertEquals(3, agent.calls)
            assertEquals(2, db.retries.size)
            assertEquals(0, db.discarded.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `application still halts immediately on permanent unknown model startup failure`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("startup-perm-app").toFile()
        try {
            val worktree = root.resolve("worktree")
            initGitRepo(worktree, "class Main {}\n")
            val db = RecordingDatabase()
            val ctx = RunContext(
                config = ProjectConfig().copy(paths = PathsSection(database = root.resolve("db.sqlite").absolutePath)),
                build = BuildSection(),
                sourceCompatibility = "17",
                targetCompatibility = "17",
                runId = RunId("startup-perm"),
                sampleIndex = 0,
                sampleTemperature = 0.0,
                repoDir = root.resolve("no-repo"),
                casDir = root.resolve("cas"),
                worktreeDir = worktree,
                agentWorkspaceDir = root.resolve("agent"),
                database = db,
                stepId = "step-perm",
                stageName = StageName.APPLICATION,
            )
            val agent = ScriptedStartupAgent(
                mutableListOf("stderr:\nunknown model: opencode-go/bad-model")
            ) {}
            val build = object : BuildRunner {
                override suspend fun compile(worktreeDir: File, checker: CheckerConfig?, extraClasspath: List<File>) =
                    error("unused")

                override suspend fun runTests(
                    worktreeDir: File,
                    testFilter: TestCoordinate?,
                    checker: CheckerConfig?,
                    extraClasspath: List<File>,
                ) = error("unused")

                override suspend fun runChecker(
                    worktreeDir: File,
                    checkerHome: File,
                    customQualsJar: File,
                    processor: String,
                    quals: List<Fqcn>,
                    checkerCategory: CheckerCategory,
                    guardrailsMode: GuardrailsMode,
                ): CheckerResult {
                    val log = File(worktreeDir.parentFile, ".pipeline-logs/baseline.log")
                    log.parentFile.mkdirs()
                    log.writeText("")
                    return CheckerResult(true, 0, true, 0, 0, emptyList(), log)
                }
            }
            val lattice = SynthesizedLattice(
                customQualsJar = root.resolve("quals.jar").apply { writeText("x") },
                placementGuideFile = root.resolve("guide.md").apply { writeText("# default\n") },
                customQualsSrcDir = root.resolve("quals").apply { mkdirs() },
                qualifierClassNames = listOf(Fqcn("example.NonNull")),
                qualifiersCount = 1,
                processor = "example.Checker",
                checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
            )
            val stage = ApplicationStage(
                agent,
                build,
                AgentStartupRetryConfig(maxRetries = 3, backoffBaseMs = 0L),
            )

            assertFailsWith<StageHaltException> {
                stage.execute(ctx, ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice))
            }
            assertEquals(1, agent.calls)
            assertEquals(0, db.retries.size)
            assertEquals(1, db.discarded.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `application returns TransientFailure when transient startup retries are exhausted`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("startup-exhaust-app").toFile()
        try {
            val worktree = root.resolve("worktree")
            initGitRepo(worktree, "class Main {}\n")
            val db = RecordingDatabase()
            val ctx = RunContext(
                config = ProjectConfig().copy(paths = PathsSection(database = root.resolve("db.sqlite").absolutePath)),
                build = BuildSection(),
                sourceCompatibility = "17",
                targetCompatibility = "17",
                runId = RunId("startup-exhaust"),
                sampleIndex = 0,
                sampleTemperature = 0.0,
                repoDir = root.resolve("no-repo"),
                casDir = root.resolve("cas"),
                worktreeDir = worktree,
                agentWorkspaceDir = root.resolve("agent"),
                database = db,
                stepId = "step-exhaust",
                stageName = StageName.APPLICATION,
            )
            val agent = ScriptedStartupAgent(
                mutableListOf(noRouteMessage(), noRouteMessage(), noRouteMessage(), noRouteMessage())
            ) {}
            val build = object : BuildRunner {
                override suspend fun compile(worktreeDir: File, checker: CheckerConfig?, extraClasspath: List<File>) =
                    error("unused")

                override suspend fun runTests(
                    worktreeDir: File,
                    testFilter: TestCoordinate?,
                    checker: CheckerConfig?,
                    extraClasspath: List<File>,
                ) = error("unused")

                override suspend fun runChecker(
                    worktreeDir: File,
                    checkerHome: File,
                    customQualsJar: File,
                    processor: String,
                    quals: List<Fqcn>,
                    checkerCategory: CheckerCategory,
                    guardrailsMode: GuardrailsMode,
                ): CheckerResult {
                    val log = File(worktreeDir.parentFile, ".pipeline-logs/baseline.log")
                    log.parentFile.mkdirs()
                    log.writeText("")
                    return CheckerResult(true, 0, true, 0, 0, emptyList(), log)
                }
            }
            val lattice = SynthesizedLattice(
                customQualsJar = root.resolve("quals.jar").apply { writeText("x") },
                placementGuideFile = root.resolve("guide.md").apply { writeText("# default\n") },
                customQualsSrcDir = root.resolve("quals").apply { mkdirs() },
                qualifierClassNames = listOf(Fqcn("example.NonNull")),
                qualifiersCount = 1,
                processor = "example.Checker",
                checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
            )
            val stage = ApplicationStage(
                agent,
                build,
                AgentStartupRetryConfig(maxRetries = 3, backoffBaseMs = 0L),
            )

            val result = stage.execute(
                ctx,
                ApplicationInput(ApplicationTarget(CommitHash("a".repeat(40)), worktree), lattice),
            )

            assertIs<StageResult.TransientFailure>(result)
            assertEquals(4, agent.calls)
            assertEquals(4, db.retries.size)
            assertEquals(listOf(true, true, true, false), db.retries.map { it.willRetry })
            assertEquals(1, db.discarded.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `repair retries transient provider no-route startup failure without burning a repair turn`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("startup-retry-repair").toFile()
        try {
            val worktree = root.resolve("run/repair")
            initGitRepo(worktree, "class Main {\n    String f() { return null; }\n}\n", secondCommit = true)
            val db = RecordingDatabase()
            val ctx = RunContext(
                config = ProjectConfig().copy(
                    paths = PathsSection(database = root.resolve("db.sqlite").absolutePath),
                    repair = RepairSection(retryTurns = 1),
                ),
                build = BuildSection(),
                sourceCompatibility = "17",
                targetCompatibility = "17",
                runId = RunId("startup-repair"),
                sampleIndex = 0,
                sampleTemperature = 0.0,
                repoDir = root.resolve("no-repo"),
                casDir = root.resolve("cas"),
                worktreeDir = worktree,
                agentWorkspaceDir = root.resolve("agent"),
                database = db,
                stepId = "step-repair",
                stageName = StageName.REPAIR,
            )
            val agent = ScriptedStartupAgent(mutableListOf(noRouteMessage())) { cwd ->
                File(cwd, "src/main/java/Main.java").writeText(
                    "class Main {\n    String f() { return \"\"; }\n}\n"
                )
            }
            val build = object : BuildRunner {
                override suspend fun compile(worktreeDir: File, checker: CheckerConfig?, extraClasspath: List<File>) =
                    error("unused")

                override suspend fun compileTests(worktreeDir: File, checker: CheckerConfig?) =
                    BuildResult(true, 0, "ok")

                override suspend fun runTests(
                    worktreeDir: File,
                    testFilter: TestCoordinate?,
                    checker: CheckerConfig?,
                    extraClasspath: List<File>,
                ) = error("unused")

                override suspend fun runChecker(
                    worktreeDir: File,
                    checkerHome: File,
                    customQualsJar: File,
                    processor: String,
                    quals: List<Fqcn>,
                    checkerCategory: CheckerCategory,
                    guardrailsMode: GuardrailsMode,
                ): CheckerResult {
                    val log = File(worktreeDir.parentFile, ".pipeline-logs/repair.log")
                    log.parentFile.mkdirs()
                    log.writeText("")
                    return CheckerResult(true, 0, true, 0, 0, emptyList(), log)
                }
            }
            val input = RepairInput(
                target = BlindRepairTarget(CommitHash("a".repeat(40)), worktree),
                checker = CheckerConfig(
                    customQualsJar = root.resolve("quals.jar").apply { writeText("x") },
                    processor = "example.Checker",
                    checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
                    qualifierClassNames = listOf(Fqcn("example.NonNull")),
                ),
                initialCheckerErrorsLog = root.resolve("initial.log").apply {
                    writeText("src/main/java/Main.java:2: error: [return] incompatible types\n")
                },
                annotationsPatch = root.resolve("annotations.patch").apply { writeText("") },
            )
            val stage = RepairStage(
                agent,
                build,
                AgentStartupRetryConfig(maxRetries = 3, backoffBaseMs = 0L),
            )

            val result = stage.execute(ctx, input)

            assertIs<StageResult.Success<RepairResult>>(result)
            assertEquals(2, agent.calls)
            assertEquals(1, db.retries.size)
            assertEquals(0, db.discarded.size)
        } finally {
            root.deleteRecursively()
        }
    }
}
