package pipeline.runners

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import mu.KotlinLogging
import pipeline.stages.AgentEventType
import pipeline.stages.AgentTranscriptEvent
import pipeline.stages.TokenUsage
import pipeline.util.Env

internal data class OpenCodeReasoning(
    val sessionId: String,
    val partId: String,
    val messageId: String,
    val timeCreated: Long,
    val turnIndex: Int,
    val text: String,
    val reasoningTokens: Int?
)

private data class ChildSessionRow(
    val id: String,
    val parentId: String,
    val title: String?
)

private data class LegacyPartRow(
    val timeCreated: Long,
    val data: JsonObject
)

private data class LegacyMessageGroup(
    val id: String,
    val timeCreated: Long,
    val data: JsonObject,
    val parts: MutableList<LegacyPartRow> = mutableListOf()
)

/**
 * OpenCode stores provider credentials in its global SQLite DB. The pipeline
 * isolates agent sessions in a separate DB so a killed agent cannot corrupt the
 * user's chats, but a blank DB has no OpenCode Go account/credential rows and
 * the provider router therefore reports `provider.no-route`.
 *
 * This helper builds a one-run DB from the global schema and copies only the
 * schema/account/migration/catalog rows needed for provider routing. It never
 * copies chat/session history.
 */
object OpenCodeDb {
    private val log = KotlinLogging.logger {}
    private val json = Json { ignoreUnknownKeys = true }
    private val registeredForExit = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val cloneLock = Any()

    private val copiedTables = listOf(
        "account",
        "account_state",
        "credential",
        "control_account",
        "migration",
        "kv"
    )

    fun prepare(target: File = defaultTarget()): File? {
        registerForExit(target)
        return prepare(locateGlobalDb(), target)
    }

    private fun registerForExit(target: File) {
        val base = target.absoluteFile
        if (!registeredForExit.add(base.path)) return
        Runtime.getRuntime().addShutdownHook(Thread({
            listOf(base, File(base.path + "-wal"), File(base.path + "-shm"), File(base.path + "-journal"))
                .forEach { runCatching { it.delete() } }
        }, "opencode-db-cleanup-${base.name}"))
    }

    internal fun prepare(global: File?, target: File): File? {
        if (global == null) {
            log.warn { "OpenCode global DB not found; agents will use private empty databases" }
            return null
        }
        if (target.exists() && !target.delete()) {
            log.warn { "Could not replace ${target.absolutePath}; using a fresh path" }
        }
        target.parentFile?.mkdirs()
        Class.forName("org.sqlite.JDBC")

        return runCatching {
            DriverManager.getConnection("jdbc:sqlite:${global.absolutePath}").use { source ->
                source.createStatement().use { it.execute("PRAGMA busy_timeout=10000") }
            }
            DriverManager.getConnection("jdbc:sqlite:${target.absolutePath}").use { db ->
                db.createStatement().use { it.execute("PRAGMA busy_timeout=10000") }
                copySchema(global, db)
                copyRows(global, db)
            }
            log.info { "Prepared isolated OpenCode DB at ${target.absolutePath}" }
            target
        }.getOrElse { error ->
            throw IllegalStateException("Could not seed isolated OpenCode DB from ${global.absolutePath}", error)
        }
    }

    /** Creates a private, transactionally consistent per-invocation copy of the seeded DB. */
    fun cloneForInvocation(seed: File?, target: File): File {
        target.parentFile?.mkdirs()
        Class.forName("org.sqlite.JDBC")
        if (seed != null) {
            check(seed.isFile) { "Seed OpenCode DB missing: ${seed.absolutePath}" }
            val escaped = target.absolutePath.replace("'", "''")
            synchronized(cloneLock) {
                if (target.exists() && !target.delete()) {
                    throw IllegalStateException("Could not replace target OpenCode DB ${target.absolutePath}")
                }
                DriverManager.getConnection("jdbc:sqlite:${seed.absolutePath}").use { source ->
                    source.createStatement().use {
                        it.execute("PRAGMA busy_timeout=10000")
                        it.execute("VACUUM INTO '$escaped'")
                    }
                }
            }
            check(target.isFile && target.length() > 0L) {
                "Cloned OpenCode DB is empty: ${target.absolutePath}"
            }
        } else {
            DriverManager.getConnection("jdbc:sqlite:${target.absolutePath}").use { db ->
                db.createStatement().use { it.execute("PRAGMA busy_timeout=10000") }
            }
        }
        return target
    }

    /**
     * Read final assistant reasoning parts for only the sessions observed in a
     * single `opencode run`. OpenCode's JSON stream is not consistent across
     * versions about emitting reasoning; the run database is the durable source
     * of truth when its part rows are available.
     */
    internal fun readReasoning(database: File, sessionIds: Set<String>): List<OpenCodeReasoning> {
        if (sessionIds.isEmpty()) return emptyList()
        if (!database.isFile) {
            log.warn { "OpenCode run database is missing; cannot collect reasoning for ${sessionIds.size} session(s)" }
            return emptyList()
        }

        return runCatching {
            Class.forName("org.sqlite.JDBC")
            DriverManager.getConnection("jdbc:sqlite:${database.absolutePath}").use { connection ->
                readReasoning(connection, sessionIds)
            }
        }.onFailure { error ->
            log.warn(error) { "Could not read reasoning from OpenCode run database ${database.absolutePath}" }
        }.getOrDefault(emptyList())
    }

    /**
     * Read transcripts and token usage for all descendant subagent sessions
     * spawned by [rootSessionIds]. Root sessions themselves are never emitted.
     */
    internal fun readChildSessions(database: File, rootSessionIds: Set<String>): List<AgentTranscriptEvent> {
        if (rootSessionIds.isEmpty()) return emptyList()
        if (!database.isFile) {
            log.warn { "OpenCode run database is missing; cannot collect child sessions for ${rootSessionIds.size} session(s)" }
            return emptyList()
        }

        return runCatching {
            Class.forName("org.sqlite.JDBC")
            DriverManager.getConnection("jdbc:sqlite:${database.absolutePath}").use { connection ->
                readChildSessions(connection, rootSessionIds)
            }
        }.onFailure { error ->
            log.warn(error) { "Could not read child sessions from OpenCode run database ${database.absolutePath}" }
        }.getOrDefault(emptyList())
    }

    private fun readChildSessions(connection: Connection, rootSessionIds: Set<String>): List<AgentTranscriptEvent> {
        val children = findChildSessions(connection, rootSessionIds)
        if (children.isEmpty()) return emptyList()

        val useSessionMessage = hasTable(connection, "session_message")
        val useLegacy = !useSessionMessage && hasTable(connection, "message") && hasTable(connection, "part")
        if (!useSessionMessage && !useLegacy) {
            log.warn { "OpenCode run database has neither the session_message nor the legacy message/part tables" }
            return emptyList()
        }

        return buildList {
            for (child in children) {
                if (useSessionMessage) {
                    addAll(readSessionMessageChildEvents(connection, child))
                } else {
                    addAll(readLegacyChildEvents(connection, child))
                }
            }
        }
    }

    private fun findChildSessions(connection: Connection, rootSessionIds: Set<String>): List<ChildSessionRow> {
        val sessionTable = when {
            hasTable(connection, "session_v2") -> "session_v2"
            hasTable(connection, "session") -> "session"
            else -> return emptyList()
        }
        val columns = tableColumns(connection, sessionTable)
        if ("id" !in columns || "parent_id" !in columns) {
            log.warn { "OpenCode table $sessionTable lacks id/parent_id columns; skipping child session capture" }
            return emptyList()
        }
        val titleExpr = if ("title" in columns) "title" else "NULL"
        val orderBy = if ("time_created" in columns) "ORDER BY time_created, id" else "ORDER BY id"
        val query = "SELECT id, $titleExpr FROM $sessionTable WHERE parent_id = ? $orderBy"

        val visited = rootSessionIds.toMutableSet()
        val queue = ArrayDeque<String>().apply { addAll(rootSessionIds) }
        val children = mutableListOf<ChildSessionRow>()
        connection.prepareStatement(query).use { statement ->
            while (queue.isNotEmpty()) {
                val parentId = queue.removeFirst()
                statement.setString(1, parentId)
                statement.executeQuery().use { rows ->
                    while (rows.next()) {
                        val childId = rows.getString(1)
                        val title = rows.getString(2)
                        if (visited.add(childId)) {
                            children += ChildSessionRow(id = childId, parentId = parentId, title = title)
                            queue.addLast(childId)
                        }
                    }
                }
            }
        }
        return children
    }

    private fun readSessionMessageChildEvents(
        connection: Connection,
        child: ChildSessionRow
    ): List<AgentTranscriptEvent> {
        val columns = tableColumns(connection, "session_message")
        val orderBy = if ("seq" in columns) "ORDER BY seq, time_created, id" else "ORDER BY time_created, id"
        val query = """SELECT id, type, time_created, data
                       FROM session_message
                       WHERE session_id = ?
                       $orderBy"""
        val events = mutableListOf<AgentTranscriptEvent>()
        var turnIndex = 0
        connection.prepareStatement(query).use { statement ->
            statement.setString(1, child.id)
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val messageId = rows.getString(1)
                    val type = rows.getString(2)
                    val timeCreated = rows.getLong(3)
                    val data = parseObject(rows.getString(4))
                    if (data == null) {
                        log.warn { "Ignoring malformed OpenCode child message $messageId in session ${child.id}" }
                        continue
                    }
                    val timestamp = formatTimestamp(timeCreated)
                    when (type) {
                        "user" -> {
                            val prompt = extractUserPromptText(data)
                            if (prompt != null) {
                                events += childEvent(
                                    child = child,
                                    timestamp = timestamp,
                                    eventType = AgentEventType.INITIAL_PROMPT,
                                    turnIndex = 0,
                                    content = prompt
                                )
                            }
                        }
                        "assistant" -> {
                            turnIndex++
                            events += childEvent(
                                child = child,
                                timestamp = timestamp,
                                eventType = AgentEventType.STEP_START,
                                turnIndex = turnIndex
                            )
                            val messageReasoningTokens = parseReasoningTokens(data)
                            var reasoningTokensAssigned = false
                            val content = data["content"] as? JsonArray
                            content?.forEach { item ->
                                val part = item as? JsonObject ?: return@forEach
                                reasoningTokensAssigned = appendAssistantPartEvents(
                                    events = events,
                                    child = child,
                                    part = part,
                                    turnIndex = turnIndex,
                                    timestamp = timestamp,
                                    messageReasoningTokens = messageReasoningTokens,
                                    reasoningTokensAssigned = reasoningTokensAssigned
                                )
                            }
                            val usage = parseTokenUsage(data)
                            events += childEvent(
                                child = child,
                                timestamp = timestamp,
                                eventType = AgentEventType.STEP_FINISH,
                                turnIndex = turnIndex,
                                tokenUsage = usage,
                                reasoningTokens = usage?.reasoningTokens ?: messageReasoningTokens
                            )
                        }
                    }
                }
            }
        }
        return events
    }

    private fun readLegacyChildEvents(
        connection: Connection,
        child: ChildSessionRow
    ): List<AgentTranscriptEvent> {
        val query = """SELECT m.id, m.time_created, m.data, p.id, p.time_created, p.data
                       FROM message m
                       LEFT JOIN part p ON p.message_id = m.id
                       WHERE m.session_id = ?
                       ORDER BY m.time_created, m.id, p.time_created, p.id"""
        val messages = linkedMapOf<String, LegacyMessageGroup>()
        connection.prepareStatement(query).use { statement ->
            statement.setString(1, child.id)
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val messageId = rows.getString(1)
                    val messageTime = rows.getLong(2)
                    val messageRaw = rows.getString(3)
                    val partId = rows.getString(4)
                    val partTime = rows.getLong(5)
                    val partRaw = rows.getString(6)

                    var group = messages[messageId]
                    if (group == null) {
                        val messageData = parseObject(messageRaw)
                        if (messageData == null) {
                            log.warn { "Ignoring malformed OpenCode child message $messageId in session ${child.id}" }
                            continue
                        }
                        group = LegacyMessageGroup(id = messageId, timeCreated = messageTime, data = messageData)
                        messages[messageId] = group
                    }
                    if (partId != null && partRaw != null) {
                        val partData = parseObject(partRaw)
                        if (partData == null) {
                            log.warn { "Ignoring malformed OpenCode child part $partId in session ${child.id}" }
                        } else {
                            group.parts += LegacyPartRow(timeCreated = partTime, data = partData)
                        }
                    }
                }
            }
        }

        val events = mutableListOf<AgentTranscriptEvent>()
        var turnIndex = 0
        for (group in messages.values) {
            val role = stringValue(group.data, "role") ?: stringValue(group.data, "type")
            val msgTimestamp = formatTimestamp(group.timeCreated)
            when (role) {
                "user" -> {
                    val prompt = extractUserPromptText(group.data)
                        ?: group.parts.mapNotNull { part -> extractTextPart(part.data) }
                            .takeIf { it.isNotEmpty() }
                            ?.joinToString("\n")
                    if (prompt != null) {
                        events += childEvent(
                            child = child,
                            timestamp = msgTimestamp,
                            eventType = AgentEventType.INITIAL_PROMPT,
                            turnIndex = 0,
                            content = prompt
                        )
                    }
                }
                "assistant" -> {
                    turnIndex++
                    events += childEvent(
                        child = child,
                        timestamp = msgTimestamp,
                        eventType = AgentEventType.STEP_START,
                        turnIndex = turnIndex
                    )
                    val messageReasoningTokens = parseReasoningTokens(group.data)
                    var reasoningTokensAssigned = false
                    for (part in group.parts) {
                        val partTimestamp = formatTimestamp(if (part.timeCreated > 0L) part.timeCreated else group.timeCreated)
                        reasoningTokensAssigned = appendAssistantPartEvents(
                            events = events,
                            child = child,
                            part = part.data,
                            turnIndex = turnIndex,
                            timestamp = partTimestamp,
                            messageReasoningTokens = messageReasoningTokens,
                            reasoningTokensAssigned = reasoningTokensAssigned
                        )
                    }
                    val usage = parseTokenUsage(group.data)
                    events += childEvent(
                        child = child,
                        timestamp = msgTimestamp,
                        eventType = AgentEventType.STEP_FINISH,
                        turnIndex = turnIndex,
                        tokenUsage = usage,
                        reasoningTokens = usage?.reasoningTokens ?: messageReasoningTokens
                    )
                }
            }
        }
        return events
    }

    private fun appendAssistantPartEvents(
        events: MutableList<AgentTranscriptEvent>,
        child: ChildSessionRow,
        part: JsonObject,
        turnIndex: Int,
        timestamp: String,
        messageReasoningTokens: Int?,
        reasoningTokensAssigned: Boolean
    ): Boolean {
        var assigned = reasoningTokensAssigned
        when (stringValue(part, "type")) {
            "reasoning" -> {
                val text = stringValue(part, "text") ?: return assigned
                events += childEvent(
                    child = child,
                    timestamp = timestamp,
                    eventType = AgentEventType.REASONING,
                    turnIndex = turnIndex,
                    content = text,
                    reasoningTokens = if (assigned) null else messageReasoningTokens
                )
                assigned = true
            }
            "text" -> {
                val text = stringValue(part, "text") ?: return assigned
                events += childEvent(
                    child = child,
                    timestamp = timestamp,
                    eventType = AgentEventType.MESSAGE,
                    turnIndex = turnIndex,
                    content = text
                )
            }
            "tool", "tool-call", "tool_use", "tool_call" -> {
                val toolName = stringValue(part, "tool") ?: stringValue(part, "name") ?: stringValue(part, "toolName")
                val state = part["state"] as? JsonObject
                val toolArgs = extractToolArguments(state?.get("input") ?: part["input"] ?: part["args"])
                events += childEvent(
                    child = child,
                    timestamp = timestamp,
                    eventType = AgentEventType.TOOL_CALL,
                    turnIndex = turnIndex,
                    toolName = toolName,
                    toolArguments = toolArgs,
                    content = toolName
                )
                val output = extractToolOutput(state?.get("output") ?: part["output"] ?: part["result"])
                if (output != null) {
                    events += childEvent(
                        child = child,
                        timestamp = timestamp,
                        eventType = AgentEventType.TOOL_RESULT,
                        turnIndex = turnIndex,
                        toolName = toolName,
                        toolResult = output
                    )
                }
            }
            "tool-result", "tool_result" -> {
                val toolName = stringValue(part, "tool") ?: stringValue(part, "name") ?: stringValue(part, "toolName")
                val state = part["state"] as? JsonObject
                val output = extractToolOutput(part["output"] ?: part["result"] ?: part["content"] ?: state?.get("output"))
                events += childEvent(
                    child = child,
                    timestamp = timestamp,
                    eventType = AgentEventType.TOOL_RESULT,
                    turnIndex = turnIndex,
                    toolName = toolName,
                    toolResult = output
                )
            }
        }
        return assigned
    }

    private fun childEvent(
        child: ChildSessionRow,
        timestamp: String,
        eventType: AgentEventType,
        turnIndex: Int,
        toolName: String? = null,
        toolArguments: Map<String, JsonElement>? = null,
        toolResult: String? = null,
        content: String? = null,
        tokenUsage: TokenUsage? = null,
        reasoningTokens: Int? = null
    ): AgentTranscriptEvent = AgentTranscriptEvent(
        timestamp = timestamp,
        eventType = eventType,
        turnIndex = turnIndex,
        toolName = toolName,
        toolArguments = toolArguments,
        toolResult = toolResult,
        content = content,
        tokenUsage = tokenUsage,
        reasoningTokens = reasoningTokens,
        subagentSessionId = child.id,
        parentSessionId = child.parentId,
        subagentTitle = child.title
    )

    private fun extractUserPromptText(data: JsonObject): String? {
        stringValue(data, "text")?.let { return it }
        val content = data["content"] ?: return null
        if (content is JsonPrimitive && content.isString) return content.contentOrNull
        if (content !is JsonArray) return null
        val texts = content.mapNotNull { item ->
            when (item) {
                is JsonPrimitive -> if (item.isString) item.contentOrNull else null
                is JsonObject -> extractTextPart(item)
                else -> null
            }
        }
        return texts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun extractTextPart(part: JsonObject): String? {
        val type = stringValue(part, "type")
        if (type != null && type != "text" && type != "input_text") return null
        return stringValue(part, "text") ?: stringValue(part, "content")
    }

    private fun extractToolArguments(raw: JsonElement?): Map<String, JsonElement>? = when (raw) {
        is JsonObject -> raw.entries.associate { (k, v) -> k to v }
        is JsonPrimitive -> if (raw.isString) {
            parseObject(raw.content)?.entries?.associate { (k, v) -> k to v }
        } else {
            null
        }
        else -> null
    }

    private fun extractToolOutput(raw: JsonElement?): String? =
        raw?.takeUnless { it is JsonNull }?.let(::primitiveOrText)

    private fun formatTimestamp(epochMillis: Long): String =
        runCatching {
            if (epochMillis > 0L) Instant.ofEpochMilli(epochMillis).toString() else Instant.now().toString()
        }.getOrDefault(Instant.now().toString())

    private fun readReasoning(connection: Connection, sessionIds: Set<String>): List<OpenCodeReasoning> =
        when {
            hasTable(connection, "session_message") -> readSessionMessageReasoning(connection, sessionIds)
            hasTable(connection, "message") && hasTable(connection, "part") ->
                readLegacyReasoning(connection, sessionIds)
            else -> {
                log.warn { "OpenCode run database has neither the session_message nor the legacy message/part tables" }
                emptyList()
            }
        }

    private fun hasTable(connection: Connection, name: String): Boolean =
        connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?").use { statement ->
            statement.setString(1, name)
            statement.executeQuery().use { it.next() }
        }

    private fun tableColumns(connection: Connection, table: String): Set<String> = buildSet {
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($table)").use { rs ->
                while (rs.next()) add(rs.getString("name"))
            }
        }
    }

    /**
     * OpenCode 2.x layout: one `session_message` row per message whose JSON `data`
     * carries a `content` array (`text`, `reasoning`, ...) and message-level
     * `tokens`. `session_part` is not populated for assistant content, and
     * content items have no ids, so part ids are synthesized as `<messageId>:<index>`.
     */
    private fun readSessionMessageReasoning(connection: Connection, sessionIds: Set<String>): List<OpenCodeReasoning> {
        val placeholders = sessionIds.joinToString(",") { "?" }
        val query = """SELECT id, session_id, time_created, data
                       FROM session_message
                       WHERE type='assistant' AND session_id IN ($placeholders)
                       ORDER BY session_id, seq"""
        val nextTurnBySession = mutableMapOf<String, Int>()
        val reasoning = mutableListOf<OpenCodeReasoning>()
        connection.prepareStatement(query).use { statement ->
            sessionIds.forEachIndexed { index, sessionId -> statement.setString(index + 1, sessionId) }
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val messageId = rows.getString(1)
                    val sessionId = rows.getString(2)
                    val messageTime = rows.getLong(3)
                    val data = parseObject(rows.getString(4))
                    if (data == null) {
                        log.warn { "Ignoring malformed OpenCode message data in session $sessionId" }
                        continue
                    }
                    val turnIndex = (nextTurnBySession[sessionId] ?: 0) + 1
                    nextTurnBySession[sessionId] = turnIndex

                    val messageTokens = (data["tokens"] as? JsonObject)?.let { intValue(it, "reasoning") }
                    var tokensAssigned = false
                    val content = data["content"] as? JsonArray ?: continue
                    content.forEachIndexed { index, item ->
                        val part = item as? JsonObject ?: return@forEachIndexed
                        if (stringValue(part, "type") != "reasoning") return@forEachIndexed
                        val text = stringValue(part, "text")
                        if (text == null) {
                            log.warn { "Ignoring OpenCode reasoning content without text (message $messageId)" }
                            return@forEachIndexed
                        }
                        reasoning += OpenCodeReasoning(
                            sessionId = sessionId,
                            partId = "$messageId:$index",
                            messageId = messageId,
                            timeCreated = messageTime,
                            turnIndex = turnIndex,
                            text = text,
                            reasoningTokens = if (tokensAssigned) null else messageTokens
                        )
                        tokensAssigned = true
                    }
                }
            }
        }
        return reasoning
    }

    /** OpenCode 1.x layout (`message` + `part` tables). */
    private fun readLegacyReasoning(connection: Connection, sessionIds: Set<String>): List<OpenCodeReasoning> {
        val placeholders = sessionIds.joinToString(",") { "?" }
        val query = """SELECT p.id, p.message_id, p.session_id, p.time_created, p.data, m.data
                       FROM part p JOIN message m ON m.id=p.message_id
                       WHERE p.session_id IN ($placeholders)
                       ORDER BY p.session_id, m.time_created, m.id, p.time_created, p.id"""
        val turnByMessage = mutableMapOf<String, Int>()
        val nextTurnBySession = mutableMapOf<String, Int>()
        val countedReasoningTokens = mutableSetOf<String>()
        val reasoning = mutableListOf<OpenCodeReasoning>()
        connection.prepareStatement(query).use { statement ->
            sessionIds.forEachIndexed { index, sessionId -> statement.setString(index + 1, sessionId) }
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val partId = rows.getString(1)
                    val messageId = rows.getString(2)
                    val sessionId = rows.getString(3)
                    val partTimeCreated = rows.getLong(4)
                    val partData = parseObject(rows.getString(5))
                    val messageData = parseObject(rows.getString(6))
                    if (partData == null || messageData == null) {
                        log.warn { "Ignoring malformed OpenCode part/message data in session $sessionId" }
                        continue
                    }
                    if (stringValue(messageData, "role") != "assistant") continue

                    val turnIndex = turnByMessage.getOrPut(messageId) {
                        (nextTurnBySession[sessionId] ?: 0) + 1
                    }
                    nextTurnBySession[sessionId] = maxOf(nextTurnBySession[sessionId] ?: 0, turnIndex)

                    if (stringValue(partData, "type") != "reasoning") continue
                    val text = stringValue(partData, "text")
                    if (text == null) {
                        log.warn { "Ignoring OpenCode reasoning part without text (part $partId)" }
                        continue
                    }
                    val tokens = if (countedReasoningTokens.add(messageId)) {
                        (messageData["tokens"] as? JsonObject)?.let { intValue(it, "reasoning") }
                    } else {
                        null
                    }
                    reasoning += OpenCodeReasoning(
                        sessionId = sessionId,
                        partId = partId,
                        messageId = messageId,
                        timeCreated = partTimeCreated,
                        turnIndex = turnIndex,
                        text = text,
                        reasoningTokens = tokens
                    )
                }
            }
        }
        return reasoning
    }

    internal fun parseTokenUsage(part: JsonObject?): TokenUsage? {
        val tokens = part?.get("tokens") as? JsonObject ?: return null
        val prompt = intValue(tokens, "input") ?: 0
        val completion = intValue(tokens, "output") ?: 0
        val reasoning =
            intValue(tokens, "reasoning")
                ?: part.let { intValue(it, "reasoning_tokens") }
                ?: 0
        val cache = tokens["cache"] as? JsonObject
        val cacheRead =
            cache?.let { intValue(it, "read") }
                ?: intValue(tokens, "cache_read")
                ?: intValue(tokens, "cache_read_tokens")
                ?: intValue(part, "cache_read_tokens")
                ?: 0
        val cacheWrite =
            cache?.let { intValue(it, "write") }
                ?: intValue(tokens, "cache_write")
                ?: intValue(tokens, "cache_write_tokens")
                ?: intValue(part, "cache_write_tokens")
                ?: 0
        val rawTotal = intValue(tokens, "total")
        val accounted = prompt + completion + reasoning + cacheRead + cacheWrite
        // When prompt-cache tokens are present, providers vary on whether `tokens.total`
        // omits cache/reasoning or already sums all components; taking maxOf avoids
        // both undercounting and double-counting. Without cache, preserve `tokens.total + reasoning`.
        val total = if (cacheRead + cacheWrite > 0) {
            maxOf(rawTotal ?: 0, accounted)
        } else {
            (rawTotal ?: (prompt + completion)) + reasoning
        }
        return TokenUsage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = total,
            reasoningTokens = reasoning,
            cacheReadTokens = cacheRead,
            cacheWriteTokens = cacheWrite
        )
    }

    internal fun parseReasoningTokens(part: JsonObject?): Int? {
        val tokens = part?.get("tokens") as? JsonObject
        return tokens?.let { intValue(it, "reasoning") } ?: part?.let { intValue(it, "reasoning_tokens") }
    }

    internal fun primitiveOrText(element: JsonElement): String =
        when (element) {
            is JsonPrimitive ->
                if (element.isString) element.contentOrNull ?: element.toString() else element.toString()
            else -> element.toString()
        }

    private fun parseObject(raw: String?): JsonObject? =
        raw?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }

    private fun stringValue(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.contentOrNull

    private fun intValue(obj: JsonObject, key: String): Int? =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    private fun defaultTarget(): File =
        File(Env.get("PIPELINE_OPENCODE_DB") ?: "data/opencode-agent-${ProcessHandle.current().pid()}.db")

    private fun locateGlobalDb(): File? {
        val home = System.getProperty("user.home")
        return listOfNotNull(
            Env.get("OPENCODE_GLOBAL_DB")?.let(::File),
            File(home, ".local/share/opencode/opencode.db"),
            File(home, "Library/Application Support/opencode/opencode.db"),
            Env.get("XDG_DATA_HOME")?.let { File(it, "opencode/opencode.db") }
        ).firstOrNull { it.isFile }
    }

    private fun copySchema(global: File, db: Connection) {
        DriverManager.getConnection("jdbc:sqlite:${global.absolutePath}").use { source ->
            source.createStatement().use { it.execute("PRAGMA busy_timeout=10000") }
            val statements = source.createStatement().use { statement ->
                statement.executeQuery(
                    """SELECT sql FROM sqlite_master
                       WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%'
                       ORDER BY CASE type WHEN 'table' THEN 0 WHEN 'index' THEN 1 WHEN 'trigger' THEN 2 ELSE 3 END"""
                ).use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
            db.createStatement().use { statement ->
                statements.forEach { statement.execute(it) }
            }
        }
    }

    private fun copyRows(global: File, db: Connection) {
        val escaped = global.absolutePath.replace("'", "''")
        db.createStatement().use {
            it.execute("PRAGMA busy_timeout=10000")
            it.execute("ATTACH DATABASE '$escaped' AS source")
            it.execute("PRAGMA source.busy_timeout=10000")
        }
        try {
            copiedTables.forEach { table ->
                val columns = db.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA table_info($table)").use { rs ->
                        buildList { while (rs.next()) add(rs.getString(2)) }
                    }
                }
                if (columns.isEmpty()) return@forEach
                val list = columns.joinToString(",")
                db.createStatement().use { statement ->
                    statement.execute("INSERT OR REPLACE INTO main.$table ($list) SELECT $list FROM source.$table")
                }
            }
        } finally {
            runCatching { db.createStatement().use { it.execute("DETACH DATABASE source") } }
        }
    }
}
