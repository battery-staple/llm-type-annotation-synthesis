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
import pipeline.stages.CheckerCategory
import pipeline.stages.GuardrailsMode
import pipeline.util.FileOps

/**
 * The checker wrapper replays cached diagnostics and fails the build when the
 * cached exit code is non-zero. A non-zero exit must only count as "the checker
 * reported type errors" when the wrapper failure marker and parseable file
 * diagnostics are both present; every other non-zero exit is a configuration or
 * infrastructure failure and must stay visible.
 */
class CheckerFailureDetectionTest {

    @Test
    fun `checker task detection matches the wrapper task and not its cached dependency`() {
        assertTrue(outputMentionsCheckerTask("> Task :checkerPass FAILED", "checkerPass"))
        assertTrue(outputMentionsCheckerTask("> Task :core:checkerPass FAILED", "checkerPass"))
        assertTrue(outputMentionsCheckerTask("    > Task :checkerPass", "checkerPass"))
        assertFalse(outputMentionsCheckerTask("> Task :checkerPassCached", "checkerPass"))
        assertFalse(outputMentionsCheckerTask("Task 'checkerPass' not found", "checkerPass"))
        assertFalse(outputMentionsCheckerTask("checkerPass appears in a summary line", "checkerPass"))
    }

    @Test
    fun `parseCheckerDiagnostics makes absolute paths relative but keeps foreign paths distinct`() {
        val root = Files.createTempDirectory("checker-diagnostics").toFile()
        try {
            val local = "${root.absolutePath}/src/main/java/A.java:12: error: [argument] incompatible argument"
            val repeated = "$local\n$local"
            val parsed = parseCheckerDiagnostics(
                listOf(
                    repeated,
                    "src/main/java/B.java:7: warning: [cast] redundant cast",
                    "/outside/C.java:3: error: [nullness] dereference of null",
                ).joinToString("\n"),
                root
            )
            // Gradle echoes diagnostics twice; each unique one is counted once.
            assertEquals(3, parsed.size)
            assertEquals("src/main/java/A.java", parsed[0].filePath)
            assertEquals("argument", parsed[0].errorCategory)
            assertEquals(12, parsed[0].lineNumber)
            assertEquals("src/main/java/B.java", parsed[1].filePath)
            assertEquals("warning", parsed[1].severity)
            assertEquals("/outside/C.java", parsed[2].filePath)

            // A diagnostic restored from a different worktree must not be
            // attributed to this one; C-1 baseline subtraction depends on it.
            val foreign = File(root.parentFile, "other-worktree/src/main/java/A.java")
            assertEquals(
                foreign.absolutePath,
                parseCheckerDiagnostics("${foreign.absolutePath}:12: error: [argument] incompatible", root)
                    .single().filePath
            )
            // Already-normalized (cached) diagnostics need no root to parse.
            assertEquals(
                "src/main/java/A.java",
                parseCheckerDiagnostics("src/main/java/A.java:12: error: [argument] incompatible")
                    .single().filePath
            )
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `replayed checker type errors keep a non-zero exit successful`() {
        val dir = fakeWorktree(
            "checker-replayed-errors",
            listOf(
                "> Task :checkerPassCached",
                "> Task :checkerPass FAILED",
                "checkerPass failed with exit code 1",
                "src/main/java/A.java:12: error: [argument] incompatible argument for parameter accountId of Repo.debit.",
                "1 error",
            ).joinToString("\n"),
            exitCode = 1
        )
        try {
            val result = runChecker(dir)
            assertTrue(result.success, "a replayed checker error is a completed run: ${result.diagnostics}")
            assertEquals(1, result.exitCode)
            assertTrue(result.checkerInvoked)
            assertEquals(1, result.errorCount)
            assertEquals("src/main/java/A.java", result.diagnostics.single().filePath)
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `replayed plain compiler errors keep a non-zero exit successful`() {
        val dir = fakeWorktree(
            "checker-replayed-compiler-errors",
            listOf(
                "> Task :checkerPass FAILED",
                "checkerPass failed with exit code 1",
                "src/main/java/A.java:3: error: cannot find symbol",
                "1 error",
            ).joinToString("\n"),
            exitCode = 1
        )
        try {
            val result = runChecker(dir)
            assertTrue(result.success, "parseable compiler diagnostics are a completed run: ${result.diagnostics}")
            assertEquals(1, result.exitCode)
            assertEquals(1, result.errorCount)
            assertEquals("", result.diagnostics.single().errorCategory)
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `a missing checker task is not masked by its cached dependency`() {
        val dir = fakeWorktree(
            "checker-missing-task",
            listOf(
                "FAILURE: Build failed with an exception.",
                "Task 'checkerPass' not found in root project",
                "> Task :checkerPassCached FAILED",
            ).joinToString("\n"),
            exitCode = 1
        )
        try {
            val result = runChecker(dir)
            assertFalse(result.success, "a configuration failure must not look clean: ${result.diagnosticsLog.readText()}")
            assertEquals(1, result.exitCode)
            assertFalse(result.checkerInvoked, "checkerPassCached is only a dependency, not the checker pass")
            assertEquals(0, result.errorCount)
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `wrapper failure without parseable checker diagnostics is not a clean run`() {
        val dir = fakeWorktree(
            "checker-unparseable-failure",
            listOf(
                "> Task :checkerPass FAILED",
                "checkerPass failed with exit code 1",
                "No processor claimed any of these annotations: policy.qual.RawPolicyState",
            ).joinToString("\n"),
            exitCode = 1
        )
        try {
            val result = runChecker(dir)
            assertFalse(result.success, "the wrapper failed before reporting a file diagnostic: ${result.diagnosticsLog.readText()}")
            assertTrue(result.checkerInvoked)
            assertEquals(0, result.errorCount)
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `an unexpected exit code without replayed diagnostics is not a clean run`() {
        // An infrastructure failure makes the cacheable task throw before it
        // writes diagnostics, so the wrapper never gets a checker exit code to
        // replay. Gradle's own non-1 exit must stay visible as a failure.
        val dir = fakeWorktree(
            "checker-unexpected-exit",
            listOf(
                "> Task :checkerPassCached FAILED",
                "checkerPassCached failed before producing checker diagnostics (exit=2)",
            ).joinToString("\n"),
            exitCode = 2
        )
        try {
            val result = runChecker(dir)
            assertFalse(result.success, "an infrastructure failure must not look clean: ${result.diagnosticsLog.readText()}")
            assertEquals(2, result.exitCode)
            assertEquals(0, result.errorCount)
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `a checker crash marker still fails the invocation`() {
        val dir = fakeWorktree(
            "checker-crash-marker",
            listOf(
                "> Task :checkerPass",
                "error: PolicySignal is not a key in the directSuperMap.  Does it have a @SubtypeOf annotation?",
            ).joinToString("\n"),
            exitCode = 0
        )
        try {
            val result = runChecker(dir)
            assertTrue(outputShowsCheckerCrash(result.diagnosticsLog.readText()))
            assertFalse(result.success, "a crashed checker must not be reported as a clean run: ${result.diagnosticsLog.readText()}")
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    private fun runChecker(dir: File) = runBlocking {
        GradleBuildRunner(ProjectConfig(), BuildSection(), "17", "17").runChecker(
            worktreeDir = dir,
            checkerHome = File(dir, "checker-home"),
            customQualsJar = File(dir, "quals.jar"),
            processor = "org.checkerframework.common.subtyping.SubtypingChecker",
            quals = emptyList(),
            checkerCategory = CheckerCategory.BUILTIN_CHECKER,
            guardrailsMode = GuardrailsMode.DISABLED
        )
    }

    private fun fakeWorktree(prefix: String, output: String, exitCode: Int): File {
        val dir = Files.createTempDirectory(prefix).toFile()
        val wrapper = File(dir, "gradlew")
        // Build the heredoc without trimIndent(): interpolating a multi-line
        // output would otherwise make the common indent zero and leave the
        // terminating OUT indented, so the script would never exit.
        wrapper.writeText(
            "#!/usr/bin/env bash\ncat <<'OUT'\n$output\nOUT\nexit $exitCode\n"
        )
        wrapper.setExecutable(true)
        return dir
    }
}
