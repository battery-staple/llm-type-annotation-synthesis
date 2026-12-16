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
        assertContains(template, "dependsOn project.tasks.named('compileJava')")
    }

    @Test
    fun `bundled template wires main sources into JavaExec source generators only`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "class SourceGeneratorTasks")
        assertContains(template, "task.name.toLowerCase(java.util.Locale.ROOT).startsWith('generate')")
        assertContains(template, "project.tasks.withType(org.gradle.api.tasks.JavaExec).configureEach { execTask ->")
        assertContains(template, "mainSourceSet.allSource.minus(execTask.outputs.files)")
        assertContains(template, "withPropertyName('harnessMainSources')")
        assertContains(template, "org.gradle.api.tasks.PathSensitivity.RELATIVE")
        assertContains(template, "it.name != 'main'")
        // Source generators gain inputs; unrelated tasks are never forced to rerun.
        assertFalse("execTask.outputs.upToDateWhen" in template)
        assertFalse("execTask.inputs.files(mainSourceSet.allSource)" in template)
    }

    @Test
    fun `bundled template injects harness classpath into all source sets via configureEach`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "project.sourceSets.configureEach { ss ->")
        assertContains(template, "ss.compileClasspath += project.files(checkerQualJar, customQualJar, extraFiles)")
        assertContains(template, "ss.runtimeClasspath += project.files(checkerQualJar, customQualJar, extraFiles)")
        assertFalse(template.contains("project.sourceSets.main.compileClasspath +="))
        assertFalse(template.contains("project.sourceSets.test.compileClasspath +="))
        assertFalse(template.contains("project.sourceSets.test.runtimeClasspath +="))
    }

    @Test
    fun `bundled template accepts harness-owned astubs without inlining them`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "CF_ASTUBS")
        assertContains(template, "it instanceof CheckerStubsArgumentProvider")
        assertFalse(template.contains("boundary.astub"))
    }

    @Test
    fun `stub provider emits -Astubs from filtered paths so a double colon emits nothing`() {
        val template = resourceText("/templates/checker.init.gradle")
        // asArguments() must be driven by the same trimmed, non-empty list that
        // @InputFiles sees. A raw "::" yields no paths, so no -Astubs flag at all.
        assertContains(template, "List<String> getStubPaths()")
        assertContains(template, "return stubPaths.collect { new File(it) }")
        // Gradle 9 fails checkerPass for an @InputFiles property with no normalization.
        assertContains(
            template,
            "@org.gradle.api.tasks.InputFiles\n    @org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.NONE)\n    Iterable<File> getStubFiles()"
        )
        assertContains(template, "def paths = stubPaths")
        assertContains(template, "paths.isEmpty() ? [] :")
        assertContains(template, "paths.join(java.io.File.pathSeparator)")
        assertFalse(
            template.contains("-Astubs=${'$'}{astubs}"),
            "the raw CF_ASTUBS string must never be interpolated into a flag"
        )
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
        } finally {
            FileOps.deleteRecursively(root)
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
            assertContains(script, "exec \"./gradlew\" :core:checkerPass --init-script")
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
            assertContains(script, "exec \"./gradlew\" :core:compileJava :core:compileTestJava --init-script")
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
            assertTrue(checkerScript.trimEnd().endsWith("--init-script \"\$SCRIPT_DIR/../.pipeline-init/checker.init.gradle\" --build-cache -Dorg.gradle.daemon.idletimeout=180000"), checkerScript)
            assertTrue(compileScript.trimEnd().endsWith("--init-script \"\$SCRIPT_DIR/../.pipeline-init/checker.init.gradle\" --console=plain --build-cache -Dorg.gradle.daemon.idletimeout=180000"), compileScript)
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
                "exec \"./gradlew\" :core:checkerPass --init-script \"/harness/checker.init.gradle\" --build-cache -Dorg.gradle.daemon.idletimeout=180000 '--offline' " +
                    "'-Porg.gradle.java.installations.paths=/opt/java/17,/opt/java/21'"
            )
            assertContains(compileScript, "--init-script \"/harness/checker.init.gradle\" --console=plain --build-cache -Dorg.gradle.daemon.idletimeout=180000 '--offline'")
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
                assertContains(script, "\necho prelude\n")
                assertFalse(root.path in script, "no host path reaches a container helper:\n$script")
            }
            // The prelude runs after the exports and before Gradle.
            assertTrue(checkerScript.indexOf("export JAVA_HOME") < checkerScript.indexOf("echo prelude"))
            assertTrue(checkerScript.indexOf("echo prelude") < checkerScript.indexOf("exec \"./gradlew\""))
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `bundled template caches only relocatable checker results`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "@org.gradle.api.tasks.CacheableTask")
        assertContains(template, "project.tasks.register('checkerPassCached', CheckerCachedTask)")
        assertContains(template, "abstract org.gradle.api.file.RegularFileProperty getDiagnosticsFile()")
        assertContains(template, "abstract org.gradle.api.file.RegularFileProperty getExitCodeFile()")
        // javac args and worktree metadata must never be restored from another
        // worktree's cache entry: they are regenerated by the wrapper task.
        assertFalse("getJavacArgsFile()" in template)
        assertFalse("getJavacJvmArgsFile()" in template)
        assertFalse("javacArgsFile.set(" in template)
        assertFalse("javacJvmArgsFile.set(" in template)
        assertContains(template, "static String normalizeOutput(String output, File root)")
        assertContains(template, "diagOut.setText(normalizeOutput(output, workspaceRoot), 'UTF-8')")
        assertContains(template, "normalized.replace(prefix + File.separator, '')")
    }

    @Test
    fun `bundled template regenerates worktree-local fast-path metadata in the uncached wrapper`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "project.tasks.register('checkerPass')")
        assertContains(template, "dependsOn checkerPassCached")
        assertContains(template, "outputs.cacheIf { false }")
        assertContains(template, "outputs.upToDateWhen { false }")
        listOf(
            "javac.args", "javac.jvm-args", "javac.bin", "javac.workdir",
            "workspace.txt", "sources.txt", "fastpath-fresh.txt", "javac.stamp",
        ).forEach { assertContains(template, "checker-cache/$it") }

        val wrapper = template.substringAfter("project.tasks.register('checkerPass')")
        assertTrue(
            wrapper.indexOf("cached.writeJavacArtifacts()") <
                wrapper.indexOf("checkerPass failed with exit code"),
            "the wrapper must regenerate metadata even before replaying a failing exit code"
        )
        assertContains(template, "void writeJavacArtifacts()")
        assertContains(template, "new File(cacheDir, 'javac.args')")
        assertContains(template, "new File(cacheDir, 'javac.jvm-args')")
        assertContains(template, "new File(cacheDir, 'javac.bin').setText(javacExecutable.get()")
        assertContains(template, "new File(cacheDir, 'javac.workdir').setText(projectDir.canonicalPath")
        assertContains(template, "new File(cacheDir, 'workspace.txt').setText(workspaceRoot.canonicalPath")
        assertContains(template, "new File(cacheDir, 'sources.txt').setText(")
        assertContains(template, "new File(cacheDir, 'fastpath-fresh.txt').setText((fresh ? '1' : '0')")
        assertContains(template, "stamp.setLastModified(System.currentTimeMillis())")
    }

    @Test
    fun `bundled template keys the cache on stub content instead of absolute stub paths`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "Provider<String> stubSignature")
        assertContains(template, "stubSignature = stubSignatureProvider")
        assertContains(template, "java.security.MessageDigest.getInstance('SHA-256')")
        assertContains(template, "digest.update(file.bytes)")
        assertContains(
            template,
            "@org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.NONE)\n" +
                "    org.gradle.api.file.FileCollection stubFiles"
        )
        assertContains(template, "@org.gradle.api.tasks.Internal\n    List<File> orderedStubFiles")
        assertFalse("Provider<List<String>> stubArgs" in template)
        assertFalse("stubArgs = project.provider" in template)
    }

    @Test
    fun `bundled template resolves the compiler from compileJava and runs javac in the project directory`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "class CheckerJavac")
        assertContains(template, "compileTask.options.forkOptions.javaHome")
        assertContains(template, "compileTask.javaCompiler.getOrNull()")
        assertContains(template, "def javacExecutableProvider = project.provider { CheckerJavac.executablePath(project) }")
        assertContains(template, "def javacVersionProvider = project.provider { CheckerJavac.version(project) }")
        assertContains(template, "Provider<String> javacExecutable")
        assertContains(template, "Provider<String> javacVersion")
        assertContains(template, "pb.directory(projectDir)")
        // Speedups stay intact.
        assertContains(template, "-proc:only")
        assertContains(template, "-XX:TieredStopAtLevel=1")
    }

    @Test
    fun `bundled template fails the cacheable task on infrastructure failures`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "static boolean isInfrastructureFailure(int exitCode, String output)")
        assertContains(template, "if (exitCode != 0 && exitCode != 1) return true")
        assertContains(template, "OutOfMemoryError|There is insufficient memory|Killed")
        assertContains(template, "if (exitCode == 1 && !hasSourceDiagnostic(output)) return true")
        assertContains(template, "diagOut.delete()")
        assertContains(template, "codeOut.delete()")
        assertContains(template, "checkerPassCached failed before producing checker diagnostics")
        // Legitimate diagnostics are cached after normalization, not dropped.
        assertContains(template, "diagOut.setText(normalizeOutput(output, workspaceRoot), 'UTF-8')")
    }

    @Test
    fun `bundled template excludes harness providers from inherited compile semantics`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "static boolean isHarnessProvider(Object it)")
        assertContains(template, "it instanceof ModuleReadsArgumentProvider ||")
        assertContains(template, "findAll { p -> !CheckerCompileSanitizer.isHarnessProvider(p) }")
        // The module-read provider is only attached to JavaCompile tasks; the
        // checker pass is a plain task, so no name guard is needed any more.
        assertContains(template, "project.tasks.withType(JavaCompile).configureEach { compileTask ->")
        assertFalse("if (compileTask.name == 'checkerPass') return" in template)
        // The old JavaCompile sanitizer was a task action installed at graph-ready
        // time; none of that dead wiring may survive the switch to CheckerCachedTask.
        assertFalse("class CheckerCompileSanitizer implements" in template)
        assertFalse("EXTRA_PROPERTY" in template)
        assertFalse("taskGraph.whenReady" in template)
        assertFalse("CheckerCompileSanitizer.install(" in template)
        // The retained compile-semantics allowlist still covers --release/-parameters.
        assertContains(template, "'--release', '--add-exports', '--add-modules', '--limit-modules', '-encoding'")
        assertContains(template, "'--enable-preview', '-XDignore.symbol.file', '-parameters'")
    }

    @Test
    fun `bundled template writes a relative source manifest and freshness metadata for the fast path`() {
        val template = resourceText("/templates/checker.init.gradle")
        assertContains(template, "String sourcePathForManifest(File file)")
        assertContains(template, "root.relativize(path).toString().replace(File.separator, '/')")
        assertContains(template, "def sourceLines = checkerSources().collect { sourcePathForManifest(it) }")
        assertContains(template, "requiresFreshCompile = project.provider {")
        assertContains(template, "return generated || declaresProcessor || hasProcessorPath")
        assertContains(template, "def fresh = true")
        assertContains(template, "fresh = requiresFreshCompile.getOrElse(true)")
    }

    @Test
    fun `run-checker script verifies the workspace sentinel before taking the fast path`() {
        val root = Files.createTempDirectory("checker-run-workspace-sentinel").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            val ctx = context(root, workspace, BuildSection(subproject = "core"))
            writeRunCheckerScript(workspace, checker(root), ctx)
            val script = workspace.resolve("run-checker.sh").readText()

            assertContains(script, "FAST_PATH=0")
            assertContains(script, "[ -z \"\${CF_FORCE_GRADLE:-}\" ]")
            assertContains(script, "WORKSPACE_NOW=\"\$(cd \"\$SCRIPT_DIR\" && pwd -P)\"")
            assertContains(
                script,
                "[ \"\$(head -n 1 \"\$CACHE_DIR/workspace.txt\")\" = \"\$WORKSPACE_NOW\" ] || FAST_PATH=0"
            )
            assertTrue(script.indexOf("CACHE_DIR/workspace.txt") < script.indexOf("exec \"./gradlew\""), script)
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `run-checker script checks the source manifest and stamp before the fast path`() {
        val root = Files.createTempDirectory("checker-run-manifest").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            writeRunCheckerScript(workspace, checker(root), context(root, workspace, BuildSection()))
            val script = workspace.resolve("run-checker.sh").readText()

            assertContains(script, "FRESH=\"\$(head -n 1 \"\$CACHE_DIR/fastpath-fresh.txt\")\"")
            assertContains(script, "while IFS= read -r src; do")
            assertContains(script, "done < \"\$CACHE_DIR/sources.txt\"")
            assertContains(script, "[ ! -f \"\$SRC_PATH\" ]")
            assertContains(script, "/*) SRC_PATH=\"\$src\" ;;")
            assertContains(script, "*) SRC_PATH=\"\$SCRIPT_DIR/\$src\" ;;")
            assertContains(script, "\"\$FRESH\" = \"1\"")
            assertContains(script, "\"\$SRC_PATH\" -nt \"\$CACHE_DIR/javac.stamp\"")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `run-checker script falls back to Gradle for Java and non-Java source set changes`() {
        val root = Files.createTempDirectory("checker-run-fallback").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            writeRunCheckerScript(workspace, checker(root), context(root, workspace, BuildSection()))
            val script = workspace.resolve("run-checker.sh").readText()

            assertContains(script, "git -C \"\$SCRIPT_DIR\" diff --name-status HEAD")
            assertContains(script, "if [ \"\$status\" != \"M\" ]; then")
            assertContains(script, "grep -Fxq -- \"\$changed\" \"\$CACHE_DIR/sources.txt\"")
            assertContains(script, "ls-files --others --exclude-standard -- '*.java'")
            assertContains(script, "[ -z \"\$UNTRACKED_JAVA\" ] || FAST_PATH=0")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `run-checker script fast path uses the regenerated compiler and workdir`() {
        val root = Files.createTempDirectory("checker-run-fastpath-args").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            writeRunCheckerScript(workspace, checker(root), context(root, workspace, BuildSection()))
            val script = workspace.resolve("run-checker.sh").readText()

            assertContains(script, "JAVAC_BIN=\"\$(head -n 1 \"\$CACHE_DIR/javac.bin\")\"")
            assertContains(script, "done < \"\$CACHE_DIR/javac.jvm-args\"")
            assertContains(script, "cd \"\$(head -n 1 \"\$CACHE_DIR/javac.workdir\")\" || exit 1")
            assertContains(
                script,
                "exec \"\$JAVAC_BIN\" \"\${JVM_FLAGS[@]}\" \"@\$CACHE_DIR/javac.args\" \"\${EXTRA_ARGS[@]}\""
            )
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `run-checker script keeps budget redaction slot and FQDN onlyDefs behavior around the fast path`() {
        val root = Files.createTempDirectory("checker-run-invariants").toFile()
        try {
            val workspace = root.resolve("workspace").also { it.mkdirs() }
            val layout = pipeline.ports.AgentLayout(
                initScript = "/harness/checker.init.gradle",
                counterDir = "/state/checker-invocations",
                redactCommand = "/usr/bin/python3 -I /harness/redact-checker-output.py",
                checkerSlotPrelude = "echo slot",
                checkerFrameworkHome = "/opt/checker-framework",
                gradleArgs = listOf("--offline"),
                workspacePath = "/workspace",
            )
            writeRunCheckerScript(workspace, checker(root), context(root, workspace, BuildSection()), layout)
            val script = workspace.resolve("run-checker.sh").readText()

            assertContains(script, "checker invocation budget exhausted")
            assertContains(script, "COUNT_FILE=\"\$COUNT_DIR/count\"")
            assertContains(script, "exec > >(/usr/bin/python3 -I /harness/redact-checker-output.py --token '[REDACTED]') 2>&1")
            assertContains(script, "export CF_ONLY_DEFS=\"\$ONLY_DEFS\"")
            assertContains(script, "EXTRA_ARGS+=(\"-AonlyDefs=\$ONLY_DEFS\")")
            assertTrue(script.indexOf("checker invocation budget exhausted") < script.indexOf("\necho slot\n"), script)
            assertTrue(script.indexOf("\necho slot\n") < script.indexOf("exec > >("), script)
            assertTrue(script.indexOf("exec > >(") < script.indexOf("FAST_PATH=0"), script)
            assertTrue(script.indexOf("FAST_PATH=0") < script.indexOf("exec \"./gradlew\""), script)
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
