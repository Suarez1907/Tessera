package com.suarez.coder.data

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.MessageJson
import com.suarez.coder.llm.NoticeCode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class SessionMeta(
    val id: String,
    val title: String,
    val repo: String,
    val createdAt: Long,
    val updatedAt: Long,
    val costUsd: Double,
    val vpsJobId: String? = null,
    val lastVpsEventId: String? = null,
    val branch: String = "",
    val projectId: String = "",
)

/**
 * Chats kept on the device: one append-only log per session (`<id>.jsonl`, one message per line) plus a small index.
 * A save that only adds messages appends them (cost independent of the chat's length); anything else (compaction,
 * a message inserted in the middle) rewrites the log atomically. Older `<id>.json` files are still read.
 */
class SessionStore(private val dir: File, private val legacyChat: File? = null) {
    private val indexFile = File(dir, "index.json")

    // Declared before init: migrateLegacy() saves.
    /** What each log holds right now (same message objects), to tell an append from a rewrite. */
    private val written = HashMap<String, List<ChatMessage>>()

    /** Bytes written by the last [save] (for tests and the performance view). */
    @Volatile var lastWriteBytes = 0L
        private set

    init {
        dir.mkdirs()
        migrateLegacy()
    }

    fun newId(): String = System.currentTimeMillis().toString(36) + "-" + UUID.randomUUID().toString().take(4)

    @Synchronized
    fun list(): List<SessionMeta> = readIndex().sortedByDescending { it.updatedAt }

    private fun log(id: String) = File(dir, "$id.jsonl")
    private fun legacy(id: String) = File(dir, "$id.json")

    @Synchronized
    fun load(id: String): List<ChatMessage> {
        val f = log(id)
        val msgs = if (f.exists()) readLog(f) else runCatching { MessageJson.fromJson(legacy(id).readText()) }.getOrDefault(emptyList())
        if (f.exists()) written[id] = msgs
        return msgs
    }

    /** One message per line; a torn last line (the app died mid-write) is skipped. */
    private fun readLog(f: File): List<ChatMessage> = f.readLines().mapNotNull { line ->
        if (line.isBlank()) null else runCatching { MessageJson.decode(JSONObject(line)) }.getOrNull()
    }

    /** Saves messages and refreshes the index entry. Empty chats are not listed. */
    @Synchronized
    fun save(
        id: String,
        messages: List<ChatMessage>,
        repo: String,
        costUsd: Double,
        branch: String? = null,
        projectId: String? = null,
    ) {
        if (messages.none { it is ChatMessage.User }) {
            if (branch == null && projectId == null) return
            if (messages.isNotEmpty()) {
                val text = messages.joinToString("") { MessageJson.encode(it).toString() + "\n" }
                replace(log(id), text)
                written[id] = messages.toList()
                lastWriteBytes = text.length.toLong()
            }
            val now = System.currentTimeMillis()
            val list = readIndex()
            val old = list.firstOrNull { it.id == id }
            val meta = SessionMeta(
                id = id,
                title = old?.title ?: titleOf(messages),
                repo = old?.repo?.ifBlank { repo } ?: repo,
                createdAt = old?.createdAt ?: now,
                updatedAt = now,
                costUsd = old?.costUsd ?: costUsd,
                vpsJobId = old?.vpsJobId,
                lastVpsEventId = old?.lastVpsEventId,
                branch = branch ?: old?.branch.orEmpty(),
                projectId = projectId ?: old?.projectId.orEmpty(),
            )
            writeIndex(list.filter { it.id != id } + meta)
            return
        }
        val f = log(id)
        val before = written[id]
        val appendOnly = before != null && f.exists() && before.size <= messages.size && before.indices.all { before[it] === messages[it] }
        lastWriteBytes = if (appendOnly) {
            val tail = messages.subList(before!!.size, messages.size)
            val text = tail.joinToString("") { MessageJson.encode(it).toString() + "\n" }
            if (text.isNotEmpty()) f.appendText(text)
            text.length.toLong()
        } else {
            val text = messages.joinToString("") { MessageJson.encode(it).toString() + "\n" }
            replace(f, text)
            legacy(id).delete()
            text.length.toLong()
        }
        written[id] = messages.toList()
        val now = System.currentTimeMillis()
        val list = readIndex()
        val old = list.firstOrNull { it.id == id }
        val meta = SessionMeta(
            id = id,
            title = titleOf(messages),
            repo = old?.repo?.ifBlank { repo } ?: repo,
            createdAt = old?.createdAt ?: now,
            updatedAt = now,
            costUsd = costUsd,
            vpsJobId = old?.vpsJobId,
            lastVpsEventId = old?.lastVpsEventId,
            branch = branch ?: old?.branch.orEmpty(),
            projectId = projectId ?: old?.projectId.orEmpty(),
        )
        writeIndex(list.filter { it.id != id } + meta)
    }

    /** Updates the selected repository target for one existing session. */
    @Synchronized
    fun updateTarget(id: String, repo: String, branch: String, projectId: String) {
        if (id.isBlank()) return
        val list = readIndex()
        val old = list.firstOrNull { it.id == id } ?: return
        val updated = old.copy(
            repo = repo,
            branch = branch,
            projectId = projectId,
            updatedAt = System.currentTimeMillis(),
        )
        writeIndex(list.filter { it.id != id } + updated)
    }

    @Synchronized
    fun getMeta(id: String): SessionMeta? = readIndex().firstOrNull { it.id == id }

    @Synchronized
    fun sessionsWithActiveVpsJob(): List<SessionMeta> =
        list().filter { !it.vpsJobId.isNullOrBlank() }

    /** Aktif VPS Persistent iş kimliğini ve son işlenen SSE eventId değerini oturum dizinine kaydeder. */
    @Synchronized
    fun updateVpsJob(
        id: String,
        vpsJobId: String?,
        lastVpsEventId: String?,
        repo: String = "",
    ) {
        if (id.isBlank()) return
        val now = System.currentTimeMillis()
        val list = readIndex()
        val old = list.firstOrNull { it.id == id }
        val cleanJobId = vpsJobId?.trim()?.takeIf { it.isNotBlank() }
        val cleanEventId = if (cleanJobId == null) null else lastVpsEventId?.trim()?.takeIf { it.isNotBlank() }
        if (old == null && cleanJobId == null) return
        val meta = if (old != null) {
            old.copy(
                repo = old.repo.ifBlank { repo },
                updatedAt = now,
                vpsJobId = cleanJobId,
                lastVpsEventId = cleanEventId ?: if (cleanJobId == old.vpsJobId) old.lastVpsEventId else null,
            )
        } else {
            val loaded = runCatching { load(id) }.getOrDefault(emptyList())
            SessionMeta(
                id = id,
                title = titleOf(loaded),
                repo = repo,
                createdAt = now,
                updatedAt = now,
                costUsd = 0.0,
                vpsJobId = cleanJobId,
                lastVpsEventId = cleanEventId,
            )
        }
        writeIndex(list.filter { it.id != id } + meta)
    }

    @Synchronized
    fun clearVpsJob(id: String) {
        updateVpsJob(id, vpsJobId = null, lastVpsEventId = null)
    }

    /** Deletes the session and its pictures. */
    @Synchronized
    fun delete(id: String) {
        val pictures = load(id).flatMap(::picturesOf)
        log(id).delete(); legacy(id).delete(); written.remove(id)
        writeIndex(readIndex().filter { it.id != id })
        deleteUnshown(pictures)
    }

    @Synchronized
    fun deletePicture(path: String) = deleteUnshown(listOf(Picture(File(path))))

    /** A picture, and how a chat that shows it names it. */
    private class Picture(val file: File, val name: String = file.name)

    private fun picturesOf(m: ChatMessage): List<Picture> =
        when (m) {
            is ChatMessage.User -> m.images.map { Picture(File(it)) }
            is ChatMessage.Notice -> listOfNotNull(m.step?.picture?.let { Picture(sightFile(dir.absoluteFile.parentFile, it), it.substringBefore('/')) })
            else -> emptyList()
        }

    /** A chat that was split off shows the pictures of the one it came from, so a file can still be needed. */
    private fun deleteUnshown(pictures: List<Picture>) {
        val unshown = pictures.toMutableList()
        for (meta in readIndex()) {
            if (unshown.isEmpty()) return
            val chat = runCatching { (log(meta.id).takeIf { it.exists() } ?: legacy(meta.id)).readText() }.getOrDefault("")
            unshown.removeAll { it.name in chat }
        }
        unshown.forEach { runCatching { it.file.delete() } }
    }

    /** What the user wrote in a session, oldest first. Only reads: [written] stays what the open chat knows of its log. */
    fun saidIn(id: String): List<String> {
        val messages = log(id).takeIf { it.exists() }?.let(::readLog) ?: runCatching { MessageJson.fromJson(legacy(id).readText()) }.getOrDefault(emptyList())
        return messages.filterIsInstance<ChatMessage.User>().filter { !it.isHarnessInternal }.map { it.text }
    }

    /** Sessions whose title, repo or text contains [query] (case-insensitive). */
    @Synchronized
    fun search(query: String): List<SessionMeta> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return list()
        return list().filter { m ->
            m.title.lowercase().contains(q) || m.repo.lowercase().contains(q) ||
                runCatching { (log(m.id).takeIf { it.exists() } ?: legacy(m.id)).readText().lowercase().contains(q) }.getOrDefault(false)
        }
    }

    private fun titleOf(messages: List<ChatMessage>): String {
        // Two chats with the same beginning are told apart by what was said since they went separate ways.
        val split = messages.indexOfLast { (it as? ChatMessage.Notice)?.code?.startsWith(NoticeCode.SPLIT_FROM) == true }
        val words = titleFrom(messages.drop(split + 1)) ?: titleFrom(messages) ?: "Sohbet"
        return if (split < 0) words else "↳ $words"
    }

    private fun titleFrom(messages: List<ChatMessage>): String? =
        (messages.firstOrNull { it is ChatMessage.User } as? ChatMessage.User)?.text?.lines()?.firstOrNull { it.isNotBlank() }?.trim()?.take(70)

    private fun readIndex(): List<SessionMeta> = runCatching {
        val arr = JSONArray(indexFile.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val jobId = o.optString("vpsJobId", "").takeIf { it.isNotBlank() }
            val lastEventId = o.optString("lastVpsEventId", "").takeIf { it.isNotBlank() }
            SessionMeta(
                id = o.getString("id"),
                title = o.optString("title"),
                repo = o.optString("repo"),
                createdAt = o.optLong("created"),
                updatedAt = o.optLong("updated"),
                costUsd = o.optDouble("cost", 0.0),
                vpsJobId = jobId,
                lastVpsEventId = lastEventId,
                branch = o.optString("branch", ""),
                projectId = o.optString("projectId", ""),
            )
        }
    }.getOrDefault(emptyList())

    private fun writeIndex(list: List<SessionMeta>) {
        val arr = JSONArray()
        list.forEach { m ->
            val obj = JSONObject().put("id", m.id).put("title", m.title).put("repo", m.repo)
                .put("created", m.createdAt).put("updated", m.updatedAt).put("cost", m.costUsd)
                .put("branch", m.branch).put("projectId", m.projectId)
            if (!m.vpsJobId.isNullOrBlank()) obj.put("vpsJobId", m.vpsJobId)
            if (!m.lastVpsEventId.isNullOrBlank()) obj.put("lastVpsEventId", m.lastVpsEventId)
            arr.put(obj)
        }
        replace(indexFile, arr.toString())
    }

    /** Whoever reads [f] meanwhile, and an app that dies in the middle, has the old text or the new one and never a part. */
    private fun replace(
        f: File,
        text: String,
    ) {
        val tmp = File(dir, "${f.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    /** The single chat.json of earlier versions becomes the first session. */
    private fun migrateLegacy() {
        val f = legacyChat ?: return
        if (!f.exists()) return
        val msgs = runCatching { MessageJson.fromJson(f.readText()) }.getOrDefault(emptyList())
        if (msgs.any { it is ChatMessage.User }) save(newId(), msgs, "", 0.0)
        f.renameTo(File(f.parentFile, "chat.json.migrated"))
    }

    companion object {
        private val stores = ConcurrentHashMap<File, SessionStore>()

        /** The chats of the app whose folder is [filesDir]. One store for all, because two would overwrite each other's list. */
        fun of(filesDir: File): SessionStore =
            stores.computeIfAbsent(filesDir.absoluteFile) { SessionStore(File(it, "chats"), legacyChat = File(it, "chat.json")) }

        /** Where the file with something an agent saw lies once it was loaded. [picture] is the one of its step, [filesDir] the folder of the app. */
        fun sightFile(
            filesDir: File?,
            picture: String,
        ): File = File(File(filesDir, "images"), picture.replace(Regex("[^A-Za-z0-9_-]"), "-") + ".jpg")
    }
}
