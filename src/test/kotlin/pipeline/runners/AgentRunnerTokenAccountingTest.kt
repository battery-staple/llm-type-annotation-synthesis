package pipeline.runners

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.stages.AgentEventType
import pipeline.stages.AgentTranscriptEvent
import pipeline.stages.TokenUsage
import pipeline.util.PipelineJson

class AgentRunnerTokenAccountingTest {

    @Test
    fun `step finish adds reasoning to total and measures per-call latency`() = runBlocking {
        val dir = Files.createTempDirectory("agent-token-accounting").toFile()
        try {
            val script = fakeOpenCode(
                dir,
                """
                {"type":"step_start","sessionID":"s","part":{"id":"step-1"}}
                {"type":"reasoning","sessionID":"s","part":{"id":"r-1","text":"thinking","tokens":{"reasoning":3}}}
                {"type":"step_finish","sessionID":"s","part":{"tokens":{"input":10,"output":5,"total":15,"reasoning":3}}}
                {"type":"step_start","sessionID":"s","part":{"id":"step-2"}}
                {"type":"step_finish","sessionID":"s","part":{"tokens":{"input":2,"output":1},"reasoning_tokens":4}}
                """.trimIndent()
            )
            val result = CoroutineOpenCodeRunner(executable = script.absolutePath).runAgent(
                prompt = "prompt",
                cwd = dir,
                agentRole = "test",
                model = "fake/model",
                maxSteps = 10,
                timeoutSeconds = 10,
                seed = 0,
                temperature = 0.0
            )

            val finishes = result.transcript.filter { it.eventType == AgentEventType.STEP_FINISH }
            assertEquals(2, finishes.size)
            assertEquals(TokenUsage(10, 5, 18, 3), finishes[0].tokenUsage)
            assertEquals(TokenUsage(2, 1, 7, 4), finishes[1].tokenUsage, "part.reasoning_tokens fallback")
            assertTrue(finishes.all { it.latencyMs != null && it.latencyMs!! >= 0 }, "latency: $finishes")
            assertEquals(0, result.unmeteredSteps)
            assertTrue(
                result.transcript.none { it.eventType == AgentEventType.REASONING && it.tokenUsage != null },
                "reasoning events must not carry usage that could be counted twice"
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `started steps without metered finish are reported as unmetered`() = runBlocking {
        val dir = Files.createTempDirectory("agent-unmetered").toFile()
        try {
            val script = fakeOpenCode(
                dir,
                """
                {"type":"step_start","sessionID":"s","part":{"id":"step-1"}}
                {"type":"step_finish","sessionID":"s","part":{"tokens":{"input":1,"output":2,"total":3}}}
                {"type":"step_start","sessionID":"s","part":{"id":"step-2"}}
                {"type":"text","sessionID":"s","part":{"text":"answer with no usage"}}
                """.trimIndent()
            )
            val result = CoroutineOpenCodeRunner(executable = script.absolutePath).runAgent(
                prompt = "prompt",
                cwd = dir,
                agentRole = "test",
                model = "fake/model",
                maxSteps = 10,
                timeoutSeconds = 10,
                seed = 0,
                temperature = 0.0
            )

            assertEquals(2, result.stepsCounted)
            assertEquals(1, result.unmeteredSteps)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `latency serializes as latency_ms and survives a transcript round trip`() {
        val event = AgentTranscriptEvent(
            timestamp = "2026-01-01T00:00:00Z",
            eventType = AgentEventType.STEP_FINISH,
            turnIndex = 1,
            tokenUsage = TokenUsage(1, 2, 3, 1),
            latencyMs = 1234L
        )
        val json = PipelineJson.compact.encodeToString(AgentTranscriptEvent.serializer(), event)
        assertTrue("\"latency_ms\":1234" in json, json)
        assertEquals(1234L, PipelineJson.compact.decodeFromString<AgentTranscriptEvent>(json).latencyMs)
    }

    private fun fakeOpenCode(dir: File, output: String): File {
        val script = File(dir, "fake-opencode")
        script.writeText("#!/bin/sh\ncat <<'EVENTS'\n$output\nEVENTS\n")
        assertTrue(script.setExecutable(true), "could not make fake executable")
        return script
    }
}
