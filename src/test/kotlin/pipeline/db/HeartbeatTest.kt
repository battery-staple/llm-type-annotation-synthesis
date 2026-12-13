package pipeline.db

import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The owner-process heartbeat stamps only this process's still-running rows,
 * and databases created before the column existed gain it on open.
 */
class HeartbeatTest {

    private fun heartbeatAt(file: File, runId: String): String? {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c ->
            c.prepareStatement("SELECT last_heartbeat_at FROM evaluation_runs WHERE run_id=?").use { s ->
                s.setString(1, runId)
                s.executeQuery().use { rs -> rs.next(); return rs.getString(1) }
            }
        }
    }

    private fun insertRuns(file: File, rows: List<Triple<String, Long?, String>>) {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c ->
            c.createStatement().use { it.execute("PRAGMA foreign_keys=OFF") }
            for ((id, pid, st) in rows) {
                c.prepareStatement(
                    """INSERT INTO evaluation_runs (run_id, benchmark_id, commit_hash, config_snapshot,
                       guardrails_mode, status, started_at, owner_pid) VALUES (?,?,?,?,?,?,?,?)"""
                ).use { s ->
                    s.setString(1, id); s.setString(2, "b"); s.setString(3, "c"); s.setString(4, "{}")
                    s.setString(5, "lenient"); s.setString(6, st); s.setString(7, "2026-01-01T00:00:00Z")
                    if (pid == null) s.setNull(8, java.sql.Types.INTEGER) else s.setLong(8, pid)
                    s.executeUpdate()
                }
            }
        }
    }

    @Test
    fun `legacy evaluation_runs gains last_heartbeat_at on open`() {
        Class.forName("org.sqlite.JDBC")
        val file: File = Files.createTempFile("pipeline-legacy-heartbeat", ".db").toFile()
        try {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        """
                        CREATE TABLE evaluation_runs (
                            run_id TEXT PRIMARY KEY,
                            benchmark_id TEXT NOT NULL,
                            commit_hash TEXT NOT NULL,
                            sample_index INTEGER NOT NULL DEFAULT 0,
                            sample_temperature REAL NOT NULL DEFAULT 0.0,
                            cas_cache_key TEXT,
                            config_snapshot JSON NOT NULL,
                            guardrails_mode TEXT NOT NULL,
                            verification_scope TEXT NOT NULL DEFAULT 'full_suite',
                            status TEXT NOT NULL,
                            started_at TIMESTAMP NOT NULL,
                            completed_at TIMESTAMP,
                            batch_id TEXT,
                            owner_pid INTEGER
                        )
                        """.trimIndent()
                    )
                }
            }

            SQLiteDatabaseManager(file).use { }

            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
                val columns = mutableSetOf<String>()
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA table_info(evaluation_runs)").use { rs ->
                        while (rs.next()) columns += rs.getString("name")
                    }
                }
                assertTrue("last_heartbeat_at" in columns, "expected heartbeat migration, got: $columns")
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `heartbeat stamps only this process's running runs`() {
        val file: File = Files.createTempFile("pipeline-heartbeat", ".db").toFile()
        try {
            SQLiteDatabaseManager(file).use { }
            val mine = ProcessHandle.current().pid()
            insertRuns(file, listOf(
                Triple("mine", mine, "running"),
                Triple("mine-done", mine, "success"),
                Triple("other", 2_000_000_000L, "running"),
            ))

            SQLiteDatabaseManager(file, heartbeatIntervalMs = 50).use {
                val deadline = System.nanoTime() + 5_000_000_000L
                var beatAt: String? = null
                while (System.nanoTime() < deadline) {
                    beatAt = heartbeatAt(file, "mine")
                    if (beatAt != null) break
                    Thread.sleep(25)
                }
                assertNotNull(beatAt, "expected a heartbeat stamp within 5s")
            }

            assertNull(heartbeatAt(file, "mine-done"), "finished runs must not be stamped")
            assertNull(heartbeatAt(file, "other"), "another process's runs must not be stamped")
        } finally {
            file.delete()
        }
    }
}
