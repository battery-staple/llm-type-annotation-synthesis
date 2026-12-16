package pipeline.runners

import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.io.path.createTempFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.db.SQLiteDatabaseManager
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.DatabasePort
import pipeline.stages.AgentEventType
import pipeline.stages.AgentTelemetry
import pipeline.stages.AgentTranscriptEvent
import pipeline.stages.RunContext
import pipeline.stages.RunId
import pipeline.stages.StageName
import pipeline.stages.TokenUsage
import pipeline.util.PipelineJson

class OpenCodeSubagentCaptureTest {

    @Test
    fun `runner captures nested OpenCode 2x child sessions without skewing parent step counts`() = runBlocking {
        val dir = Files.createTempDirectory("opencode-subagent-v2").toFile()
        try {
            val database = File(dir, "opencode.db")
            createV2SubagentDb(database)
            val script = fakeOpenCode(
                dir,
                """
                {"type":"step_start","sessionID":"root-1","part":{"id":"step-1","messageID":"root-m1"}}
                {"type":"tool_use","sessionID":"root-1","part":{"tool":"task","state":{"status":"completed","input":{"description":"inspect"},"output":"done"}}}
                {"type":"step_finish","sessionID":"root-1","part":{"tokens":{"input":10,"output":5,"total":15}}}
                """.trimIndent()
            )
            val callbacks = mutableListOf<AgentTranscriptEvent>()
            val result = CoroutineOpenCodeRunner(
                executable = script.absolutePath,
                databasePath = database.absolutePath
            ).runAgent(
                prompt = "top prompt",
                cwd = dir,
                agentRole = "test",
                model = "fake/model",
                maxSteps = 10,
                timeoutSeconds = 10,
                seed = 0,
                temperature = 0.0,
                onEvent = { callbacks += it }
            )

            assertEquals(0, result.exitCode)
            assertEquals(1, result.stepsCounted)
            assertEquals(0, result.unmeteredSteps, "subagent steps must not skew parent unmeteredSteps")

            // Root session itself must not be re-emitted as a subagent.
            assertFalse(result.transcript.any { it.subagentSessionId == "root-1" })
            assertFalse(result.transcript.any { it.subagentSessionId == "unrelated-child" })

            val child1Events = result.transcript.filter { it.subagentSessionId == "child-1" }
            assertEquals(
                listOf(
                    AgentEventType.INITIAL_PROMPT,
                    AgentEventType.STEP_START,
                    AgentEventType.REASONING,
                    AgentEventType.MESSAGE,
                    AgentEventType.TOOL_CALL,
                    AgentEventType.TOOL_RESULT,
                    AgentEventType.STEP_FINISH,
                    AgentEventType.STEP_START,
                    AgentEventType.TOOL_CALL,
                    AgentEventType.TOOL_RESULT,
                    AgentEventType.STEP_FINISH
                ),
                child1Events.map { it.eventType }
            )
            assertTrue(child1Events.all { it.parentSessionId == "root-1" && it.subagentTitle == "Explore codebase" })
            assertEquals("Investigate Foo.java", child1Events.first().content)
            assertEquals(0, child1Events.first().turnIndex)
            assertEquals("Need to read Foo.java", child1Events[2].content)
            assertEquals("Checking Foo", child1Events[3].content)
            assertEquals("Read", child1Events[4].toolName)
            assertEquals(JsonPrimitive("Foo.java"), child1Events[4].toolArguments?.get("filePath"))
            assertEquals("class Foo {}", child1Events[5].toolResult)
            assertEquals(
                TokenUsage(promptTokens = 100, completionTokens = 50, totalTokens = 5360, reasoningTokens = 10, cacheReadTokens = 5000, cacheWriteTokens = 200),
                child1Events[6].tokenUsage
            )
            assertEquals(10, child1Events[6].reasoningTokens)
            // Second tool call uses `tool-call` with `args` and separate `tool-result` part.
            assertEquals("Grep", child1Events[8].toolName)
            assertEquals(JsonPrimitive("bar"), child1Events[8].toolArguments?.get("pattern"))
            assertEquals("Foo.java:10", child1Events[9].toolResult)
            assertEquals(
                TokenUsage(promptTokens = 40, completionTokens = 20, totalTokens = 4065, reasoningTokens = 5, cacheReadTokens = 4000, cacheWriteTokens = 0),
                child1Events[10].tokenUsage
            )
            assertEquals(2, child1Events[10].turnIndex)

            val grandchildEvents = result.transcript.filter { it.subagentSessionId == "grandchild-1" }
            assertTrue(grandchildEvents.isNotEmpty(), "nested grandchild subagent must be captured")
            assertTrue(grandchildEvents.all { it.parentSessionId == "child-1" && it.subagentTitle == "Nested check" })
            assertEquals("Inspect Bar.java", grandchildEvents.first { it.eventType == AgentEventType.INITIAL_PROMPT }.content)
            val grandchildFinish = grandchildEvents.single { it.eventType == AgentEventType.STEP_FINISH }
            assertEquals(TokenUsage(promptTokens = 12, completionTokens = 8, totalTokens = 23, reasoningTokens = 3), grandchildFinish.tokenUsage)
            assertEquals(3, grandchildFinish.reasoningTokens)

            // Creation-order BFS: child-1 before child-2 before grandchild-1.
            val subagentOrder = result.transcript.mapNotNull { it.subagentSessionId }.distinct()
            assertEquals(listOf("child-1", "child-2", "grandchild-1"), subagentOrder)

            // All child events were also forwarded to onEvent.
            assertEquals(
                result.transcript.count { it.subagentSessionId != null },
                callbacks.count { it.subagentSessionId != null }
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `legacy OpenCode 1x child sessions are captured from session, message, and part tables`() {
        val dir = Files.createTempDirectory("opencode-subagent-legacy").toFile()
        try {
            val database = File(dir, "opencode-legacy.db")
            createLegacySubagentDb(database)

            val events = OpenCodeDb.readChildSessions(database, setOf("legacy-root"))
            assertFalse(events.any { it.subagentSessionId == "legacy-root" })

            val childEvents = events.filter { it.subagentSessionId == "legacy-child" }
            assertEquals(
                listOf(
                    AgentEventType.INITIAL_PROMPT,
                    AgentEventType.STEP_START,
                    AgentEventType.REASONING,
                    AgentEventType.MESSAGE,
                    AgentEventType.TOOL_CALL,
                    AgentEventType.TOOL_RESULT,
                    AgentEventType.STEP_FINISH
                ),
                childEvents.map { it.eventType }
            )
            assertTrue(childEvents.all { it.parentSessionId == "legacy-root" && it.subagentTitle == "Legacy subagent" })
            assertEquals("Legacy prompt", childEvents[0].content)
            assertEquals("Legacy thinking", childEvents[2].content)
            assertEquals(4, childEvents[2].reasoningTokens)
            assertEquals("Legacy text", childEvents[3].content)
            assertEquals("bash", childEvents[4].toolName)
            assertEquals(JsonPrimitive("./gradlew test"), childEvents[4].toolArguments?.get("command"))
            assertEquals("BUILD SUCCESSFUL", childEvents[5].toolResult)
            assertEquals(
                TokenUsage(promptTokens = 30, completionTokens = 15, totalTokens = 349, reasoningTokens = 4, cacheReadTokens = 300, cacheWriteTokens = 0),
                childEvents[6].tokenUsage
            )
            assertEquals(4, childEvents[6].reasoningTokens)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `telemetry keeps session index on parent prompts and persists subagent llm invocations`() = runBlocking {
        val dbFile = createTempFile("subagent-telemetry", ".db").toFile().also { it.delete() }
        try {
            SQLiteDatabaseManager(dbFile).use { database ->
                seedRunAndStep(database)
                val ctx = testContext(database)

                val transcript = listOf(
                    AgentTranscriptEvent("2026-01-01T00:00:00Z", AgentEventType.INITIAL_PROMPT, 0, content = "parent 1"),
                    AgentTranscriptEvent("2026-01-01T00:00:01Z", AgentEventType.STEP_START, 1),
                    AgentTranscriptEvent("2026-01-01T00:00:02Z", AgentEventType.TOOL_CALL, 1, toolName = "task", content = "task"),
                    AgentTranscriptEvent(
                        "2026-01-01T00:00:03Z", AgentEventType.STEP_FINISH, 1,
                        tokenUsage = TokenUsage(10, 5, 15), latencyMs = 100L
                    ),
                    // Appended child session events from session 1:
                    AgentTranscriptEvent(
                        "2026-01-01T00:00:04Z", AgentEventType.INITIAL_PROMPT, 0, content = "child prompt",
                        subagentSessionId = "child-a", parentSessionId = "root-1", subagentTitle = "Sub A"
                    ),
                    AgentTranscriptEvent(
                        "2026-01-01T00:00:05Z", AgentEventType.TOOL_CALL, 1, toolName = "Read", content = "Read",
                        subagentSessionId = "child-a", parentSessionId = "root-1", subagentTitle = "Sub A"
                    ),
                    AgentTranscriptEvent(
                        "2026-01-01T00:00:06Z", AgentEventType.STEP_FINISH, 1,
                        tokenUsage = TokenUsage(50, 20, 275, reasoningTokens = 5, cacheReadTokens = 200),
                        reasoningTokens = 5,
                        subagentSessionId = "child-a", parentSessionId = "root-1", subagentTitle = "Sub A"
                    ),
                    // Second top-level runAgent() retry round:
                    AgentTranscriptEvent("2026-01-01T00:00:07Z", AgentEventType.INITIAL_PROMPT, 0, content = "parent 2"),
                    AgentTranscriptEvent(
                        "2026-01-01T00:00:08Z", AgentEventType.STEP_FINISH, 1,
                        tokenUsage = TokenUsage(20, 10, 30), latencyMs = 80L
                    )
                )

                val turns = AgentTelemetry.turns(ctx, StageName.SYNTHESIS, transcript)
                assertEquals(1, turns.size, "agent_turns only tracks parent turns to avoid turn_index collisions")
                assertEquals("task", turns.single().toolName)
                assertEquals(1, turns.single().sessionIndex)

                val invocations = AgentTelemetry.llmInvocations(ctx, StageName.SYNTHESIS, transcript, "fake/model")
                assertEquals(3, invocations.size, "both parent and subagent STEP_FINISH events must be recorded")
                assertEquals(listOf(1, 1, 2), invocations.map { it.sessionIndex }, "subagent INITIAL_PROMPT must not increment sessionIndex")
                assertEquals(listOf(null, "child-a", null), invocations.map { it.subagentSessionId })

                database.recordStageTelemetry(TelemetryProjection(agentTurns = turns, llmInvocations = invocations))

                val persistedRows = mutableListOf<Pair<String?, Int>>()
                database.connectionForReads().createStatement().use { statement ->
                    statement.executeQuery(
                        "SELECT subagent_session_id, total_tokens FROM llm_invocations WHERE run_id='run-1' ORDER BY session_index, total_tokens"
                    ).use { rs ->
                        while (rs.next()) {
                            persistedRows += rs.getString(1) to rs.getInt(2)
                        }
                    }
                }
                assertEquals(listOf(null to 15, "child-a" to 275, null to 30), persistedRows)

                database.connectionForReads().createStatement().use { statement ->
                    statement.executeQuery("SELECT total_tokens, total_cache_read_tokens FROM v_step_summaries WHERE step_id='step-1'").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(320, rs.getInt(1))
                        assertEquals(200, rs.getInt(2))
                    }
                }
            }
        } finally {
            dbFile.delete()
        }
    }

    @Test
    fun `AgentTranscriptEvent subagent fields are backwards-compatible in JSON`() {
        val legacyJson = """{"timestamp":"2026-01-01T00:00:00Z","event_type":"message","turn_index":1,"content":"hi"}"""
        val decodedLegacy = PipelineJson.compact.decodeFromString<AgentTranscriptEvent>(legacyJson)
        assertNull(decodedLegacy.subagentSessionId)
        assertNull(decodedLegacy.parentSessionId)
        assertNull(decodedLegacy.subagentTitle)

        val child = AgentTranscriptEvent(
            timestamp = "2026-01-01T00:00:00Z",
            eventType = AgentEventType.STEP_FINISH,
            turnIndex = 1,
            tokenUsage = TokenUsage(1, 2, 3),
            subagentSessionId = "sub-1",
            parentSessionId = "root-1",
            subagentTitle = "Helper"
        )
        val encoded = PipelineJson.compact.encodeToString(AgentTranscriptEvent.serializer(), child)
        assertTrue("\"subagent_session_id\":\"sub-1\"" in encoded, encoded)
        assertTrue("\"parent_session_id\":\"root-1\"" in encoded, encoded)
        assertTrue("\"subagent_title\":\"Helper\"" in encoded, encoded)
        assertEquals(child, PipelineJson.compact.decodeFromString<AgentTranscriptEvent>(encoded))
    }

    private fun testContext(database: DatabasePort): RunContext = RunContext(
        config = ProjectConfig(),
        build = BuildSection(),
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("run-1"),
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = File("."),
        casDir = File("./cas"),
        worktreeDir = File("."),
        agentWorkspaceDir = File("./agent"),
        database = database,
        stepId = "step-1",
        repoId = "repo-1"
    )

    private suspend fun seedRunAndStep(database: SQLiteDatabaseManager) {
        database.jdbc.createStatement().use { statement ->
            statement.execute("INSERT INTO repositories(repo_id,name,git_url,default_branch,config_yaml) VALUES('repo-1','r','u','main','')")
            statement.execute("INSERT INTO commits(commit_hash,repo_id,parent_commit,author_date,commit_msg,triage_status) VALUES('c1','repo-1','p','','m','verified')")
            statement.execute(
                "INSERT INTO evaluation_runs(run_id,benchmark_id,commit_hash,config_snapshot,guardrails_mode,verification_scope,status,started_at) " +
                    "VALUES('run-1','b','c1','{}','lenient','full_suite','running','2026-01-01T00:00:00Z')"
            )
        }
        database.recordStep(
            StepTrajectoryRecord(
                stepId = "step-1",
                runId = RunId("run-1"),
                stepNumber = 1,
                attemptNumber = 1,
                stepName = "synthesis",
                success = true
            )
        )
    }

    private fun createV2SubagentDb(file: File) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """CREATE TABLE session_v2 (
                       id TEXT PRIMARY KEY, parent_id TEXT, title TEXT, time_created INTEGER NOT NULL)"""
                )
                statement.execute(
                    """CREATE TABLE session_message (
                       id TEXT PRIMARY KEY, session_id TEXT NOT NULL, type TEXT NOT NULL, seq INTEGER NOT NULL,
                       time_created INTEGER NOT NULL, time_updated INTEGER NOT NULL, data TEXT NOT NULL)"""
                )
            }
            connection.prepareStatement(
                "INSERT INTO session_v2 (id, parent_id, title, time_created) VALUES (?,?,?,?)"
            ).use { s ->
                fun insertSession(id: String, parentId: String?, title: String?, created: Long) {
                    s.setString(1, id)
                    s.setString(2, parentId)
                    s.setString(3, title)
                    s.setLong(4, created)
                    s.executeUpdate()
                }
                insertSession("root-1", null, "Root", 1_000L)
                insertSession("child-1", "root-1", "Explore codebase", 2_000L)
                insertSession("child-2", "root-1", "Quick check", 3_000L)
                insertSession("grandchild-1", "child-1", "Nested check", 2_500L)
                insertSession("unrelated-root", null, "Other", 1_500L)
                insertSession("unrelated-child", "unrelated-root", "Other child", 2_100L)
            }
            connection.prepareStatement(
                "INSERT INTO session_message (id,session_id,type,seq,time_created,time_updated,data) VALUES (?,?,?,?,?,?,?)"
            ).use { s ->
                fun insertMsg(id: String, sessionId: String, type: String, seq: Int, created: Long, data: String) {
                    s.setString(1, id)
                    s.setString(2, sessionId)
                    s.setString(3, type)
                    s.setInt(4, seq)
                    s.setLong(5, created)
                    s.setLong(6, created)
                    s.setString(7, data)
                    s.executeUpdate()
                }
                // Root message (must not be re-emitted by readChildSessions).
                insertMsg("root-m1", "root-1", "assistant", 1, 1_100L,
                    """{"content":[{"type":"text","text":"root text"}],"tokens":{"input":10,"output":5,"total":15}}""")
                // Child 1: user prompt + 2 assistant turns.
                insertMsg("c1-u1", "child-1", "user", 1, 2_010L,
                    """{"content":[{"type":"text","text":"Investigate Foo.java"}]}""")
                insertMsg("c1-a1", "child-1", "assistant", 2, 2_020L,
                    """{"content":[
                        {"type":"reasoning","text":"Need to read Foo.java"},
                        {"type":"text","text":"Checking Foo"},
                        {"type":"tool","tool":"Read","state":{"status":"completed","input":{"filePath":"Foo.java"},"output":"class Foo {}"}}
                    ],"tokens":{"input":100,"output":50,"reasoning":10,"total":5360,"cache":{"read":5000,"write":200}}}""")
                insertMsg("c1-a2", "child-1", "assistant", 3, 2_030L,
                    """{"content":[
                        {"type":"tool-call","name":"Grep","args":{"pattern":"bar"}},
                        {"type":"tool-result","name":"Grep","output":"Foo.java:10"}
                    ],"tokens":{"input":40,"output":20,"reasoning":5,"total":60,"cache":{"read":4000,"write":0}}}""")
                // Child 2: user prompt via data.text.
                insertMsg("c2-u1", "child-2", "user", 1, 3_010L,
                    """{"text":"Check Baz.java"}""")
                insertMsg("c2-a1", "child-2", "assistant", 2, 3_020L,
                    """{"content":[{"type":"text","text":"Looks good"}],"tokens":{"input":5,"output":2,"total":7}}""")
                // Grandchild 1: nested under child-1.
                insertMsg("gc1-u1", "grandchild-1", "user", 1, 2_510L,
                    """{"text":"Inspect Bar.java"}""")
                insertMsg("gc1-a1", "grandchild-1", "assistant", 2, 2_520L,
                    """{"content":[{"type":"text","text":"Bar ok"}],"tokens":{"input":12,"output":8,"total":20,"reasoning":3}}""")
                // Unrelated child (must be ignored).
                insertMsg("u1-a1", "unrelated-child", "assistant", 1, 2_110L,
                    """{"content":[{"type":"text","text":"ignore"}],"tokens":{"input":999,"output":999,"total":1998}}""")
            }
        }
    }

    private fun createLegacySubagentDb(file: File) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """CREATE TABLE session (
                       id TEXT PRIMARY KEY, parent_id TEXT, title TEXT, time_created INTEGER NOT NULL)"""
                )
                statement.execute(
                    """CREATE TABLE message (
                       id TEXT PRIMARY KEY, session_id TEXT NOT NULL, time_created INTEGER NOT NULL, data TEXT NOT NULL)"""
                )
                statement.execute(
                    """CREATE TABLE part (
                       id TEXT PRIMARY KEY, message_id TEXT NOT NULL, session_id TEXT NOT NULL,
                       time_created INTEGER NOT NULL, data TEXT NOT NULL)"""
                )
                statement.execute("INSERT INTO session VALUES ('legacy-root', NULL, 'Root', 1000)")
                statement.execute("INSERT INTO session VALUES ('legacy-child', 'legacy-root', 'Legacy subagent', 2000)")
                statement.execute("INSERT INTO message VALUES ('m-user', 'legacy-child', 2010, '{\"role\":\"user\"}')")
                statement.execute("INSERT INTO part VALUES ('p-user', 'm-user', 'legacy-child', 2011, '{\"type\":\"text\",\"text\":\"Legacy prompt\"}')")
                statement.execute(
                    """INSERT INTO message VALUES ('m-asst', 'legacy-child', 2020,
                       '{"role":"assistant","tokens":{"input":30,"output":15,"reasoning":4,"cache":{"read":300,"write":0}}}')"""
                )
                statement.execute("INSERT INTO part VALUES ('p-1', 'm-asst', 'legacy-child', 2021, '{\"type\":\"reasoning\",\"text\":\"Legacy thinking\"}')")
                statement.execute("INSERT INTO part VALUES ('p-2', 'm-asst', 'legacy-child', 2022, '{\"type\":\"text\",\"text\":\"Legacy text\"}')")
                statement.execute(
                    """INSERT INTO part VALUES ('p-3', 'm-asst', 'legacy-child', 2023,
                       '{"type":"tool","tool":"bash","state":{"status":"completed","input":{"command":"./gradlew test"},"output":"BUILD SUCCESSFUL"}}')"""
                )
            }
        }
    }

    private fun fakeOpenCode(dir: File, output: String): File {
        val script = File(dir, "fake-opencode")
        script.writeText("#!/bin/sh\ncat <<'EVENTS'\n$output\nEVENTS\n")
        assertTrue(script.setExecutable(true), "could not make fake executable")
        return script
    }
}
