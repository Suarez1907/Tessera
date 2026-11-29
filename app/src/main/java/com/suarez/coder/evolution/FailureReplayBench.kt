package com.suarez.coder.evolution

import org.json.JSONObject

/** Counterfactual $0 replay summary over historical [SessionTrace]s. */
data class ReplayBenchmarkReport(
    val totalTraces: Int,
    val troubledTraces: Int,
    val cleanTraces: Int,
    val interceptedTroubled: Int,
    val falsePositives: Int,
    val activeGuardsCount: Int,
    val activeTunesCount: Int,
    val estimatedSavedUsd: Double,
    val evaluatedAt: Long = System.currentTimeMillis(),
) {
    val interceptionRatePercent: Int
        get() = if (troubledTraces == 0) 0 else ((interceptedTroubled * 100.0) / troubledTraces).toInt().coerceIn(0, 100)

    fun toJson(): JSONObject = JSONObject()
        .put("total", totalTraces)
        .put("troubled", troubledTraces)
        .put("clean", cleanTraces)
        .put("intercepted", interceptedTroubled)
        .put("fp", falsePositives)
        .put("guards", activeGuardsCount)
        .put("tunes", activeTunesCount)
        .put("savedUsd", estimatedSavedUsd)
        .put("at", evaluatedAt)

    companion object {
        fun fromJson(o: JSONObject): ReplayBenchmarkReport = ReplayBenchmarkReport(
            totalTraces = o.optInt("total"),
            troubledTraces = o.optInt("troubled"),
            cleanTraces = o.optInt("clean"),
            interceptedTroubled = o.optInt("intercepted"),
            falsePositives = o.optInt("fp"),
            activeGuardsCount = o.optInt("guards"),
            activeTunesCount = o.optInt("tunes"),
            estimatedSavedUsd = o.optDouble("savedUsd", 0.0),
            evaluatedAt = o.optLong("at", 0L),
        )
    }
}

/**
 * Evolution v2 — Failure Replay Bench ($0 Offline Counterfactual Evaluator).
 * Replays historical [SessionTrace]s (including failure windows, CI signatures and diff error samples)
 * against active [CompiledGuardEngine] rules and [AdaptiveHarnessTuner] adjustments to measure
 * prevented failures, verify zero false positives on clean sessions, and estimate saved USD.
 */
object FailureReplayBench {

    fun evaluate(
        traces: List<SessionTrace>,
        guardEngine: CompiledGuardEngine,
        tuner: AdaptiveHarnessTuner,
    ): ReplayBenchmarkReport {
        val activeGuards = guardEngine.active()
        val appliedTunes = tuner.all().filter { it.applied }
        val tunedModels = appliedTunes.map { it.modelId.lowercase() }.toSet()

        var troubled = 0
        var clean = 0
        var intercepted = 0
        var falsePositives = 0
        var savedUsd = 0.0

        for (t in traces) {
            val syntheticChanges = synthesizeChangesFromTrace(t)
            val findings = if (syntheticChanges.isNotEmpty()) {
                guardEngine.evaluate(t.repo, syntheticChanges, allowRetryBypass = false)
            } else emptyList()
            val guardBlocked = findings.any { it.blocking }
            val sigMatched = activeGuards.any { g ->
                g.pattern.isNotBlank() &&
                    (t.ciSignatures + t.diffErrorSamples).any { sig ->
                        runCatching { Regex(g.pattern).containsMatchIn(sig) }.getOrDefault(false)
                    }
            }
            val modelTuned = t.modelsUsed.any { m ->
                val low = m.lowercase()
                tunedModels.any { tm -> low.contains(tm) || tm.contains(low.substringAfterLast('/')) }
            } && (t.watchdogCuts > 0 || t.diffErrorCount >= 2 || t.oscillationEscalationsCount > 0)

            if (t.troubleScore == 0 && t.success) {
                clean++
                if (guardBlocked) falsePositives++
            } else {
                troubled++
                if (guardBlocked || sigMatched || modelTuned) {
                    intercepted++
                    savedUsd += t.totalCostUsd * 0.65
                }
            }
        }

        return ReplayBenchmarkReport(
            totalTraces = traces.size,
            troubledTraces = troubled,
            cleanTraces = clean,
            interceptedTroubled = intercepted,
            falsePositives = falsePositives,
            activeGuardsCount = activeGuards.size,
            activeTunesCount = appliedTunes.size,
            estimatedSavedUsd = savedUsd,
        )
    }

    private fun synthesizeChangesFromTrace(t: SessionTrace): List<Triple<String, String?, String?>> {
        if (t.failureWindows.isEmpty()) return emptyList()
        return t.failureWindows.mapIndexedNotNull { idx, w ->
            val obj = runCatching { JSONObject(w) }.getOrNull()
            val path = obj?.optString("path")?.ifBlank { null } ?: "Window_$idx.kt"
            val snippet = obj?.optString("snippet") ?: w
            if (snippet.isBlank()) null else Triple(path, "", snippet)
        }
    }
}
