package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import pipeline.ports.AgentRunResult
import pipeline.ports.TestOutcome
import pipeline.ports.TestStatus

class StageSupportTest {

    private fun message(text: String) = AgentTranscriptEvent(
        timestamp = "2026-01-01T00:00:00Z",
        eventType = AgentEventType.MESSAGE,
        turnIndex = 1,
        content = text
    )

    @Test
    fun `successful agent has no failure message`() {
        val result = AgentRunResult(exitCode = 0, stepsCounted = 3, transcript = emptyList(), timedOut = false)

        assertNull(agentFailureMessage(result))
        assertNull(agentStartupFailure(result))
    }

    @Test
    fun `startup failure surfaces stderr and halts retries`() {
        val result = AgentRunResult(
            exitCode = 1,
            stepsCounted = 0,
            transcript = listOf(message("stderr:\nunknown model: opencode-go/muse-spark-1.2-contributor")),
            timedOut = false
        )

        val startup = agentStartupFailure(result)
        assertNotNull(startup)
        assertEquals(
            "agent exited with code 1: stderr:\nunknown model: opencode-go/muse-spark-1.2-contributor",
            startup
        )
        assertFalse(isTransientStartupFailure(result, startup))
    }

    @Test
    fun `provider no-route and 5xx startup failures are classified as transient`() {
        val noRoute = AgentRunResult(
            exitCode = 1,
            stepsCounted = 0,
            transcript = listOf(message("{\"type\":\"error\",\"error\":{\"name\":\"provider.no-route\",\"message\":\"Model unavailable: opencode-go/minimax-m2.7\"}}")),
            timedOut = false
        )
        val rateLimited = AgentRunResult(
            exitCode = 1,
            stepsCounted = 0,
            transcript = listOf(message("stderr:\nHTTP 429 Too Many Requests")),
            timedOut = false
        )
        val serverError = AgentRunResult(
            exitCode = 1,
            stepsCounted = 0,
            transcript = listOf(message("stderr:\n503 Service Unavailable")),
            timedOut = false
        )

        assertTrue(isTransientStartupFailure(noRoute, agentStartupFailure(noRoute)!!))
        assertTrue(isTransientStartupFailure(rateLimited, agentStartupFailure(rateLimited)!!))
        assertTrue(isTransientStartupFailure(serverError, agentStartupFailure(serverError)!!))
    }

    @Test
    fun `excluded tests match FQCN, hash notation, parameterized names, and wildcards`() {
        val wiremockTest = TestOutcome(
            testClass = Fqcn("com.github.tomakehurst.wiremock.extension.responsetemplating.ResponseTemplateTransformerTest"),
            testMethod = "templatizeBodyFile()",
            status = TestStatus.FAILED,
            durationMs = 12L,
        )
        val parameterizedTest = TestOutcome(
            testClass = Fqcn("edu.cornell.cmsx.CommentTest"),
            testMethod = "submitCommentWithCommentsOn(String)[1]",
            status = TestStatus.ERROR,
            durationMs = 5L,
        )

        assertTrue(isTestExcludedByConfig(wiremockTest, listOf("com.github.tomakehurst.wiremock.extension.responsetemplating.ResponseTemplateTransformerTest.templatizeBodyFile")))
        assertTrue(isTestExcludedByConfig(wiremockTest, listOf("ResponseTemplateTransformerTest#templatizeBodyFile")))
        assertTrue(isTestExcludedByConfig(parameterizedTest, listOf("edu.cornell.cmsx.CommentTest#submitCommentWithCommentsOn")))
        assertTrue(isTestExcludedByConfig(parameterizedTest, listOf("*.CommentTest.submitComment*")))
        assertFalse(isTestExcludedByConfig(wiremockTest, listOf("com.example.OtherTest.templatizeBodyFile")))
    }

    @Test
    fun `nonzero exit after completing steps is not a startup failure`() {
        val result = AgentRunResult(
            exitCode = 2,
            stepsCounted = 3,
            transcript = listOf(message("stderr:\nconnection reset")),
            timedOut = false
        )

        assertNotNull(agentFailureMessage(result))
        assertNull(agentStartupFailure(result))
    }

    @Test
    fun `timeout is reported but not treated as a startup failure`() {
        val result = AgentRunResult(
            exitCode = -1,
            stepsCounted = 0,
            transcript = emptyList(),
            timedOut = true
        )

        assertEquals("agent timed out", agentFailureMessage(result))
        assertNull(agentStartupFailure(result))
    }
}
