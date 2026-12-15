package pipeline.db

import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.stages.RunId

/** Legacy databases must gain both token columns without losing any old row. */
class TokenAccountingMigrationTest {

    @Test
    fun `legacy database gains reasoning and unmetered columns and refreshed view`() = runBlocking {
        Class.forName("org.sqlite.JDBC")
        val file: File = Files.createTempFile("pipeline-legacy-token-accounting", ".db").toFile()
        try {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        """CREATE TABLE step_trajectories (
                             step_id TEXT PRIMARY KEY, run_id TEXT NOT NULL, step_number INTEGER NOT NULL,
                             attempt_number INTEGER NOT NULL DEFAULT 1, step_name TEXT NOT NULL,
                             cache_hit BOOLEAN NOT NULL DEFAULT 0, success BOOLEAN NOT NULL,
                             cas_key TEXT, artifacts_manifest JSON, diff_patch TEXT,
                             compiler_diagnostics TEXT, agent_transcript JSON,
                             started_at TIMESTAMP, completed_at TIMESTAMP,
                             created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)"""
                    )
                    statement.execute(
                        """CREATE TABLE llm_invocations (
                             call_id TEXT PRIMARY KEY, run_id TEXT, step_id TEXT, repo_id TEXT,
                             stage TEXT NOT NULL, session_index INTEGER NOT NULL DEFAULT 1,
                             turn_index INTEGER, model_name TEXT NOT NULL, prompt_tokens INTEGER NOT NULL,
                             completion_tokens INTEGER NOT NULL, total_tokens INTEGER NOT NULL,
                             latency_ms INTEGER NOT NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)"""
                    )
                    statement.execute("CREATE VIEW v_step_summaries AS SELECT step_id, step_number FROM step_trajectories")
                    statement.execute("INSERT INTO step_trajectories(step_id,run_id,step_number,step_name,success) VALUES('legacy-step','legacy-run',1,'synthesis',1)")
                    statement.execute(
                        "INSERT INTO llm_invocations(call_id,run_id,step_id,stage,model_name,prompt_tokens,completion_tokens,total_tokens,latency_ms) " +
                            "VALUES('legacy-call','legacy-run','legacy-step','synthesis','old-model',10,5,15,25)"
                    )
                }
            }

            SQLiteDatabaseManager(file).use { }
            // Reopening must stay idempotent.
            SQLiteDatabaseManager(file).use { database ->
                assertColumn(database, "llm_invocations", "reasoning_tokens")
                assertColumn(database, "llm_invocations", "cache_read_tokens")
                assertColumn(database, "llm_invocations", "cache_write_tokens")
                assertColumn(database, "step_trajectories", "unmetered_steps")

                database.jdbc.createStatement().use { statement ->
                    statement.executeQuery(
                        "SELECT reasoning_tokens, cache_read_tokens, cache_write_tokens, total_tokens, latency_ms FROM llm_invocations WHERE call_id='legacy-call'"
                    ).use { rs ->
                        assertTrue(rs.next())
                        assertEquals(0, rs.getInt("reasoning_tokens"), "legacy spend was not reasoning-labeled")
                        assertEquals(0, rs.getInt("cache_read_tokens"))
                        assertEquals(0, rs.getInt("cache_write_tokens"))
                        assertEquals(15, rs.getInt("total_tokens"))
                        assertEquals(25L, rs.getLong("latency_ms"))
                    }
                    statement.executeQuery("SELECT unmetered_steps FROM step_trajectories WHERE step_id='legacy-step'").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(0, rs.getInt("unmetered_steps"))
                    }
                }

                val viewColumns = mutableSetOf<String>()
                database.jdbc.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA table_info(v_step_summaries)").use { rs ->
                        while (rs.next()) viewColumns += rs.getString("name")
                    }
                }
                assertTrue("total_reasoning_tokens" in viewColumns, "view columns: $viewColumns")
                assertTrue("total_cache_read_tokens" in viewColumns, "view columns: $viewColumns")
                assertTrue("total_cache_write_tokens" in viewColumns, "view columns: $viewColumns")
                assertTrue("unmetered_steps" in viewColumns, "view columns: $viewColumns")

                database.jdbc.createStatement().use { statement ->
                    statement.execute("INSERT INTO repositories(repo_id,name,git_url,default_branch,config_yaml) VALUES('r','r','u','main','')")
                    statement.execute("INSERT INTO commits(commit_hash,repo_id,parent_commit,author_date,commit_msg,triage_status) VALUES('c','r','p','','m','verified')")
                    statement.execute(
                        "INSERT INTO evaluation_runs(run_id,benchmark_id,commit_hash,config_snapshot,guardrails_mode,verification_scope,status,started_at) " +
                            "VALUES('run','b','c','{}','lenient','full_suite','success','now')"
                    )
                }
                database.recordStep(
                    StepTrajectoryRecord(
                        stepId = "new-step", runId = RunId("run"), stepNumber = 2,
                        attemptNumber = 1, stepName = "synthesis", success = true,
                        unmeteredSteps = 2
                    )
                )
                database.recordStageTelemetry(
                    TelemetryProjection(
                        llmInvocations = listOf(
                            LlmInvocationRecord(
                                callId = "new-call", runId = RunId("run"), stepId = "new-step", repoId = null,
                                stage = "synthesis", turnIndex = 1, modelName = "new-model",
                                promptTokens = 10, completionTokens = 5, totalTokens = 522,
                                latencyMs = 25, reasoningTokens = 7,
                                cacheReadTokens = 400, cacheWriteTokens = 100
                            )
                        )
                    )
                )

                database.jdbc.createStatement().use { statement ->
                    statement.executeQuery(
                        "SELECT total_tokens, total_reasoning_tokens, total_cache_read_tokens, total_cache_write_tokens, unmetered_steps FROM v_step_summaries WHERE step_id='new-step'"
                    ).use { rs ->
                        assertTrue(rs.next())
                        assertEquals(522, rs.getInt("total_tokens"), "total already includes reasoning and cache")
                        assertEquals(7, rs.getInt("total_reasoning_tokens"))
                        assertEquals(400, rs.getInt("total_cache_read_tokens"))
                        assertEquals(100, rs.getInt("total_cache_write_tokens"))
                        assertEquals(2, rs.getInt("unmetered_steps"))
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `shutdown-hook connection leaves a usable step summary view`() = runBlocking {
        Class.forName("org.sqlite.JDBC")
        val file: File = Files.createTempFile("pipeline-shutdown-view", ".db").toFile()
        try {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        """CREATE TABLE step_trajectories (
                             step_id TEXT PRIMARY KEY, run_id TEXT NOT NULL, step_number INTEGER NOT NULL,
                             attempt_number INTEGER NOT NULL DEFAULT 1, step_name TEXT NOT NULL,
                             success BOOLEAN NOT NULL, started_at TIMESTAMP, completed_at TIMESTAMP)"""
                    )
                    statement.execute("CREATE VIEW v_step_summaries AS SELECT step_id FROM step_trajectories")
                }
            }

            SQLiteDatabaseManager(file).use { database ->
                // markOwnRunsInterrupted opens its own connection without going
                // through the constructor's DDL pass. The view must survive it.
                database.markOwnRunsInterrupted()
                database.jdbc.createStatement().use { statement ->
                    statement.executeQuery("SELECT sql FROM sqlite_master WHERE type='view' AND name='v_step_summaries'").use { rs ->
                        assertTrue(rs.next(), "v_step_summaries was dropped by the shutdown hook")
                        assertTrue(rs.getString(1).contains("total_reasoning_tokens"))
                        assertTrue(rs.getString(1).contains("total_cache_read_tokens"))
                        assertTrue(rs.getString(1).contains("total_cache_write_tokens"))
                        assertTrue(rs.getString(1).contains("unmetered_steps"))
                    }
                }

                // A database left with the view dropped by an older migration is
                // repaired the next time any connection is opened.
                database.jdbc.createStatement().use { it.execute("DROP VIEW v_step_summaries") }
                database.markOwnRunsInterrupted()
                database.jdbc.createStatement().use { statement ->
                    statement.executeQuery("SELECT sql FROM sqlite_master WHERE type='view' AND name='v_step_summaries'").use { rs ->
                        assertTrue(rs.next(), "stale view was not rebuilt")
                        assertTrue(rs.getString(1).contains("total_reasoning_tokens"))
                        assertTrue(rs.getString(1).contains("total_cache_read_tokens"))
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `intermediate database with reasoning_tokens gains cache columns and rebuilt view`() = runBlocking {
        Class.forName("org.sqlite.JDBC")
        val file: File = Files.createTempFile("pipeline-intermediate-token-accounting", ".db").toFile()
        try {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        """CREATE TABLE step_trajectories (
                             step_id TEXT PRIMARY KEY, run_id TEXT NOT NULL, step_number INTEGER NOT NULL,
                             attempt_number INTEGER NOT NULL DEFAULT 1, step_name TEXT NOT NULL,
                             cache_hit BOOLEAN NOT NULL DEFAULT 0, success BOOLEAN NOT NULL,
                             cas_key TEXT, unmetered_steps INTEGER NOT NULL DEFAULT 0)"""
                    )
                    statement.execute(
                        """CREATE TABLE llm_invocations (
                             call_id TEXT PRIMARY KEY, run_id TEXT, step_id TEXT, repo_id TEXT,
                             stage TEXT NOT NULL, session_index INTEGER NOT NULL DEFAULT 1,
                             turn_index INTEGER, model_name TEXT NOT NULL, prompt_tokens INTEGER NOT NULL,
                             completion_tokens INTEGER NOT NULL, total_tokens INTEGER NOT NULL,
                             reasoning_tokens INTEGER NOT NULL DEFAULT 0, latency_ms INTEGER NOT NULL)"""
                    )
                    statement.execute(
                        "CREATE VIEW v_step_summaries AS SELECT step_id, 0 AS total_reasoning_tokens, unmetered_steps FROM step_trajectories"
                    )
                }
            }

            SQLiteDatabaseManager(file).use { database ->
                assertColumn(database, "llm_invocations", "cache_read_tokens")
                assertColumn(database, "llm_invocations", "cache_write_tokens")
                database.jdbc.createStatement().use { statement ->
                    statement.executeQuery("SELECT sql FROM sqlite_master WHERE type='view' AND name='v_step_summaries'").use { rs ->
                        assertTrue(rs.next())
                        val sql = rs.getString(1)
                        assertTrue("total_cache_read_tokens" in sql, sql)
                        assertTrue("total_cache_write_tokens" in sql, sql)
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    private fun assertColumn(database: SQLiteDatabaseManager, table: String, column: String) {
        val columns = mutableSetOf<String>()
        database.jdbc.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($table)").use { rs ->
                while (rs.next()) columns += rs.getString("name")
            }
        }
        assertTrue(column in columns, "expected $table.$column, got: $columns")
    }
}
