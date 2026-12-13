package pipeline.db

import java.sql.Connection
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mu.KotlinLogging

private val logger = KotlinLogging.logger {}

open class DatabaseManager(
    private val connection: Connection,
    private val heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS
) : AutoCloseable {
    private val mutex = Mutex()
    // One shared single-permit dispatcher; never create a new limitedParallelism
    // view per call, which would defeat confinement and add allocation overhead.
    private val dbDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var inTransaction = false // guarded by mutex + dbDispatcher
    private val pendingOperationMetrics = ArrayDeque<OperationMetric>() // guarded by mutex + dbDispatcher

    // Daemon thread: a heartbeat must never keep the JVM alive on its own, and
    // close() cancels it explicitly before the connection is closed.
    private val heartbeatExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "pipeline-heartbeat").apply { isDaemon = true }
    }
    private var heartbeatFuture: ScheduledFuture<*>? = null

    private data class OperationMetric(
        val operation: String,
        val durationMs: Double,
        val success: Boolean,
        val errorMessage: String?
    )

    companion object {
        // One extra commit per 200 operations instead of one per operation.
        const val METRIC_FLUSH_THRESHOLD = 200

        /** Period of the owner-process heartbeat written to evaluation_runs. */
        const val HEARTBEAT_INTERVAL_MS = 30_000L
    }

    init {
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA journal_mode=WAL")
            statement.execute("PRAGMA busy_timeout=5000")
            statement.execute("PRAGMA foreign_keys=ON")
        }
        migrateTestExecutionColumns()
        migrateTestRunColumns()
        migrateCheckerRunColumns()
        migrateEvaluationRunColumns()
        migrateSynthesisRunColumns()
        migrateTelemetrySessionColumns()
        connection.createStatement().use { statement ->
            // JDBC's execute() only runs the first statement in a multi-statement string.
            Schema.DDL.split(';').forEach { ddl ->
                if (ddl.isNotBlank()) statement.execute(ddl)
            }
        }
        if (heartbeatIntervalMs > 0) {
            heartbeatFuture = heartbeatExecutor.scheduleWithFixedDelay(
                { beat() }, heartbeatIntervalMs, heartbeatIntervalMs, TimeUnit.MILLISECONDS
            )
        }
    }

    /**
     * Stamp this process's still-running rows with the current time. The viewer
     * uses the freshest stamp as liveness proof across PID namespaces (its own
     * owner_pid check is meaningless when the pipeline runs in a container and
     * the viewer on the host), so a live run stays visibly live even while a
     * single agent turn produces no DB rows or transcript events for minutes.
     * Goes through [transaction] like every other write, so it shares the
     * single-connection mutex instead of racing it. Failures are logged and
     * swallowed: a missed beat only delays the viewer's stale detection.
     */
    private fun beat() {
        try {
            runBlocking {
                transaction("heartbeat", recordMetric = false) { c ->
                    c.prepareStatement(
                        "UPDATE evaluation_runs SET last_heartbeat_at = ? WHERE status = 'running' AND owner_pid = ?"
                    ).use { s ->
                        s.setString(1, Instant.now().toString())
                        s.setLong(2, ProcessHandle.current().pid())
                        s.executeUpdate()
                    }
                }
            }
        } catch (t: Throwable) {
            logger.warn(t) { "Heartbeat update failed" }
        }
    }

    /** JUnit failure types were added after the first databases were created. */
    private fun migrateTestExecutionColumns() {
        val columns = tableColumns("test_executions")
        if (columns.isNotEmpty() && "failure_type" !in columns) {
            connection.createStatement().use { statement ->
                statement.execute("ALTER TABLE test_executions ADD COLUMN failure_type TEXT")
            }
        }
    }

    /** Add evidence metadata to databases created by earlier pipeline versions. */
    private fun migrateTestRunColumns() {
        val columns = tableColumns("test_runs")
        if (columns.isEmpty()) return // Fresh database; the DDL creates the current schema.

        connection.createStatement().use { statement ->
            if ("timed_out" !in columns) {
                statement.execute("ALTER TABLE test_runs ADD COLUMN timed_out BOOLEAN NOT NULL DEFAULT 0")
            }
            if ("reported_failed_count" !in columns) {
                statement.execute("ALTER TABLE test_runs ADD COLUMN reported_failed_count INTEGER NOT NULL DEFAULT 0")
                // Existing failed_count values already reflect the recorded outcomes.
                statement.execute("UPDATE test_runs SET reported_failed_count = failed_count")
            }
            if ("linkage_failure" !in columns) {
                // Legacy rows had no way to record this; default to false and
                // keep their verdicts unchanged.
                statement.execute("ALTER TABLE test_runs ADD COLUMN linkage_failure BOOLEAN NOT NULL DEFAULT 0")
            }
        }
    }

    /**
     * `evaluation_runs.batch_id` was added after the first databases were
     * created. `CREATE TABLE IF NOT EXISTS` does not add columns to an
     * existing table, and the schema's index on `batch_id` would otherwise
     * fail with "no such column" before any run can start.
     */
    private fun migrateEvaluationRunColumns() {
        val columns = tableColumns("evaluation_runs")
        if (columns.isEmpty()) return // Fresh database; the DDL creates the current schema.
        if ("batch_id" !in columns) {
            connection.createStatement().use { statement ->
                statement.execute("ALTER TABLE evaluation_runs ADD COLUMN batch_id TEXT")
            }
        }
        if ("owner_pid" !in columns) {
            connection.createStatement().use { statement ->
                statement.execute("ALTER TABLE evaluation_runs ADD COLUMN owner_pid INTEGER")
            }
        }
        if ("last_heartbeat_at" !in columns) {
            connection.createStatement().use { statement ->
                statement.execute("ALTER TABLE evaluation_runs ADD COLUMN last_heartbeat_at TIMESTAMP")
            }
        }
        if ("family_id" !in columns) {
            connection.createStatement().use { statement ->
                statement.execute("ALTER TABLE evaluation_runs ADD COLUMN family_id TEXT")
            }
        }
        if ("lattice_source_run_id" !in columns) {
            connection.createStatement().use { statement ->
                statement.execute("ALTER TABLE evaluation_runs ADD COLUMN lattice_source_run_id TEXT")
            }
        }
        if ("lattice_source_benchmark_id" !in columns) {
            connection.createStatement().use { statement ->
                statement.execute("ALTER TABLE evaluation_runs ADD COLUMN lattice_source_benchmark_id TEXT")
            }
        }
    }

    private fun migrateCheckerRunColumns() {
        val columns = tableColumns("checker_runs")
        if (columns.isNotEmpty() && "timed_out" !in columns) {
            connection.createStatement().use { it.execute("ALTER TABLE checker_runs ADD COLUMN timed_out BOOLEAN NOT NULL DEFAULT 0") }
        }
    }

    private fun migrateSynthesisRunColumns() {
        val columns = tableColumns("synthesis_runs")
        if (columns.isEmpty()) return // Fresh database; the DDL creates the current schema.
        connection.createStatement().use { statement ->
            if ("decision_source" !in columns) {
                statement.execute("ALTER TABLE synthesis_runs ADD COLUMN decision_source TEXT")
            }
            if ("decision_rationale" !in columns) {
                statement.execute("ALTER TABLE synthesis_runs ADD COLUMN decision_rationale TEXT")
            }
            if ("fallback_occurred" !in columns) {
                statement.execute("ALTER TABLE synthesis_runs ADD COLUMN fallback_occurred BOOLEAN")
            }
        }
    }

    /** Tag telemetry written by earlier versions as session 1 so old rows stay attributable. */
    private fun migrateTelemetrySessionColumns() {
        listOf("llm_invocations", "guardrail_events", "compilation_events", "agent_turns").forEach { table ->
            val columns = tableColumns(table)
            if (columns.isNotEmpty() && "session_index" !in columns) {
                connection.createStatement().use { statement ->
                    statement.execute("ALTER TABLE $table ADD COLUMN session_index INTEGER NOT NULL DEFAULT 1")
                }
            }
        }
    }

    private fun tableColumns(table: String): Set<String> {
        val columns = mutableSetOf<String>()
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($table)").use { rs ->
                while (rs.next()) columns += rs.getString("name")
            }
        }
        return columns
    }

    suspend fun <T> transaction(
        operation: String = "transaction",
        recordMetric: Boolean = true,
        block: (Connection) -> T
    ): T =
        mutex.withLock {
            withContext(dbDispatcher) {
                val started = System.nanoTime()
                var success = false
                var error: Throwable? = null
                check(!inTransaction) { "Nested transactions are not supported" }
                check(connection.autoCommit) {
                    "Connection must be in auto-commit mode; BEGIN IMMEDIATE manages the transaction"
                }
                connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                inTransaction = true
                try {
                    val result = block(connection)
                    connection.createStatement().use { it.execute("COMMIT") }
                    success = true
                    result
                } catch (t: Throwable) {
                    error = t
                    runCatching {
                        connection.createStatement().use { it.execute("ROLLBACK") }
                    }
                    logger.warn(t) { "Database transaction rolled back" }
                    throw t
                } finally {
                    inTransaction = false
                    if (recordMetric) {
                        enqueueOperationMetric(
                            operation,
                            (System.nanoTime() - started) / 1_000_000.0,
                            success,
                            error
                        )
                    }
                }
            }
        }

    /** Serialized read on the same single connection (MVP intentionally has no reader pool). */
    suspend fun <T> read(
        operation: String = "read",
        recordMetric: Boolean = true,
        block: (Connection) -> T
    ): T =
        mutex.withLock {
            withContext(dbDispatcher) {
                val started = System.nanoTime()
                var success = false
                var error: Throwable? = null
                try {
                    block(connection).also { success = true }
                } catch (t: Throwable) {
                    error = t
                    throw t
                } finally {
                    if (recordMetric) {
                        enqueueOperationMetric(
                            operation,
                            (System.nanoTime() - started) / 1_000_000.0,
                            success,
                            error
                        )
                    }
                }
            }
        }

    private fun enqueueOperationMetric(operation: String, durationMs: Double, success: Boolean, error: Throwable?) {
        pendingOperationMetrics.addLast(
            OperationMetric(operation, durationMs, success, error?.message?.take(300))
        )
        if (pendingOperationMetrics.size >= METRIC_FLUSH_THRESHOLD) {
            flushOperationMetricsLocked()
        }
    }

    /** Persists buffered operation metrics in one transaction; caller must hold the DB mutex. */
    private fun flushOperationMetricsLocked() {
        if (pendingOperationMetrics.isEmpty() || inTransaction) return
        val batch = pendingOperationMetrics.toList()
        pendingOperationMetrics.clear()
        runCatching {
            connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            connection.prepareStatement(
                "INSERT INTO db_operation_metrics(operation,duration_ms,success,error_message) VALUES(?,?,?,?)"
            ).use { statement ->
                batch.forEach { metric ->
                    statement.setString(1, metric.operation)
                    statement.setDouble(2, metric.durationMs)
                    statement.setInt(3, if (metric.success) 1 else 0)
                    statement.setString(4, metric.errorMessage)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
            connection.createStatement().use { it.execute("COMMIT") }
        }.onFailure { error ->
            runCatching { connection.createStatement().use { it.execute("ROLLBACK") } }
            logger.warn(error) { "Could not flush ${batch.size} database operation metrics" }
        }
    }

    /** Flushes buffered DB operation metrics. Failure is logged but never fails the caller. */
    suspend fun flushOperationMetrics() {
        mutex.withLock {
            withContext(dbDispatcher) {
                flushOperationMetricsLocked()
            }
        }
    }

    val jdbc: Connection get() = connection

    override fun close() {
        // Stop the heartbeat first and let any in-flight beat finish, so it
        // cannot touch the connection while metrics flush / the socket closes.
        heartbeatFuture?.cancel(false)
        heartbeatExecutor.shutdown()
        try {
            heartbeatExecutor.awaitTermination(2, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        flushOperationMetricsLocked()
        connection.close()
    }
}
