package pipeline.runners

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.ports.TestStatus
import pipeline.stages.CheckerCategory
import pipeline.stages.CheckerConfig
import pipeline.stages.Fqcn
import pipeline.stages.GuardrailsMode
import pipeline.stages.TestCoordinate
import pipeline.util.FileOps
import pipeline.util.Git

/**
 * Regression tests for the project-qualified Gradle invocation.
 *
 * An empty `subproject` must mean exactly the root project: CMSX includes a
 * `:regression` subproject, and an unqualified `test --tests ...` fans out
 * there, finds no matching tests, and exits non-zero even when the root
 * regression test passed.
 */
class GradleBuildRunnerTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { dir ->
            FakeGradle.install(dir)
        }

    private fun runner(build: BuildSection = BuildSection()): GradleBuildRunner =
        GradleBuildRunner(ProjectConfig(), build, "17", "17")

    @Test
    fun `empty subproject runs root-qualified cleanTest and test tasks`() = runBlocking {
        val dir = tempDir("gradle-runner-root")
        try {
            val result = runner().runTests(
                dir,
                testFilter = TestCoordinate(Fqcn("example.Sample"), "works")
            )
            val args = FakeGradle.args(dir)
            assertTrue(":cleanTest" in args, "cleanTest must be root-qualified: $args")
            assertTrue(":test" in args, "test must be root-qualified: $args")
            assertFalse("test" in args, "unqualified `test` would fan out to subprojects: $args")
            assertFalse("cleanTest" in args, "unqualified `cleanTest` would fan out to subprojects: $args")
            assertTrue("--tests" in args, "filter flag must be present: $args")
            assertTrue("example.Sample.works" in args, "filter must be present: $args")

            assertTrue(result.success, "a passing root test run must succeed: exit=${result.exitCode} ${result.output}")
            assertEquals(0, result.exitCode)
            assertEquals(1, result.testsFound)
            assertEquals(1, result.outcomes.count { it.status == TestStatus.PASSED })
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `explicit subproject still qualifies both tasks`() = runBlocking {
        val dir = tempDir("gradle-runner-subproject")
        try {
            runner(BuildSection(subproject = "module")).runTests(dir, testFilter = null)
            val args = FakeGradle.args(dir)
            assertTrue(":module:cleanTest" in args, "got: $args")
            assertTrue(":module:test" in args, "got: $args")
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `compile task is root-qualified too`() = runBlocking {
        val dir = tempDir("gradle-runner-compile")
        try {
            val result = runner().compile(dir, checker = null)
            assertTrue(result.success, "fake compile must succeed: ${result.output}")
            assertTrue(":compileJava" in FakeGradle.args(dir), "got: ${FakeGradle.args(dir)}")
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    /**
     * Compile and test builds inject the init script, which registers
     * checkerPass; plugins such as JavaCC configure it even when only
     * compileJava runs. They must carry the synthesized lattice, not a static
     * config value (formerly `checker.quals: []`).
     */
    @Test
    fun `compile and test pass the lattice qualifiers to the init script`() = runBlocking {
        val dir = tempDir("gradle-runner-checker-env")
        try {
            File(dir, "gradlew").writeText(
                """
                #!/usr/bin/env bash
                printf '%s\n' "${'$'}CF_AQUALS" "${'$'}CF_CHECKER_CATEGORY" "${'$'}CF_PROCESSOR" "${'$'}CUSTOM_QUAL_JAR_PATH" >> "${'$'}PWD/env.txt"
                printf '%s\n' "${'$'}@" > "${'$'}PWD/args.txt"
                exit 0
                """.trimIndent() + "\n"
            )
            val jar = File(dir, "lattice/custom-quals.jar")
            val checker = CheckerConfig(
                customQualsJar = jar,
                processor = "org.checkerframework.common.subtyping.SubtypingChecker",
                checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
                qualifierClassNames = listOf(Fqcn("q.IndexKind"), Fqcn("q.IndexKindBottom"))
            )

            runner().compile(dir, checker = checker)
            assertTrue("--init-script" in FakeGradle.args(dir), "compile must inject the init script")
            runner().runTests(dir, testFilter = null, checker = checker)
            assertTrue("--init-script" in FakeGradle.args(dir), "test must inject the init script")

            val expected = listOf(
                "q.IndexKind,q.IndexKindBottom",
                "custom_qualifier_hierarchy",
                "org.checkerframework.common.subtyping.SubtypingChecker",
                jar.absolutePath,
            )
            assertEquals(expected + expected, File(dir, "env.txt").readLines())
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `xml without a zero exit code is not reported as success`() = runBlocking {
        val dir = tempDir("gradle-runner-failure")
        try {
            File(dir, "gradlew").writeText(
                FakeGradle.script(exitCode = 1)
            )
            val result = runner().runTests(dir, testFilter = null)
            assertEquals(1, result.exitCode)
            assertEquals(1, result.testsFound, "the stale/passing XML is still parsed for forensics")
            assertFalse(result.success, "a non-zero Gradle exit must not be masked by the presence of XML")
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    /**
     * A `--tests` filter that matches nothing (here: a coordinate naming an
     * abstract test class) fails the build without writing JUnit XML. That is
     * a no-tests-found outcome, not a compile failure; mislabelling it made
     * triage discard agrona-readline-unsigned as TEST_COMPILATION_FAILURE.
     */
    @Test
    fun `no tests found for the filter is not a compile failure`() = runBlocking {
        val dir = tempDir("gradle-runner-no-tests")
        try {
            File(dir, "gradlew").writeText(
                """
                #!/usr/bin/env bash
                echo "> Task :agrona:compileTestJava"
                echo "> Task :agrona:test FAILED"
                echo "* What went wrong:"
                echo "Execution failed for task ':agrona:test'."
                echo "> No tests found for given includes: [org.agrona.io.DirectBufferDataInputTest.m](--tests filter)"
                exit 1
                """.trimIndent() + "\n"
            )
            val result = runner().runTests(
                dir,
                testFilter = TestCoordinate(Fqcn("org.agrona.io.DirectBufferDataInputTest"), "m")
            )
            assertFalse(result.success)
            assertFalse(result.compileFailed, "no-tests-found must not be reported as a compile failure")
            assertEquals(0, result.testsFound)
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `a real test compile failure is still reported as one`() = runBlocking {
        val dir = tempDir("gradle-runner-compile-failure")
        try {
            File(dir, "gradlew").writeText(
                """
                #!/usr/bin/env bash
                echo "Foo.java:3: error: cannot find symbol"
                echo "> Task :compileTestJava FAILED"
                echo "Compilation failed; see the compiler error output for details."
                exit 1
                """.trimIndent() + "\n"
            )
            val result = runner().runTests(dir, testFilter = TestCoordinate(Fqcn("example.Sample"), "works"))
            assertTrue(result.compileFailed, "a compile failure must be reported: ${result.output}")
            assertEquals(0, result.testsFound)
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `compile markers take precedence over the no-tests message`() {
        val both = "Compilation failed\nNo tests found for given includes: [x.Y.z]"
        assertTrue(isTestCompileFailure(exitCode = 1, noXml = true, output = both))
        assertFalse(isTestCompileFailure(exitCode = 1, noXml = true, output = "No tests found for given includes: [x.Y.z]"))
        assertTrue(isTestCompileFailure(exitCode = 1, noXml = true, output = "BUILD FAILED"), "no XML and no explanation stays a compile failure")
        assertFalse(isTestCompileFailure(exitCode = 0, noXml = true, output = "Compilation failed"), "a zero exit is never a failure")
    }

    @Test
    fun `no settings-related CLI flag is added and core flags stay pinned`() = runBlocking {
        val dir = tempDir("gradle-runner-args")
        try {
            runner().compile(dir, checker = null)
            val args = FakeGradle.args(dir)
            assertTrue("--console=plain" in args, "got: $args")
            assertTrue("--stacktrace" in args, "got: $args")
            assertTrue("--no-watch-fs" in args, "got: $args")
            val settingsFlags = setOf("-c", "-u", "--settings-file", "--no-search-parents", "-Dorg.gradle.settings.file")
            assertFalse(args.any { settingsFlags.contains(it) || it.startsWith("-c=") || it.startsWith("--settings-file=") },
                "settings isolation must be a real file in the worktree, not a wrapper flag: $args")
            assertFalse(args.any { it.startsWith("-Dorg.gradle.settings.file=") }, "got: $args")

            runner().runTests(dir, testFilter = null)
            val testArgs = FakeGradle.args(dir)
            assertTrue("--console=plain" in testArgs && "--stacktrace" in testArgs && "--no-watch-fs" in testArgs)
            assertFalse(testArgs.any { settingsFlags.contains(it) }, "got: $testArgs")
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    /**
     * The build cache is enabled centrally so identical compile inputs in fresh
     * worktrees restore FROM-CACHE. Test/checkerPass tasks are excluded
     * per-task by the init scripts (`cacheIf=false`), never by disabling the
     * cache for the whole invocation.
     */
    @Test
    fun `compile test and checker invocations enable the build cache`() = runBlocking {
        val dir = tempDir("gradle-runner-build-cache")
        try {
            runner().compile(dir, checker = null)
            val compileArgs = FakeGradle.args(dir)
            assertTrue("--build-cache" in compileArgs, "got: $compileArgs")
            assertFalse("--no-build-cache" in compileArgs, "got: $compileArgs")

            runner().runTests(dir, testFilter = null)
            val testArgs = FakeGradle.args(dir)
            assertTrue("--build-cache" in testArgs, "got: $testArgs")
            assertFalse("--no-build-cache" in testArgs, "got: $testArgs")
            val initScripts = testArgs.zipWithNext()
                .filter { it.first == "--init-script" }
                .map { it.second }
            val guard = initScripts.singleOrNull { it.endsWith("buildcache-guard.init.gradle") }
            assertTrue(guard != null, "test runs must attach the cache guard init script: $testArgs")
            val guardFile = File(guard)
            assertTrue(guardFile.isAbsolute && guardFile.isFile, "guard script must exist at an absolute path: $guard")
            assertEquals(".pipeline-init", guardFile.parentFile.name)
            assertFalse(guardFile.absolutePath.startsWith(dir.absolutePath + File.separator),
                "guard script must live outside the worktree: $guard")

            runner().runChecker(
                worktreeDir = dir,
                checkerHome = File(dir, "checker-home"),
                customQualsJar = File(dir, "quals.jar"),
                processor = "org.checkerframework.common.subtyping.SubtypingChecker",
                quals = emptyList(),
                checkerCategory = CheckerCategory.BUILTIN_CHECKER,
                guardrailsMode = GuardrailsMode.DISABLED
            )
            val checkerArgs = FakeGradle.args(dir)
            assertTrue("--build-cache" in checkerArgs, "got: $checkerArgs")
            assertFalse("--no-build-cache" in checkerArgs, "got: $checkerArgs")
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `an explicit no-build-cache opt-out is respected without a contradictory flag`() = runBlocking {
        val dir = tempDir("gradle-runner-no-build-cache")
        try {
            val preflightStyle = GradleBuildRunner(
                ProjectConfig(), BuildSection(), "17", "17",
                extraGradleArgs = listOf("--no-build-cache")
            )
            preflightStyle.compile(dir, checker = null)
            val args = FakeGradle.args(dir)
            assertTrue("--no-build-cache" in args, "got: $args")
            assertFalse("--build-cache" in args, "contradictory cache flags must never appear together: $args")
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `checker task and absolute init script outside the worktree stay pinned`() = runBlocking {
        val dir = tempDir("gradle-runner-checker-args")
        try {
            runner().runChecker(
                worktreeDir = dir,
                checkerHome = File(dir, "checker-home"),
                customQualsJar = File(dir, "quals.jar"),
                processor = "org.checkerframework.common.subtyping.SubtypingChecker",
                quals = emptyList(),
                checkerCategory = CheckerCategory.BUILTIN_CHECKER,
                guardrailsMode = GuardrailsMode.DISABLED
            )
            val args = FakeGradle.args(dir)
            assertTrue(":checkerPass" in args, "got: $args")
            assertTrue("--console=plain" in args && "--stacktrace" in args && "--no-watch-fs" in args)
            val index = args.indexOf("--init-script")
            assertTrue(index >= 0 && index + 1 < args.size, "init script must be passed: $args")
            val script = File(args[index + 1])
            assertTrue(script.isAbsolute, "init script path must be absolute: $args")
            assertEquals(File(dir.absoluteFile.parentFile, ".pipeline-init"), script.parentFile)
            assertFalse(script.absolutePath.startsWith(dir.absolutePath + File.separator),
                "init script must live outside the worktree: $args")
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    private fun checkerEnvFor(
        customQualsJar: File,
        astubs: List<File> = emptyList()
    ): Map<String, String> = runner().checkerEnv(
        processor = "org.checkerframework.common.subtyping.SubtypingChecker",
        quals = listOf(Fqcn("q.IndexKind")),
        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
        guardrailsMode = GuardrailsMode.LENIENT,
        customQualsJar = customQualsJar,
        extraClasspath = emptyList(),
        astubs = astubs
    )

    @Test
    fun `checkerEnv exports non-empty stub paths as CF_ASTUBS`() {
        val first = File("/harness/run_1/boundary.astub")
        val second = File("/harness/run_2/boundary.astub")
        val env = checkerEnvFor(File("/harness/quals.jar"), listOf(first, second))
        assertEquals(
            listOf(first.absolutePath, second.absolutePath).joinToString(File.pathSeparator),
            env["CF_ASTUBS"]
        )
    }

    @Test
    fun `checkerEnv leaves CF_ASTUBS unset without stubs`() {
        val env = checkerEnvFor(File("/harness/quals.jar"))
        assertFalse("CF_ASTUBS" in env, "no stub must mean no env var: $env")
    }

    @Test
    fun `buildMounts mounts stub paths read-only`() {
        val worktree = Files.createTempDirectory("gradle-mounts-stub").toFile()
        try {
            val first = File(worktree.parentFile, "stubs/run_1/boundary.astub")
            val second = File("/harness/stubs/run_2/boundary.astub")
            val mounts = buildMounts(
                worktree,
                emptyList(),
                mapOf("CF_ASTUBS" to listOf(first, second).joinToString(File.pathSeparator))
            )
            val stubPaths = setOf(first.absoluteFile, second.absoluteFile)
            val stubMounts = mounts.filter { it.path.absoluteFile in stubPaths }
            assertEquals(2, stubMounts.size, "each stub must be mounted: $mounts")
            assertTrue(stubMounts.all { it.readOnly }, "stub mounts must be read-only: $mounts")
        } finally {
            FileOps.deleteRecursively(worktree)
        }
    }

    @Test
    fun `buildMounts ignores blank stub entries such as a double colon`() {
        val worktree = Files.createTempDirectory("gradle-mounts-blank").toFile()
        try {
            val mounts = buildMounts(worktree, emptyList(), mapOf("CF_ASTUBS" to "::"))
            assertEquals(1, mounts.size, "only the worktree may be mounted: $mounts")
            assertEquals(worktree.absoluteFile, mounts.single().path.absoluteFile)
            assertFalse(mounts.single().readOnly, "the worktree itself stays writable")
        } finally {
            FileOps.deleteRecursively(worktree)
        }
    }

    /**
     * Blocker test: application/repair/verification run `git clean -fdx`, which
     * deletes the ignored stub. Every Gradle entry point must re-create it
     * before invoking the wrapper. Unlike tempDir()/FakeGradle.install(), this
     * fixture is a real Git repo with a committed wrapper, so git clean and
     * git check-ignore behave as they do in production.
     */
    @Test
    fun `compile, runTests and runChecker re-create the stub after git clean`() = runBlocking {
        val root = Files.createTempDirectory("gradle-runner-clean-stub").toFile()
        try {
            val worktree = gitWorktreeWithRecordingWrapper(root)
            val stub = File(worktree, "settings.gradle")
            assertTrue(stub.isFile, "creation-time helper should have written the stub")

            suspend fun assertRestoredAfterClean(invoke: suspend () -> Unit) {
                assertEquals(0, Git.run(worktree, "clean", "-fdx").exitCode)
                assertFalse(stub.exists(), "git clean -fdx must delete the ignored stub")
                invoke()
                assertEquals(
                    listOf("present", "ignored"),
                    stubState(worktree),
                    "stub must exist and be ignored at the moment the wrapper runs"
                )
            }

            assertRestoredAfterClean { runner().compile(worktree, checker = null) }
            assertRestoredAfterClean { runner().runTests(worktree, testFilter = null) }
            assertRestoredAfterClean {
                runner().runChecker(
                    worktreeDir = worktree,
                    checkerHome = File(root, "checker-home"),
                    customQualsJar = File(root, "quals.jar"),
                    processor = "org.checkerframework.common.subtyping.SubtypingChecker",
                    quals = emptyList(),
                    checkerCategory = CheckerCategory.BUILTIN_CHECKER,
                    guardrailsMode = GuardrailsMode.DISABLED
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun stubState(worktree: File): List<String> =
        File(worktree, "stub-state.txt").takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() } ?: emptyList()

    /** Real Git mirror + linked worktree whose committed wrapper records stub state on each invocation. */
    private fun gitWorktreeWithRecordingWrapper(root: File): File {
        val source = File(root, "source").apply { mkdirs() }
        fun git(vararg args: String) {
            val result = Git.run(source, *args)
            assertEquals(0, result.exitCode, "${args.joinToString(" ")}: ${result.output}")
        }
        git("init", "-q")
        git("config", "user.email", "test@example.com")
        git("config", "user.name", "Test")
        File(source, "build.gradle").writeText("plugins { id 'java' }\n")
        File(source, "gradlew").writeText(RECORDING_WRAPPER)
        File(source, "gradlew").setExecutable(true)
        git("add", "-A")
        git("commit", "-q", "--no-gpg-sign", "-m", "baseline")

        val mirror = File(root, "mirror.git")
        val clone = Git.run(root, "clone", "-q", "--mirror", source.absolutePath, mirror.absolutePath)
        assertEquals(0, clone.exitCode, clone.output)
        val worktree = File(root, "worktrees/run_1/ingestion")
        Git.addWorktree(mirror, worktree, Git.revParse(source, "HEAD"))
        return worktree
    }

    private val RECORDING_WRAPPER = """
        #!/usr/bin/env bash
        set -u
        printf '%s\n' "${'$'}@" > "${'$'}PWD/args.txt"
        if [ -f settings.gradle ]; then
          echo present > "${'$'}PWD/stub-state.txt"
        else
          echo missing > "${'$'}PWD/stub-state.txt"
        fi
        if git check-ignore -q settings.gradle; then
          echo ignored >> "${'$'}PWD/stub-state.txt"
        else
          echo visible >> "${'$'}PWD/stub-state.txt"
        fi
        mkdir -p build/test-results/test
        cat > build/test-results/test/TEST-example.Sample.xml <<'XML'
        <testsuite name="example.Sample" tests="1" failures="0" errors="0" skipped="0">
          <testcase classname="example.Sample" name="works" time="0.01"/>
        </testsuite>
        XML
        exit 0
    """.trimIndent() + "\n"

    @Test
    fun `excluded tests are passed via LLTAS_EXCLUDED_TESTS only when running unfiltered suite`() = runBlocking {
        val dir = tempDir("gradle-runner-excluded-tests")
        try {
            File(dir, "gradlew").writeText(
                """
                #!/usr/bin/env bash
                printf '%s\n' "${'$'}{LLTAS_EXCLUDED_TESTS:-<empty>}" > "${'$'}PWD/excluded.txt"
                printf '%s\n' "${'$'}@" > "${'$'}PWD/args.txt"
                mkdir -p build/test-results/test
                cat > build/test-results/test/TEST-example.Sample.xml <<'XML'
                <testsuite name="example.Sample" tests="1" failures="0" errors="0" skipped="0">
                  <testcase classname="example.Sample" name="works" time="0.01"/>
                </testsuite>
                XML
                exit 0
                """.trimIndent() + "\n"
            )
            val excludedRunner = runner(
                BuildSection(
                    excludedTests = listOf(
                        "com.example.BrokenTest#templatizeBodyFile",
                        "com.example.FlakyTest.flaky",
                    )
                )
            )
            excludedRunner.runTests(dir, testFilter = null)
            assertEquals(
                listOf("com.example.BrokenTest.templatizeBodyFile", "com.example.FlakyTest.flaky"),
                File(dir, "excluded.txt").readLines()
            )
            assertTrue("--init-script" in FakeGradle.args(dir))

            excludedRunner.runTests(dir, testFilter = TestCoordinate(Fqcn("example.Sample"), "works"))
            assertEquals(listOf("<empty>"), File(dir, "excluded.txt").readLines())
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }
}

/** Installs a fake `./gradlew` that records args and writes one JUnit XML. */
internal object FakeGradle {

    fun script(exitCode: Int = 0): String = """
        #!/usr/bin/env bash
        set -u
        printf '%s\n' "${'$'}@" > "${'$'}PWD/args.txt"
        mkdir -p build/test-results/test
        cat > build/test-results/test/TEST-example.Sample.xml <<'XML'
        <testsuite name="example.Sample" tests="1" failures="0" errors="0" skipped="0">
          <testcase classname="example.Sample" name="works" time="0.01"/>
        </testsuite>
        XML
        exit $exitCode
    """.trimIndent() + "\n"

    fun install(dir: File, exitCode: Int = 0) {
        val wrapper = File(dir, "gradlew")
        wrapper.writeText(script(exitCode))
        wrapper.setExecutable(true)
    }

    fun args(dir: File): List<String> =
        File(dir, "args.txt").takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() } ?: emptyList()
}
