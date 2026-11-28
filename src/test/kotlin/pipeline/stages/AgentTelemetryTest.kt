package pipeline.stages

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.io.path.createTempFile
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.db.SQLiteDatabaseManager
import pipeline.ports.DatabasePort

class AgentTelemetryTest {

    private fun context(database: DatabasePort): RunContext = RunContext(
        config = ProjectConfig(),
        build = BuildSection(),
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("telemetry-run"),
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = File("."),
        casDir = File("./cas"),
        worktreeDir = File("."),
        agentWorkspaceDir = File("./agent"),
        database = database,
        stepId = "telemetry-step",
        repoId = "repo-42"
    )

    private inline fun <T> withDatabase(block: (DatabasePort) -> T): T {
        val file = createTempFile("agent-telemetry-test", ".db").toFile().also { it.delete() }
        return SQLiteDatabaseManager(file).use { block(it) }.also { file.delete() }
    }

    @Test
    fun `agent invocations carry repo reasoning and per-call latency`() = withDatabase { database ->
        val ctx = context(database)
        val transcript = listOf(
            AgentTranscriptEvent("t1", AgentEventType.INITIAL_PROMPT, 0, content = "session 1"),
            AgentTranscriptEvent("t2", AgentEventType.REASONING, 1, content = "thinking", reasoningTokens = 3),
            AgentTranscriptEvent(
                "t3", AgentEventType.STEP_FINISH, 1,
                tokenUsage = TokenUsage(10, 5, 18, 3), latencyMs = 50
            ),
            AgentTranscriptEvent("t4", AgentEventType.INITIAL_PROMPT, 0, content = "session 2"),
            AgentTranscriptEvent(
                "t5", AgentEventType.STEP_FINISH, 1,
                tokenUsage = TokenUsage(20, 7, 29, 2), latencyMs = 70
            )
        )

        val records = AgentTelemetry.llmInvocations(ctx, StageName.SYNTHESIS, transcript, "fake/model")

        assertEquals(2, records.size, "reasoning events have no token usage and must be excluded")
        assertEquals(listOf(50L, 70L), records.map { it.latencyMs })
        assertEquals(listOf(18, 29), records.map { it.totalTokens })
        assertEquals(listOf(3, 2), records.map { it.reasoningTokens })
        assertEquals(listOf(1, 2), records.map { it.sessionIndex })
        assertEquals(listOf("repo-42", "repo-42"), records.map { it.repoId })
        assertEquals(listOf("telemetry-step", "telemetry-step"), records.map { it.stepId })
        assertEquals("synthesis", records.first().stage)
    }

    @Test
    fun `invocationFromUsage builds a failure-path record from a token usage`() = withDatabase { database ->
        val ctx = context(database)
        val record = AgentTelemetry.invocationFromUsage(
            ctx = ctx,
            stage = StageName.TRIAGE,
            model = "fake/triage",
            usage = TokenUsage(4, 2, 9, 3),
            latencyMs = 123L,
            turnIndex = 2,
            sessionIndex = 3
        )

        assertEquals(ctx.runId, record.runId)
        assertEquals("telemetry-step", record.stepId)
        assertEquals("repo-42", record.repoId)
        assertEquals("triage", record.stage)
        assertEquals(4, record.promptTokens)
        assertEquals(2, record.completionTokens)
        assertEquals(9, record.totalTokens)
        assertEquals(3, record.reasoningTokens)
        assertEquals(123L, record.latencyMs)
        assertEquals(2, record.turnIndex)
        assertEquals(3, record.sessionIndex)
    }

    @Test
    fun `invocationFromUsage omits an unset step id`() = withDatabase { database ->
        val ctx = context(database).copy(stepId = "", repoId = null)
        val record = AgentTelemetry.invocationFromUsage(
            ctx, StageName.TRIAGE, "fake/triage", TokenUsage(), 0L
        )

        assertNull(record.stepId)
        assertNull(record.repoId)
        assertEquals(1, record.turnIndex)
        assertEquals(1, record.sessionIndex)
    }
}
