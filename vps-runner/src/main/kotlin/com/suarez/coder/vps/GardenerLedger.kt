package com.suarez.coder.vps

import com.suarez.coder.gardener.GardenerFinding
import com.suarez.coder.gardener.GardenerRunMode
import com.suarez.coder.gardener.GardenerRunReport
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Thread-safe (`synchronized`) JSON ledger for the Overnight Red-Team & Repo
 * Gardener. Mirrors [AutopilotLedger]: atomic persistence, in-memory fallback
 * when [persistenceFile] is null (tests), corrupt file fails safe to empty.
 * No secrets are ever stored: findings arrive already redacted from the scanner.
 *
 * Bounds: last [MAX_FINGERPRINTS] fingerprints and last [MAX_REPORTS] reports.
 */
class GardenerLedger(
    private val persistenceFile: File? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val fingerprints = LinkedHashSet<String>()
    private val reports = ArrayList<GardenerRunReport>()

    @Volatile var paused: Boolean = false
        private set

    @Volatile var pauseReason: String = ""
        private set

    @Volatile var totalRuns: Int = 0
        private set

    @Volatile var lastRunAtMs: Long = 0L
        private set

    init {
        load()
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

    fun isKnownFingerprint(fingerprint: String): Boolean = synchronized(lock) { fingerprint in fingerprints }

    /**
     * Records a completed run: dedups [findings] against previously seen
     * fingerprints, remembers the new ones, bumps counters and persists.
     * Returns (newFindings, suppressedDuplicateCount).
     */
    fun recordRun(report: GardenerRunReport): Pair<List<GardenerFinding>, Int> =
        synchronized(lock) {
            val fresh = report.findings.filter { it.fingerprint !in fingerprints }
            val suppressed = report.findings.size - fresh.size
            report.findings.forEach { fingerprints += it.fingerprint }
            while (fingerprints.size > MAX_FINGERPRINTS) {
                fingerprints.remove(fingerprints.first())
            }
            reports += report
            while (reports.size > MAX_REPORTS) reports.removeAt(0)
            totalRuns += 1
            lastRunAtMs = report.finishedAtMs
            persistLocked()
            fresh to suppressed
        }

    /** Replaces a stored report (same runId) with its finalized version (counts/brief filled). */
    fun replaceReport(report: GardenerRunReport) {
        synchronized(lock) {
            val idx = reports.indexOfLast { it.runId == report.runId }
            if (idx >= 0) {
                reports[idx] = report
                persistLocked()
            }
        }
    }

    fun recentReports(limit: Int): List<GardenerRunReport> =
        synchronized(lock) { reports.takeLast(limit.coerceIn(1, MAX_REPORTS)).reversed() }

    fun snapshot(): JSONObject =
        synchronized(lock) {
            JSONObject()
                .put("ok", true)
                .put("paused", paused)
                .put("pauseReason", pauseReason)
                .put("totalRuns", totalRuns)
                .put("lastRunAtMs", lastRunAtMs)
                .put("knownFingerprints", fingerprints.size)
                .put("storedReports", reports.size)
                .put("allowAutoMerge", false)
                .put("blockMain", true)
        }

    fun reportToJson(report: GardenerRunReport): JSONObject {
        val arr = JSONArray()
        report.findings.forEach { f ->
            arr.put(
                JSONObject()
                    .put("id", f.id)
                    .put("category", f.category.name)
                    .put("severity", f.severity.name)
                    .put("filePath", f.filePath)
                    .put("lineNumber", f.lineNumber)
                    .put("title", f.title)
                    .put("evidenceSnippet", f.evidenceSnippet)
                    .put("remediationHint", f.remediationHint)
                    .put("fingerprint", f.fingerprint)
                    .put("autoFixEligible", f.autoFixEligible),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("runId", report.runId)
            .put("repo", report.repo)
            .put("baseBranch", report.baseBranch)
            .put("mode", report.mode.name)
            .put("startedAtMs", report.startedAtMs)
            .put("finishedAtMs", report.finishedAtMs)
            .put("scannedFiles", report.scannedFiles)
            .put("findings", arr)
            .put("newFindingCount", report.newFindingCount)
            .put("suppressedDuplicateCount", report.suppressedDuplicateCount)
            .put("summary", report.summary)
            .put("morningBriefMarkdown", report.morningBriefMarkdown)
            .put("allowAutoMerge", false)
            .put("blockMain", true)
    }

    private fun reportFromJson(o: JSONObject): GardenerRunReport? {
        val runId = o.optString("runId").trim()
        if (runId.isBlank()) return null
        val mode =
            runCatching { GardenerRunMode.valueOf(o.optString("mode", "FULL_OVERNIGHT")) }
                .getOrDefault(GardenerRunMode.FULL_OVERNIGHT)
        val findings = ArrayList<GardenerFinding>()
        val arr = o.optJSONArray("findings") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val category =
                runCatching {
                    com.suarez.coder.gardener.GardenerCategory
                        .valueOf(f.optString("category"))
                }.getOrNull() ?: continue
            val severity =
                runCatching {
                    com.suarez.coder.gardener.GardenerSeverity
                        .valueOf(f.optString("severity"))
                }.getOrNull() ?: continue
            findings +=
                GardenerFinding(
                    id = f.optString("id"),
                    category = category,
                    severity = severity,
                    filePath = f.optString("filePath"),
                    lineNumber = f.optInt("lineNumber", 0),
                    title = f.optString("title"),
                    evidenceSnippet = f.optString("evidenceSnippet"),
                    remediationHint = f.optString("remediationHint"),
                    fingerprint = f.optString("fingerprint"),
                    autoFixEligible = f.optBoolean("autoFixEligible", false),
                )
        }
        return GardenerRunReport(
            runId = runId,
            repo = o.optString("repo"),
            baseBranch = o.optString("baseBranch", "main"),
            mode = mode,
            startedAtMs = o.optLong("startedAtMs", 0L),
            finishedAtMs = o.optLong("finishedAtMs", 0L),
            scannedFiles = o.optInt("scannedFiles", 0),
            findings = findings,
            newFindingCount = o.optInt("newFindingCount", findings.size),
            suppressedDuplicateCount = o.optInt("suppressedDuplicateCount", 0),
            summary = o.optString("summary"),
            morningBriefMarkdown = o.optString("morningBriefMarkdown"),
        )
    }

    private fun load() {
        val f = persistenceFile ?: return
        try {
            if (!f.exists()) return
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            synchronized(lock) {
                paused = obj.optBoolean("paused", false)
                pauseReason = obj.optString("pauseReason", "")
                totalRuns = obj.optInt("totalRuns", 0)
                lastRunAtMs = obj.optLong("lastRunAtMs", 0L)
                val fps = obj.optJSONArray("fingerprints") ?: JSONArray()
                for (i in 0 until fps.length()) {
                    val fp = fps.optString(i).trim()
                    if (fp.isNotBlank()) fingerprints += fp
                }
                val reps = obj.optJSONArray("reports") ?: JSONArray()
                for (i in 0 until reps.length()) {
                    val o = reps.optJSONObject(i) ?: continue
                    reportFromJson(o)?.let { reports += it }
                }
                while (reports.size > MAX_REPORTS) reports.removeAt(0)
            }
        } catch (_: Throwable) {
            synchronized(lock) {
                fingerprints.clear()
                reports.clear()
                paused = false
                pauseReason = ""
                totalRuns = 0
                lastRunAtMs = 0L
            }
        }
    }

    private fun persistLocked() {
        val f = persistenceFile ?: return
        try {
            val fps = JSONArray()
            fingerprints.forEach { fps.put(it) }
            val reps = JSONArray()
            reports.forEach { reps.put(reportToJson(it)) }
            val body =
                JSONObject()
                    .put("paused", paused)
                    .put("pauseReason", pauseReason)
                    .put("totalRuns", totalRuns)
                    .put("lastRunAtMs", lastRunAtMs)
                    .put("fingerprints", fps)
                    .put("reports", reps)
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
            // Best-effort persistence; in-memory ledger remains authoritative.
        }
    }

    companion object {
        const val MAX_FINGERPRINTS = 2_000
        const val MAX_REPORTS = 20
    }
}
