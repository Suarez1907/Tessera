package com.suarez.coder.vps.chat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Chat sessions for [ConversationalChatEngine].
 *
 * With [storageDir], every session is one `<sessionId>.json` file. Each change replaces that file
 * atomically and syncs it to disk, so sessions survive a restart. On construction the store deletes
 * leftover temp files and warns about unreadable session files, which it skips instead of failing.
 *
 * Without [storageDir], sessions live only in memory for the life of this instance.
 */
class ConversationalChatStore(
    storageDir: Path? = null,
    private val historyLimit: Int = 100,
) {
    constructor(directory: File, historyLimit: Int = 100) : this(directory.toPath(), historyLimit)

    private val directory: File? = storageDir?.toFile()?.absoluteFile?.canonicalFile
    private val memory = LinkedHashMap<String, ChatSession>()
    private val memorySessionLocks = ConcurrentHashMap<String, Any>()
    private val lock: Any = directory?.let { locks.computeIfAbsent(it.path) { Any() } } ?: Any()

    init {
        require(historyLimit > 0)
        directory?.let { dir ->
            require(dir.isDirectory || dir.mkdirs()) { "Cannot create chat directory" }
            synchronized(lock) { recover(dir) }
        }
    }

    fun createSession(): ChatSession =
        synchronized(lock) {
            ChatSession().also { write(it) }
        }

    fun getSession(id: String): ChatSession? =
        synchronized(lock) {
            read(id)
        }

    fun listSessions(): List<ChatSession> =
        synchronized(lock) {
            sessionIds().mapNotNull { read(it) }.sortedByDescending { it.createdAtMs }
        }

    fun appendMessage(
        sessionId: String,
        message: ChatMessage,
    ): ChatSession = update(sessionId) { it.copy(messages = it.messages + message) }

    fun setPendingConfirmation(
        sessionId: String,
        pending: PendingConfirmation,
    ): ChatSession = update(sessionId) { it.copy(pendingConfirmation = pending) }

    fun clearPendingConfirmation(sessionId: String): ChatSession = update(sessionId) { it.copy(pendingConfirmation = null) }

    fun deleteSession(id: String): Boolean =
        synchronized(lock) {
            requireSessionId(id)
            val dir = directory
            if (dir == null) {
                memory.remove(id) != null
            } else {
                val file = File(dir, "$id.json")
                if (!file.exists()) {
                    false
                } else {
                    check(file.delete()) { "Cannot delete chat session" }
                    true
                }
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
        requireSessionId(id)
        val sessionLock =
            directory?.let { dir -> sharedSessionLocks.computeIfAbsent("${dir.path}/$id") { Any() } }
                ?: memorySessionLocks.computeIfAbsent(id) { Any() }
        return synchronized(sessionLock, action)
    }

    private fun update(
        sessionId: String,
        change: (ChatSession) -> ChatSession,
    ): ChatSession =
        synchronized(lock) {
            val session = read(sessionId) ?: throw IllegalArgumentException("Chat session not found")
            change(session).also { write(it) }
        }

    private fun recover(dir: File) {
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith(".chat-") && it.name.endsWith(".tmp") }
            .forEach { Files.deleteIfExists(it.toPath()) }
        sessionIds().forEach { read(it) }
    }

    private fun sessionIds(): List<String> {
        val dir = directory ?: return memory.keys.toList()
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".json") }
            .map { it.name.removeSuffix(".json") }
            .filter { SESSION_ID.matches(it) }
    }

    private fun read(id: String): ChatSession? {
        requireSessionId(id)
        val dir = directory ?: return memory[id]
        val file = File(dir, "$id.json")
        return if (file.isFile) parseFile(file, id) else null
    }

    private fun parseFile(
        file: File,
        id: String,
    ): ChatSession? =
        try {
            val json = JSONObject(file.readText())
            require(json.getString("id") == id) { "Session id does not match file name" }
            val messages = json.getJSONArray("messages")
            ChatSession(
                id = id,
                createdAtMs = json.getLong("createdAtMs"),
                messages = List(messages.length()) { messageFromJson(messages.getJSONObject(it)) },
                pendingConfirmation = json.optJSONObject("pendingConfirmation")?.let(::pendingFromJson),
            )
        } catch (e: Exception) {
            // Only the exception type is logged: parse errors can echo session content.
            System.err.println("WARN [chat-store] skipping unreadable session file ${file.name}: ${e.javaClass.simpleName}")
            null
        }

    private fun write(session: ChatSession) {
        val dir = directory
        if (dir == null) {
            memory[session.id] = session
            return
        }
        val json =
            JSONObject()
                .put("id", session.id)
                .put("createdAtMs", session.createdAtMs)
                .put("messages", JSONArray(session.messages.map(::messageToJson)))
                .put("pendingConfirmation", session.pendingConfirmation?.let(::pendingToJson) ?: JSONObject.NULL)
        writeAtomically(dir, File(dir, "${session.id}.json"), json.toString())
    }

    private fun writeAtomically(
        dir: File,
        target: File,
        text: String,
    ) {
        val temp = Files.createTempFile(dir.toPath(), ".chat-", ".tmp")
        try {
            FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8))
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            // Syncing the directory makes the rename itself durable. Not every platform allows it.
            runCatching { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun requireSessionId(id: String) {
        require(SESSION_ID.matches(id)) { "Invalid chat session id" }
    }

    private fun messageToJson(message: ChatMessage): JSONObject =
        JSONObject()
            .put("id", message.id)
            .put("role", message.role)
            .put("content", message.content)
            .put("toolCalls", JSONArray(message.toolCalls.map(::callToJson)))
            .put("toolCallId", message.toolCallId ?: JSONObject.NULL)
            .put("createdAtMs", message.createdAtMs)

    private fun messageFromJson(json: JSONObject): ChatMessage {
        val calls = json.getJSONArray("toolCalls")
        return ChatMessage(
            id = json.getString("id"),
            role = json.getString("role"),
            content = json.getString("content"),
            toolCalls = List(calls.length()) { callFromJson(calls.getJSONObject(it)) },
            toolCallId = if (json.isNull("toolCallId")) null else json.getString("toolCallId"),
            createdAtMs = json.getLong("createdAtMs"),
        )
    }

    private fun callToJson(call: ChatToolCall): JSONObject =
        JSONObject().put("id", call.id).put("name", call.name).put("argumentsJson", call.argumentsJson)

    private fun callFromJson(json: JSONObject): ChatToolCall =
        ChatToolCall(json.getString("id"), json.getString("name"), json.getString("argumentsJson"))

    private fun requestToJson(request: ChatTurnRequest): JSONObject =
        JSONObject()
            .put("message", request.message)
            .put("repo", request.repo ?: JSONObject.NULL)
            .put("baseBranch", request.baseBranch ?: JSONObject.NULL)
            .put("modelProfile", request.modelProfile ?: JSONObject.NULL)

    private fun requestFromJson(json: JSONObject): ChatTurnRequest =
        ChatTurnRequest(
            message = json.getString("message"),
            repo = optionalString(json, "repo"),
            baseBranch = optionalString(json, "baseBranch"),
            modelProfile = optionalString(json, "modelProfile"),
        )

    private fun pendingToJson(pending: PendingConfirmation): JSONObject =
        JSONObject()
            .put("turnId", pending.turnId)
            .put("toolCall", callToJson(pending.toolCall))
            .put("request", requestToJson(pending.request))
            .put("prompt", pending.prompt)
            .put("branch", pending.branch ?: JSONObject.NULL)
            .put("estimatedBudgetUsd", pending.estimatedBudgetUsd ?: JSONObject.NULL)
            .put("createdAtMs", pending.createdAtMs)

    private fun pendingFromJson(json: JSONObject): PendingConfirmation =
        PendingConfirmation(
            turnId = json.getString("turnId"),
            toolCall = callFromJson(json.getJSONObject("toolCall")),
            request = requestFromJson(json.getJSONObject("request")),
            prompt = json.getString("prompt"),
            branch = optionalString(json, "branch"),
            estimatedBudgetUsd = if (json.isNull("estimatedBudgetUsd")) null else json.getDouble("estimatedBudgetUsd"),
            createdAtMs = json.getLong("createdAtMs"),
        )

    private fun optionalString(
        json: JSONObject,
        key: String,
    ): String? = if (json.isNull(key)) null else json.getString(key)

    companion object {
        private val SESSION_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val locks = ConcurrentHashMap<String, Any>()
        private val sharedSessionLocks = ConcurrentHashMap<String, Any>()
    }
}
