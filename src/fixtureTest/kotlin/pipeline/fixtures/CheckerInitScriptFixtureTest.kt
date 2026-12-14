package pipeline.fixtures

import java.io.File
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testkit.runner.UnexpectedBuildFailure
import pipeline.config.BuildSection
import pipeline.config.EnvironmentSection
import pipeline.config.ProjectConfig
import pipeline.db.CommitTriageUpdate
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.DatabasePort
import pipeline.runners.CheckerInitScript
import pipeline.runners.JavacRunner
import pipeline.runners.parseCheckerDiagnostics
import pipeline.stages.CheckerCategory
import pipeline.stages.CheckerConfig
import pipeline.stages.EvalVerdict
import pipeline.stages.Fqcn
import pipeline.stages.PreflightStage
import pipeline.stages.RunContext
import pipeline.stages.RunId
import pipeline.stages.writeCheckerInitScript
import pipeline.stages.writeRunCheckerScript
import pipeline.stages.writeRunCompileScript
import pipeline.util.FileOps

/**
 * Runs the real `checker.init.gradle` with Gradle TestKit on small generated
 * projects, one per build condition that broke the harness on a third-party
 * repository. Each test fails against the init script from before its fix
 * (commit 9cc12d7 for bugs 1-4).
 *
 * Every checker assertion plants ill-typed returns and requires each to be
 * reported: "the build succeeds" also holds when the checker silently did not
 * run. Projects that compile with `-Werror` supply their own checker-qual where
 * the test targets checkerPass, so that the pre-fix compile (bug 3) does not
 * fail first and hide the checkerPass behavior under test.
 *
 * The fixtures are offline: no repositories, no test framework, no toolchain.
 */
class CheckerInitScriptFixtureTest {

    // --- Bug 2: module projects --------------------------------------------

    /** Also covers bug 3 in module mode (checker-qual must be readable) and `-Xlint:-exports`. */
    @Test
    fun `module project compiles with its descriptor and the checker reports the planted error`() = fixture { p ->
        p.strictGroovyBuild()
        p.moduleInfo("module demo.app { exports demo.app; }")
        p.packageInfo()
        p.account(planted = 1)
        p.testSupport()

        val compile = p.run("compileJava", "compileTestJava")
        assertSucceeded(compile, ":compileJava", ":compileTestJava")
        assertTrue(p.dir.resolve("build/classes/java/main/module-info.class").isFile, "the descriptor must be kept")

        val checker = p.run("checkerPass")
        p.assertPlantedErrorsReported(checker)
        assertFalse("--add-modules" in checker.output, "harness module flags leaked into the checker run:\n${checker.output}")
        val args = p.cacheArgs()
        assertFalse(
            args.any { it == "--add-modules" || it.startsWith("--add-modules=") || it == "--add-reads" },
            "module-read arguments must not reach the plain classpath checker: $args",
        )
    }

    @Test
    fun `module that requires checker-qual itself still compiles and checks`() = fixture { p ->
        p.groovyBuild(
            """
            dependencies { compileOnly files('${CHECKER_QUAL.invariantSeparatorsPath}') }
            tasks.withType(JavaCompile).configureEach {
                options.compilerArgs += ['-Xlint:all,-requires-automatic', '-Werror']
            }
            """
        )
        p.moduleInfo("module demo.app { exports demo.app; requires static org.checkerframework.checker.qual; }")
        p.packageInfo()
        p.account(planted = 1)
        p.testSupport()

        assertSucceeded(p.run("compileJava", "compileTestJava"), ":compileJava", ":compileTestJava")
        p.assertPlantedErrorsReported(p.run("checkerPass"))
    }

    @Test
    fun `a harness jar that is an explicit module is rejected with a clear message`() = fixture { p ->
        p.groovyBuild("")
        p.moduleInfo("module demo.app { exports demo.app; }")
        p.account(planted = 0)

        val result = p.run("compileJava", env = mapOf("CF_EXTRA_CLASSPATH" to explicitModuleJar(p.dir.parentFile).path))
        assertEquals(TaskOutcome.FAILED, result.task(":compileJava")?.outcome, result.output)
        assertTrue("is an explicit module" in result.output, result.output)
    }

    @Test
    fun `filtered checker run via onlyDefs reports only selected class definitions`() = fixture { p ->
        p.groovyBuild("")
        p.account(planted = 1)
        p.source(
            "src/main/java/demo/app/Other.java",
            "package demo.app;\n\nimport lltas.probe.ProbeBottom;\n\n" +
                "public class Other {\n" +
                "    static @ProbeBottom Object other() { return new Object(); }\n" +
                "}\n",
        )

        val regex = "^(?:\\Qdemo.app.Account\\E)(?:\\..*)?\$"
        val checker = p.run("checkerPass", env = mapOf("CF_ONLY_DEFS" to regex))
        p.assertPlantedErrorsReported(checker)
        assertFalse("/Other.java" in checker.output, "unselected class diagnostics must be suppressed:\n${checker.output}")
    }

    // --- Bug 3: checker-qual on the main compile classpath -------------------

    @Test
    fun `strict project with a checker-qual package-info compiles against the harness checker-qual`() = fixture { p ->
        p.strictGroovyBuild()
        p.packageInfo()
        p.account(planted = 1)
        p.testSupport()

        assertSucceeded(p.run("compileJava", "compileTestJava"), ":compileJava", ":compileTestJava")
        val checker = p.run("checkerPass")
        p.assertPlantedErrorsReported(checker)
        assertFalse("warnings found and -Werror specified" in checker.output, checker.output)
    }

    /** Agrona: qualifiers alone make javac warn "Cannot find annotation method 'value()' in type 'SubtypeOf'". */
    @Test
    fun `strict project without a package-info compiles against the harness checker-qual`() = fixture { p ->
        p.strictGroovyBuild()
        p.account(planted = 0)

        val compile = p.run("compileJava")
        assertSucceeded(compile, ":compileJava")
        assertFalse("Cannot find annotation method" in compile.output, compile.output)
    }

    // --- Bug 4: checkerPass gets the checker's compiler configuration --------

    /**
     * With inherited `-Werror`, the warning "No processor claimed any of these
     * annotations" about the package-info's `@DefaultQualifier` failed
     * checkerPass and the planted error was never reported. The package-info is
     * what makes the inherited flags observable.
     */
    @Test
    fun `inherited -Werror and -Xlint do not reach checkerPass`() = fixture { p ->
        p.strictGroovyBuild(ownCheckerQual = true)
        p.packageInfo()
        p.account(planted = 1)

        assertSucceeded(p.run("compileJava"), ":compileJava")
        val checker = p.run("checkerPass")
        p.assertPlantedErrorsReported(checker)
        assertFalse("warnings found and -Werror specified" in checker.output, checker.output)
        assertFalse("No processor claimed" in checker.output, checker.output)
    }

    /** `-proc:none` in compilerArgs silently disabled the checker: the build "succeeded" with no errors. */
    @Test
    fun `proc none and other diagnostics flags from compilerArgs are dropped`() = fixture { p ->
        p.groovyBuild(
            """
            dependencies { compileOnly files('${CHECKER_QUAL.invariantSeparatorsPath}') }
            tasks.withType(JavaCompile).configureEach {
                options.compilerArgs = ['--release', '11', '-proc:none', '-Werror', '-Xlint:all', '-parameters']
            }
            """
        )
        p.account(planted = 2)

        assertSucceeded(p.run("compileJava"), ":compileJava")
        p.assertPlantedErrorsReported(p.run("checkerPass"))
    }

    /**
     * checkerPass now forks javac with -proc:only, so it no longer produces class
     * files to inspect. The retained compile semantics are asserted on the
     * regenerated build/checker-cache/javac.args instead: --release and
     * -parameters survive the sanitizer while -proc:none, -Werror and -Xlint:all
     * are dropped, and -source/-target are not added on top of --release.
     */
    @Test
    fun `--release and -parameters from compilerArgs are kept in generated javac args`() = fixture { p ->
        p.groovyBuild(
            """
            dependencies { compileOnly files('${CHECKER_QUAL.invariantSeparatorsPath}') }
            tasks.withType(JavaCompile).configureEach {
                options.compilerArgs = ['--release', '11', '-proc:none', '-Werror', '-Xlint:all', '-parameters']
            }
            """
        )
        p.account(planted = 0)

        assertSucceeded(p.run("checkerPass"), ":checkerPass")
        val args = p.cacheArgs()
        assertTrue("--release" in args, "javac.args=$args")
        assertTrue("11" in args, "javac.args=$args")
        assertTrue("-parameters" in args, "javac.args=$args")
        assertFalse("-proc:none" in args, "javac.args=$args")
        assertFalse("-Werror" in args, "javac.args=$args")
        assertFalse("-Xlint:all" in args, "javac.args=$args")
        assertFalse("-source" in args, "--release must replace -source: javac.args=$args")
        assertFalse("-target" in args, "--release must replace -target: javac.args=$args")
    }

    /** A project doFirst runs at execution time; the sanitizer must still have the last word. */
    @Test
    fun `proc none added by a project doFirst does not disable the checker`() = fixture { p ->
        p.groovyBuild("tasks.withType(JavaCompile).configureEach { doFirst { options.compilerArgs += ['-proc:none'] } }")
        p.account(planted = 1)

        p.assertPlantedErrorsReported(p.run("checkerPass"))
    }

    /**
     * Error Prone adds -Xplugin:ErrorProne through an argument provider; it is
     * dropped. A provider's --add-exports decides whether sources compile; it is
     * kept. The plugin provider stands in for Error Prone and is attached only
     * to checkerPass, because compileJava has no Error Prone on its path here.
     */
    @Test
    fun `project argument providers pass through the allowlist`() = fixture { p ->
        p.groovyBuild(
            """
            class Fixed implements org.gradle.process.CommandLineArgumentProvider {
                @org.gradle.api.tasks.Input List<String> values
                Iterable<String> asArguments() { values }
            }
            tasks.withType(JavaCompile).configureEach {
                options.compilerArgumentProviders.add(new Fixed(values: ['--add-exports', 'java.base/sun.nio.ch=ALL-UNNAMED']))
            }
            tasks.withType(JavaCompile).matching { it.name == 'checkerPass' }.configureEach {
                options.compilerArgumentProviders.add(new Fixed(values: ['-Xplugin:ErrorProne']))
            }
            """
        )
        p.account(planted = 1)
        p.source(
            "src/main/java/demo/app/Internal.java",
            "package demo.app;\nfinal class Internal {\n    static boolean direct(java.nio.ByteBuffer b) { return b instanceof sun.nio.ch.DirectBuffer; }\n}\n",
        )

        assertSucceeded(p.run("compileJava"), ":compileJava")
        val checker = p.run("checkerPass")
        p.assertPlantedErrorsReported(checker)
        assertFalse("plug-in not found" in checker.output, checker.output)
        assertFalse("is not visible" in checker.output, checker.output)
    }

    // --- Immutable or late-assigned compilerArgs (RoaringBitmap) -------------

    /** Pre-fix: "Could not create task ':checkerPass'. > java.lang.UnsupportedOperationException". */
    @Test
    fun `an immutable compilerArgs list does not break checkerPass`() = fixture { p ->
        p.kotlinBuild("tasks.withType<JavaCompile>().configureEach { options.compilerArgs = listOf(\"-Xlint:unchecked\") }")
        p.account(planted = 1)

        assertSucceeded(p.run("compileJava"), ":compileJava")
        p.assertPlantedErrorsReported(p.run("checkerPass"))
    }

    /** Pre-fix: the reassignment wiped -processor and the checker silently did not run. */
    @Test
    fun `compilerArgs reassigned after evaluation do not remove the checker`() = fixture { p ->
        p.groovyBuild("afterEvaluate { tasks.withType(JavaCompile).configureEach { options.compilerArgs = ['-Xlint:unchecked'] } }")
        p.account(planted = 1)

        p.assertPlantedErrorsReported(p.run("checkerPass"))
    }

    // --- Configuration-time safety -------------------------------------------

    /**
     * Plugins such as JavaCC realize every JavaCompile task while configuring,
     * checkerPass included. Its -Aquals validation must wait until checkerPass
     * executes, or builds that only compile fail.
     */
    @Test
    fun `realizing checkerPass during configuration does not validate the lattice`() = fixture { p ->
        p.groovyBuild("afterEvaluate { tasks.withType(JavaCompile).each { it.options.compilerArgs } }")
        p.account(planted = 0)

        assertSucceeded(p.run("compileJava", env = mapOf("CF_AQUALS" to "")), ":compileJava")
    }

    // --- Agent helper ----------------------------------------------------------

    /**
     * The application agent's run-compile.sh must compile qualifier-annotated
     * main and test sources (pre-fix it ran `./gradlew compileJava` without the
     * init script, so qualifier imports did not resolve) and must not run the
     * checker.
     */
    @Test
    fun `run-compile helper compiles annotated sources and never runs the checker`() = fixture { workspace ->
        workspace.groovyBuild("")
        workspace.account(planted = 1)
        workspace.testSupport()
        val agentLibs = workspace.dir.resolve(".agent-libs").apply { mkdirs() }
        PROBE_JAR.copyTo(agentLibs.resolve("custom-quals.jar"))
        val ctx = helperContext(workspace.dir)
        writeCheckerInitScript(workspace.dir)
        writeRunCompileScript(workspace.dir, PROBE_CHECKER, ctx)

        val home = TESTKIT_DIR.resolve("run-compile-home").apply { mkdirs() }
        home.resolve("gradle.properties").writeText("org.gradle.daemon=false\n")
        val process = ProcessBuilder("bash", workspace.dir.resolve("run-compile.sh").path)
            .directory(workspace.dir)
            .redirectErrorStream(true)
            .apply {
                environment().keys.removeIf { it in HARNESS_ENV_NAMES || it.startsWith("CF_") }
                environment()["JAVA_HOME"] = System.getProperty("java.home")
                environment()["GRADLE_USER_HOME"] = home.path
            }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
        assertTrue(workspace.dir.resolve("build/classes/java/main/demo/app/Account.class").isFile, output)
        assertTrue(workspace.dir.resolve("build/classes/java/test/demo/app/AccountSupport.class").isFile, output)
        assertFalse(workspace.dir.resolve("build/checker-classes").exists(), "the helper must not run the checker")
        assertFalse(":checkerPass" in output, output)
    }

    // --- Generated-source staleness --------------------------------------------

    /**
     * Agrona's generatePrimitiveSpecialisations declares outputs.dir but no
     * inputs, so Gradle marks it UP-TO-DATE and keeps stale generated sources
     * after a generator main source edit. The init script adds main sources as
     * inputs for JavaExec source generators (by generate* name or generated
     * source output), while unrelated JavaExec tasks stay UP-TO-DATE.
     */
    @Test
    fun `editing a main source regenerates JavaExec source generators instead of staying up to date`() = fixture { p ->
        p.groovyBuild(
            """
            def generatedDir = layout.buildDirectory.dir('generated-src')
            def specialisedDir = layout.buildDirectory.dir('generated-specialised')
            sourceSets {
                generated {
                    java.srcDir generatedDir
                    compileClasspath += sourceSets.main.runtimeClasspath
                }
                specialised {
                    java.srcDir specialisedDir
                    compileClasspath += sourceSets.main.runtimeClasspath
                }
                tools {
                    java.srcDir 'src/tools/java'
                }
            }
            tasks.register('generateDemo', JavaExec) {
                mainClass = 'demo.gen.Generator'
                classpath = sourceSets.main.runtimeClasspath
                outputs.dir generatedDir
                args 'src/main/java/demo/app/Input.java',
                    'build/generated-src/demo/app/Generated.java',
                    'Generated'
            }
            tasks.register('specialiseSources', JavaExec) {
                mainClass = 'demo.gen.Generator'
                classpath = sourceSets.main.runtimeClasspath
                outputs.dir specialisedDir
                args 'src/main/java/demo/app/Input.java',
                    'build/generated-specialised/demo/app/Specialised.java',
                    'Specialised'
            }
            tasks.register('writeOther', JavaExec) {
                mainClass = 'demo.gen.Other'
                classpath = sourceSets.tools.runtimeClasspath
                outputs.file layout.buildDirectory.file('other.txt')
            }
            """
        )
        p.source(
            "src/main/java/demo/gen/Generator.java",
            """
            package demo.gen;

            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;

            public final class Generator {
                public static void main(String[] args) throws Exception {
                    Path input = Paths.get(args[0]);
                    Path output = Paths.get(args[1]);
                    Files.createDirectories(output.getParent());
                    java.util.regex.Matcher matcher = java.util.regex.Pattern
                        .compile("VERSION_[A-Z]+").matcher(Files.readString(input));
                    if (!matcher.find()) throw new IllegalStateException("missing marker");
                    String marker = matcher.group();
                    Files.writeString(output,
                        "package demo.app;\npublic final class " + args[2] +
                            " { public static final String MARKER = \"" + marker + "\"; }\n");
                }
            }
            """.trimIndent() + "\n",
        )
        p.source(
            "src/tools/java/demo/gen/Other.java",
            """
            package demo.gen;

            import java.nio.file.Files;
            import java.nio.file.Paths;

            public final class Other {
                public static void main(String[] args) throws Exception {
                    Files.writeString(Paths.get("build/other.txt"), "other\n");
                }
            }
            """.trimIndent() + "\n",
        )
        val input = p.dir.resolve("src/main/java/demo/app/Input.java")
        input.parentFile.mkdirs()
        input.writeText("package demo.app;\nfinal class Input { static final String VERSION = \"VERSION_ONE\"; }\n")
        val generated = p.dir.resolve("build/generated-src/demo/app/Generated.java")
        val specialised = p.dir.resolve("build/generated-specialised/demo/app/Specialised.java")

        assertSucceeded(p.run("generateDemo", "specialiseSources", "writeOther"),
            ":generateDemo", ":specialiseSources", ":writeOther")
        assertTrue("VERSION_ONE" in generated.readText(), generated.readText())
        assertTrue("VERSION_ONE" in specialised.readText(), specialised.readText())

        val second = p.run("generateDemo", "specialiseSources", "writeOther")
        assertEquals(TaskOutcome.UP_TO_DATE, second.task(":generateDemo")?.outcome, second.output)
        assertEquals(TaskOutcome.UP_TO_DATE, second.task(":specialiseSources")?.outcome, second.output)
        assertEquals(TaskOutcome.UP_TO_DATE, second.task(":writeOther")?.outcome, second.output)

        input.writeText("package demo.app;\nfinal class Input { static final String VERSION = \"VERSION_TWO\"; }\n")

        val afterEdit = p.run("generateDemo", "specialiseSources", "writeOther")
        assertEquals(TaskOutcome.SUCCESS, afterEdit.task(":generateDemo")?.outcome, afterEdit.output)
        assertEquals(TaskOutcome.SUCCESS, afterEdit.task(":specialiseSources")?.outcome, afterEdit.output)
        assertTrue("VERSION_TWO" in generated.readText(), "stale generated source:\n${generated.readText()}")
        assertTrue("VERSION_TWO" in specialised.readText(), "stale generated source:\n${specialised.readText()}")
        assertEquals(
            TaskOutcome.UP_TO_DATE,
            afterEdit.task(":writeOther")?.outcome,
            "unrelated JavaExec tasks must not gain main sources as inputs:\n${afterEdit.output}",
        )
    }

    // --- Build cache -----------------------------------------------------------

    /**
     * checkerPass is `cacheIf=false` + `upToDateWhen=false`: with
     * `--build-cache` enabled, a second identical invocation must still
     * execute and print diagnostics. A FROM-CACHE/UP-TO-DATE pass prints
     * nothing and would be misread as a clean run.
     */
    @Test
    fun `checkerPass executes on every invocation even with the build cache enabled`() = fixture { p ->
        p.strictGroovyBuild()
        p.packageInfo()
        p.account(planted = 1)
        p.testSupport()

        p.assertPlantedErrorsReported(p.run("--build-cache", "checkerPass"))
        val second = p.run("--build-cache", "checkerPass")
        p.assertPlantedErrorsReported(second)
        val outcome = second.task(":checkerPass")?.outcome
        assertTrue(
            outcome != TaskOutcome.FROM_CACHE && outcome != TaskOutcome.UP_TO_DATE,
            "checkerPass must execute on the second run, outcome=$outcome:\n${second.output}",
        )
    }

    /** The Test cache guard must load and apply cleanly on a plain java project. */
    @Test
    fun `buildcache guard init script applies to a java project`() = fixture { p ->
        p.groovyBuild("")
        p.account(planted = 0)
        p.testSupport()

        val result = p.run(
            "compileJava",
            "compileTestJava",
            initScripts = listOf(INIT_SCRIPT, GUARD_SCRIPT),
        )
        assertSucceeded(result, ":compileJava", ":compileTestJava")
    }

    // --- Cross-worktree build cache ---------------------------------------------

    /**
     * With a shared local build cache, checkerPassCached restores the checker
     * result in a second worktree. Only relocatable results are cached: the
     * diagnostics are relative to the current worktree, while every fast-path
     * artifact is regenerated with the second worktree's paths.
     */
    @Test
    fun `cached checker result restores in another worktree with relocated args and relative diagnostics`() =
        twoWorktreeFixture { first, second, shared ->
            val body = "dependencies { compileOnly files('${CHECKER_QUAL.invariantSeparatorsPath}') }"
            first.groovyBuild(body, shared)
            second.groovyBuild(body, shared)
            first.account(planted = 1)
            second.account(planted = 1)

            first.assertPlantedErrorsReported(first.run("--build-cache", "checkerPass"))

            val restored = second.run("--build-cache", "checkerPass")
            assertEquals(
                TaskOutcome.FROM_CACHE,
                restored.task(":checkerPassCached")?.outcome,
                "the checker result should be restored from the shared cache:\n${restored.output}",
            )
            assertFalse(
                first.dir.path in restored.output,
                "the first worktree's absolute path leaked into cached diagnostics:\n${restored.output}",
            )
            second.assertPlantedErrorsReported(restored)
            assertTrue("checkerPass failed with exit code 1" in restored.output, restored.output)

            val args = second.cacheArgs()
            assertTrue(
                second.dir.resolve("src/main/java/demo/app/Account.java").path in args,
                "javac.args must point at the second worktree: $args",
            )
            assertFalse(first.dir.path in args, "javac.args must not point at the first worktree: $args")
            assertEquals(second.dir.canonicalPath, second.cacheFile("workspace.txt").readText().trim())
            assertEquals(second.dir.canonicalPath, second.cacheFile("javac.workdir").readText().trim())
            assertTrue(second.cacheFile("javac.bin").readText().trim().endsWith("/bin/javac"))
        }

    /** A cached non-zero exit is replayed by the uncached wrapper, which still fails the build. */
    @Test
    fun `cached failing checker result replays and still fails the wrapper`() = fixture { p ->
        p.strictGroovyBuild()
        p.account(planted = 1)

        val first = p.run("--build-cache", "checkerPass")
        p.assertPlantedErrorsReported(first)
        assertTrue("checkerPass failed with exit code 1" in first.output, first.output)

        val replay = p.run("--build-cache", "checkerPass")
        p.assertPlantedErrorsReported(replay)
        assertTrue("checkerPass failed with exit code 1" in replay.output, replay.output)
        assertEquals(
            parseCheckerDiagnostics(first.output, p.dir).map { it.lineNumber }.sorted(),
            parseCheckerDiagnostics(replay.output, p.dir).map { it.lineNumber }.sorted(),
        )
    }

    /**
     * A checker crash before diagnostics must fail the cacheable task, leaving no
     * outputs to cache and failing again on a later invocation. An unknown
     * processor makes javac fail with no source diagnostic, which the init script
     * classifies as an infrastructure failure rather than a checker result.
     */
    @Test
    fun `infrastructure failures are not cached and remain failing`() = fixture { p ->
        p.groovyBuild("")
        p.account(planted = 0)
        val env = mapOf("CF_PROCESSOR" to "lltas.probe.NoSuchProcessor")

        val first = p.run("--build-cache", "checkerPass", env = env)
        assertEquals(TaskOutcome.FAILED, first.task(":checkerPassCached")?.outcome, first.output)
        assertTrue("checkerPassCached failed before producing checker diagnostics" in first.output, first.output)
        assertFalse(p.cacheFile("diagnostics.txt").isFile, "a crash must not leave diagnostics to cache")
        assertFalse(p.cacheFile("exit-code.txt").isFile, "a crash must not leave an exit code to cache")

        val second = p.run("--build-cache", "checkerPass", env = env)
        assertEquals(TaskOutcome.FAILED, second.task(":checkerPassCached")?.outcome, second.output)
        assertFalse("BUILD SUCCESSFUL" in second.output, second.output)
    }

    // --- Stub cache inputs ------------------------------------------------------

    /** Stub content/order invalidate the key; the same content at another path restores it. */
    @Test
    fun `stub contents and order invalidate the cache while relocation does not`() =
        twoWorktreeFixture { first, second, shared ->
            val body = "dependencies { compileOnly files('${CHECKER_QUAL.invariantSeparatorsPath}') }"
            first.groovyBuild(body, shared)
            second.groovyBuild(body, shared)
            first.account(planted = 0)
            second.account(planted = 0)

            fun stubs(dirName: String): List<File> {
                val dir = first.dir.parentFile.resolve(dirName).apply { mkdirs() }
                return listOf(
                    dir.resolve("one.stub").apply { writeText("package demo.stubs;\nclass Marker1 {}\n") },
                    dir.resolve("two.stub").apply { writeText("package demo.stubs;\nclass Marker2 {}\n") },
                )
            }
            val stubsA = stubs("stubs-a")
            val stubsB = stubs("stubs-b")
            val envA = mapOf("CF_ASTUBS" to stubsA.joinToString(File.pathSeparator) { it.path })
            val envB = mapOf("CF_ASTUBS" to stubsB.joinToString(File.pathSeparator) { it.path })

            assertSucceeded(first.run("--build-cache", "checkerPass", env = envA), ":checkerPass")
            val restored = second.run("--build-cache", "checkerPass", env = envB)
            assertEquals(TaskOutcome.FROM_CACHE, restored.task(":checkerPassCached")?.outcome, restored.output)
            assertSucceeded(restored, ":checkerPass")
            assertTrue(
                second.cacheArgs().any { it.startsWith("-Astubs=") && it.contains(stubsB[0].path) },
                "javac.args must use the second worktree's stubs: ${second.cacheArgs()}",
            )

            // Changed stub content forks the key.
            stubsB[1].writeText("package demo.stubs;\nclass Marker2 { int value; }\n")
            val changed = second.run("--build-cache", "checkerPass", env = envB)
            assertEquals(TaskOutcome.SUCCESS, changed.task(":checkerPassCached")?.outcome, changed.output)

            // The same content in a different order forks the key too.
            stubsB[1].writeText("package demo.stubs;\nclass Marker2 {}\n")
            val reordered = mapOf(
                "CF_ASTUBS" to listOf(stubsB[1], stubsB[0]).joinToString(File.pathSeparator) { it.path },
            )
            val swapped = second.run("--build-cache", "checkerPass", env = reordered)
            assertEquals(TaskOutcome.SUCCESS, swapped.task(":checkerPassCached")?.outcome, swapped.output)
        }

    // --- Compiler selection -----------------------------------------------------

    /** The resolved compiler is reflected in javac.bin and participates in the cache key. */
    @Test
    fun `compiler selection is reflected in javac bin and the cache key`() =
        twoWorktreeFixture { first, second, shared ->
            val jdkA = fakeJdk(first.dir.parentFile.resolve("jdk-a"), "javac fake-A")
            val jdkB = fakeJdk(first.dir.parentFile.resolve("jdk-b"), "javac fake-B")
            fun body(home: File) = """
                dependencies { compileOnly files('${CHECKER_QUAL.invariantSeparatorsPath}') }
                compileJava {
                    options.fork = true
                    options.forkOptions.javaHome = file('${home.invariantSeparatorsPath}')
                }
            """
            first.groovyBuild(body(jdkA), shared)
            second.groovyBuild(body(jdkB), shared)
            first.account(planted = 0)
            second.account(planted = 0)

            assertSucceeded(first.run("--build-cache", "checkerPass"), ":checkerPass", ":compileJava")
            assertEquals(jdkA.resolve("bin/javac").absolutePath, first.cacheFile("javac.bin").readText().trim())

            val result = second.run("--build-cache", "checkerPass")
            assertSucceeded(result, ":checkerPass")
            assertNotEquals(TaskOutcome.FAILED, result.task(":compileJava")?.outcome, result.output)
            assertEquals(jdkB.resolve("bin/javac").absolutePath, second.cacheFile("javac.bin").readText().trim())
            assertNotEquals(
                TaskOutcome.FROM_CACHE,
                result.task(":checkerPassCached")?.outcome,
                "a different compiler identity must fork the cache key:\n${result.output}",
            )
        }

    // --- Direct javac fast path -------------------------------------------------

    /**
     * The agent helper keeps the direct javac path for a normal Java-only edit,
     * but falls back to Gradle for source-set changes, non-Java changes and a
     * foreign workspace marker. A sentinel wrapper stands in for Gradle: when it
     * is invoked it records a marker and exits 42, so a fallback is unmistakable.
     */
    @Test
    fun `direct javac fast path is used for safe edits and rejected for unsafe changes`() = fixture { p ->
        val root = p.dir.parentFile
        p.groovyBuild("")
        p.account(planted = 1)

        val marker = root.resolve("gradle-invoked")
        val sentinel = root.resolve("fake-gradle").apply {
            writeText("#!/bin/sh\necho invoked > '${marker.invariantSeparatorsPath}'\nexit 42\n")
            setExecutable(true)
        }
        val ctx = helperContext(p.dir).copy(build = BuildSection(wrapperExecutable = sentinel.path))
        writeCheckerInitScript(p.dir)
        writeRunCheckerScript(p.dir, PROBE_CHECKER, ctx)
        // Commit the helper too: the subcases use git clean, which would delete an untracked script.
        p.gitInitCommit()

        // checkerPass fails on the planted return, but still regenerates the fast-path artifacts.
        p.run("checkerPass")
        assertTrue(p.cacheFile("javac.args").isFile, "checkerPass must write javac.args")

        fun runAgent(): Pair<Int, String> {
            marker.delete()
            return runCheckerScript(p.dir)
        }

        val account = p.dir.resolve("src/main/java/demo/app/Account.java")

        // Safe: a modified, still-present tracked Java source listed in sources.txt.
        account.writeText(account.readText() + "\n// comment\n")
        var (code, out) = runAgent()
        assertFalse(marker.isFile, "a Java-only edit must use the fast path:\n$out")
        assertEquals(1, code, "the fast path must report the planted error:\n$out")
        assertTrue("error:" in out, out)
        git(p.dir, "checkout", "--", "src/main/java/demo/app/Account.java")
        touchStamp(p)

        // Deleted Java source.
        account.delete()
        val (deletedCode, deletedOut) = runAgent()
        assertEquals(42, deletedCode, "a deleted source must fall back:\n$deletedOut")
        git(p.dir, "checkout", "--", "src/main/java/demo/app/Account.java")
        touchStamp(p)

        // Renamed Java source.
        git(p.dir, "mv", "src/main/java/demo/app/Account.java", "src/main/java/demo/app/Renamed.java")
        val (renamedCode, renamedOut) = runAgent()
        assertEquals(42, renamedCode, "a renamed source must fall back:\n$renamedOut")
        git(p.dir, "reset", "--hard", "HEAD")
        git(p.dir, "clean", "-fd")
        touchStamp(p)

        // Untracked Java source.
        p.source("src/main/java/demo/app/Untracked.java", "package demo.app; class Untracked {}\n")
        val (untrackedCode, untrackedOut) = runAgent()
        assertEquals(42, untrackedCode, "an untracked Java file must fall back:\n$untrackedOut")
        git(p.dir, "clean", "-fd")
        touchStamp(p)

        // Newly added (staged) Java source.
        p.source("src/main/java/demo/app/Added.java", "package demo.app; class Added {}\n")
        git(p.dir, "add", "src/main/java/demo/app/Added.java")
        val (addedCode, addedOut) = runAgent()
        assertEquals(42, addedCode, "an added Java file must fall back:\n$addedOut")
        git(p.dir, "reset", "--hard", "HEAD")
        git(p.dir, "clean", "-fd")
        touchStamp(p)

        // Tracked non-Java change that affects build configuration.
        val buildFile = p.dir.resolve("build.gradle")
        buildFile.writeText(buildFile.readText() + "\n// config change\n")
        val (nonJavaCode, nonJavaOut) = runAgent()
        assertEquals(42, nonJavaCode, "a non-Java change must fall back:\n$nonJavaOut")
        git(p.dir, "checkout", "--", "build.gradle")
        touchStamp(p)

        // Foreign workspace marker.
        p.cacheFile("workspace.txt").writeText(root.resolve("elsewhere").canonicalPath + "\n")
        val (sentinelCode, sentinelOut) = runAgent()
        assertEquals(42, sentinelCode, "a foreign workspace sentinel must fall back:\n$sentinelOut")
    }

    /** Projects with generated sources or annotation processors require a fresh compile. */
    @Test
    fun `fast path falls back when annotation processors require freshness`() = fixture { p ->
        val root = p.dir.parentFile
        p.groovyBuild(
            """
            dependencies {
                compileOnly files('${CHECKER_QUAL.invariantSeparatorsPath}')
                annotationProcessor files('${CHECKER_QUAL.invariantSeparatorsPath}')
            }
            """
        )
        p.account(planted = 0)
        p.gitInitCommit()

        val marker = root.resolve("gradle-invoked")
        val sentinel = root.resolve("fake-gradle").apply {
            writeText("#!/bin/sh\necho invoked > '${marker.invariantSeparatorsPath}'\nexit 42\n")
            setExecutable(true)
        }
        val ctx = helperContext(p.dir).copy(build = BuildSection(wrapperExecutable = sentinel.path))
        writeCheckerInitScript(p.dir)
        writeRunCheckerScript(p.dir, PROBE_CHECKER, ctx)

        assertSucceeded(p.run("checkerPass"), ":checkerPass")
        assertEquals("1", p.cacheFile("fastpath-fresh.txt").readText().trim())

        // With no source change the direct path is still usable.
        marker.delete()
        var (code, out) = runCheckerScript(p.dir)
        assertFalse(marker.isFile, "an unchanged project should use the fast path:\n$out")
        assertEquals(0, code, out)

        // A source newer than the cache stamp must force a fresh Gradle compile.
        p.dir.resolve("src/main/java/demo/app/Account.java")
            .setLastModified(System.currentTimeMillis() + 10_000)
        marker.delete()
        val (staleCode, staleOut) = runCheckerScript(p.dir)
        assertEquals(42, staleCode, "a stale source must fall back:\n$staleOut")
        assertTrue(marker.isFile, staleOut)
    }

    // --- Fixture support -------------------------------------------------------

    private class Project(val dir: File) {
        private var plantedLines: List<Int> = emptyList()

        fun source(path: String, text: String) {
            dir.resolve(path).apply { parentFile.mkdirs() }.writeText(text)
        }

        fun groovyBuild(body: String, buildCacheDir: File? = null) {
            val settings = buildString {
                append("rootProject.name = 'fixture'\n")
                if (buildCacheDir != null) {
                    append("buildCache { local { directory = new File('${buildCacheDir.invariantSeparatorsPath}') } }\n")
                }
            }
            source("settings.gradle", settings)
            source("build.gradle", "plugins { id 'java' }\n${body.trimIndent()}\n")
        }

        fun kotlinBuild(body: String) {
            source("settings.gradle.kts", "rootProject.name = \"fixture\"\n")
            source("build.gradle.kts", "plugins { java }\n${body.trimIndent()}\n")
        }

        /** `-Xlint:all -Werror` on every compile task, as Agrona configures it. */
        fun strictGroovyBuild(ownCheckerQual: Boolean = false) = groovyBuild(
            (if (ownCheckerQual) "dependencies { compileOnly files('${CHECKER_QUAL.invariantSeparatorsPath}') }\n" else "") +
                "tasks.withType(JavaCompile).configureEach { options.compilerArgs += ['-Xlint:all', '-Werror'] }"
        )

        fun moduleInfo(text: String) = source("src/main/java/module-info.java", "$text\n")

        fun packageInfo() = source(
            "src/main/java/demo/app/package-info.java",
            """
            @DefaultQualifier(value = ProbeTop.class, locations = TypeUseLocation.FIELD)
            package demo.app;

            import lltas.probe.ProbeTop;
            import org.checkerframework.framework.qual.DefaultQualifier;
            import org.checkerframework.framework.qual.TypeUseLocation;
            """.trimIndent() + "\n",
        )

        /** A public API carrying a qualifier, plus [planted] ill-typed returns. */
        fun account(planted: Int) {
            val lines = mutableListOf(
                "package demo.app;",
                "",
                "import lltas.probe.ProbeBottom;",
                "import lltas.probe.ProbeTop;",
                "",
                "public class Account {",
                "    public Account() {}",
                "",
                "    public @ProbeTop String id(@ProbeTop String value) {",
                "        return value;",
                "    }",
            )
            val planted = (0 until planted).map { i ->
                lines += "    static @ProbeBottom Object planted$i() { return new Object(); }"
                lines.size
            }
            lines += "}"
            plantedLines = planted
            source("src/main/java/demo/app/Account.java", lines.joinToString("\n") + "\n")
        }

        /** Test sources that use the qualifiers, so compileTestJava proves they resolve there too. */
        fun testSupport() = source(
            "src/test/java/demo/app/AccountSupport.java",
            "package demo.app;\n\nimport lltas.probe.ProbeTop;\n\nfinal class AccountSupport {\n" +
                "    static @ProbeTop String id(@ProbeTop String value) { return new Account().id(value); }\n}\n",
        )

        fun cacheDir() = dir.resolve("build/checker-cache")

        fun cacheFile(name: String) = cacheDir().resolve(name)

        fun cacheArgs(): List<String> = cacheFile("javac.args").readLines()

        /** Makes the tree a clean git checkout, as the agent workspace is before the fast path runs. */
        fun gitInitCommit() {
            source(".gitignore", "build/\n")
            git(dir, "init", "-q")
            git(dir, "add", "-A")
            git(
                dir, "-c", "user.name=Fixture", "-c", "user.email=fixture@localhost",
                "commit", "-q", "-m", "baseline",
            )
        }

        fun run(
            vararg tasks: String,
            env: Map<String, String> = emptyMap(),
            initScripts: List<File> = listOf(INIT_SCRIPT),
        ): BuildResult {
            val runner = GradleRunner.create()
                .withProjectDir(dir)
                .withTestKitDir(TESTKIT_DIR)
                .withEnvironment(fixtureEnvironment() + env)
                .withArguments(
                    listOf("--console=plain", "--stacktrace") +
                        initScripts.flatMap { listOf("--init-script", it.path) } + tasks
                )
            return try {
                runner.build()
            } catch (failure: UnexpectedBuildFailure) {
                failure.buildResult
            }
        }

        /** Every planted return, and nothing else, is reported as an error. */
        fun assertPlantedErrorsReported(result: BuildResult) {
            val errors = parseCheckerDiagnostics(result.output).filter { it.severity == "error" }
            val reported = errors.filter { it.filePath.endsWith("/Account.java") && it.errorCategory == "return" }
                .map { it.lineNumber }.sorted()
            assertEquals(plantedLines, reported, "planted errors at $plantedLines, got:\n${result.output}")
            assertEquals(plantedLines.size, errors.size, "unexpected extra errors:\n${result.output}")
            assertTrue(result.output.contains(":checkerPass"), "checkerPass must have run:\n${result.output}")
        }
    }

    private fun assertSucceeded(result: BuildResult, vararg tasks: String) {
        tasks.forEach { task ->
            assertEquals(TaskOutcome.SUCCESS, result.task(task)?.outcome, "$task:\n${result.output}")
        }
    }

    private fun fixture(block: (Project) -> Unit) {
        val root = Files.createTempDirectory("init-script-fixture").toFile()
        try {
            block(Project(root.resolve("project").apply { mkdirs() }))
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    /** Two identical projects with a shared local build cache, as separate worktrees are. */
    private fun twoWorktreeFixture(block: (Project, Project, File) -> Unit) {
        val root = Files.createTempDirectory("init-script-worktrees").toFile()
        try {
            block(
                Project(root.resolve("first").apply { mkdirs() }),
                Project(root.resolve("second").apply { mkdirs() }),
                root.resolve("shared-cache"),
            )
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    /** Marks the cache stamp as fresh so only the change under test affects the fast path. */
    private fun touchStamp(p: Project) {
        p.cacheFile("javac.stamp").setLastModified(System.currentTimeMillis())
    }

    /** A fake JDK whose javac delegates to the real one but reports a distinct version. */
    private fun fakeJdk(dir: File, versionLine: String): File {
        val home = System.getProperty("java.home")
        val bin = dir.resolve("bin").apply { mkdirs() }
        val javac = bin.resolve("javac")
        javac.writeText(
            listOf(
                "#!/bin/sh",
                "if [ \"${'$'}1\" = \"-version\" ]; then echo '$versionLine'; exit 0; fi",
                "exec \"${File(home, "bin/javac").path}\" \"${'$'}@\"",
                "",
            ).joinToString("\n"),
        )
        javac.setExecutable(true)
        // Gradle probes a specific javaHome via bin/java before using its javac.
        val java = bin.resolve("java").apply {
            writeText("#!/bin/sh\nexec \"${File(home, "bin/java").path}\" \"${'$'}@\"\n")
            setExecutable(true)
        }
        check(java.isFile)
        return dir
    }

    /** Runs the agent helper exactly as an agent would: harness env, no CF_FORCE_GRADLE. */
    private fun runCheckerScript(workspace: File): Pair<Int, String> {
        val proc = ProcessBuilder("bash", workspace.resolve("run-checker.sh").path)
            .directory(workspace)
            .redirectErrorStream(true)
            .apply {
                environment().keys.removeIf { it.startsWith("CF_") || it in HARNESS_ENV_NAMES }
                environment().putAll(fixtureEnvironment())
                environment()["JAVA_HOME"] = System.getProperty("java.home")
            }
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        return proc.waitFor() to output
    }

    /** A jar with a `module-info.class`, built with the system compiler. */
    private fun explicitModuleJar(dir: File): File {
        val src = dir.resolve("explicit-src").apply { mkdirs() }
        val out = dir.resolve("explicit-classes").apply { mkdirs() }
        val info = src.resolve("module-info.java").apply { writeText("module explicit.mod { exports explicit; }\n") }
        val type = src.resolve("explicit/Thing.java").apply { parentFile.mkdirs(); writeText("package explicit; public class Thing {}\n") }
        val compiler = ToolProvider.getSystemJavaCompiler()
        check(compiler.run(null, null, null, "--release", "11", "-d", out.path, info.path, type.path) == 0)
        val jar = dir.resolve("explicit.jar")
        JarOutputStream(jar.outputStream()).use { zip ->
            out.walkTopDown().filter { it.isFile }.forEach { file ->
                zip.putNextEntry(JarEntry(file.relativeTo(out).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return jar
    }

    private fun helperContext(workspace: File) = RunContext(
        config = ProjectConfig(environment = EnvironmentSection(checkerFrameworkHome = CF_HOME.path)),
        build = BuildSection(wrapperExecutable = File(GRADLE_HOME, "bin/gradle").path),
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("run-compile-fixture"),
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = workspace,
        casDir = workspace,
        worktreeDir = workspace,
        agentWorkspaceDir = workspace.parentFile,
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
            internalAttemptNumber: Int?
        ): List<pipeline.db.DiscardedAttemptRecord> = emptyList()
    }

    companion object {
        private val CF_HOME = File(requireNotNull(System.getProperty("lltas.checkerFrameworkHome")))
        private val CHECKER_QUAL = CF_HOME.resolve("checker/dist/checker-qual.jar")
        private val TESTKIT_DIR = File(requireNotNull(System.getProperty("lltas.testKitDir")))
        private val GRADLE_HOME = File(requireNotNull(System.getProperty("lltas.gradleHome")))
        private val HARNESS_ENV_NAMES = setOf("CHECKERFRAMEWORK_HOME", "CUSTOM_QUAL_JAR_PATH", "GUARDRAILS_MODE")

        private fun git(dir: File, vararg args: String): String {
            val proc = ProcessBuilder(listOf("git", "-C", dir.path) + args)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().readText()
            check(proc.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
            return output
        }

        private val HARNESS_DIR: File by lazy { Files.createTempDirectory("init-script-harness").toFile() }

        /** The bundled template, outside every fixture project, as the harness renders it. */
        private val INIT_SCRIPT: File by lazy { CheckerInitScript.writeTo(HARNESS_DIR.resolve("init")) }

        /** The bundled build-cache guard template, rendered as the harness renders it. */
        private val GUARD_SCRIPT: File by lazy { CheckerInitScript.writeGuardTo(HARNESS_DIR.resolve("guard")) }

        /** The preflight probe lattice, compiled the way production compiles qualifiers (--release 8). */
        private val PROBE_JAR: File by lazy {
            val src = HARNESS_DIR.resolve("probe-src/lltas/probe").apply { mkdirs() }
            val sources = listOf("ProbeTop.java", "ProbeBottom.java").map { name ->
                src.resolve(name).apply { writeText(PreflightStage.template(name)) }
            }
            val jar = HARNESS_DIR.resolve("probe-quals.jar")
            val result = JavacRunner().compileAndPackageJar(sources, jar, listOf(CHECKER_QUAL))
            check(result.success) { "probe lattice: ${result.diagnostics}" }
            jar
        }

        private val PROBE_CHECKER: CheckerConfig by lazy {
            CheckerConfig(
                customQualsJar = PROBE_JAR,
                processor = PreflightStage.SUBTYPING_CHECKER,
                checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
                qualifierClassNames = listOf(Fqcn("lltas.probe.ProbeTop"), Fqcn("lltas.probe.ProbeBottom")),
            )
        }

        /** The ambient environment without harness settings, plus the harness's own. */
        private fun fixtureEnvironment(): Map<String, String> =
            System.getenv().filterKeys { it !in HARNESS_ENV_NAMES && !it.startsWith("CF_") } + mapOf(
                "CHECKERFRAMEWORK_HOME" to CF_HOME.path,
                "CUSTOM_QUAL_JAR_PATH" to PROBE_JAR.path,
                "CF_PROCESSOR" to PreflightStage.SUBTYPING_CHECKER,
                "CF_AQUALS" to "lltas.probe.ProbeTop,lltas.probe.ProbeBottom",
                "CF_CHECKER_CATEGORY" to "custom_qualifier_hierarchy",
                "CF_SOURCE_COMPATIBILITY" to "17",
                "CF_TARGET_COMPATIBILITY" to "17",
                "GUARDRAILS_MODE" to "lenient",
                // checkerPass forks with a 4g heap by default.
                "CF_FORK_MAX_HEAP" to "1g",
            )
    }
}
