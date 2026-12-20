package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Thread-safe dedup / cooldown / kill-switch ledger for Self-Healing Autopilot.
 * Optional JSON persistence (atomic write) in workspaces root; in-memory fallback
 * when [persistenceFile] is null (tests). No secrets are ever stored here.
 */
class AutopilotLedger(
    private val persistenceFile: File? = null,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val maxActivePerRepo: Int = DEFAULT_MAX_ACTIVE_PER_REPO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val entryTtlMs: Long = DEFAULT_ENTRY_TTL_MS,
    private val staleActiveMs: Long = DEFAULT_STALE_ACTIVE_MS,
) {
    data class Entry(
        val repo: String,
        val fingerprint: String,
        val jobId: String,
        val startedAtMs: Long,
        var completedAtMs: Long? = null,
        var status: String = "active",
    )

    sealed class Admission {
        data class Admitted(
            val entry: Entry,
        ) : Admission()

        data class Paused(
            val reason: String,
        ) : Admission()

        data class Cooldown(
            val retryAfterMs: Long,
        ) : Admission()

        data class QuotaExceeded(
            val activeCount: Int,
            val maxActive: Int,
        ) : Admission()
    }

    private val lock = Any()
    private val entries = ArrayList<Entry>()

    @Volatile var paused: Boolean = false
        private set

    @Volatile var pauseReason: String = ""
        private set

    init {
        load()
        synchronized(lock) {
            // Jobs do not survive a process restart: anything still "active" on disk is orphaned.
            val recovered = recoverOrphanedActiveLocked(clock(), force = true)
            val pruned = pruneExpiredLocked(clock())
            if (recovered > 0 || pruned > 0) persistLocked()
        }
    }

    /** Marks stale in-progress entries as abandoned and drops expired ones. Returns how many entries changed. */
    fun sweep(): Int =
        synchronized(lock) {
            val now = clock()
            val n = recoverOrphanedActiveLocked(now, force = false) + pruneExpiredLocked(now)
            if (n > 0) persistLocked()
            n
        }

    /**
     * An abandoned entry is closed at its own start time, so it no longer holds a quota slot; it still counts for
     * the dedup cooldown until that expires.
     */
    private fun recoverOrphanedActiveLocked(
        now: Long,
        force: Boolean,
    ): Int {
        var n = 0
        for (e in entries) {
            if (e.status == "active" && (force || now - e.startedAtMs >= staleActiveMs.coerceAtLeast(1L))) {
                e.status = STATUS_ABANDONED
                e.completedAtMs = e.startedAtMs
                n++
            }
        }
        return n
    }

    private fun pruneExpiredLocked(now: Long): Int {
        val ttl = entryTtlMs.coerceAtLeast(cooldownMs)
        val before = entries.size
        entries.removeAll { it.status != "active" && now - (it.completedAtMs ?: it.startedAtMs) >= ttl }
        return before - entries.size
    }

    fun pause(reason: String = "") {
        synchronized(lock) {
            paused = true
            pauseReason = reason.take(500)
            persistLocked()
        }
    }

    fun resume() {
        synchronized(lock) {
            paused = false
            pauseReason = ""
            persistLocked()
        }
    }

    fun isPaused(): Boolean = paused

    /** Fail-closed admission: paused -> cooldown -> quota, in that order. */
    fun tryAdmit(
        repo: String,
        fingerprint: String,
        jobId: String,
    ): Admission {
        val cleanRepo = repo.trim()
        val fp = fingerprint.trim()
        if (cleanRepo.isBlank() || fp.isBlank() || jobId.isBlank()) {
            return Admission.Paused("geçersiz repo/fingerprint/jobId")
        }
        synchronized(lock) {
            if (paused) return Admission.Paused(pauseReason.ifBlank { "autopilot paused" })
            val now = clock()
            if (recoverOrphanedActiveLocked(now, force = false) + pruneExpiredLocked(now) > 0) persistLocked()
            val last =
                entries
                    .filter { it.repo.equals(cleanRepo, true) && it.fingerprint == fp }
                    .maxByOrNull { it.startedAtMs }
            if (last != null && now - last.startedAtMs < cooldownMs) {
                return Admission.Cooldown(cooldownMs - (now - last.startedAtMs))
            }
            val active =
                entries.count {
                    it.repo.equals(cleanRepo, true) && (it.status == "active" || isRecent(it, now))
                }
            if (active >= maxActivePerRepo.coerceAtLeast(1)) {
                return Admission.QuotaExceeded(active, maxActivePerRepo)
            }
            val entry = Entry(cleanRepo, fp, jobId, now)
            entries += entry
            persistLocked()
            return Admission.Admitted(entry)
        }
    }

    fun complete(
        repo: String,
        fingerprint: String,
        jobId: String,
        status: String = "completed",
    ) {
        synchronized(lock) {
            val e =
                entries.lastOrNull {
                    it.repo.equals(repo.trim(), true) && it.fingerprint == fingerprint.trim() && it.jobId == jobId
                } ?: return
            e.completedAtMs = clock()
            e.status = status
            persistLocked()
        }
    }

    fun completeByJobId(
        jobId: String,
        status: String = "completed",
    ) {
        synchronized(lock) {
            val e = entries.lastOrNull { it.jobId == jobId } ?: return
            e.completedAtMs = clock()
            e.status = status
            persistLocked()
        }
    }

    fun activeCount(repo: String): Int =
        synchronized(lock) {
            entries.count { it.repo.equals(repo.trim(), true) && it.status == "active" }
        }

    fun snapshot(): JSONObject =
        synchronized(lock) {
            val now = clock()
            val arr = JSONArray()
            entries.takeLast(MAX_SNAPSHOT_ENTRIES).forEach { e ->
                arr.put(
                    JSONObject()
                        .put("repo", e.repo)
                        .put("fingerprint", e.fingerprint)
                        .put("jobId", e.jobId)
                        .put("startedAtMs", e.startedAtMs)
                        .put("completedAtMs", e.completedAtMs ?: JSONObject.NULL)
                        .put("status", e.status),
                )
            }
            JSONObject()
                .put("ok", true)
                .put("paused", paused)
                .put("pauseReason", pauseReason)
                .put("cooldownMs", cooldownMs)
                .put("maxActivePerRepo", maxActivePerRepo)
                .put("totalEntries", entries.size)
                .put("activeEntries", entries.count { it.status == "active" })
                .put("recentEntries", entries.count { isRecent(it, now) })
                .put("allowAutoMerge", false)
                .put("blockMain", true)
                .put("entries", arr)
        }

    private fun isRecent(
        e: Entry,
        now: Long,
    ): Boolean = e.status == "active" || (e.completedAtMs?.let { now - it < cooldownMs } ?: false)

    private fun load() {
        val f = persistenceFile ?: return
        try {
            if (!f.exists()) return
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            synchronized(lock) {
                paused = obj.optBoolean("paused", false)
                pauseReason = obj.optString("pauseReason", "")
                val arr = obj.optJSONArray("entries") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val repo = o.optString("repo").trim()
                    val fp = o.optString("fingerprint").trim()
                    val jobId = o.optString("jobId").trim()
                    if (repo.isBlank() || fp.isBlank() || jobId.isBlank()) continue
                    entries +=
                        Entry(
                            repo = repo,
                            fingerprint = fp,
                            jobId = jobId,
                            startedAtMs = o.optLong("startedAtMs", 0L),
                            completedAtMs = if (o.isNull("completedAtMs")) null else o.optLong("completedAtMs", 0L),
                            status = o.optString("status", "active").ifBlank { "active" },
                        )
                }
            }
        } catch (_: Throwable) {
            // Corrupt persistence must not switch the stop button back to "running": fail CLOSED (paused) until a
            // person resumes, and keep the damaged file for inspection.
            synchronized(lock) {
                entries.clear()
                paused = true
                pauseReason = "Otopilot kaydı okunamadı; güvenlik için duraklatıldı (elle devam ettirin)."
            }
        }
    }

    private fun persistLocked() {
        val f = persistenceFile ?: return
        try {
            val arr = JSONArray()
            entries.takeLast(MAX_PERSISTED_ENTRIES).forEach { e ->
                arr.put(
                    JSONObject()
                        .put("repo", e.repo)
                        .put("fingerprint", e.fingerprint)
                        .put("jobId", e.jobId)
                        .put("startedAtMs", e.startedAtMs)
                        .put("completedAtMs", e.completedAtMs ?: JSONObject.NULL)
                        .put("status", e.status),
                )
            }
            val body =
                JSONObject()
                    .put("paused", paused)
                    .put("pauseReason", pauseReason)
                    .put("entries", arr)
                    .toString()
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            Files.write(tmp.toPath(), body.toByteArray(Charsets.UTF_8))
            try {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: Throwable) {
            // Persistence is best-effort; in-memory ledger remains authoritative.
        }
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 60L * 60L * 1000L
        const val DEFAULT_MAX_ACTIVE_PER_REPO = 3
        const val DEFAULT_ENTRY_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        const val DEFAULT_STALE_ACTIVE_MS = 6L * 60L * 60L * 1000L
        const val STATUS_ABANDONED = "abandoned"
        const val MAX_SNAPSHOT_ENTRIES = 100
        const val MAX_PERSISTED_ENTRIES = 500
    }
}
