package pipeline.stages

import java.nio.file.Files
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.db.CommitTriageUpdate
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.util.Git
import pipeline.ports.CheckerResult
import pipeline.ports.DatabasePort

class RepairStageTest {

    @Test
    fun `zero checker errors do not establish convergence when checker did not complete`() {
        val diagnostics = File.createTempFile("incomplete-checker", ".log")
        try {
            val incomplete = CheckerResult(false, 1, true, 0, 0, emptyList(), diagnostics)
            assertEquals(0, incomplete.errorCount)
            assertFalse(checkerCompletedSuccessfully(incomplete))
            assertFalse(checkerCompletedSuccessfully(
                CheckerResult(false, 1, false, 0, 0, emptyList(), diagnostics)
            ))
            assertTrue(checkerCompletedSuccessfully(
                CheckerResult(true, 0, true, 0, 0, emptyList(), diagnostics)
            ))
        } finally {
            diagnostics.delete()
        }
    }

    @Test
    fun `annotated baseline commit disables configured signing`() {
        val worktree = Files.createTempDirectory("annotated-baseline-test").toFile()
        try {
            assertEquals(0, Git.run(worktree, "init").exitCode)
            assertEquals(0, Git.run(worktree, "config", "user.name", "Test").exitCode)
            assertEquals(0, Git.run(worktree, "config", "user.email", "test@example.com").exitCode)
            assertEquals(0, Git.run(worktree, "config", "commit.gpgsign", "false").exitCode)

            worktree.resolve("Example.java").writeText("class Example {}\n")
            assertEquals(0, Git.run(worktree, "add", "-A").exitCode)
            assertEquals(0, Git.run(worktree, "commit", "-m", "baseline").exitCode)

            assertEquals(0, Git.run(worktree, "config", "commit.gpgsign", "true").exitCode)
            assertEquals(
                0,
                Git.run(worktree, "config", "gpg.program", "__pipeline_test_missing_signer__").exitCode,
            )
            worktree.resolve("Example.java").appendText("// annotated\n")

            commitAnnotatedBaseline(worktree)

            assertEquals("annotated baseline", Git.metadata(worktree, "HEAD").message)
            assertTrue(Git.statusPorcelain(worktree).isBlank())
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `diagnostic canonicalization redacts paths but keeps severity file and line`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = "error: [nullness] ${worktree.absolutePath}/src/Foo.java:42: [cast] invalid cast\n"
            val redacted = sanitizeCheckerLogPaths(worktree, raw)
            assertTrue(!redacted.contains(worktree.absolutePath), "absolute worktree path must be removed")
            assertTrue(redacted.contains("error: [nullness]"), "severity and checker category must survive")
            assertTrue(redacted.contains("src/Foo.java:42"), "file and line must survive")
            assertTrue(redacted.contains("[cast]"), "error category must survive")
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `diagnostic canonicalization withholds contract expressions and bound literals`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [value] src/Foo.java:7: incompatible bounds
                  found: @IntRange(from = 7, to = 42) on String s
                  required: @Regex("^secret-[0-9]+$") and @KeyFor("usersTable")
                  contract: @RequiresQualifier(expression = "s.startsWith(\"secret\")", qualifier = Foo.class)
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertFalse(redacted.contains("42"), "numeric bound must be withheld")
            assertFalse(redacted.contains("secret-[0-9]+"), "regex pattern must be withheld")
            assertFalse(redacted.contains("usersTable"), "map name must be withheld")
            assertFalse(redacted.contains("startsWith"), "contract expression must be withheld")
            assertTrue(redacted.contains("@IntRange("), "annotation category must survive")
            assertTrue(redacted.contains("@Regex("), "annotation category must survive")
            assertTrue(redacted.contains("@KeyFor("), "annotation category must survive")
            assertTrue(redacted.contains("@RequiresQualifier("), "contract category must survive")
            assertTrue(redacted.contains("error: [value] src/Foo.java:7"), "location and category must survive")
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `disabled diagnostic redaction returns raw checker text`() {
        val worktree = Files.createTempDirectory("repair-redaction-off").toFile()
        try {
            val raw = """
                error: [value] ${worktree.absolutePath}/src/Foo.java:7: incompatible bounds
                  found: @IntRange(from = 7, to = 42)
                  required: @Regex("^secret-[0-9]+$")
                  equals("hunter2") was false
            """.trimIndent()
            assertEquals(raw, sanitizeCheckerLogPaths(worktree, raw, redactDiagnostics = false))
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `canonicalization leaves text without known annotations untouched`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = "warning: [nullness] src/Bar.java:3: dereference of possibly-null value on line 3"
            assertEquals(raw, sanitizeCheckerLogPaths(worktree, raw))
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `whitespace after at-sign and non-literal arguments are redacted`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [value] src/Foo.java:1: incompatible bounds
                  found: @ org.checkerframework.common.value.qual.IntRange(from = LOWER_BOUND, to = UPPER_BOUND) on String s
                  required: @KeyFor ( MAP_NAME ) and @MinLen(min = MIN_LENGTH)
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertFalse(redacted.contains("LOWER_BOUND"), "identifier bound must be withheld")
            assertFalse(redacted.contains("UPPER_BOUND"), "identifier bound must be withheld")
            assertFalse(redacted.contains("MAP_NAME"), "non-literal map name must be withheld")
            assertFalse(redacted.contains("MIN_LENGTH"), "identifier bound must be withheld")
            assertTrue(redacted.contains("@ org.checkerframework.common.value.qual.IntRange("))
            assertTrue(redacted.contains("@KeyFor"))
            assertTrue(redacted.contains("@MinLen"))
            assertEquals(3, redacted.count { it == '<' }, "each sensitive argument list must be replaced")
            assertTrue(redacted.contains("error: [value] src/Foo.java:1"), "location and category must survive")
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `character literals do not terminate annotation argument scanning`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [regex] src/Foo.java:2: bad pattern
                  found: @Regex(pattern = ')') and @RequiresQualifier(expression = "leakMe", qualifier = Foo.class)
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertFalse(redacted.contains("leakMe"), "contract after a char literal must still be redacted")
            assertTrue(redacted.contains("<bound redacted>"))
            assertTrue(redacted.contains("<contract redacted>"))
            assertTrue(redacted.contains("@RequiresQualifier("))
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `nested executable expressions in contracts are fully redacted`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [nullness] src/Foo.java:3: unmatched contract
                  found: @RequiresQualifier(expression = compute("secret", other(42)), qualifier = Foo.class)
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertFalse(redacted.contains("secret"))
            assertFalse(redacted.contains("compute"))
            assertFalse(redacted.contains("other"))
            assertFalse(redacted.contains("42"))
            assertTrue(redacted.contains("<contract redacted>"))
            assertTrue(redacted.contains("error: [nullness] src/Foo.java:3"))
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `both worktrees and arbitrary run worktrees are canonicalized`() {
        val root = Files.createTempDirectory("repair-cross-worktree").toFile()
        try {
            val application = root.resolve("worktrees/run_7/application").also { it.mkdirs() }
            val repair = root.resolve("worktrees/run_7/repair").also { it.mkdirs() }
            val initial = "error: [value] ${application.absolutePath}/src/Foo.java:3:2: incompatible bounds\n"
            val intermediate = "error: [nullness] ${repair.absolutePath}/src/Bar.java:9:4: dereference\n"
            val sibling = "error: [value] /some/where/.worktrees/run_99/ingestion/src/Baz.java:1:1: bad\n"
            val redacted = sanitizeCheckerLogPaths(repair, initial + intermediate + sibling, application)

            assertFalse(redacted.contains(application.absolutePath))
            assertFalse(redacted.contains(repair.absolutePath))
            assertFalse(redacted.contains("/some/where/.worktrees/run_99"))
            assertTrue(redacted.contains("./src/Foo.java:3:2"), redacted)
            assertTrue(redacted.contains("./src/Bar.java:9:4"), redacted)
            assertTrue(redacted.contains("./src/Baz.java:1:1"), redacted)
            assertTrue(redacted.contains("error: [value]"))
            assertTrue(redacted.contains("error: [nullness]"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `quoted found and required values and comparison literals are redacted`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [value] src/Foo.java:12:5: incompatible bounds
                  found: "hunter2"
                  required: 'admin-secret'
                  equals("hunter2") was false
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertFalse(redacted.contains("hunter2"))
            assertFalse(redacted.contains("admin-secret"))
            assertTrue(redacted.contains("found: [REDACTED]"), redacted)
            assertTrue(redacted.contains("required: [REDACTED]"), redacted)
            assertTrue(redacted.contains("equals([REDACTED])"), redacted)
            assertTrue(redacted.contains("error: [value] src/Foo.java:12:5"), redacted)
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `polymorphic qualifier names stay visible while their arguments are redacted`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [nullness] src/Poly.java:4:1: incompatible bounds
                  found: @org.checkerframework.framework.qual.PolymorphicQualifier(/poly/Qual)
                  required: @org.checkerframework.dataflow.qual.Pure(value = "secret")
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertTrue(redacted.contains("@org.checkerframework.framework.qual.PolymorphicQualifier("), redacted)
            assertTrue(redacted.contains("@org.checkerframework.dataflow.qual.Pure("), redacted)
            assertFalse(redacted.contains("/poly/Qual"), redacted)
            assertFalse(redacted.contains("secret"), redacted)
            assertTrue(redacted.contains("<bound redacted>"), redacted)
            assertTrue(redacted.contains("error: [nullness] src/Poly.java:4:1"), redacted)
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `source export is not rewritten by redaction`() {
        val root = Files.createTempDirectory("repair-source-export").toFile()
        try {
            val worktree = root.resolve("worktree").also { it.mkdirs() }
            val sourceDir = worktree.resolve("src/main/java").also { it.mkdirs() }
            val canary = "class Foo { String secret() { return \"CANARY_SHOULD_SURVIVE\"; } }\n"
            sourceDir.resolve("Foo.java").writeText(canary)
            val workspace = root.resolve("workspace")
            prepareRepairWorkspace(worktree, workspace, checker(root), context(root, workspace, BuildSection()))

            val exported = workspace.resolve("src/main/java/Foo.java").readText()
            assertEquals(canary, exported)
            assertFalse("[REDACTED]" in exported)
            assertFalse("<bound redacted>" in exported)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `checker script installs redactor and keeps the exact final exec line`() {
        val root = Files.createTempDirectory("repair-agent-redaction").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            val ctx = context(root, workspace, BuildSection(subproject = "core"))
            writeCheckerInitScript(workspace)
            writeRunCheckerScript(workspace, checker(root), ctx)

            val script = workspace.resolve("run-checker.sh").readText()
            val execLine = "exec \"./gradlew\" :core:checkerPass --init-script \"\$SCRIPT_DIR/../.pipeline-init/checker.init.gradle\" --build-cache -Dorg.gradle.daemon.idletimeout=180000"
            assertTrue(script.contains(execLine), script)
            assertTrue(script.trimEnd().endsWith(execLine), script)
            val redirect = "exec > >(python3 \"\$SCRIPT_DIR/../.pipeline-init/redact-checker-output.py\" --token '[REDACTED]') 2>&1"
            assertTrue(script.contains(redirect), script)
            assertTrue(script.indexOf(redirect) < script.indexOf(execLine), script)

            val redactor = root.resolve(".pipeline-init/redact-checker-output.py")
            assertTrue(redactor.isFile)
            assertTrue(redactor.readText().contains("--token"))
            assertTrue(redactor.readText().contains("PolymorphicQualifier"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `disabled diagnostic redaction omits the run-checker output filter`() {
        val root = Files.createTempDirectory("repair-agent-no-redaction").toFile()
        try {
            val worktree = root.resolve("worktree").also { it.mkdirs() }
            val workspace = root.resolve("workspace")
            val ctx = context(
                root, workspace, BuildSection(subproject = "core"),
                config = ProjectConfig().copy(repair = ProjectConfig().repair.copy(redactDiagnostics = false)),
            )
            prepareRepairWorkspace(worktree, workspace, checker(root), ctx)

            val script = workspace.resolve("run-checker.sh").readText()
            assertFalse("redact-checker-output.py" in script, script)
            assertFalse("exec > >(" in script, script)
            assertTrue(script.contains("exec \"./gradlew\" :core:checkerPass"), script)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `installed checker redactor rewrites values and preserves diagnostic structure`() {
        val file = File.createTempFile("redact-checker-output", ".py")
        try {
            file.writeText(checkerOutputRedactorScript())
            val compile = ProcessBuilder("python3", "-m", "py_compile", file.absolutePath)
                .redirectErrorStream(true).start()
            val compileOutput = compile.inputStream.bufferedReader().readText()
            assertEquals(0, compile.waitFor(), compileOutput)

            val process = ProcessBuilder("python3", file.absolutePath, "--token", "[REDACTED]")
                .redirectErrorStream(true).start()
            process.outputStream.bufferedWriter().use { writer ->
                writer.write("error: [value] src/Foo.java:4:2: found: \"hunter2\"\n")
                writer.write("  required: @Regex(\"^secret\") and equals(\"hunter2\")\n")
                writer.write("  found: @org.checkerframework.framework.qual.PolymorphicQualifier(/poly/Qual)\n")
            }
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), output)

            assertFalse("hunter2" in output, output)
            assertFalse("^secret" in output, output)
            assertFalse("/poly/Qual" in output, output)
            assertTrue("error: [value] src/Foo.java:4:2: found: [REDACTED]" in output, output)
            assertTrue("required: @Regex(<bound redacted>)" in output, output)
            assertTrue("equals([REDACTED])" in output, output)
            assertTrue("@org.checkerframework.framework.qual.PolymorphicQualifier(<bound redacted>)" in output, output)
        } finally {
            file.delete()
            File(file.parentFile, "__pycache__").deleteRecursively()
        }
    }

    private fun checker(root: File) = CheckerConfig(
        customQualsJar = File(root, "custom-quals.jar"),
        processor = "org.checkerframework.common.subtyping.SubtypingChecker",
        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
        qualifierClassNames = listOf(Fqcn("policy.qual.RawPolicyState")),
    )

    private fun context(
        root: File,
        workspace: File,
        build: BuildSection,
        config: ProjectConfig = ProjectConfig(),
    ) = RunContext(
        config = config,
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
}
