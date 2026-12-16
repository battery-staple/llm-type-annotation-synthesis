package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import pipeline.ports.BuildResult

/**
 * Unit tests for the ordered pre-warm classifier (plan §6.1). Fixtures are the
 * verbatim Gradle settings-discovery block from the field logs (with the
 * harness root replaced by a placeholder) and the observed client-socket
 * timeout line from run `e639ffbb` attempt 1.
 */
class IngestionStageClassificationTest {

    private val settingsFailure = """
        * What went wrong:
        Project directory '<harness>/.worktrees/run_7611e50d-012d-484a-bb91-433d53f0639a/ingestion' is not part of the build defined by settings file '<harness>/settings.gradle.kts'. If this is an unrelated build, it must have its own settings file.

        * Try:
        > Run with --stacktrace option to get the stack trace.

        * Exception is:
        org.gradle.api.InvalidUserDataException: Project directory '<harness>/.worktrees/run_7611e50d-012d-484a-bb91-433d53f0639a/ingestion' is not part of the build defined by settings file '<harness>/settings.gradle.kts'. If this is an unrelated build, it must have its own settings file.
            at org.gradle.api.internal.project.AbstractProjectSpec.selectProject(AbstractProjectSpec.java:102)
    """.trimIndent()

    private val socketTimeout =
        "Timed out waiting for finished message from client socket connection " +
            "from /127.0.0.1:63445 to /127.0.0.1:63759. Discarding connection."

    private fun classify(output: String, timedOut: Boolean = false): PrewarmFailure =
        classifyPrewarmFailure(BuildResult(success = false, exitCode = 1, output = output, timedOut = timedOut))

    @Test
    fun `settings error is DETERMINISTIC_BUILD_CONFIG`() {
        val failure = classify(settingsFailure)
        assertEquals(PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG, failure.kind)
        assertEquals("is not part of the build defined by settings file", failure.signature)
    }

    @Test
    fun `must have its own settings file is DETERMINISTIC_BUILD_CONFIG`() {
        val failure = classify("* What went wrong:\nIf this is an unrelated build, it must have its own settings file.")
        assertEquals(PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG, failure.kind)
        assertEquals("must have its own settings file", failure.signature)
    }

    @Test
    fun `contiguous settings file does not exist is DETERMINISTIC_BUILD_CONFIG`() {
        val failure = classify("What went wrong:\nSettings file '/repo/settings.gradle' does not exist.")
        assertEquals(PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG, failure.kind)
        assertEquals("settings file does not exist", failure.signature)
    }

    @Test
    fun `non contiguous settings file and does not exist stay transient`() {
        // The two substrings occur separately, as they might in an unrelated
        // build whose own source file is missing; only a contiguous Gradle
        // settings-discovery signature is deterministic.
        val output = "Using settings file '/repo/settings.gradle'.\n" +
            "Source file 'Missing.java' does not exist.\nRead timed out"
        val failure = classify(output)
        assertEquals(PrewarmFailureClass.TRANSIENT_NETWORK, failure.kind)
        assertEquals("read timed out", failure.signature)
    }

    @Test
    fun `bare InvalidUserDataException is not treated as config error`() {
        val failure = classify("org.gradle.api.InvalidUserDataException: task 'unknownTask' not found")
        assertNotEquals(PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG, failure.kind)
    }

    @Test
    fun `compile error stays DETERMINISTIC_COMPILE`() {
        val failure = classify("Example.java:3: error: cannot find symbol\n1 error\nFAILURE: Build failed")
        assertEquals(PrewarmFailureClass.DETERMINISTIC_COMPILE, failure.kind)
        assertEquals("error: cannot find symbol", failure.signature)
    }

    @Test
    fun `network signatures stay TRANSIENT_NETWORK`() {
        val outputs = listOf(
            "Could not resolve all files for configuration ':compileClasspath'.",
            "Could not download commons-lang3.jar",
            "Connect to example.org:443 failed: Read timed out",
            "Connection refused: no further information",
            "java.net.UnknownHostException: repo.example.org",
            "Network is unreachable",
            "temporary failure in name resolution"
        )
        outputs.forEach { output ->
            assertEquals(PrewarmFailureClass.TRANSIENT_NETWORK, classify(output).kind, output)
        }
    }

    @Test
    fun `observed client-socket timeout without a config marker is TRANSIENT_NETWORK`() {
        val failure = classify(socketTimeout)
        assertEquals(PrewarmFailureClass.TRANSIENT_NETWORK, failure.kind)
        assertEquals("timed out waiting for finished message from client socket connection", failure.signature)
    }

    @Test
    fun `observed client-socket timeout plus a settings marker is DETERMINISTIC_BUILD_CONFIG`() {
        val failure = classify("$socketTimeout\n$settingsFailure")
        assertEquals(PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG, failure.kind)
    }

    @Test
    fun `timedOut wins without a keyword`() {
        val failure = classify("gradle was killed after the timeout budget", timedOut = true)
        assertEquals(PrewarmFailureClass.TRANSIENT_NETWORK, failure.kind)
        assertEquals("timedOut", failure.signature)
    }

    @Test
    fun `deterministic marker outranks a stray connection keyword`() {
        val failure = classify("$settingsFailure\nConnection closed by daemon after the failure")
        assertEquals(PrewarmFailureClass.DETERMINISTIC_BUILD_CONFIG, failure.kind)
    }

    @Test
    fun `unknown output is deterministic`() {
        val failure = classify("FAILURE: Build failed with an exception. No further details.")
        assertEquals(PrewarmFailureClass.DETERMINISTIC_COMPILE, failure.kind)
        assertEquals("unclassified", failure.signature)
    }

    @Test
    fun `bare connection substring is not a transient signature`() {
        val failure = classify("Daemon connection was closed unexpectedly; build configuration failed for another reason")
        assertNotEquals(PrewarmFailureClass.TRANSIENT_NETWORK, failure.kind)
    }

    @Test
    fun `matching is bounded to the first 8 KiB of output`() {
        val failure = classify("${"x".repeat(8192)}\n$socketTimeout")
        assertEquals(PrewarmFailureClass.DETERMINISTIC_COMPILE, failure.kind)
    }

    @Test
    fun `journal cache lock timeout wrapped in service creation failure is TRANSIENT_NETWORK`() {
        val output = """
            * What went wrong:
            Gradle could not start your build.
            > Could not create service of type FileAccessTimeJournal using GradleUserHomeScopeServices.createFileAccessTimeJournal().
               > Timeout waiting to lock journal cache (/gradle-home/caches/journal-1). It is currently in use by another process.
                 Owner PID: 41
                 Our PID: 41
        """.trimIndent()
        val failure = classify(output)
        assertEquals(PrewarmFailureClass.TRANSIENT_NETWORK, failure.kind)
        assertEquals("timeout waiting to lock", failure.signature)
    }
}
