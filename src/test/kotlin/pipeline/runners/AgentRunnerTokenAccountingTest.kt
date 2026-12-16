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
    fun `step finish parses prompt cache read and write tokens without double counting`() = runBlocking {
        val dir = Files.createTempDirectory("agent-cache-accounting").toFile()
        try {
            val script = fakeOpenCode(
                dir,
                """
                {"type":"step_start","sessionID":"s","part":{"id":"step-1"}}
                {"type":"step_finish","sessionID":"s","part":{"tokens":{"input":100,"output":50,"reasoning":10,"cache":{"read":5000,"write":200}}}}
                {"type":"step_start","sessionID":"s","part":{"id":"step-2"}}
                {"type":"step_finish","sessionID":"s","part":{"tokens":{"input":100,"output":50,"total":150,"reasoning":10,"cache":{"read":4000,"write":0}}}}
                {"type":"step_start","sessionID":"s","part":{"id":"step-3"}}
                {"type":"step_finish","sessionID":"s","part":{"tokens":{"input":100,"output":50,"total":5360,"reasoning":10,"cache":{"read":5000,"write":200}}}}
                {"type":"step_start","sessionID":"s","part":{"id":"step-4"}}
                {"type":"step_finish","sessionID":"s","part":{"tokens":{"input":20,"output":10},"cache_read_tokens":300,"cache_write_tokens":40}}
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
            assertEquals(4, finishes.size)
            assertEquals(
                TokenUsage(100, 50, 5360, 10, cacheReadTokens = 5000, cacheWriteTokens = 200),
                finishes[0].tokenUsage,
                "omitted total sums input, output, reasoning, and cache"
            )
            assertEquals(
                TokenUsage(100, 50, 4160, 10, cacheReadTokens = 4000, cacheWriteTokens = 0),
                finishes[1].tokenUsage,
                "partial total (input+output only) still includes cache and reasoning"
            )
            assertEquals(
                TokenUsage(100, 50, 5360, 10, cacheReadTokens = 5000, cacheWriteTokens = 200),
                finishes[2].tokenUsage,
                "full total already including cache must not double-count"
            )
            assertEquals(
                TokenUsage(20, 10, 370, 0, cacheReadTokens = 300, cacheWriteTokens = 40),
                finishes[3].tokenUsage,
                "flat part.cache_*_tokens fallback"
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `latency and cache tokens survive a transcript round trip`() {
        val event = AgentTranscriptEvent(
            timestamp = "2026-01-01T00:00:00Z",
            eventType = AgentEventType.STEP_FINISH,
            turnIndex = 1,
            tokenUsage = TokenUsage(1, 2, 14, 1, cacheReadTokens = 8, cacheWriteTokens = 2),
            latencyMs = 1234L
        )
        val json = PipelineJson.compact.encodeToString(AgentTranscriptEvent.serializer(), event)
        assertTrue("\"latency_ms\":1234" in json, json)
        assertTrue("\"cache_read_tokens\":8" in json, json)
        assertTrue("\"cache_write_tokens\":2" in json, json)
        val decoded = PipelineJson.compact.decodeFromString<AgentTranscriptEvent>(json)
        assertEquals(1234L, decoded.latencyMs)
        assertEquals(TokenUsage(1, 2, 14, 1, cacheReadTokens = 8, cacheWriteTokens = 2), decoded.tokenUsage)
    }

    private fun fakeOpenCode(dir: File, output: String): File {
        val script = File(dir, "fake-opencode")
        script.writeText("#!/bin/sh\ncat <<'EVENTS'\n$output\nEVENTS\n")
        assertTrue(script.setExecutable(true), "could not make fake executable")
        return script
    }
}
