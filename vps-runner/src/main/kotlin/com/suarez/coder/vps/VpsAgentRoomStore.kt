package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue

/** Disk-backed Agent Room messages, derived deploy locks, and the in-memory SSE fan-out bus. */
class VpsAgentRoomStore(
    dataDir: File,
    private val envProvider: (String) -> String? = System::getenv,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Used only when the rooms directory derived from [dataDir] cannot be created or written. */
    fallbackRoomsDir: File = File(System.getProperty("java.io.tmpdir"), "tessera-rooms"),
) : Closeable {
    private val roomsDir: File = resolveRoomsDir(dataDir, envProvider, fallbackRoomsDir)
    private val monitor = Any()
    private val messagesByRoom = mutableMapOf<String, MutableList<RoomMessage>>()
    private val subscribers = mutableMapOf<String, MutableSet<Subscription>>()
    private var nextId = 1L
    private val webhookExecutor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "agent-room-webhook").apply { isDaemon = true }
        }

    init {
        loadFromDisk()
    }

    data class RoomMessage(
        val id: String,
        val room: String,
        val sender: String,
        val role: String,
        val body: String,
        val mentions: List<String>,
        val lockAction: String?,
        val lockResource: String?,
        val createdAtMs: Long,
    ) {
        companion object {
            fun fromJson(obj: JSONObject): RoomMessage =
                RoomMessage(
                    id = obj.getString("id"),
                    room = obj.getString("room"),
                    sender = obj.getString("sender"),
                    role = obj.getString("role"),
                    body = obj.getString("body"),
                    mentions = obj.optJSONArray("mentions")?.let { array -> List(array.length()) { array.getString(it) } }.orEmpty(),
                    lockAction = obj.optString("lockAction").takeIf { it.isNotBlank() },
                    lockResource = obj.optString("lockResource").takeIf { it.isNotBlank() },
                    createdAtMs = obj.getLong("createdAtMs"),
                )
        }

        fun toJson(): JSONObject =
            JSONObject()
                .put("id", id)
                .put("room", room)
                .put("sender", sender)
                .put("role", role)
                .put("body", body)
                .put("mentions", JSONArray(mentions))
                .put("lockAction", lockAction ?: JSONObject.NULL)
                .put("lockResource", lockResource ?: JSONObject.NULL)
                .put("createdAtMs", createdAtMs)
    }

    data class ActiveLock(
        val resource: String,
        val holder: String,
        val room: String,
        val acquiredAtMs: Long,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("resource", resource)
                .put("holder", holder)
                .put("room", room)
                .put("acquiredAtMs", acquiredAtMs)
    }

    data class RoomSummary(
        val room: String,
        val messageCount: Int,
        val lastMessageAtMs: Long?,
        val lastSender: String?,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("room", room)
                .put("messageCount", messageCount)
                .put("lastMessageAtMs", lastMessageAtMs ?: JSONObject.NULL)
                .put("lastSender", lastSender ?: JSONObject.NULL)
    }

    inner class Subscription internal constructor(
        internal val room: String,
        internal val queue: LinkedBlockingQueue<RoomMessage>,
    ) : Closeable {
        override fun close() {
            synchronized(monitor) {
                subscribers[room]?.remove(this)
                if (subscribers[room]?.isEmpty() == true) subscribers.remove(room)
            }
        }
    }

    fun append(
        room: String,
        sender: String,
        role: String,
        body: String,
        lockAction: String? = null,
        lockResource: String? = null,
    ): RoomMessage {
        val validRoom = validateRoom(room)
        val cleanSender = sender.trim()
        val cleanRole = role.trim().lowercase()
        require(cleanSender.isNotEmpty()) { "sender zorunludur" }
        require(cleanRole in ROLES) { "Geçersiz role" }
        require(body.isNotBlank()) { "body zorunludur" }
        require(body.length <= MAX_BODY_CHARS) { "body çok uzun" }
        val action = lockAction?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        require(action == null || action in LOCK_ACTIONS) { "Geçersiz lockAction" }
        val resource = lockResource?.trim()?.takeIf { it.isNotEmpty() }
        require(action == null || resource != null) { "lockAction için lockResource zorunludur" }
        require(resource == null || RESOURCE_NAME.matches(resource)) { "Geçersiz lockResource" }

        val message =
            synchronized(monitor) {
                val created =
                    RoomMessage(
                        id = nextId++.toString(),
                        room = validRoom,
                        sender = cleanSender,
                        role = cleanRole,
                        body = body,
                        mentions = extractMentions(body),
                        lockAction = action,
                        lockResource = resource,
                        createdAtMs = clock(),
                    )
                appendAtomically(created)
                messagesByRoom.getOrPut(validRoom) { mutableListOf() }.add(created)
                created
            }
        broadcast(message)
        dispatchWebhookIfMentioned(message)
        return message
    }

    fun messages(
        room: String,
        limit: Int = 50,
        sinceId: String? = null,
        sinceMs: Long? = null,
    ): List<RoomMessage> {
        val validRoom = validateRoom(room)
        synchronized(monitor) {
            var result = messagesByRoom[validRoom].orEmpty().toList()
            if (sinceId != null) {
                val index = result.indexOfFirst { it.id == sinceId }
                result = if (index < 0) emptyList() else result.drop(index + 1)
            }
            if (sinceMs != null) result = result.filter { it.createdAtMs > sinceMs }
            return result.takeLast(limit.coerceIn(1, MAX_LIMIT))
        }
    }

    fun statusJson(): JSONObject {
        val summaries: List<RoomSummary>
        val locks: List<ActiveLock>
        synchronized(monitor) {
            val rooms = DEFAULT_CHANNELS + messagesByRoom.keys
            summaries =
                rooms.sorted().map { room ->
                    val messages = messagesByRoom[room].orEmpty()
                    RoomSummary(room, messages.size, messages.lastOrNull()?.createdAtMs, messages.lastOrNull()?.sender)
                }
            val byResource = mutableMapOf<String, ActiveLock>()
            messagesByRoom.values
                .flatten()
                .sortedBy { it.id.toLongOrNull() ?: Long.MAX_VALUE }
                .forEach messageLoop@{ message ->
                    val resource = message.lockResource ?: return@messageLoop
                    when (message.lockAction) {
                        "acquire" -> {
                            byResource[resource] =
                                ActiveLock(resource, message.sender, message.room, message.createdAtMs)
                        }

                        "release" -> {
                            byResource.remove(resource)
                        }
                    }
                }
            locks = byResource.values.sortedBy { it.resource }
        }
        return JSONObject()
            .put("ok", true)
            .put("channels", JSONArray(summaries.map { it.toJson() }))
            .put("activeLocks", JSONArray(locks.map { it.toJson() }))
    }

    fun subscribe(room: String): Subscription {
        val validRoom = validateRoom(room)
        val subscription = Subscription(validRoom, LinkedBlockingQueue(SUBSCRIBER_QUEUE_SIZE))
        synchronized(monitor) {
            subscribers.getOrPut(validRoom) { mutableSetOf() }.add(subscription)
        }
        return subscription
    }

    override fun close() {
        webhookExecutor.shutdownNow()
        synchronized(monitor) { subscribers.clear() }
    }

    private fun broadcast(message: RoomMessage) {
        val targets = synchronized(monitor) { subscribers[message.room]?.toList().orEmpty() }
        targets.forEach { subscription ->
            if (!subscription.queue.offer(message)) subscription.close()
        }
    }

    private fun dispatchWebhookIfMentioned(message: RoomMessage) {
        if (message.mentions.isEmpty()) return
        val webhook = envProvider("AGENT_ROOM_WEBHOOK_URL")?.trim()?.takeIf { it.isNotEmpty() } ?: return
        webhookExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = URI.create(webhook).toURL().openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.connectTimeout = 3_000
                connection.readTimeout = 3_000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val payload = JSONObject().put("message", message.toJson()).toString()
                connection.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { it.write(payload) }
                connection.responseCode
            } catch (_: Exception) {
                // Webhooks are best-effort. Never log the configured URL or credentials.
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun appendAtomically(message: RoomMessage) {
        val target = File(roomsDir, "${message.room}.jsonl").toPath()
        val temporary = Files.createTempFile(roomsDir.toPath(), ".${message.room}-", ".tmp")
        try {
            if (Files.exists(target)) Files.copy(target, temporary, StandardCopyOption.REPLACE_EXISTING)
            Files
                .newBufferedWriter(
                    temporary,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.APPEND,
                ).use { writer ->
                    writer.write(message.toJson().toString())
                    writer.newLine()
                }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun loadFromDisk() {
        roomsDir.listFiles { file -> file.isFile && file.name.endsWith(".jsonl") }.orEmpty().sortedBy { it.name }.forEach { file ->
            val room = file.name.removeSuffix(".jsonl")
            if (!ROOM_NAME.matches(room)) return@forEach
            file.forEachLine(Charsets.UTF_8) { line ->
                val message = runCatching { RoomMessage.fromJson(JSONObject(line)) }.getOrNull() ?: return@forEachLine
                if (message.room != room) return@forEachLine
                messagesByRoom.getOrPut(room) { mutableListOf() }.add(message)
                nextId = maxOf(nextId, (message.id.toLongOrNull() ?: 0L) + 1)
            }
        }
    }

    companion object {
        /** Explicit rooms directory. When set, it is used as-is and failures are not masked by a fallback. */
        const val ROOMS_DIR_ENV = "TESSERA_ROOMS_DIR"
        val DEFAULT_CHANNELS = linkedSetOf("genel", "tessera", "taktikx", "deploy-kilidi")
        private val ROOM_NAME = Regex("[a-z0-9_-]+")
        private val RESOURCE_NAME = Regex("[a-z0-9_-]+")
        private val ROLES = setOf("gemini", "claude", "tessera", "user", "system")
        private val LOCK_ACTIONS = setOf("acquire", "release")
        private val MENTION = Regex("(?<![A-Za-z0-9_])@([A-Za-z0-9_][A-Za-z0-9_-]{0,63})")
        private const val MAX_BODY_CHARS = 8_000
        private const val MAX_LIMIT = 200
        private const val SUBSCRIBER_QUEUE_SIZE = 256

        /**
         * Picks the rooms directory. Order: [ROOMS_DIR_ENV] when set (no fallback), then `dataDir/rooms`,
         * then [fallbackDir] when the derived directory cannot be created or written (sandboxes, dev machines).
         */
        internal fun resolveRoomsDir(
            dataDir: File,
            envProvider: (String) -> String?,
            fallbackDir: File,
        ): File {
            val explicit = envProvider(ROOMS_DIR_ENV)?.trim()?.takeIf { it.isNotEmpty() }
            if (explicit != null) {
                val dir = File(explicit)
                require(ensureWritableDir(dir)) { "Oda veri dizini oluşturulamadı" }
                return dir
            }
            val derived = File(dataDir, "rooms")
            if (ensureWritableDir(derived)) return derived
            require(ensureWritableDir(fallbackDir)) { "Oda veri dizini oluşturulamadı" }
            return fallbackDir
        }

        private fun ensureWritableDir(dir: File): Boolean =
            try {
                Files.createDirectories(dir.toPath())
                dir.isDirectory && Files.isWritable(dir.toPath())
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }

        fun validateRoom(room: String): String {
            require(ROOM_NAME.matches(room)) { "Geçersiz oda adı; yalnızca [a-z0-9_-]+ kullanılabilir" }
            return room
        }

        fun extractMentions(body: String): List<String> =
            MENTION
                .findAll(body)
                .map { it.groupValues[1] }
                .distinct()
                .toList()
    }
}
