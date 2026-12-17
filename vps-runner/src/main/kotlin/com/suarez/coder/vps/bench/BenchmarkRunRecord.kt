package com.suarez.coder.vps.bench

import org.json.JSONObject

/** A single task result from a benchmark run. */
data class BenchmarkRunRecord(
    val taskId: String,
    val repo: String,
    val passed: Boolean,
    val durationSec: Double,
    val costUsd: Double,
    val turns: Int,
    val cacheHitPct: Double,
    val failureCategory: String? = null,
    val modeTag: String? = null,
)

/**
 * Parses newline-delimited benchmark JSON. Blank, malformed, and incomplete lines are ignored so
 * one bad result does not prevent the rest of a run from being analysed.
 */
fun parseJsonl(text: String): List<BenchmarkRunRecord> =
    text
        .lineSequence()
        .mapNotNull { line ->
            if (line.isBlank()) {
                null
            } else {
                runCatching {
                    val json = JSONObject(line)
                    BenchmarkRunRecord(
                        taskId = json.getString("taskId"),
                        repo = json.getString("repo"),
                        passed = json.getBoolean("passed"),
                        durationSec = json.getDouble("durationSec").requireFinite(),
                        costUsd = json.getDouble("costUsd").requireFinite(),
                        turns = json.getInt("turns"),
                        cacheHitPct = json.getDouble("cacheHitPct").requireFinite(),
                        failureCategory = json.optionalString("failureCategory"),
                        modeTag = json.optionalString("modeTag"),
                    )
                }.getOrNull()
            }
        }.toList()

private fun JSONObject.optionalString(name: String): String? = if (!has(name) || isNull(name)) null else getString(name)

private fun Double.requireFinite(): Double {
    require(isFinite())
    return this
}
