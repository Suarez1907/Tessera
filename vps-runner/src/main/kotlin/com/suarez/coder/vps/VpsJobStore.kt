package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Kalıcı iş geçmişi deposu (P6): `index.jsonl` (satır başına bir kayıt snapshot'ı, append-only —
 * aynı `jobId` için SON satır kazanır) + `events/<jobId>.jsonl` (kompakt olay zaman çizelgesi).
 *
 * - Sınırsız saklama: eviction YOKTUR; RAM tarafındaki `VpsJobRegistry` yalnızca canlı önbellektir.
 * - Yazmalar tek kilitle serileştirilir; index append edilir, snapshot'lar atomik değiştirilir.
 * - Bozuk satırlar toleransla atlanır (skip + stderr log); hata mesajları sır içermez.
 * - Tüm IO hataları yutulur: geçmiş özelliği asıl iş akışını (POST /v2/jobs, SSE) ASLA bozamaz.
 */
class VpsJobStore(
    private val dir: File,
) {
    /** Base storage directory containing `index.jsonl` and the `events/` subdirectory. */
    val storageDir: File get() = dir

    companion object {
        /** Kayıtlı olay zaman çizelgesinin üst sınırı (job başına). */
        const val MAX_STORED_EVENTS = 400

        /** Tek bir olay mesajının kaydedilen maksimum uzunluğu. */
        const val MAX_EVENT_MESSAGE_CHARS = 300

        /** `changedFiles` listesinin kaydedilen maksimum boyutu. */
        const val MAX_CHANGED_FILES = 200

        private const val INDEX_FILE = "index.jsonl"
    }

    /** Bir işin kalıcı, zengin kaydı: özet rapor + maliyet/performans metrikleri. */
    data class Record(
        val jobId: String,
        val repo: String = "",
        val baseBranch: String = "",
        val newBranch: String = "",
        val status: String = "",
        val terminal: Boolean = false,
        val createdAtMs: Long = 0L,
        val startedAtMs: Long = 0L,
        val finishedAtMs: Long = 0L,
        val durationMs: Long = 0L,
        val promptPreview: String = "",
        val summary: String = "",
        val whatWasDone: String = "",
        val changedFiles: List<String> = emptyList(),
        val prNumber: Int = 0,
        val prUrl: String = "",
        val ciStatus: String = "",
        val localTest: String = "",
        val costUsd: Double = 0.0,
        val model: String = "",
        val modelBreakdown: String = "",
        val turns: Int = 0,
        val inputTokens: Long = 0L,
        val outputTokens: Long = 0L,
        val cachedTokens: Long = 0L,
        val cacheHitPct: Int = 0,
        val rateLimits429: Int = 0,
        val errorsCount: Int = 0,
        val lastError: String = "",
        val toolLatency: String = "",
        /** See [VpsOutputRedactor.PROJECT_PATHS]. */
        val projectPaths: List<String> = emptyList(),
    ) {
        /** KV-cache isabet yüzdesi: açıkça verildiyse o, yoksa cached/input'tan hesaplanır. */
        val effectiveCacheHitPct: Int
            get() =
                if (cacheHitPct > 0) {
                    cacheHitPct
                } else if (inputTokens > 0L) {
                    (cachedTokens.coerceAtLeast(0L).toDouble() * 100.0 / inputTokens).toInt().coerceIn(0, 100)
                } else {
                    0
                }

        /** Süre: açıkça verildiyse o, yoksa started/finished farkı. */
        val effectiveDurationMs: Long
            get() =
                when {
                    durationMs > 0L -> durationMs
                    startedAtMs > 0L && finishedAtMs > startedAtMs -> finishedAtMs - startedAtMs
                    else -> 0L
                }

        private fun toolLatencyJson(): Any = runCatching { JSONObject(toolLatency) }.getOrNull() ?: JSONObject.NULL

        fun toJson(): JSONObject =
            JSONObject()
                .put("jobId", jobId)
                .put("repo", repo)
                .put("baseBranch", baseBranch)
                .put("newBranch", newBranch)
                .put("status", status)
                .put("terminal", terminal)
                .put("createdAtMs", createdAtMs)
                .put("startedAtMs", startedAtMs)
                .put("finishedAtMs", finishedAtMs)
                .put("durationMs", effectiveDurationMs)
                .put("promptPreview", promptPreview)
                .put("summary", summary)
                .put("whatWasDone", whatWasDone)
                .put("changedFiles", JSONArray(changedFiles.take(MAX_CHANGED_FILES)))
                .put("prNumber", prNumber)
                .put("prUrl", prUrl)
                .put("ciStatus", ciStatus)
                .put("localTest", localTest)
                .put("costUsd", costUsd)
                .put("model", model)
                .put("modelBreakdown", modelBreakdown)
                .put("turns", turns)
                .put("inputTokens", inputTokens)
                .put("outputTokens", outputTokens)
                .put("cachedTokens", cachedTokens)
                .put("cacheHitPct", effectiveCacheHitPct)
                .put("rateLimits429", rateLimits429)
                .put("errorsCount", errorsCount)
                .put("toolLatency", toolLatencyJson())
                .put("lastError", lastError)
                .apply { if (projectPaths.isNotEmpty()) put(VpsOutputRedactor.PROJECT_PATHS, JSONArray(projectPaths)) }

        companion object {
            /** Tolerant parse: eksik/bozuk alan → default; `jobId` boşsa null. */
            fun fromJson(o: JSONObject): Record? {
                val id = o.optString("jobId").trim()
                if (id.isBlank()) return null
                val files = o.optJSONArray("changedFiles")
                val changed =
                    if (files == null) {
                        emptyList()
                    } else {
                        (0 until files.length()).mapNotNull { i -> files.optString(i)?.trim()?.takeIf { it.isNotBlank() } }
                    }
                return Record(
                    jobId = id,
                    repo = o.optString("repo"),
                    baseBranch = o.optString("baseBranch"),
                    newBranch = o.optString("newBranch"),
                    status = o.optString("status"),
                    terminal = o.optBoolean("terminal", false),
                    createdAtMs = o.optLong("createdAtMs", 0L),
                    startedAtMs = o.optLong("startedAtMs", 0L),
                    finishedAtMs = o.optLong("finishedAtMs", 0L),
                    durationMs = o.optLong("durationMs", 0L),
                    promptPreview = o.optString("promptPreview"),
                    summary = o.optString("summary"),
                    whatWasDone = o.optString("whatWasDone"),
                    changedFiles = changed,
                    prNumber = o.optInt("prNumber", 0),
                    prUrl = o.optString("prUrl"),
                    ciStatus = o.optString("ciStatus"),
                    localTest = o.optString("localTest"),
                    costUsd = o.optDouble("costUsd", 0.0),
                    model = o.optString("model"),
                    modelBreakdown = o.optString("modelBreakdown"),
                    turns = o.optInt("turns", 0),
                    inputTokens = o.optLong("inputTokens", 0L),
                    outputTokens = o.optLong("outputTokens", 0L),
                    cachedTokens = o.optLong("cachedTokens", 0L),
                    cacheHitPct = o.optInt("cacheHitPct", 0),
                    rateLimits429 = o.optInt("rateLimits429", 0),
                    errorsCount = o.optInt("errorsCount", 0),
                    lastError = o.optString("lastError"),
                    toolLatency = o.optJSONObject("toolLatency")?.toString().orEmpty(),
                    projectPaths = VpsOutputRedactor.pathsOf(o).toList(),
                )
            }
        }
    }

    /** Kompakt kayıtlı olay: ham telemetri değil, tek satırlık insan okunur mesaj. */
    data class StoredEvent(
        val id: Long,
        val type: String,
        val message: String,
        val tsMs: Long,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("id", id)
                .put("type", type)
                .put("message", message)
                .put("tsMs", tsMs)

        companion object {
            fun fromJson(o: JSONObject): StoredEvent? {
                val type = o.optString("type").trim()
                if (type.isBlank()) return null
                return StoredEvent(
                    id = o.optLong("id", 0L),
                    type = type,
                    message =
                        o
                            .optString("message")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                            .take(MAX_EVENT_MESSAGE_CHARS),
                    tsMs = o.optLong("tsMs", 0L),
                )
            }
        }
    }

    private val lock = Any()
    private val records = LinkedHashMap<String, Record>()
    private var loaded = false

    private val indexFile get() = File(dir, INDEX_FILE)

    private fun eventsFile(jobId: String): File {
        val safe = jobId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(File(dir, "events"), "$safe.jsonl")
    }

    /**
     * `index.jsonl`'i yükler (son satır kazanır) ve yarım kalmış (terminal olmayan) kayıtları
     * "interrupted" olarak işaretler: koşucu yeniden başlayınca RUNNING işler kaldığı yerden devam edemez.
     * Bozuk satırlar atlanır. Yüklenen kayıt sayısını döner.
     */
    fun load(): Int =
        synchronized(lock) {
            records.clear()
            val file = indexFile
            val readSucceeded =
                if (file.isFile) {
                    runCatching {
                        file.useLines { lines ->
                            lines.forEach { line ->
                                val trimmed = line.trim()
                                if (trimmed.isBlank()) return@forEach
                                val parsed =
                                    runCatching { JSONObject(trimmed) }
                                        .getOrNull()
                                        ?.let { runCatching { Record.fromJson(it) }.getOrNull() }
                                if (parsed == null) {
                                    System.err.println("[vps-job-store] bozuk index satırı atlandı (${trimmed.length} karakter)")
                                } else {
                                    records[parsed.jobId] = parsed
                                }
                            }
                        }
                    }.onFailure {
                        System.err.println("[vps-job-store] index okunamadı: ${it.javaClass.simpleName}")
                    }
                        .isSuccess
                } else {
                    false
                }
            var interrupted = 0
            for ((id, rec) in records.toMap()) {
                if (!rec.terminal && rec.status !in setOf("completed", "cancelled", "canceled", "error", "done")) {
                    records[id] =
                        rec.copy(
                            status = "interrupted",
                            terminal = true,
                            finishedAtMs = if (rec.finishedAtMs > 0L) rec.finishedAtMs else System.currentTimeMillis(),
                            summary = rec.summary.ifBlank { "Koşucu yeniden başladı; iş yarıda kesildi (interrupted)." },
                        )
                    interrupted++
                }
            }
            if (readSucceeded) {
                runCatching {
                    replaceFile(file, records.values.joinToString("") { it.toJson().toString() + "\n" })
                }.onFailure {
                    System.err.println("[vps-job-store] index sıkıştırılamadı: ${it.javaClass.simpleName}")
                }
            }
            loaded = true
            records.size + interrupted
        }

    /** Kaydı ekler/günceller ve diske append eder. IO hatası yutulur. */
    fun upsert(record: Record) {
        if (record.jobId.isBlank()) return
        synchronized(lock) {
            records[record.jobId] = record
            appendLine(indexFile, record.toJson().toString())
        }
    }

    fun get(jobId: String): Record? = synchronized(lock) { records[jobId] }

    /** Tüm kalıcı kayıtlar, newest-first (`createdAtMs` azalan; eşitlikte `jobId` azalan). */
    fun all(): List<Record> =
        synchronized(lock) {
            records.values
                .sortedWith(compareByDescending<Record> { it.createdAtMs }.thenByDescending { it.jobId })
        }

    /** Olay zaman çizelgesini yazar (kompakt, sınırlı; dosya başına tek seferde). */
    fun saveEvents(
        jobId: String,
        events: List<StoredEvent>,
    ) {
        if (jobId.isBlank()) return
        val bounded = events.takeLast(MAX_STORED_EVENTS)
        synchronized(lock) {
            val file = eventsFile(jobId)
            runCatching {
                replaceFile(file, bounded.joinToString("\n") { it.toJson().toString() } + if (bounded.isNotEmpty()) "\n" else "")
            }.onFailure {
                System.err.println("[vps-job-store] events yazılamadı: ${it.javaClass.simpleName}")
            }
        }
    }

    /** Kayıtlı olay zaman çizelgesi; dosya yoksa/bozuksa boş liste. */
    fun eventsOf(jobId: String): List<StoredEvent> =
        synchronized(lock) {
            val file = eventsFile(jobId)
            if (!file.isFile) return emptyList()
            val out = ArrayList<StoredEvent>()
            runCatching {
                file.useLines { lines ->
                    lines.forEach { line ->
                        val trimmed = line.trim()
                        if (trimmed.isBlank()) return@forEach
                        runCatching { JSONObject(trimmed) }
                            .getOrNull()
                            ?.let { runCatching { StoredEvent.fromJson(it) }.getOrNull() }
                            ?.let { out += it }
                    }
                }
            }.onFailure {
                System.err.println("[vps-job-store] events okunamadı: ${it.javaClass.simpleName}")
            }
            out.takeLast(MAX_STORED_EVENTS)
        }

    private fun appendLine(
        file: File,
        line: String,
    ) {
        runCatching {
            file.parentFile?.mkdirs()
            val needsNewline =
                if (file.isFile && file.length() > 0) {
                    RandomAccessFile(file, "r").use {
                        it.seek(it.length() - 1)
                        it.read() != '\n'.code
                    }
                } else {
                    false
                }
            FileOutputStream(file, true).use { output ->
                if (needsNewline) output.write('\n'.code)
                output.write((line + "\n").toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        }.onFailure {
            System.err.println("[vps-job-store] index yazılamadı: ${it.javaClass.simpleName}")
        }
    }

    private fun replaceFile(
        file: File,
        content: String,
    ) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        var opened = false
        try {
            FileOutputStream(tmp).use { output ->
                opened = true
                output.write(content.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                // A non-atomic replacement can remove the destination before a failed move.
                if (Files.exists(file.toPath())) throw e
                Files.move(tmp.toPath(), file.toPath())
            }
        } finally {
            if (opened) tmp.delete()
        }
    }

    fun isLoaded(): Boolean = synchronized(lock) { loaded }
}
