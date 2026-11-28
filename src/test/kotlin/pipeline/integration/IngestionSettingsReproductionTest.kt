package pipeline.integration

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import pipeline.util.Git
import pipeline.util.Processes

/**
 * End-to-end settings-discovery reproduction (plan §6.3).
 *
 * A Gradle wrapper in a worktree nested under a settings file fails during
 * settings evaluation; a pipeline-owned stub inside the worktree makes the
 * same tree compile. The stub is git-ignored, so `git clean -fdx` removes it —
 * re-establishing it must be enough to restore a successful build.
 */
class IngestionSettingsReproductionTest {

    private fun tempRoot(): File = Files.createTempDirectory("ingestion-settings-repro").toFile()

    private fun copyHarnessWrapperInto(dir: File) {
        val harness = File(System.getProperty("user.dir"))
        File(dir, "gradle/wrapper").mkdirs()
        File(harness, "gradlew").copyTo(File(dir, "gradlew")).setExecutable(true)
        File(harness, "gradle/wrapper/gradle-wrapper.jar").copyTo(File(dir, "gradle/wrapper/gradle-wrapper.jar"))
        File(harness, "gradle/wrapper/gradle-wrapper.properties").copyTo(
            File(dir, "gradle/wrapper/gradle-wrapper.properties")
        )
    }

    private fun mirrorOf(source: File, root: File): File {
        val mirror = File(root, "mirror.git")
        val result = Git.run(root, "clone", "-q", "--mirror", source.absolutePath, mirror.absolutePath)
        assertEquals(0, result.exitCode, result.output)
        return mirror
    }

    private fun gradleCompile(worktree: File) = Processes.run(
        listOf("./gradlew", "--offline", "compileJava", "--console=plain", "--no-daemon"),
        worktree,
        timeoutSeconds = 300
    )

    /** Remove the stub, show the failure, then restore the stub and show success. */
    private fun assertBeforeAfter(worktree: File) {
        assertEquals(0, Git.run(worktree, "clean", "-fdx").exitCode)
        assertTrue(!File(worktree, "settings.gradle").exists(), "git clean -fdx must delete the ignored stub")

        val before = gradleCompile(worktree)
        assertTrue(
            before.output.contains("not part of the build defined by settings file"),
            "nested worktree without a stub must fail at settings discovery: ${before.output.takeLast(2000)}"
        )

        Git.ensureGradleSettingsIsolation(worktree)
        assertTrue(File(worktree, "settings.gradle").isFile)
        assertEquals(0, Git.run(worktree, "check-ignore", "-q", "settings.gradle").exitCode)

        val after = gradleCompile(worktree)
        assertEquals(0, after.exitCode, "with the stub, compileJava must succeed: ${after.output.takeLast(3000)}")
    }

    @Test
    fun `hermetic nested Gradle worktree fails without the stub and compiles with it`() {
        val root = tempRoot()
        try {
            // Ancestor settings file, as in the harness build tree.
            File(root, "settings.gradle.kts").writeText("rootProject.name = \"harness\"\n")

            val source = File(root, "source").apply { mkdirs() }
            fun git(vararg args: String) {
                val result = Git.run(source, *args)
                assertEquals(0, result.exitCode, "${args.joinToString(" ")}: ${result.output}")
            }
            git("init", "-q")
            git("config", "user.email", "test@example.com")
            git("config", "user.name", "Test")
            File(source, "build.gradle").writeText("plugins { id 'java' }\n")
            File(source, "src/main/java/Example.java").apply {
                parentFile.mkdirs()
                writeText("class Example {}\n")
            }
            copyHarnessWrapperInto(source)
            git("add", "-A")
            git("commit", "-q", "--no-gpg-sign", "-m", "baseline")

            val mirror = mirrorOf(source, root)
            val worktree = File(root, "worktrees/run_1/ingestion")
            Git.addWorktree(mirror, worktree, Git.revParse(source, "HEAD"))
            assertBeforeAfter(worktree)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `pinned cmsx commit has the settings-less shape and is fixed by the stub`() {
        val harness = File(System.getProperty("user.dir"))
        val pinned = File(harness, "eval-repos/cmsx.git")
        assumeTrue(pinned.isDirectory, "pinned CMSX mirror is not present")

        val target = "0602abad862a29e1233a0b2b2695fe8d8d2b64d1"
        val parent = "6f147fe8b04ab059c6c22c897424ba4785397e19"
        val fixture = File(harness, "src/test/resources/fixtures/cmsx-0602abad-settings/README.md")
        assertTrue(fixture.isFile, "the recorded commit-shape fixture must be present")
        val recorded = fixture.readText()
        assertTrue(recorded.contains(target) && recorded.contains(parent), "fixture must pin both hashes")

        // Compare the real object store against the fixture rather than skipping silently.
        listOf(target, parent).forEach { hash ->
            assertEquals(0, Git.run(pinned, "cat-file", "-e", "$hash:build.gradle").exitCode)
            assertEquals(0, Git.run(pinned, "cat-file", "-e", "$hash:gradlew").exitCode)
            assertNotEquals(0, Git.run(pinned, "cat-file", "-e", "$hash:settings.gradle").exitCode)
            assertNotEquals(0, Git.run(pinned, "cat-file", "-e", "$hash:settings.gradle.kts").exitCode)
        }

        val root = tempRoot()
        val exclude = Git.run(
            pinned, "rev-parse", "--path-format=absolute", "--git-path", "info/exclude"
        ).stdout.trim().let(::File)
        val rulePresentBefore = exclude.isFile && exclude.readLines().any { it.trim() == "/settings.gradle" }
        val worktree = File(root, "worktrees/run_1/ingestion")
        try {
            File(root, "settings.gradle.kts").writeText("rootProject.name = \"harness\"\n")
            // Reuse the pinned mirror directly: cloning a 1.3 GB mirror into a
            // temp dir is wasteful and can fail on a nearly-full disk.
            Git.addWorktree(pinned, worktree, target)
            assertBeforeAfter(worktree)
        } finally {
            Git.run(pinned, "worktree", "remove", "--force", worktree.absolutePath)
            if (!rulePresentBefore && exclude.isFile) {
                val kept = exclude.readLines().filter { it.trim() != "/settings.gradle" }
                exclude.writeText((kept + "").joinToString("\n"))
            }
            root.deleteRecursively()
        }
    }
}
