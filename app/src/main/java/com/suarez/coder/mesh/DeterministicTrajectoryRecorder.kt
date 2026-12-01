package com.suarez.coder.mesh

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 12. DeterministicTrajectoryRecorder (Hafif Telemetri İz Kaydedicisi).
 *
 * Her görevin model geçişlerini, `MicroConsult` kullanımını, risk skorunu, maliyet sigortasını
 * ve ilk-seferde-yeşil sonucunu `Dispatchers.IO` üzerinde append-only JSONL olarak kaydeder;
 * Kokpit ekranı için verimlilik özeti üretir.
 */
class DeterministicTrajectoryRecorder(private val file: File) {

    data class TrajectoryEntry(
        val taskId: String,
        val repo: String,
        val modelChain: List<String>,
        val riskScore: Int,
        val microConsultUsed: Boolean,
        val costBreakerTripped: Boolean,
        val firstPassGreen: Boolean,
        val costUsd: Double,
        val at: Long = System.currentTimeMillis(),
        val visualRegression: Boolean = false,
        val turnsToGreen: Int = 1,
        val errorSignature: String = "",
        val taskCategory: String = "",
        val goalSummary: String = "",
        val targetFiles: List<String> = emptyList(),
        val skillsUsed: List<String> = emptyList(),
        val failedHypotheses: List<String> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("taskId", taskId)
            .put("repo", repo)
            .put("modelChain", JSONArray(modelChain))
            .put("riskScore", riskScore)
            .put("microConsultUsed", microConsultUsed)
            .put("costBreakerTripped", costBreakerTripped)
            .put("firstPassGreen", firstPassGreen)
            .put("costUsd", costUsd)
            .put("at", at)
            .put("visualRegression", visualRegression)
            .put("turnsToGreen", turnsToGreen)
            .put("errorSignature", errorSignature)
            .put("taskCategory", taskCategory)
            .put("goalSummary", goalSummary)
            .put("targetFiles", JSONArray(targetFiles))
            .put("skillsUsed", JSONArray(skillsUsed))
            .put("failedHypotheses", JSONArray(failedHypotheses))

        companion object {
            fun fromJson(o: JSONObject): TrajectoryEntry? {
                val id = o.optString("taskId")
                if (id.isBlank()) return null
                val arr = o.optJSONArray("modelChain")
                val models = buildList {
                    if (arr != null) for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                }
                fun strList(k: String): List<String> {
                    val a = o.optJSONArray(k) ?: return emptyList()
                    return (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
                }
                return TrajectoryEntry(
                    taskId = id,
                    repo = o.optString("repo"),
                    modelChain = models,
                    riskScore = o.optInt("riskScore", 0),
                    microConsultUsed = o.optBoolean("microConsultUsed", false),
                    costBreakerTripped = o.optBoolean("costBreakerTripped", false),
                    firstPassGreen = o.optBoolean("firstPassGreen", false),
                    costUsd = o.optDouble("costUsd", 0.0),
                    at = o.optLong("at", 0L),
                    visualRegression = o.optBoolean("visualRegression", false),
                    turnsToGreen = o.optInt("turnsToGreen", 1).coerceAtLeast(1),
                    errorSignature = o.optString("errorSignature", ""),
                    taskCategory = o.optString("taskCategory", ""),
                    goalSummary = o.optString("goalSummary", ""),
                    targetFiles = strList("targetFiles"),
                    skillsUsed = strList("skillsUsed"),
                    failedHypotheses = strList("failedHypotheses"),
                )
            }
        }
    }

    data class TelemetrySummary(
        val totalRuns: Int,
        val firstPassGreenCount: Int,
        val firstPassGreenPercent: Int,
        val avgCostUsd: Double,
        val microConsultSaves: Int,
        val circuitBreaks: Int,
    )

    suspend fun record(entry: TrajectoryEntry) {
        withContext(Dispatchers.IO) {
            recordBlocking(entry)
        }
    }

    @Synchronized
    internal fun recordBlocking(entry: TrajectoryEntry) {
        runCatching {
            file.parentFile?.mkdirs()
            file.appendText(entry.toJson().toString() + "\n")
        }
    }

    suspend fun readSummary(limit: Int = 50): TelemetrySummary = withContext(Dispatchers.IO) {
        readSummaryBlocking(limit)
    }

    @Synchronized
    internal fun readSummaryBlocking(limit: Int = 50): TelemetrySummary {
        val entries = readAllBlocking().takeLast(limit)
        if (entries.isEmpty()) return TelemetrySummary(0, 0, 0, 0.0, 0, 0)
        val green = entries.count { it.firstPassGreen }
        val avgCost = entries.sumOf { it.costUsd } / entries.size
        val mcSaves = entries.count { it.microConsultUsed }
        val breaks = entries.count { it.costBreakerTripped }
        val pct = ((green.toDouble() / entries.size) * 100.0).toInt().coerceIn(0, 100)
        return TelemetrySummary(entries.size, green, pct, avgCost, mcSaves, breaks)
    }

    @Synchronized
    internal fun readAllBlocking(): List<TrajectoryEntry> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        return runCatching {
            file.readLines()
                .mapNotNull { line ->
                    val s = line.trim()
                    if (s.isEmpty()) null else runCatching { TrajectoryEntry.fromJson(JSONObject(s)) }.getOrNull()
                }
        }.getOrDefault(emptyList())
    }
}
