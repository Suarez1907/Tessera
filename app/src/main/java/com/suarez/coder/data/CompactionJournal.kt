package com.suarez.coder.data

import org.json.JSONObject
import java.io.File

/**
 * Append-only sıkıştırma kilidi defteri: satır başına tek bir JSON nesnesi.
 * Orijinal sohbet geçmişine dokunmaz; yalnızca START / SUMMARY / END kayıtlarını tutar.
 * Bozuk satırlar atlanır, böylece yarım yazılmış bir dosya açılışı çökertmez.
 */
class CompactionJournal(private val file: File) {

    enum class Kind { COMPACTION_START, COMPACTION_SUMMARY, COMPACTION_END }

    data class Entry(val sessionId: String, val kind: Kind, val at: Long, val payload: String = "")

    fun begin(sessionId: String): Entry = write(Entry(sessionId, Kind.COMPACTION_START, System.currentTimeMillis()))

    fun summary(sessionId: String, payload: String): Entry =
        write(Entry(sessionId, Kind.COMPACTION_SUMMARY, System.currentTimeMillis(), payload))

    fun end(sessionId: String): Entry = write(Entry(sessionId, Kind.COMPACTION_END, System.currentTimeMillis()))

    private fun write(e: Entry): Entry {
        val line = runCatching {
            JSONObject()
                .put("sessionId", e.sessionId)
                .put("kind", e.kind.name)
                .put("at", e.at)
                .put("payload", e.payload)
                .toString()
        }.getOrElse { "" }
        synchronized(this) {
            runCatching {
                if (line.isNotEmpty()) {
                    file.parentFile?.mkdirs()
                    file.appendText(line + "\n")
                }
            }
        }
        return e
    }

    @Synchronized
    fun entries(): List<Entry> {
        if (!file.isFile) return emptyList()
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        return lines.mapNotNull { raw ->
            val text = raw.trim()
            if (text.isEmpty()) return@mapNotNull null
            runCatching {
                val o = JSONObject(text)
                val kind = Kind.valueOf(o.getString("kind"))
                Entry(o.optString("sessionId"), kind, o.optLong("at"), o.optString("payload"))
            }.getOrNull()
        }
    }

    /** START görüp eşleşen END görmemiş oturumlar. */
    @Synchronized
    fun lockedSessions(): Set<String> {
        val open = LinkedHashSet<String>()
        for (e in entries()) {
            when (e.kind) {
                Kind.COMPACTION_START -> open.add(e.sessionId)
                Kind.COMPACTION_END -> open.remove(e.sessionId)
                Kind.COMPACTION_SUMMARY -> Unit
            }
        }
        return open
    }

    @Synchronized
    fun isLocked(sessionId: String): Boolean = lockedSessions().contains(sessionId)

    /** Her orphan START için sentetik END yazar; ikinci çağrı boş küme döner (idempotent). */
    @Synchronized
    fun recoverOrphans(): Set<String> {
        val orphans = lockedSessions()
        for (sid in orphans) {
            write(Entry(sid, Kind.COMPACTION_END, System.currentTimeMillis(), "orphan"))
        }
        return orphans
    }

    @Synchronized
    fun recoveryNotice(sessionIds: Set<String>): String? =
        if (sessionIds.isEmpty()) null
        else "Yarım kalan sıkıştırma kurtarıldı: " + sessionIds.joinToString(", ")
}
