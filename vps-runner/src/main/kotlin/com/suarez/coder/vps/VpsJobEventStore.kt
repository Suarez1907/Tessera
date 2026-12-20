package com.suarez.coder.vps

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Append-only NDJSON event store for VPS job SSE streams.
 *
 * Persists one `<sanitizedJobId>.ndjson` file per job under [dir] (typically `<jobStoreDir>/events`)
 * so `GET /v2/jobs/{id}/events` can replay events after runner deploys/restarts or in-memory eviction
 * and post-deploy latency/bottleneck analysis has the full timestamped event log.
 *
 * Thread-safety & durability guarantees:
 * - Per-job striped locking serializes concurrent appends/reads for the same job while allowing
 *   parallel I/O across different jobs.
 * - Individual job files are capped by [maxEventsPerJob] and [maxBytesPerJob].
 * - Oldest `.ndjson` files are pruned via [pruneOld] (automatically on new job creation and on demand).
 * - All I/O failures fail soft (logged to stderr without payload secrets) and never throw into callers.
 */
class VpsJobEventStore(
    val dir: File,
    private val maxEventsPerJob: Int = DEFAULT_MAX_EVENTS_PER_JOB,
    private val maxBytesPerJob: Long = DEFAULT_MAX_BYTES_PER_JOB,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {
    companion object {
        const val DEFAULT_MAX_EVENTS_PER_JOB = 2_000
        const val DEFAULT_MAX_BYTES_PER_JOB = 2L * 1024L * 1024L
        const val DEFAULT_MAX_FILES = 200
        const val DEFAULT_READ_LIMIT = 2_000
        const val FILE_EXTENSION = ".ndjson"

        private const val LOCK_STRIPE_COUNT = 64
        private const val MAX_JOB_ID_CHARS = 120
        private val TERMINAL_EVENT_TYPES = setOf("completed", "done", "cancelled", "canceled", "error", "interrupted")

        /** Creates a store rooted at `<storeDir>/events`, sibling to `VpsJobStore`'s `index.jsonl`. */
        fun forStoreDir(
            storeDir: File,
            maxEventsPerJob: Int = DEFAULT_MAX_EVENTS_PER_JOB,
            maxBytesPerJob: Long = DEFAULT_MAX_BYTES_PER_JOB,
            maxFiles: Int = DEFAULT_MAX_FILES,
        ): VpsJobEventStore =
            VpsJobEventStore(
                dir = File(storeDir, "events"),
                maxEventsPerJob = maxEventsPerJob,
                maxBytesPerJob = maxBytesPerJob,
                maxFiles = maxFiles,
            )

        /**
         * Sanitizes [jobId] into a safe single-segment filename stem (no path separators, no `..`,
         * no leading dots, bounded length). Returns empty string for blank inputs.
         */
        fun sanitizeJobId(jobId: String): String {
            val trimmed = jobId.trim()
            if (trimmed.isEmpty()) return ""
            val cleaned =
                trimmed
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .replace(Regex("\\.{2,}"), "_")
                    .trimStart('.')
                    .take(MAX_JOB_ID_CHARS)
            return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") {
                "job_${Integer.toHexString(trimmed.hashCode())}"
            } else {
                cleaned
            }
        }
    }

    data class EventRecord(
        val id: Long,
        val type: String,
        val data: String,
        val tsMs: Long = 0L,
        val terminal: Boolean = false,
    ) {
        fun toStoredEvent(): VpsJobRegistry.StoredEvent =
            VpsJobRegistry.StoredEvent(
                id = id,
                type = type,
                data = data,
                terminal = terminal,
            )

        fun toNdjsonLine(): String =
            JSONObject()
                .put("id", id)
                .put("type", type)
                .put("ts", tsMs)
                .put("terminal", terminal)
                .put("data", data)
                .toString()

        companion object {
            fun fromNdjsonLine(line: String): EventRecord? {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return null
                val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
                val id = obj.optLong("id", 0L)
                val type = obj.optString("type").trim()
                if (id <= 0L || type.isBlank()) return null
                val data =
                    when (val raw = obj.opt("data")) {
                        is String -> raw
                        is JSONObject -> raw.toString()
                        else -> return null
                    }
                val tsMs = obj.optLong("ts", 0L)
                val terminal = obj.optBoolean("terminal", false)
                return EventRecord(
                    id = id,
                    type = type,
                    data = data,
                    tsMs = tsMs,
                    terminal = terminal,
                )
            }
        }
    }

    private data class FileStats(
        var eventCount: Int,
        var bytes: Long,
        var capLogged: Boolean = false,
    )

    private val locks = Array(LOCK_STRIPE_COUNT) { Any() }
    private val pruneLock = Any()
    private val fileStats = ConcurrentHashMap<String, FileStats>()

    private fun lockFor(safeId: String): Any = locks[(safeId.hashCode() and 0x7fffffff) % locks.size]

    /** Returns the resolved NDJSON file for [jobId], or `null` if [jobId] is blank. */
    fun eventFile(jobId: String): File? {
        val safeId = sanitizeJobId(jobId)
        if (safeId.isBlank()) return null
        return File(dir, "$safeId$FILE_EXTENSION")
    }

    /** Returns `true` if a non-empty NDJSON event file exists for [jobId]. Never throws. */
    fun hasEvents(jobId: String): Boolean {
        val safeId = sanitizeJobId(jobId)
        if (safeId.isBlank()) return false
        return synchronized(lockFor(safeId)) {
            runCatching {
                val file = File(dir, "$safeId$FILE_EXTENSION")
                file.isFile && file.length() > 0L
            }.onFailure {
                System.err.println("[vps-job-event-store] hasEvents failed: ${it.javaClass.simpleName}")
            }.getOrElse { false }
        }

        fun nextEventId(jobId: String): Long {
            val safeId = sanitizeJobId(jobId)
            if (safeId.isBlank()) return 1L
            return synchronized(lockFor(safeId)) {
                val file = File(dir, "$safeId$FILE_EXTENSION")
                runCatching {
                    if (!file.isFile) return@synchronized 1L
                    val lastId =
                        file.useLines { lines ->
                            lines.mapNotNull { EventRecord.fromNdjsonLine(it)?.id }.maxOrNull() ?: 0L
                        }
                    lastId + 1L
                }.getOrDefault(1L)
            }
        }
    }

    /**
     * Thread-safely appends a single SSE event line to `<dir>/<sanitizedJobId>.ndjson`.
     * Enforces [maxEventsPerJob] and [maxBytesPerJob] caps, triggers automatic retention pruning
     * when a new job file is created, and fails soft on any I/O error.
     *
     * @return `true` if the event was persisted, `false` if skipped (invalid input, cap reached, or I/O error).
     */
    fun append(
        jobId: String,
        eventId: Long,
        eventType: String,
        dataJson: String,
    ): Boolean {
        val safeId = sanitizeJobId(jobId)
        val cleanType = eventType.trim()
        if (safeId.isBlank() || cleanType.isBlank() || eventId <= 0L) return false
        if (maxEventsPerJob <= 0 || maxBytesPerJob <= 0L) return false

        val parsed = runCatching { JSONObject(dataJson) }.getOrNull()
        val tsMs = parsed?.optLong("ts", 0L)?.takeIf { it > 0L } ?: System.currentTimeMillis()
        val terminal =
            if (parsed != null && parsed.has("terminal")) {
                parsed.optBoolean("terminal", false)
            } else {
                cleanType.lowercase() in TERMINAL_EVENT_TYPES
            }
        val record =
            EventRecord(
                id = eventId,
                type = cleanType,
                data = dataJson,
                tsMs = tsMs,
                terminal = terminal,
            )
        val lineBytes = (record.toNdjsonLine() + "\n").toByteArray(StandardCharsets.UTF_8)

        var createdNewFile = false
        val appended =
            synchronized(lockFor(safeId)) {
                runCatching {
                    val file = File(dir, "$safeId$FILE_EXTENSION")
                    val stats = getOrLoadStatsLocked(safeId, file)
                    if (stats.eventCount >= maxEventsPerJob || stats.bytes + lineBytes.size.toLong() > maxBytesPerJob) {
                        if (!stats.capLogged) {
                            stats.capLogged = true
                            System.err.println(
                                "[vps-job-event-store] event cap reached for $safeId " +
                                    "(events=${stats.eventCount}/$maxEventsPerJob, bytes=${stats.bytes}/$maxBytesPerJob)",
                            )
                        }
                        return@runCatching false
                    }
                    if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                        System.err.println("[vps-job-event-store] could not create event directory: ${dir.name}")
                        return@runCatching false
                    }
                    if (!dir.isDirectory) {
                        System.err.println("[vps-job-event-store] event storage path is not a directory: ${dir.name}")
                        return@runCatching false
                    }
                    createdNewFile = !file.exists()
                    FileOutputStream(file, true).use { fos ->
                        fos.write(lineBytes)
                        fos.flush()
                    }
                    stats.eventCount += 1
                    stats.bytes += lineBytes.size.toLong()
                    true
                }.onFailure {
                    System.err.println("[vps-job-event-store] append failed: ${it.javaClass.simpleName}")
                }.getOrElse { false }
            }

        if (appended && createdNewFile && maxFiles > 0) {
            pruneOldInternal(maxFiles = maxFiles, excludeFileName = "$safeId$FILE_EXTENSION")
        }
        return appended
    }

    /**
     * Reads persisted events for [jobId] with `id > afterEventId`, returning at most [limit] records
     * in file (chronological) order. Corrupt lines are skipped; I/O errors fail soft with empty list.
     */
    fun read(
        jobId: String,
        afterEventId: Long = 0L,
        limit: Int = DEFAULT_READ_LIMIT,
    ): List<EventRecord> {
        if (limit <= 0) return emptyList()
        val safeId = sanitizeJobId(jobId)
        if (safeId.isBlank()) return emptyList()

        return synchronized(lockFor(safeId)) {
            val file = File(dir, "$safeId$FILE_EXTENSION")
            if (!file.isFile) return@synchronized emptyList()
            val out = ArrayList<EventRecord>()
            runCatching {
                file.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                    while (out.size < limit) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val record = EventRecord.fromNdjsonLine(line)
                        if (record == null) {
                            System.err.println("[vps-job-event-store] skipped corrupt event line (${line.length} chars)")
                            continue
                        }
                        if (record.id > afterEventId) {
                            out += record
                        }
                    }
                }
            }.onFailure {
                System.err.println("[vps-job-event-store] read failed: ${it.javaClass.simpleName}")
            }
            out
        }
    }

    /**
     * Deletes the oldest `.ndjson` event files in [dir] so at most [maxFiles] remain.
     * Leaves non-`.ndjson` files (e.g. `VpsJobStore`'s `.jsonl` files) untouched.
     *
     * @return number of files deleted.
     */
    fun pruneOld(maxFiles: Int = this.maxFiles): Int =
        pruneOldInternal(maxFiles = maxFiles, excludeFileName = null)

    private fun pruneOldInternal(
        maxFiles: Int,
        excludeFileName: String?,
    ): Int =
        synchronized(pruneLock) {
            runCatching {
                if (!dir.isDirectory) return@runCatching 0
                val keepLimit = maxFiles.coerceAtLeast(0)
                val files =
                    dir
                        .listFiles { f -> f.isFile && f.name.endsWith(FILE_EXTENSION) }
                        ?.toList()
                        .orEmpty()
                if (files.size <= keepLimit) return@runCatching 0

                val excess = files.size - keepLimit
                val candidates =
                    files
                        .filter { it.name != excludeFileName }
                        .sortedWith(
                            compareBy<File> { modifiedInstant(it) }
                                .thenBy { it.name },
                        )
                var deleted = 0
                for (candidate in candidates) {
                    if (deleted >= excess) break
                    val safeId = candidate.name.removeSuffix(FILE_EXTENSION)
                    val removed =
                        synchronized(lockFor(safeId)) {
                            val ok = candidate.delete()
                            if (ok) {
                                fileStats.remove(safeId)
                            }
                            ok
                        }
                    if (removed) deleted++
                }
                deleted
            }.onFailure {
                System.err.println("[vps-job-event-store] pruneOld failed: ${it.javaClass.simpleName}")
            }.getOrElse { 0 }
        }

    private fun getOrLoadStatsLocked(
        safeId: String,
        file: File,
    ): FileStats {
        if (!file.isFile) {
            val fresh = FileStats(eventCount = 0, bytes = 0L)
            fileStats[safeId] = fresh
            return fresh
        }
        val currentBytes = file.length()
        val cached = fileStats[safeId]
        if (cached != null && cached.bytes == currentBytes) {
            return cached
        }
        var lines = 0
        runCatching {
            file.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isNotBlank()) lines++
                }
            }
        }
        val loaded = FileStats(eventCount = lines, bytes = currentBytes)
        fileStats[safeId] = loaded
        return loaded
    }

    private fun modifiedInstant(file: File): Instant =
        runCatching { Files.getLastModifiedTime(file.toPath()).toInstant() }
            .getOrElse { Instant.ofEpochMilli(file.lastModified()) }
}
