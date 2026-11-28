package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.util.Git

/**
 * Track A: worktrees that use a Gradle wrapper but have no settings file get a
 * pipeline-owned, git-ignored stub so Gradle stops its upward search at the
 * worktree instead of picking up the harness's settings.gradle.kts.
 */
class IngestionSettingsIsolationTest {

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    private fun git(cwd: File, vararg args: String) {
        val result = Git.run(cwd, *args)
        assertEquals(0, result.exitCode, "${args.joinToString(" ")}: ${result.output}")
    }

    /** Minimal Gradle-shaped repo: wrapper, build.gradle, one Java source, optional real settings file. */
    private fun mirrorWithGradle(
        root: File,
        wrapperName: String? = "gradlew",
        settingsFile: String? = null,
        settingsBody: String = "rootProject.name = 'real'\n",
        settingsSymlink: String? = null
    ): Pair<File, String> {
        val source = File(root, "source").apply { mkdirs() }
        git(source, "init", "-q")
        git(source, "config", "user.email", "test@example.com")
        git(source, "config", "user.name", "Test")
        if (wrapperName != null) {
            File(source, wrapperName).writeText("#!/usr/bin/env bash\nexit 0\n")
            File(source, wrapperName).setExecutable(true)
        }
        File(source, "build.gradle").writeText("plugins { id 'java' }\n")
        File(source, "src/main/java/Example.java").apply {
            parentFile.mkdirs()
            writeText("class Example {}\n")
        }
        if (settingsFile != null) File(source, settingsFile).writeText(settingsBody)
        if (settingsSymlink != null) {
            Files.createSymbolicLink(File(source, "settings.gradle").toPath(), File(settingsSymlink).toPath())
        }
        git(source, "add", "-A")
        git(source, "commit", "-q", "--no-gpg-sign", "-m", "baseline")
        val commit = Git.revParse(source, "HEAD")

        val mirror = File(root, "mirror.git")
        git(root, "clone", "-q", "--mirror", source.absolutePath, mirror.absolutePath)
        return mirror to commit
    }

    private fun excludeRules(mirror: File): List<String> {
        val path = Git.run(
            mirror, "rev-parse", "--path-format=absolute", "--git-path", "info/exclude"
        ).stdout.trim().let(::File)
        return if (path.isFile) path.readLines().map { it.trim() } else emptyList()
    }

    private fun isIgnored(worktree: File, path: String): Boolean =
        Git.run(worktree, "check-ignore", "-q", path).exitCode == 0

    @Test
    fun `stub is created only when the configured wrapper exists and no settings file exists`() {
        val root = tempDir("settings-isolation-create")
        try {
            val (mirror, commit) = mirrorWithGradle(root, wrapperName = "custom-wrapper")

            val worktree = File(root, "worktrees/run_1/ingestion")
            Git.addWorktree(mirror, worktree, commit, "custom-wrapper")

            val stub = File(worktree, "settings.gradle")
            assertTrue(stub.isFile, "stub should be created for the configured wrapper")
            assertTrue(stub.readText().contains("rootProject.name = 'ingestion'"), stub.readText())
            assertTrue(isIgnored(worktree, "settings.gradle"), "stub must be git-ignored")
            assertTrue("/settings.gradle" in excludeRules(mirror), "common git dir must carry the ignore rule")
            assertTrue(Git.changedPaths(worktree).isEmpty(), "stub must not appear in a staged diff")

            // A wrapper name that does not resolve at the worktree root is a no-op.
            val noWrapper = File(root, "worktrees/run_2/ingestion")
            Git.addWorktree(mirror, noWrapper, commit, "not-a-wrapper")
            assertFalse(File(noWrapper, "settings.gradle").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `existing settings files are byte-for-byte untouched`() {
        listOf("settings.gradle" to "include ':legacy'\n", "settings.gradle.kts" to "include(\":kts\")\n").forEach { (name, body) ->
            val root = tempDir("settings-isolation-real")
            try {
                val (mirror, commit) = mirrorWithGradle(root, settingsFile = name, settingsBody = body)
                val worktree = File(root, "worktrees/run_1/ingestion")
                Git.addWorktree(mirror, worktree, commit)

                assertEquals(body, File(worktree, name).readText(), "real $name must not be modified")
                // The real settings file is the only settings file; no .gradle stub was added.
                assertFalse(
                    name != "settings.gradle" && File(worktree, "settings.gradle").exists(),
                    "no stub should be created when a real settings file exists"
                )
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun `stub is hidden from changedPaths and stagedDiff`() {
        val root = tempDir("settings-isolation-diff")
        try {
            val (mirror, commit) = mirrorWithGradle(root)
            val worktree = File(root, "worktrees/run_1/ingestion")
            Git.addWorktree(mirror, worktree, commit)

            assertTrue(Git.changedPaths(worktree).isEmpty())
            assertFalse(Git.stagedDiff(worktree).contains("settings.gradle"), Git.stagedDiff(worktree))

            // A real source edit is still reported, and the stub stays invisible.
            File(worktree, "src/main/java/Example.java").writeText("class Example { int x; }\n")
            val paths = Git.changedPaths(worktree)
            assertTrue(paths.any { it.contains("Example.java") }, paths.toString())
            assertFalse(paths.any { it.contains("settings.gradle") }, paths.toString())
            assertFalse(Git.stagedDiff(worktree).contains("settings.gradle"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `non-Gradle worktree is untouched`() {
        val root = tempDir("settings-isolation-no-wrapper")
        try {
            val (mirror, commit) = mirrorWithGradle(root, wrapperName = null)
            val worktree = File(root, "worktrees/run_1/ingestion")
            Git.addWorktree(mirror, worktree, commit)

            assertFalse(File(worktree, "settings.gradle").exists())
            assertFalse(File(worktree, "settings.gradle.kts").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `helper is idempotent and does not duplicate the exclude rule`() {
        val root = tempDir("settings-isolation-idempotent")
        try {
            val (mirror, commit) = mirrorWithGradle(root)
            val worktree = File(root, "worktrees/run_1/ingestion")
            Git.addWorktree(mirror, worktree, commit)
            Git.ensureGradleSettingsIsolation(worktree)
            Git.ensureGradleSettingsIsolation(worktree)

            assertEquals(1, excludeRules(mirror).count { it == "/settings.gradle" }, excludeRules(mirror).toString())
            assertEquals(
                "// Pipeline-owned settings isolation stub; do not edit or commit.\n" +
                    "rootProject.name = 'ingestion'\n",
                File(worktree, "settings.gradle").readText()
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `failure to prepare the stub does not break an otherwise valid worktree`() {
        val root = tempDir("settings-isolation-failure")
        try {
            // A committed symlink whose target is missing: exists() is false, so
            // the helper tries to write the stub and gets FileNotFoundException.
            // addWorktree must log and continue instead of throwing or undoing
            // the successful registration.
            val (mirror, commit) = mirrorWithGradle(root, settingsSymlink = "missing-dir/stub")
            val worktree = File(root, "worktrees/run_1/ingestion")
            Git.addWorktree(mirror, worktree, commit)

            assertTrue(worktree.isDirectory)
            assertEquals(commit, Git.currentCommit(worktree))
            assertTrue(Git.run(mirror, "worktree", "list", "--porcelain").stdout.contains(worktree.absolutePath))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `git clean removes the ignored stub and the helper restores it`() {
        val root = tempDir("settings-isolation-clean")
        try {
            val (mirror, commit) = mirrorWithGradle(root)
            val worktree = File(root, "worktrees/run_1/ingestion")
            Git.addWorktree(mirror, worktree, commit)
            assertTrue(isIgnored(worktree, "settings.gradle"))

            git(worktree, "clean", "-fdx")
            assertFalse(File(worktree, "settings.gradle").exists(), "git clean -fdx removes the ignored stub")
            assertTrue(worktree.isDirectory, "clean must not unregister the worktree")

            Git.ensureGradleSettingsIsolation(worktree)
            assertTrue(File(worktree, "settings.gradle").isFile)
            assertTrue(isIgnored(worktree, "settings.gradle"))
            assertTrue(Git.changedPaths(worktree).isEmpty())
            assertEquals(1, excludeRules(mirror).count { it == "/settings.gradle" })
        } finally {
            root.deleteRecursively()
        }
    }
}
