package com.suarez.coder.vps.chat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

class ConversationalChatStore(
    directory: File,
    private val historyLimit: Int = 100,
) {
    private val directory = directory.canonicalFile
    private val lock = locks.computeIfAbsent(this.directory.path) { Any() }

    init {
        require(historyLimit > 0)
        require(this.directory.isDirectory || this.directory.mkdirs()) { "Cannot create chat directory" }
    }

    fun createSession(): ChatSession =
        synchronized(lock) {
            val session = ChatSession()
            write(session)
            session
        }

    fun getSession(id: String): ChatSession? =
        synchronized(lock) {
            read(id)
        }

    fun listSessions(): List<ChatSession> =
        synchronized(lock) {
            directory.listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".json") }
                .map { read(it.name.removeSuffix(".json")) ?: error("Chat session disappeared") }
                .sortedByDescending { it.createdAtMs }
        }

    fun appendMessage(
        sessionId: String,
        message: ChatMessage,
    ): ChatSession =
        synchronized(lock) {
            val session = read(sessionId) ?: throw IllegalArgumentException("Chat session not found")
            session.copy(messages = session.messages + message).also { write(it) }
        }

    fun deleteSession(id: String): Boolean =
        synchronized(lock) {
            val file = sessionFile(id)
            if (!file.exists()) {
                false
            } else {
                check(file.delete()) { "Cannot delete chat session" }
                true
            }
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

    private fun read(id: String): ChatSession? {
        val file = sessionFile(id)
        if (!file.isFile) return null
        val json = JSONObject(file.readText())
        val messages = json.getJSONArray("messages")
        return ChatSession(
            id = json.getString("id").also { require(it == id) },
            createdAtMs = json.getLong("createdAtMs"),
            messages = List(messages.length()) { messageFromJson(messages.getJSONObject(it)) },
        )
    }

    private fun write(session: ChatSession) {
        val file = sessionFile(session.id)
        val json =
            JSONObject()
                .put("id", session.id)
                .put("createdAtMs", session.createdAtMs)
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
            toolCallId = if (json.isNull("toolCallId")) null else json.getString("toolCallId"),
            createdAtMs = json.getLong("createdAtMs"),
        )
    }

    companion object {
        private val SESSION_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val locks = ConcurrentHashMap<String, Any>()
        private val sessionLocks = ConcurrentHashMap<String, Any>()
    }
}
