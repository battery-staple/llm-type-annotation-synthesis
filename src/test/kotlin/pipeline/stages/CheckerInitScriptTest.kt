package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.db.CommitTriageUpdate
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.DatabasePort
import pipeline.runners.HarnessAstub
import pipeline.util.FileOps

/**
 * The checker post-pass recompiles `main.allJava` with only the Checker
 * Framework processor. Annotation processors that generate types (AutoValue,
 * static JPA weaving) are therefore not re-run, and sources referencing their
 * output cannot compile unless the normally compiled classes are on the
 * classpath. CMSX hits this with seven AutoValue classes.
 */
class CheckerInitScriptTest {

    @Test
    fun `bundled template puts compiled main output on the checker classpath`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "classpath = project.files(main.output,")
        assertContains(template, "dependsOn(hasLazyTasks ? project.tasks.named('compileJava') : 'compileJava')")
    }

    @Test
    fun `bundled template accepts harness-owned astubs without inlining them`() {
        val template = resourceText("/templates/checker.init.gradle")
        val providers = resourceText("/templates/checker-providers.gradle")
        assertContains(template, "CF_ASTUBS")
        // The provider class lives in checker-providers.gradle (Gradle 4.6+), so the
        // init script recognizes it by name and gets it from the registered factory.
        assertContains(template, "'CheckerStubsArgumentProvider'")
        assertContains(template, "providerFactories.stubs.call(astubs)")
        assertContains(providers, "stubs      : { String astubs -> new CheckerStubsArgumentProvider(astubs: astubs) }")
        assertFalse(template.contains("boundary.astub") || providers.contains("boundary.astub"))
    }

    @Test
    fun `stub provider emits -Astubs from filtered paths so a double colon emits nothing`() {
        val providers = resourceText("/templates/checker-providers.gradle")
        val template = resourceText("/templates/checker.init.gradle")
        // asArguments() must be driven by the same trimmed, non-empty list that
        // @InputFiles sees. A raw "::" yields no paths, so no -Astubs flag at all.
        assertContains(providers, "List<String> getStubPaths()")
        assertContains(providers, "return stubPaths.collect { new File(it) }")
        // Gradle 9 fails checkerPass for an @InputFiles property with no normalization.
        assertContains(
            providers,
            "@org.gradle.api.tasks.InputFiles\n    @org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.NONE)\n    Iterable<File> getStubFiles()"
        )
        assertContains(providers, "def paths = stubPaths")
        assertContains(providers, "paths.isEmpty() ? [] :")
        assertContains(providers, "paths.join(java.io.File.pathSeparator)")
        // Before Gradle 4.6 the sanitizer appends -Astubs itself, by the same rule,
        // and declares the same filtered files as task inputs.
        assertContains(template, "static List<String> stubPaths(String astubs)")
        assertContains(template, "def paths = stubPaths(astubs)")
        assertContains(template, "task.inputs.files(CheckerCompileSanitizer.stubPaths(astubs).collect { new File(it) })")
        assertContains(template, ".withPathSensitivity(org.gradle.api.tasks.PathSensitivity.NONE)")
        listOf(providers, template).forEach {
            assertFalse(
                it.contains("-Astubs=${'$'}{astubs}"),
                "the raw CF_ASTUBS string must never be interpolated into a flag"
            )
        }
    }

    @Test
    fun `harness stub is written outside the worktree in a per-worktree directory`() {
        val root = Files.createTempDirectory("harness-astub").toFile()
        try {
            val worktree = root.resolve("worktree").also { it.mkdirs() }
            val stub = HarnessAstub.writeTo(worktree, "package java.lang; class String {}")
            assertEquals(
                root.resolve(".pipeline-astubs/worktree/boundary.astub").absolutePath,
                stub.absolutePath
            )
            assertTrue(stub.isFile)
            assertEquals(emptyList<File>(), worktree.walkTopDown().filter { it.extension == "astub" }.toList())
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `stubs for sibling worktrees never clobber one another`() {
        val root = Files.createTempDirectory("harness-astub-parallel").toFile()
        try {
            // Two stages of one run share an anchor directory, so without the
            // per-worktree subdirectory both writes target the same file.
            val first = root.resolve("worktrees/run_1/ingestion").also { it.mkdirs() }
            val second = root.resolve("worktrees/run_1/repair").also { it.mkdirs() }
            val a = HarnessAstub.writeTo(first, "STUB_A")
            val b = HarnessAstub.writeTo(second, "STUB_B")
            assertNotEquals(a.absolutePath, b.absolutePath)
            assertEquals("STUB_A", a.readText())
            assertEquals("STUB_B", b.readText())
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `harness stub refuses a parentless worktree instead of writing inside it`() {
        val result = runCatching { HarnessAstub.writeTo(File(File.separator), "MUST_NOT_BE_WRITTEN") }
        assertTrue(result.isFailure, "a parentless worktree must be rejected: ${result.getOrNull()}")
    }

    @Test
    fun `repair agent init script is the bundled harness template`() {
        val root = Files.createTempDirectory("checker-init-script").toFile()
        try {
            val workspace = root.resolve("workspace")
            writeCheckerInitScript(workspace)

            // The agent's checker must be the one that scores it; a hand-maintained
            // copy had drifted (Gradle 8-only APIs, no module-info exclusion).
            val script = root.resolve(".pipeline-init/checker.init.gradle").readText()
            assertEquals(resourceText("/templates/checker.init.gradle"), script)
            // The init script applies its providers from its own directory.
            val providers = root.resolve(".pipeline-init/checker-providers.gradle").readText()
            assertEquals(resourceText("/templates/checker-providers.gradle"), providers)
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    /**
     * Groovy resolves types named in type positions (`implements`, declarations,
     * `new`, `instanceof`, casts) when it compiles a script, even in branches that
     * never run, so one such reference to a class an old Gradle lacks fails the
     * whole init script there. CommandLineArgumentProvider is the one the script
     * needs that Gradle 4.2.1 lacks; it may appear only in the providers file,
     * which the init script applies on Gradle 4.6 and later.
     */
    @Test
    fun `init script compiles without classes newer than Gradle 4_2_1`() {
        val template = resourceText("/templates/checker.init.gradle")
        val providers = resourceText("/templates/checker-providers.gradle")
        val code = template.lines().filterNot { it.trim().startsWith("//") }.joinToString("\n")

        assertFalse("CommandLineArgumentProvider" in code, "the init script must not name CommandLineArgumentProvider")
        assertContains(providers, "implements org.gradle.process.CommandLineArgumentProvider")
        // Newer classes appear only as expressions behind a version flag.
        assertContains(code, "(hasJavaExtension\n                ? project.extensions.findByType(org.gradle.api.plugins.JavaPluginExtension) : null)")
        assertContains(code, "if (hasArgumentProviders) {")
        assertContains(code, "apply from: providersScript")
    }

    /** Before Gradle 4.6 the sanitizer validates -Aquals itself, with the provider's rule. */
    @Test
    fun `both copies of the -Aquals validation report the same errors`() {
        val template = resourceText("/templates/checker.init.gradle")
        val providers = resourceText("/templates/checker-providers.gradle")
        listOf(
            "\"checker.init.gradle: CF_AQUALS is required for custom_qualifier_hierarchy\"",
            "\"checker.init.gradle: CF_AQUALS must be empty for builtin_checker; \" +",
            "\"-Aquals is only passed to custom qualifier hierarchies\"",
            "return [\"-Aquals=\${quals}\".toString()]",
        ).forEach { line ->
            assertContains(template, line)
            assertContains(providers, line)
        }
    }

    @Test
    fun `repair run-checker script invokes the project-qualified checker task`() {
        val root = Files.createTempDirectory("checker-run-script").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            val ctx = context(root, workspace, BuildSection(subproject = "core"))
            writeRunCheckerScript(workspace, checker(root), ctx)

            val script = workspace.resolve("run-checker.sh").readText()
            assertContains(script, "exec ./gradlew :core:checkerPass --init-script")
            assertContains(script, "export CF_AQUALS=\"policy.qual.RawPolicyState\"")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `builtin repair run-checker script leaves -Aquals empty`() {
        val root = Files.createTempDirectory("checker-run-script-builtin").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            val ctx = context(root, workspace, BuildSection())
            val builtin = CheckerConfig(
                customQualsJar = File(root, "custom-quals.jar"),
                processor = BuiltinCheckerCatalog.nullness.processor,
                checkerCategory = CheckerCategory.BUILTIN_CHECKER,
                qualifierClassNames = emptyList(),
            )
            writeRunCheckerScript(workspace, builtin, ctx)

            val script = workspace.resolve("run-checker.sh").readText()
            assertContains(script, "export CF_AQUALS=\"\"")
            assertContains(script, "export CF_CHECKER_CATEGORY=\"builtin_checker\"")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `application compile helper uses the harness init script and never runs the checker`() {
        val root = Files.createTempDirectory("run-compile-script").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            val ctx = context(root, workspace, BuildSection(subproject = "core"))
            writeRunCompileScript(workspace, checker(root), ctx)

            val script = workspace.resolve("run-compile.sh").readText()
            assertTrue(script.startsWith("#!/usr/bin/env bash\n"), "shebang must start the file:\n$script")
            assertContains(script, "exec ./gradlew :core:compileJava :core:compileTestJava --init-script")
            assertContains(script, "export CUSTOM_QUAL_JAR_PATH=\"\$SCRIPT_DIR/.agent-libs/custom-quals.jar\"")
            assertContains(script, "export CF_AQUALS=\"policy.qual.RawPolicyState\"")
            assertFalse("checkerPass" in script, "the application agent must not run the checker")
            assertFalse(Regex("""(?m)^\s+export""").containsMatchIn(script), "exports must not be indented:\n$script")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `repair run-checker script keeps a column-zero shebang`() {
        val root = Files.createTempDirectory("checker-run-shebang").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            writeRunCheckerScript(workspace, checker(root), context(root, workspace, BuildSection()))
            val script = workspace.resolve("run-checker.sh").readText()
            assertTrue(script.startsWith("#!/usr/bin/env bash\n"), "shebang must start the file:\n$script")
            assertContains(script, "\nexport GUARDRAILS_MODE=\"lenient\"\n")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `host helpers keep the harness next to the workspace and pass no extra Gradle arguments`() {
        val root = Files.createTempDirectory("helpers-host").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            val ctx = context(root, workspace, BuildSection())
            writeRunCheckerScript(workspace, checker(root), ctx)
            writeRunCompileScript(workspace, checker(root), ctx)
            val checkerScript = workspace.resolve("run-checker.sh").readText()
            val compileScript = workspace.resolve("run-compile.sh").readText()
            assertContains(checkerScript, "COUNT_DIR=\"\$SCRIPT_DIR/../.checker-invocations\"")
            assertContains(checkerScript, "exec > >(python3 \"\$SCRIPT_DIR/../.pipeline-init/redact-checker-output.py\" --token '[REDACTED]') 2>&1")
            assertFalse("flock" in checkerScript || "@@" in checkerScript, checkerScript)
            assertTrue(checkerScript.trimEnd().endsWith("--init-script \"\$SCRIPT_DIR/../.pipeline-init/checker.init.gradle\""), checkerScript)
            assertTrue(compileScript.trimEnd().endsWith("--init-script \"\$SCRIPT_DIR/../.pipeline-init/checker.init.gradle\" --console=plain"), compileScript)
            listOf(checkerScript, compileScript).forEach { script ->
                assertFalse("JAVA_HOME" in script || "--offline" in script || "/gradle-ro" in script, script)
                assertContains(script, "export CHECKERFRAMEWORK_HOME=\"${ctx.config.environment.checkerFrameworkHome}\"")
            }
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `container helpers use container paths, the runtime JDK, and offline Gradle`() {
        val root = Files.createTempDirectory("helpers-container").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            val ctx = context(root, workspace, BuildSection(subproject = "core", runtimeJdk = "17"))
            val layout = pipeline.ports.AgentLayout(
                initScript = "/harness/checker.init.gradle",
                counterDir = "/state/checker-invocations",
                redactCommand = "/usr/bin/python3 -I /harness/redact-checker-output.py",
                checkerSlotPrelude = "echo slot",
                checkerFrameworkHome = "/opt/checker-framework",
                jdkHomes = mapOf("17" to "/opt/java/17", "21" to "/opt/java/21"),
                gradleArgs = listOf("--offline", "-Porg.gradle.java.installations.paths=/opt/java/17,/opt/java/21"),
                gradlePrelude = "echo prelude",
                workspacePath = "/workspace",
            )
            writeRunCheckerScript(workspace, checker(root), ctx, layout)
            writeRunCompileScript(workspace, checker(root), ctx, layout)
            val checkerScript = workspace.resolve("run-checker.sh").readText()
            val compileScript = workspace.resolve("run-compile.sh").readText()
            assertContains(checkerScript, "COUNT_DIR=\"/state/checker-invocations\"")
            assertContains(
                checkerScript,
                "exec ./gradlew :core:checkerPass --init-script \"/harness/checker.init.gradle\" '--offline' " +
                    "'-Porg.gradle.java.installations.paths=/opt/java/17,/opt/java/21'"
            )
            assertContains(compileScript, "--init-script \"/harness/checker.init.gradle\" --console=plain '--offline'")
            assertContains(checkerScript, "exec > >(/usr/bin/python3 -I /harness/redact-checker-output.py --token '[REDACTED]') 2>&1")
            assertFalse("../" in checkerScript || "../" in compileScript, "a container helper has nothing beside its workspace")
            // Waiting for a slot comes after the budget check and before the run is counted.
            assertTrue(checkerScript.indexOf("budget exhausted") < checkerScript.indexOf("\necho slot\n"), checkerScript)
            assertTrue(checkerScript.indexOf("\necho slot\n") < checkerScript.indexOf("COUNT + 1"), checkerScript)
            assertFalse("slot" in compileScript, "compiling needs no checker slot")
            listOf(checkerScript, compileScript).forEach { script ->
                assertTrue(script.startsWith("#!/usr/bin/env bash\n"), script)
                assertContains(script, "\nexport CHECKERFRAMEWORK_HOME=\"/opt/checker-framework\"\n")
                assertContains(script, "\nexport JAVA_HOME=\"/opt/java/17\"\n")
                assertContains(script, "\nexport CF_FORK_JAVA_HOME=\"/opt/java/21\"\n")
                assertFalse("--no-daemon" in script || "GRADLE_OPTS" in script, script)
                assertContains(script, "\necho prelude\n")
                assertFalse(root.path in script, "no host path reaches a container helper:\n$script")
            }
            // The prelude runs after the exports and before Gradle.
            assertTrue(checkerScript.indexOf("export JAVA_HOME") < checkerScript.indexOf("echo prelude"))
            assertTrue(checkerScript.indexOf("echo prelude") < checkerScript.indexOf("exec ./gradlew"))
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    /**
     * Agent helpers call Gradle themselves, so they need what runGradle gives an
     * old build: no daemon (a reused daemon keeps the CF_* environment of the
     * build that started it), the default daemon heap in the wrapper JVM, and the
     * configured JDK, since Gradle 4 cannot start on the pipeline's JDK 21.
     */
    @Test
    fun `helpers for a Gradle before 7 run without a daemon on the configured JDK`() {
        val root = Files.createTempDirectory("helpers-old-gradle").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            workspace.resolve("gradle/wrapper").mkdirs()
            workspace.resolve("gradle/wrapper/gradle-wrapper.properties").writeText(
                "distributionUrl=https\\://services.gradle.org/distributions/gradle-4.6-all.zip\n"
            )
            val base = context(root, workspace, BuildSection())
            val ctx = base.copy(
                config = base.config.copy(environment = base.config.environment.copy(javaHome = "/jdk8"))
            )
            writeRunCheckerScript(workspace, checker(root), ctx)
            writeRunCompileScript(workspace, checker(root), ctx)
            val checkerScript = workspace.resolve("run-checker.sh").readText()
            val compileScript = workspace.resolve("run-compile.sh").readText()
            assertTrue(checkerScript.trimEnd().endsWith("checker.init.gradle\" '--no-daemon'"), checkerScript)
            assertTrue(compileScript.trimEnd().endsWith("--console=plain '--no-daemon'"), compileScript)
            listOf(checkerScript, compileScript).forEach { script ->
                assertContains(script, "\nexport JAVA_HOME=\"/jdk8\"\n")
                assertContains(script, "\nexport GRADLE_OPTS=\"-Xmx1024m\${GRADLE_OPTS:+ \$GRADLE_OPTS}\"\n")
                assertFalse("CF_FORK_JAVA_HOME" in script, "on the host it is inherited:\n$script")
            }
            // The export keeps an inherited GRADLE_OPTS after the heap, and adds nothing without one.
            val line = checkerScript.lines().single { it.startsWith("export GRADLE_OPTS=") }
            fun opts(inherited: String?): String {
                val pb = ProcessBuilder("bash", "-c", "$line; printf %s \"\$GRADLE_OPTS\"")
                pb.environment().remove("GRADLE_OPTS")
                inherited?.let { pb.environment()["GRADLE_OPTS"] = it }
                val p = pb.start()
                return p.inputStream.bufferedReader().readText().also { p.waitFor() }
            }
            assertEquals("-Xmx1024m -Dx=1", opts("-Dx=1"))
            assertEquals("-Xmx1024m", opts(null))
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    private fun checker(root: File) = CheckerConfig(
        customQualsJar = File(root, "custom-quals.jar"),
        processor = "org.checkerframework.common.subtyping.SubtypingChecker",
        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
        qualifierClassNames = listOf(Fqcn("policy.qual.RawPolicyState"))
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
        database = NoopDatabase
    )

    private fun resourceText(path: String): String =
        CheckerInitScriptTest::class.java.getResourceAsStream(path)
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: error("missing classpath resource $path")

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
            runId: pipeline.stages.RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?
        ): List<pipeline.db.DiscardedAttemptRecord> = emptyList()
    }
}
