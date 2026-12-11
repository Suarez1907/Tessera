package com.suarez.coder.memory

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/** Memory kinds. Short engineering facts only — never raw chat logs. */
enum class MemoryKind {
    ARCHITECTURAL_DECISION,
    BUG_TRAP_ROOT_CAUSE,
    REPO_CONVENTION,
    USER_PREFERENCE,
}

enum class MemoryStatus { ACTIVE, SUPERSEDED, ARCHIVED }

data class MemoryEntry(
    val id: String,
    val repoKey: String,
    val kind: MemoryKind,
    val title: String,
    val summary: String,
    val relatedFiles: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val confidence: Double = 0.7,
    val status: MemoryStatus = MemoryStatus.ACTIVE,
    val supersededById: String? = null,
    val sourceSessionId: String = "",
    val createdAt: Long = 0L,
    val lastRecalledAt: Long = 0L,
    val recallCount: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("repoKey", repoKey)
        .put("kind", kind.name)
        .put("title", title)
        .put("summary", summary)
        .put("relatedFiles", JSONArray(relatedFiles))
        .put("tags", JSONArray(tags))
        .put("confidence", confidence)
        .put("status", status.name)
        .put("supersededById", supersededById ?: JSONObject.NULL)
        .put("sourceSessionId", sourceSessionId)
        .put("createdAt", createdAt)
        .put("lastRecalledAt", lastRecalledAt)
        .put("recallCount", recallCount)

    companion object {
        const val MAX_SUMMARY = 280

        fun clampSummary(text: String): String =
            text.trim().replace(Regex("\\s+"), " ").take(MAX_SUMMARY)

        fun fromJson(o: JSONObject): MemoryEntry? {
            val id = o.optString("id")
            if (id.isBlank()) return null
            val kind = runCatching { MemoryKind.valueOf(o.optString("kind")) }
                .getOrDefault(MemoryKind.ARCHITECTURAL_DECISION)
            val status = runCatching { MemoryStatus.valueOf(o.optString("status")) }
                .getOrDefault(MemoryStatus.ACTIVE)
            val rawSuper = o.optString("supersededById")
            return MemoryEntry(
                id = id,
                repoKey = o.optString("repoKey"),
                kind = kind,
                title = o.optString("title"),
                summary = clampSummary(o.optString("summary")),
                relatedFiles = strings(o.optJSONArray("relatedFiles")),
                tags = strings(o.optJSONArray("tags")),
                confidence = o.optDouble("confidence", 0.7).coerceIn(0.0, 1.0),
                status = status,
                supersededById = rawSuper.takeIf { it.isNotBlank() && it != "null" },
                sourceSessionId = o.optString("sourceSessionId"),
                createdAt = o.optLong("createdAt"),
                lastRecalledAt = o.optLong("lastRecalledAt"),
                recallCount = o.optInt("recallCount"),
            )
        }

        private fun strings(a: JSONArray?): List<String> {
            if (a == null) return emptyList()
            return (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { it.isNotBlank() } }
        }
    }
}

/** Upsert sonucu: saklanan satır + yerini aldığı (SUPERSEDED olarak korunan) satır kimlikleri. */
data class MemoryUpsert(val entry: MemoryEntry, val supersededIds: List<String>)

/**
 * Repo-scoped, versioned, fully local memory. No API key is ever needed: rows live in a JSON file under
 * `filesDir/memory`. Every read filters on repoKey, so repo A's memory can never surface for repo B.
 */
class HybridMemoryStore(
    private val dir: File?,
    private val maxActivePerRepo: Int = MAX_ACTIVE_PER_REPO,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val rows = LinkedHashMap<String, MemoryEntry>()
    private var loaded = false

    val dirPath: String? get() = dir?.absolutePath

    fun entries(repoKey: String? = null): List<MemoryEntry> = synchronized(lock) {
        load()
        val all = rows.values.sortedByDescending { it.createdAt }
        if (repoKey.isNullOrBlank()) all else all.filter { it.repoKey == normRepo(repoKey) }
    }

    fun active(repoKey: String): List<MemoryEntry> = entries(repoKey).filter { it.status == MemoryStatus.ACTIVE }

    fun byId(id: String): MemoryEntry? = synchronized(lock) { load(); rows[id] }

    /**
     * Stores [newEntry]. Any ACTIVE row of the same repo that covers the same topic or touches the same files becomes
     * SUPERSEDED: it drops out of search but is kept for the inspector / audit trail.
     */
    fun upsertWithSupersede(newEntry: MemoryEntry): MemoryUpsert = synchronized(lock) {
        load()
        val next = newEntry.copy(
            id = newEntry.id.ifBlank { UUID.randomUUID().toString() },
            repoKey = normRepo(newEntry.repoKey),
            title = newEntry.title.trim().take(120),
            summary = MemoryEntry.clampSummary(newEntry.summary),
            confidence = newEntry.confidence.coerceIn(0.0, 1.0),
            createdAt = if (newEntry.createdAt == 0L) now() else newEntry.createdAt,
            relatedFiles = newEntry.relatedFiles.map { normPath(it) }.filter { it.isNotBlank() }.distinct(),
            tags = newEntry.tags.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotBlank() }.distinct(),
        )
        val superseded = ArrayList<String>()
        for ((id, old) in rows.entries.toList()) {
            if (old.id == next.id) continue
            if (old.repoKey != next.repoKey || old.status != MemoryStatus.ACTIVE) continue
            if (!conflicts(old, next)) continue
            rows[id] = old.copy(status = MemoryStatus.SUPERSEDED, supersededById = next.id)
            superseded += id
        }
        rows[next.id] = next
        enforceCap(next.repoKey)
        save()
        MemoryUpsert(next, superseded)
    }

    fun save(newEntry: MemoryEntry): MemoryEntry = upsertWithSupersede(newEntry).entry

    fun update(
        id: String,
        title: String? = null,
        summary: String? = null,
        kind: MemoryKind? = null,
        relatedFiles: List<String>? = null,
        tags: List<String>? = null,
        confidence: Double? = null,
    ): MemoryEntry? = synchronized(lock) {
        load()
        val old = rows[id] ?: return null
        val next = old.copy(
            title = (title ?: old.title).trim().take(120),
            summary = MemoryEntry.clampSummary(summary ?: old.summary),
            kind = kind ?: old.kind,
            relatedFiles = (relatedFiles ?: old.relatedFiles).map { normPath(it) }.filter { it.isNotBlank() }.distinct(),
            tags = (tags ?: old.tags).map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotBlank() }.distinct(),
            confidence = (confidence ?: old.confidence).coerceIn(0.0, 1.0),
        )
        rows[id] = next
        save()
        next
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        load()
        val removed = rows.remove(id) != null
        if (removed) save()
        removed
    }

    /** Geri Al: satırı yeniden ACTIVE yapar; onu supersede eden satır hâlâ aktifse o arşivlenir (çift aktif karar olmaz). */
    fun restore(id: String): MemoryEntry? = synchronized(lock) {
        load()
        val old = rows[id] ?: return null
        val superseder = old.supersededById?.let { rows[it] }
        if (superseder != null && superseder.status == MemoryStatus.ACTIVE) {
            rows[superseder.id] = superseder.copy(status = MemoryStatus.ARCHIVED)
        }
        val next = old.copy(status = MemoryStatus.ACTIVE, supersededById = null)
        rows[id] = next
        save()
        next
    }

    fun archive(id: String): MemoryEntry? = synchronized(lock) {
        load()
        val old = rows[id] ?: return null
        val next = old.copy(status = MemoryStatus.ARCHIVED)
        rows[id] = next
        save()
        next
    }

    /** Search feedback: bump recallCount / lastRecalledAt for the recalled rows. */
    fun recall(ids: Collection<String>, at: Long = now()) = synchronized(lock) {
        load()
        if (ids.isEmpty()) return@synchronized
        for (id in ids) {
            val old = rows[id] ?: continue
            rows[id] = old.copy(recallCount = old.recallCount + 1, lastRecalledAt = at)
        }
        save()
    }

    fun clearRepo(repoKey: String): Int = synchronized(lock) {
        load()
        val key = normRepo(repoKey)
        val doomed = rows.values.filter { it.repoKey == key }.map { it.id }
        doomed.forEach { rows.remove(it) }
        if (doomed.isNotEmpty()) save()
        doomed.size
    }

    /** Tavan aşılırsa en düşük confidence + en az çağrılan eski satırlar ARCHIVED olur. */
    fun enforceCap(repoKey: String): Int = synchronized(lock) {
        load()
        val key = normRepo(repoKey)
        val live = rows.values.filter { it.repoKey == key && it.status == MemoryStatus.ACTIVE }
        if (live.size <= maxActivePerRepo) return 0
        val sorted = live.sortedWith(
            compareBy<MemoryEntry> { it.confidence }
                .thenBy { it.recallCount }
                .thenBy { it.lastRecalledAt }
                .thenBy { it.createdAt },
        )
        var archived = 0
        for (row in sorted) {
            if (live.size - archived <= maxActivePerRepo) break
            rows[row.id] = row.copy(status = MemoryStatus.ARCHIVED)
            archived++
        }
        if (archived > 0) save()
        archived
    }

    private fun conflicts(a: MemoryEntry, b: MemoryEntry): Boolean {
        if (a.kind != b.kind) return false
        if (normTitle(a.title) == normTitle(b.title)) return true
        val shared = topicTokens(a).intersect(topicTokens(b)).size
        if (shared >= 4) return true
        val fileShared = a.relatedFiles.toSet().intersect(b.relatedFiles.toSet()).isNotEmpty()
        return fileShared && shared >= 2
    }

    private fun topicTokens(e: MemoryEntry): Set<String> =
        HybridTokenizer.tokens(e.title + " " + e.summary)
            .filter { it.length > 3 && it !in STOP }
            .take(24)
            .toSet()

    /**
     * [dir] is a directory (filesDir/memory, shared with the other memory stores) and the rows live in memory.json
     * inside it. Older versions wrote the rows to the directory path itself; once another store had created the
     * directory every save failed silently and repo memory was lost on restart. A legacy file is migrated once.
     */
    private fun storeFile(): File? {
        val d = dir ?: return null
        if (d.isFile) {
            val legacy = File(d.parentFile, d.name + ".legacy.json")
            if (d.renameTo(legacy)) {
                d.mkdirs()
                runCatching { legacy.copyTo(fileIn(d), overwrite = false) }
            }
        }
        return fileIn(d)
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = storeFile() ?: return
        val text = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (text.isBlank()) return
        val arr = runCatching { JSONObject(text).optJSONArray("e") }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val row = MemoryEntry.fromJson(o) ?: continue
            rows[row.id] = row
        }
    }

    private fun save() {
        val f = storeFile() ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            rows.values.forEach { arr.put(it.toJson()) }
            val body = JSONObject().put("v", 1).put("e", arr).toString()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) f.writeText(body)
        }
    }

    companion object {
        const val MAX_ACTIVE_PER_REPO = 200
        private const val FILE = "memory.json"
        private val STOP = setOf(
            "the", "and", "for", "with", "that", "this", "bir", "ile", "icin", "için",
            "daha", "olarak", "gibi", "ancak", "veya", "ama",
        )

        fun normRepo(repo: String): String = repo.trim().trim('/').lowercase(Locale.ROOT)

        fun normPath(path: String): String = path.trim().removePrefix("./").removePrefix("/")

        private fun normTitle(title: String): String = HybridTokenizer.tokens(title).joinToString(" ")

        fun fileIn(dir: File): File = File(dir, FILE)
    }
}
