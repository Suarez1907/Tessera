package com.suarez.coder.vps.chat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * File-backed chat sessions. Each session is one `<id>.json` file (metadata and messages) plus an append-only
 * `<id>.events.jsonl` log of SSE events, so `Last-Event-ID` replay survives a server restart.
 */
class ConversationalChatStore(
    directory: File,
    private val historyLimit: Int = 100,
) {
    private val directory = directory.canonicalFile
    private val lock = locks.computeIfAbsent(this.directory.path) { Any() }

    /** Last event id per session, loaded from the event log on first use. Guarded by [lock]. */
    private val lastEventIds = HashMap<String, Long>()

    init {
        require(historyLimit > 0)
        require(this.directory.isDirectory || this.directory.mkdirs()) { "Cannot create chat directory" }
    }

    fun createSession(
        repo: String? = null,
        baseBranch: String? = null,
        modelProfile: String? = null,
        maxBudgetUsd: Double? = null,
    ): ChatSession =
        synchronized(lock) {
            val session =
                ChatSession(
                    repo = repo,
                    baseBranch = baseBranch,
                    modelProfile = modelProfile,
                    maxBudgetUsd = maxBudgetUsd,
                )
            write(session)
            session
        }

    fun getSession(id: String): ChatSession? =
        synchronized(lock) {
            read(id)
        }

    fun sessionExists(id: String): Boolean =
        SESSION_ID.matches(id) &&
            synchronized(lock) {
                sessionFile(id).isFile
            }

    fun listSessions(): List<ChatSession> =
        synchronized(lock) {
            directory.listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".json") && SESSION_ID.matches(it.name.removeSuffix(".json")) }
                .mapNotNull { read(it.name.removeSuffix(".json")) }
                .sortedByDescending { it.createdAtMs }
        }

    /**
     * Creates the session with [id] when it is missing, or updates the metadata of an existing one. Messages and the
     * original creation time are kept. Used to mirror a non-chat record into a stable, id-addressed session.
     */
    fun upsertSession(
        id: String,
        createdAtMs: Long,
        repo: String? = null,
        baseBranch: String? = null,
        modelProfile: String? = null,
        maxBudgetUsd: Double? = null,
    ): ChatSession =
        synchronized(lock) {
            val existing = read(id)
            val wanted =
                (existing ?: ChatSession(id = id, createdAtMs = createdAtMs)).copy(
                    repo = repo,
                    baseBranch = baseBranch,
                    modelProfile = modelProfile,
                    maxBudgetUsd = maxBudgetUsd,
                )
            if (wanted != existing) write(wanted)
            wanted
        }

    /** Replaces the message with the same id, or appends [message] when there is none. Returns false when nothing changed. */
    fun upsertMessage(
        sessionId: String,
        message: ChatMessage,
    ): Boolean =
        synchronized(lock) {
            val session = read(sessionId) ?: throw IllegalArgumentException("Chat session not found")
            val index = session.messages.indexOfFirst { it.id == message.id }
            val messages =
                if (index < 0) {
                    session.messages + message
                } else {
                    session.messages.toMutableList().also { it[index] = message }
                }
            if (messages == session.messages) return@synchronized false
            write(session.copy(messages = messages))
            true
        }

    fun appendMessage(
        sessionId: String,
        message: ChatMessage,
    ): ChatSession =
        synchronized(lock) {
            val session = read(sessionId) ?: throw IllegalArgumentException("Chat session not found")
            session.copy(messages = session.messages + message).also { write(it) }
        }

    /** Replaces one message in place, for example to record the route once the turn has decided it. */
    fun updateMessage(
        sessionId: String,
        messageId: String,
        transform: (ChatMessage) -> ChatMessage,
    ) {
        synchronized(lock) {
            val session = read(sessionId) ?: throw IllegalArgumentException("Chat session not found")
            write(session.copy(messages = session.messages.map { if (it.id == messageId) transform(it) else it }))
        }
    }

    fun deleteSession(id: String): Boolean =
        synchronized(lock) {
            val file = sessionFile(id)
            if (!file.exists()) {
                false
            } else {
                check(file.delete()) { "Cannot delete chat session" }
                eventFile(id).delete()
                lastEventIds.remove(id)
                true
            }
        }

    /** Appends one SSE event to the session log and returns its id (1, 2, 3, ... per session). */
    fun appendEvent(
        sessionId: String,
        type: String,
        data: JSONObject,
    ): Long =
        synchronized(lock) {
            check(sessionFile(sessionId).isFile) { "Chat session not found" }
            val id = (lastEventIds[sessionId] ?: scanLastEventId(sessionId)) + 1
            val line = JSONObject().put("id", id).put("type", type).put("data", data.toString()).toString()
            eventFile(sessionId).appendText(line + "\n", Charsets.UTF_8)
            lastEventIds[sessionId] = id
            id
        }

    /** Events with an id above [afterId], oldest first, at most [limit]. */
    fun eventsAfter(
        sessionId: String,
        afterId: Long,
        limit: Int = MAX_REPLAY_EVENTS,
    ): List<ChatStoredEvent> =
        synchronized(lock) {
            val file = eventFile(sessionId)
            if (!file.isFile) return@synchronized emptyList()
            file
                .useLines(Charsets.UTF_8) { lines ->
                    lines
                        .filter { it.isNotBlank() }
                        .map { JSONObject(it) }
                        .filter { it.getLong("id") > afterId }
                        .take(limit)
                        .map { ChatStoredEvent(it.getLong("id"), it.getString("type"), it.getString("data")) }
                        .toList()
                }
        }

    fun lastEventId(sessionId: String): Long =
        synchronized(lock) {
            lastEventIds[sessionId] ?: scanLastEventId(sessionId).also { lastEventIds[sessionId] = it }
        }

    fun history(sessionId: String): List<ChatMessage> {
        val messages = getSession(sessionId)?.messages ?: throw IllegalArgumentException("Chat session not found")
        val window = messages.takeLast(historyLimit)
        val firstUser = window.indexOfFirst { it.role == "user" }
        return if (firstUser < 0) emptyList() else window.drop(firstUser)
    }

    internal fun <T> withSessionLock(
        id: String,
        action: () -> T,
    ): T {
        sessionFile(id)
        val sessionLock = sessionLocks.computeIfAbsent("${directory.path}/$id") { Any() }
        return synchronized(sessionLock, action)
    }

    private fun sessionFile(id: String): File {
        require(SESSION_ID.matches(id)) { "Invalid chat session id" }
        return File(directory, "$id.json")
    }

    private fun eventFile(id: String): File {
        require(SESSION_ID.matches(id)) { "Invalid chat session id" }
        return File(directory, "$id.events.jsonl")
    }

    private fun scanLastEventId(sessionId: String): Long {
        val file = eventFile(sessionId)
        if (!file.isFile) return 0L
        return file.useLines(Charsets.UTF_8) { lines ->
            lines.filter { it.isNotBlank() }.map { JSONObject(it).getLong("id") }.lastOrNull() ?: 0L
        }
    }

    private fun read(id: String): ChatSession? {
        val file = sessionFile(id)
        if (!file.isFile) return null
        val json = JSONObject(file.readText())
        val messages = json.getJSONArray("messages")
        return ChatSession(
            id = json.getString("id").also { require(it == id) },
            createdAtMs = json.getLong("createdAtMs"),
            messages = List(messages.length()) { messageFromJson(messages.getJSONObject(it)) },
            repo = json.optStringOrNull("repo"),
            baseBranch = json.optStringOrNull("baseBranch"),
            modelProfile = json.optStringOrNull("modelProfile"),
            maxBudgetUsd = if (json.isNull("maxBudgetUsd")) null else json.getDouble("maxBudgetUsd"),
        )
    }

    private fun write(session: ChatSession) {
        val file = sessionFile(session.id)
        val json =
            JSONObject()
                .put("id", session.id)
                .put("createdAtMs", session.createdAtMs)
                .put("repo", session.repo ?: JSONObject.NULL)
                .put("baseBranch", session.baseBranch ?: JSONObject.NULL)
                .put("modelProfile", session.modelProfile ?: JSONObject.NULL)
                .put("maxBudgetUsd", session.maxBudgetUsd ?: JSONObject.NULL)
                .put("messages", JSONArray(session.messages.map(::messageToJson)))
        val temp = Files.createTempFile(directory.toPath(), ".chat-", ".tmp")
        try {
            Files.writeString(temp, json.toString())
            try {
                Files.move(temp, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun messageToJson(message: ChatMessage): JSONObject =
        JSONObject()
            .put("id", message.id)
            .put("role", message.role)
            .put("content", message.content)
            .put("toolCalls", JSONArray(message.toolCalls.map { JSONObject().put("id", it.id).put("name", it.name).put("argumentsJson", it.argumentsJson) }))
            .put("toolCallId", message.toolCallId ?: JSONObject.NULL)
            .put("createdAtMs", message.createdAtMs)
            .put("turnId", message.turnId ?: JSONObject.NULL)
            .put("clientMessageId", message.clientMessageId ?: JSONObject.NULL)
            .put("route", message.route ?: JSONObject.NULL)

    private fun messageFromJson(json: JSONObject): ChatMessage {
        val calls = json.getJSONArray("toolCalls")
        return ChatMessage(
            id = json.getString("id"),
            role = json.getString("role"),
            content = json.getString("content"),
            toolCalls =
                List(calls.length()) {
                    val call = calls.getJSONObject(it)
                    ChatToolCall(call.getString("id"), call.getString("name"), call.getString("argumentsJson"))
                },
            toolCallId = json.optStringOrNull("toolCallId"),
            createdAtMs = json.getLong("createdAtMs"),
            turnId = json.optStringOrNull("turnId"),
            clientMessageId = json.optStringOrNull("clientMessageId"),
            route = json.optStringOrNull("route"),
        )
    }

    private fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else getString(key)

    companion object {
        /**
         * `chat-` + 12 hex (current format), a bare UUID (sessions written before the contract), or `job-` + a short
         * safe token (the chat thread that mirrors a VPS job). No other characters, so the id is always a safe file name.
         */
        private val SESSION_ID =
            Regex(
                "chat-[0-9a-f]{12}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|job-[0-9A-Za-z_-]{1,64}",
            )
        private val locks = ConcurrentHashMap<String, Any>()
        private val sessionLocks = ConcurrentHashMap<String, Any>()
        const val MAX_REPLAY_EVENTS = 1_000
    }
}
