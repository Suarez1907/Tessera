package com.suarez.coder.data

import com.suarez.coder.benchmark.BenchmarkMarkdownExporter
import com.suarez.coder.benchmark.SessionBenchmarkRecord
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * `benchmark_summary` SSE kayıtlarının yerel JSON defteri (app files dir).
 *
 * - En fazla [MAX_RUNS] (50) koşu tutulur; en yeni önce sıralanır (`timestampIso` azalan, eşitlikte `jobId` artan).
 * - Aynı `jobId` yeniden gelirse (SSE replay / reconnect) kayıt değiştirilir, çift sayılmaz.
 * - Atomik yazma: tmp dosya + rename (KonseyStore düzeni).
 * - Bozuk/eksik dosya sessizce boş deftere düşer; UI akışı asla kırılmaz.
 * - Kayıtlar sır/token içermez; yalnızca performans/maliyet telemetrisi diske yazılır.
 */
class SessionBenchmarkStore(
    private val file: File,
    private val cap: Int = MAX_RUNS,
) {
    @Synchronized
    fun load(): List<SessionBenchmarkRecord> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        val parsed =
            runCatching {
                val root = JSONObject(file.readText())
                val arr = root.optJSONArray("runs") ?: JSONArray()
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    runCatching { SessionBenchmarkRecord.fromJson(o) }.getOrNull()
                }
            }.getOrElse { emptyList() }
        return normalize(parsed)
    }

    /** Kaydı ekler/günceller ve sınırlı, sıralı defteri diske yazar; yeni defteri döndürür. */
    @Synchronized
    fun append(record: SessionBenchmarkRecord): List<SessionBenchmarkRecord> {
        if (record.jobId.isBlank()) return load()
        val merged = load().filterNot { it.jobId == record.jobId } + record
        val next = normalize(merged)
        save(next)
        return next
    }

    @Synchronized
    fun save(records: List<SessionBenchmarkRecord>) {
        val limited = normalize(records)
        val arr = JSONArray()
        limited.forEach { arr.put(it.toJson()) }
        val json = JSONObject().put("runs", arr).toString()
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(file)) {
            file.writeText(json)
            tmp.delete()
        }
    }

    @Synchronized
    fun clear() {
        save(emptyList())
    }

    private fun normalize(records: List<SessionBenchmarkRecord>): List<SessionBenchmarkRecord> =
        BenchmarkMarkdownExporter.sortRecords(records.filter { it.jobId.isNotBlank() }).take(cap.coerceAtLeast(1))

    companion object {
        const val MAX_RUNS = 50
    }
}
