package pipeline.db

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Track B DB effects: only a genuine compile failure poisons the commit row. */
class IngestionDiscardPersistenceTest {

    private fun dbWithCommit(): Pair<File, SQLiteDatabaseManager> {
        val dir = Files.createTempDirectory("ingestion-discard-db-").toFile()
        val db = SQLiteDatabaseManager(File(dir, "test.db"))
        db.jdbc.createStatement().use { s ->
            s.execute("INSERT INTO repositories(repo_id,name,git_url,default_branch,config_yaml) VALUES('r','r','u','main','')")
            s.execute("INSERT INTO commits(commit_hash,repo_id,parent_commit,author_date,commit_msg,triage_status) VALUES('c','r','p','','m','pending')")
        }
        return dir to db
    }

    private suspend fun SQLiteDatabaseManager.readCommit(): Triple<String?, String?, String?> = read { c ->
        c.createStatement().executeQuery(
            "SELECT triage_status,discard_reason,compiler_error_log FROM commits WHERE commit_hash='c'"
        ).use { rs ->
            assertTrue(rs.next())
            Triple(rs.getString(1), rs.getString(2), rs.getString(3))
        }
    }

    @Test
    fun `compile discard writes triage status reason and compiler log`(): Unit = runBlocking {
        val (dir, db) = dbWithCommit()
        try {
            db.updateCommit(
                CommitTriageUpdate(
                    commitHash = "c",
                    triageStatus = "discarded_build_broken",
                    discardReason = "build_broken_unpatched",
                    compilerErrorLog = "[class=DETERMINISTIC_COMPILE signature=\"error: cannot find symbol\"] output"
                )
            )
            val (status, reason, log) = db.readCommit()
            assertEquals("discarded_build_broken", status)
            assertEquals("build_broken_unpatched", reason)
            assertTrue(log!!.startsWith("[class=DETERMINISTIC_COMPILE "), log)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `config error leaves pending and writes no discard metadata`(): Unit = runBlocking {
        val (dir, db) = dbWithCommit()
        try {
            // Fresh ingestion writes only pending, even after a stale discard.
            db.jdbc.createStatement().use { s ->
                s.execute("UPDATE commits SET triage_status='discarded_build_broken', discard_reason='build_broken_unpatched', compiler_error_log='stale' WHERE commit_hash='c'")
            }
            db.updateCommit(CommitTriageUpdate(commitHash = "c", triageStatus = "pending", authorDate = "", commitMsg = "m"))

            val (status, reason, log) = db.readCommit()
            assertEquals("pending", status)
            assertNull(reason)
            assertNull(log)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `transient failure leaves pending and records retry events`(): Unit = runBlocking {
        val (dir, db) = dbWithCommit()
        try {
            listOf(true, true, false).forEachIndexed { index, willRetry ->
                db.recordRetry(
                    RetryEvent(
                        retryId = "r$index", runId = "run", stepId = "step$index", stage = "ingestion",
                        attemptNumber = index + 1, maxAttempts = 3, willRetry = willRetry,
                        delayMs = if (willRetry) 2000L shl index else 0L,
                        errorClass = "RuntimeException", errorMessage = "transient pre-warm failure"
                    )
                )
            }

            assertEquals(listOf(1, 1, 0), db.read { c ->
                c.createStatement().executeQuery("SELECT will_retry FROM retry_events ORDER BY attempt_number")
                    .use { rs -> mutableListOf<Int>().also { while (rs.next()) it += rs.getInt(1) } }
            })
            val (status, reason, log) = db.readCommit()
            assertEquals("pending", status)
            assertNull(reason)
            assertNull(log)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a pending update clears stale discard metadata`(): Unit = runBlocking {
        val (dir, db) = dbWithCommit()
        try {
            db.jdbc.createStatement().use { s ->
                s.execute("UPDATE commits SET triage_status='discarded_build_broken', discard_reason='build_broken_unpatched', compiler_error_log='stale' WHERE commit_hash='c'")
            }
            db.updateCommit(CommitTriageUpdate(commitHash = "c", triageStatus = "pending"))

            val (status, reason, log) = db.readCommit()
            assertEquals("pending", status)
            assertNull(reason)
            assertNull(log)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
