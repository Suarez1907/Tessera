package com.suarez.coder.vps.conversation

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap

/** Where a chat stood at one moment: what it had delivered, what it had not, and how long the conversation was. */
internal data class Standing(
    /** The branch with the work of the chat; blank while nothing was delivered. */
    val branch: String,
    val prUrl: String,
    /** The commit whose files the model has seen. */
    val head: String,
    /** A git tree with changes to [head] that were never delivered; blank when there are none. */
    val unfinished: String,
    /** How many messages the conversation had, and what the provider counted for them. Both 0 when it began anew since. */
    val messages: Int,
    val contextTokens: Long,
    /** The chat itself closed [prUrl], because the user took back all of it. */
    val withdrawn: Boolean = false,
) {
    /** The same code, but nothing is left of the conversation as it was then. */
    fun withoutPlace(): Standing = copy(messages = 0, contextTokens = 0L)

    fun toJson(): JSONObject =
        JSONObject()
            .put("branch", branch)
            .put("prUrl", prUrl)
            .put("head", head)
            .put("unfinished", unfinished)
            .put("messages", messages)
            .put("contextTokens", contextTokens)
            .put("withdrawn", withdrawn)

    companion object {
        fun fromJson(o: JSONObject) =
            Standing(
                branch = o.optString("branch"),
                prUrl = o.optString("prUrl"),
                head = o.optString("head"),
                unfinished = o.optString("unfinished"),
                messages = o.optInt("messages"),
                contextTokens = o.optLong("contextTokens"),
                withdrawn = o.optBoolean("withdrawn"),
            )
    }
}

/** Something that the user said in a chat. */
internal data class Said(
    /** The [StoredConversation.fingerprint] of it. */
    val text: String,
    /** Where the chat stood just before it. Null when git could not tell. */
    val before: Standing?,
)

/** A chat between two of its jobs. */
internal data class StoredConversation(
    val repo: String,
    /** Endpoint and model that wrote the replies. Another one cannot read the private reasoning in them. */
    val worker: String,
    /** The conversation as the provider saw it, with stand-ins in the place of secrets. */
    val messages: List<JSONObject>,
    val standing: Standing,
    /** What the user said, oldest first. */
    val said: List<Said>,
    /** When the provider last read the conversation. */
    val savedAtMs: Long,
    /** What the model still has to be told with the next message. */
    val pending: String = "",
) {
    /** The conversation as it was when only the first [count] things had been said. The code stands as it did last. */
    fun cutTo(count: Int): StoredConversation {
        val place = if (count < said.size) said[count].before else standing
        return copy(messages = messages.take(place?.messages ?: 0), standing = standing.copy(messages = place?.messages ?: 0, contextTokens = place?.contextTokens ?: 0L), said = said.take(count))
    }

    fun toJson(): JSONObject =
        JSONObject()
            .put("version", VERSION)
            .put("repo", repo)
            .put("worker", worker)
            .put("standing", standing.toJson())
            .put("pending", pending)
            .put("said", JSONArray(said.map { JSONObject().put("text", it.text).putOpt("before", it.before?.toJson()) }))
            .put("savedAtMs", savedAtMs)
            .put("messages", JSONArray(messages))

    companion object {
        private const val VERSION = 1

        fun fromJson(o: JSONObject): StoredConversation? {
            if (o.optInt("version") != VERSION) return null
            val messages = o.getJSONArray("messages")
            val said = o.getJSONArray("said")
            return StoredConversation(
                repo = o.optString("repo"),
                worker = o.optString("worker"),
                messages = (0 until messages.length()).map { messages.getJSONObject(it) },
                standing = Standing.fromJson(o.getJSONObject("standing")),
                said = (0 until said.length()).map { said.getJSONObject(it) }.map { Said(it.getString("text"), it.optJSONObject("before")?.let(Standing::fromJson)) },
                savedAtMs = o.optLong("savedAtMs"),
                pending = o.optString("pending"),
            )
        }

        /** Stands for a message of the user, so that the client's history can be compared with what the jobs were told. */
        fun fingerprint(text: String): String {
            val plain = text.trim().replace(WHITESPACE, " ").take(MAX_COMPARED_CHARS)
            return java.security.MessageDigest.getInstance("SHA-256").digest(plain.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        }

        private const val MAX_COMPARED_CHARS = 4_000
        private val WHITESPACE = Regex("\\s+")
    }
}

/**
 * Keeps the conversations of chats between their jobs, one file each. A chat that is not found here still works: its next
 * job starts from the history the client sends. The newest [MAX_KEPT] chats of the last two weeks are kept.
 */
class ConversationStore(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * Waits until no other job works on the chat. A job that was just stopped still has to save what it did, and the next
     * message must not start without that. Returns false when it takes too long; the caller then goes on without the lock.
     */
    internal suspend fun lock(id: String): Boolean = withTimeoutOrNull(MAX_WAIT_MS) { locks.computeIfAbsent(id) { Mutex() }.lock() } != null

    internal fun unlock(id: String) {
        locks[id]?.unlock()
    }

    internal fun load(id: String): StoredConversation? {
        val file = fileOf(id) ?: return null
        if (!file.isFile || clock() - file.lastModified() > MAX_AGE_MS) return null
        return runCatching { StoredConversation.fromJson(JSONObject(file.readText())) }.getOrNull()
    }

    internal fun save(
        id: String,
        conversation: StoredConversation,
    ) {
        val file = fileOf(id) ?: return
        val text = conversation.toJson().toString()
        if (text.length > MAX_CHARS) return forget(id)
        dir.mkdirs()
        val part = Files.createTempFile(dir.toPath(), id, ".part")
        try {
            // What the model read of a private repository stands in there.
            runCatching { Files.setPosixFilePermissions(part, PosixFilePermissions.fromString("rw-------")) }
            Files.write(part, text.toByteArray())
            Files.move(part, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(part)
        }
        file.setLastModified(clock())
        prune()
    }

    internal fun forget(id: String) {
        fileOf(id)?.delete()
    }

    private fun prune() {
        val files = dir.listFiles { f -> f.name.endsWith(SUFFIX) }.orEmpty().sortedByDescending { it.lastModified() }
        files.filterIndexed { i, f -> i >= MAX_KEPT || clock() - f.lastModified() > MAX_AGE_MS }.forEach { it.delete() }
    }

    private fun fileOf(id: String): File? = if (SAFE_ID.matches(id)) File(dir, id + SUFFIX) else null

    companion object {
        private const val SUFFIX = ".json"
        private const val MAX_KEPT = 200
        private const val MAX_CHARS = 12_000_000
        private const val MAX_WAIT_MS = 30_000L

        /** Git drops the files of an undelivered change after two weeks, so nothing older can be put back. */
        private const val MAX_AGE_MS = 13L * 24 * 60 * 60 * 1000
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,64}")
    }
}
