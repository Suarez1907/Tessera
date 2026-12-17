package com.suarez.coder.vps.benchmark

import org.json.JSONArray
import org.json.JSONObject

data class BenchmarkTaskOutcome(
    val taskId: String,
    val repo: String,
    val category: String,
    val model: String,
    val passed: Boolean,
    val costUsd: Double,
    val durationMs: Long,
    val turns: Int,
    val errorSummary: String? = null,
) {
    init {
        require(taskId.isNotBlank()) { "outcome taskId is required" }
        require(repo.isNotBlank()) { "outcome repo is required" }
        require(category.isNotBlank()) { "outcome category is required" }
        require(model.isNotBlank()) { "outcome model is required" }
        require(costUsd.isFinite() && costUsd >= 0.0) { "outcome costUsd must be finite and non-negative" }
        require(durationMs >= 0) { "outcome durationMs must be non-negative" }
        require(turns >= 0) { "outcome turns must be non-negative" }
    }

    fun toJson(): JSONObject =
        JSONObject()
            .put("taskId", taskId)
            .put("repo", repo)
            .put("category", category)
            .put("model", model)
            .put("passed", passed)
            .put("costUsd", costUsd)
            .put("durationMs", durationMs)
            .put("turns", turns)
            .put("errorSummary", errorSummary ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject): BenchmarkTaskOutcome =
            try {
                BenchmarkTaskOutcome(
                    taskId = json.getString("taskId"),
                    repo = json.getString("repo"),
                    category = json.getString("category"),
                    model = json.getString("model"),
                    passed = json.getBoolean("passed"),
                    costUsd = json.getDouble("costUsd"),
                    durationMs = json.getLong("durationMs"),
                    turns = json.getInt("turns"),
                    errorSummary = json.optString("errorSummary", "").takeIf { it.isNotBlank() },
                )
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid benchmark outcome: ${e.message}", e)
            }
    }
}

data class BenchmarkGroupStats(
    val totalTasks: Int,
    val passedTasks: Int,
    val passRatePct: Double,
    val totalCostUsd: Double,
    val avgCostUsd: Double,
    val avgDurationMs: Double,
    val medianDurationMs: Double,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("totalTasks", totalTasks)
            .put("passedTasks", passedTasks)
            .put("passRatePct", passRatePct)
            .put("totalCostUsd", totalCostUsd)
            .put("avgCostUsd", avgCostUsd)
            .put("avgDurationMs", avgDurationMs)
            .put("medianDurationMs", medianDurationMs)
}

data class BenchmarkScorecard(
    val totalTasks: Int,
    val passedTasks: Int,
    val passRatePct: Double,
    val totalCostUsd: Double,
    val avgCostUsd: Double,
    val avgDurationMs: Double,
    val medianDurationMs: Double,
    val byCategory: Map<String, BenchmarkGroupStats>,
    val byModel: Map<String, BenchmarkGroupStats>,
    val byRepo: Map<String, BenchmarkGroupStats>,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("totalTasks", totalTasks)
            .put("passedTasks", passedTasks)
            .put("passRatePct", passRatePct)
            .put("totalCostUsd", totalCostUsd)
            .put("avgCostUsd", avgCostUsd)
            .put("avgDurationMs", avgDurationMs)
            .put("medianDurationMs", medianDurationMs)
            .put("byCategory", statsMapJson(byCategory))
            .put("byModel", statsMapJson(byModel))
            .put("byRepo", statsMapJson(byRepo))

    fun compareToBaseline(baseline: BenchmarkScorecard): BenchmarkDelta =
        BenchmarkDelta(
            passRateDeltaPct = passRatePct - baseline.passRatePct,
            avgCostDeltaUsd = avgCostUsd - baseline.avgCostUsd,
            avgDurationDeltaMs = avgDurationMs - baseline.avgDurationMs,
            regressed = passRatePct - baseline.passRatePct < -2.0,
        )

    companion object {
        fun fromJson(json: JSONObject): BenchmarkScorecard =
            try {
                BenchmarkScorecard(
                    totalTasks = json.getInt("totalTasks"),
                    passedTasks = json.getInt("passedTasks"),
                    passRatePct = json.getDouble("passRatePct"),
                    totalCostUsd = json.getDouble("totalCostUsd"),
                    avgCostUsd = json.getDouble("avgCostUsd"),
                    avgDurationMs = json.getDouble("avgDurationMs"),
                    medianDurationMs = json.getDouble("medianDurationMs"),
                    byCategory = emptyMap(),
                    byModel = emptyMap(),
                    byRepo = emptyMap(),
                )
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid baseline scorecard: ${e.message}", e)
            }

        private fun statsMapJson(stats: Map<String, BenchmarkGroupStats>): JSONObject {
            val json = JSONObject()
            stats.toSortedMap().forEach { (key, value) -> json.put(key, value.toJson()) }
            return json
        }
    }
}

data class BenchmarkDelta(
    val passRateDeltaPct: Double,
    val avgCostDeltaUsd: Double,
    val avgDurationDeltaMs: Double,
    val regressed: Boolean,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("passRateDeltaPct", passRateDeltaPct)
            .put("avgCostDeltaUsd", avgCostDeltaUsd)
            .put("avgDurationDeltaMs", avgDurationDeltaMs)
            .put("regressed", regressed)
}

object BenchmarkScorecardAggregator {
    fun aggregate(outcomes: List<BenchmarkTaskOutcome>): BenchmarkScorecard {
        val overall = stats(outcomes)
        return BenchmarkScorecard(
            totalTasks = overall.totalTasks,
            passedTasks = overall.passedTasks,
            passRatePct = overall.passRatePct,
            totalCostUsd = overall.totalCostUsd,
            avgCostUsd = overall.avgCostUsd,
            avgDurationMs = overall.avgDurationMs,
            medianDurationMs = overall.medianDurationMs,
            byCategory = groupedStats(outcomes, BenchmarkTaskOutcome::category),
            byModel = groupedStats(outcomes, BenchmarkTaskOutcome::model),
            byRepo = groupedStats(outcomes, BenchmarkTaskOutcome::repo),
        )
    }

    fun aggregateJson(outcomes: List<BenchmarkTaskOutcome>): JSONObject = aggregate(outcomes).toJson()

    fun outcomesFromJson(array: JSONArray): List<BenchmarkTaskOutcome> =
        (0 until array.length()).map { index ->
            BenchmarkTaskOutcome.fromJson(array.getJSONObject(index))
        }

    private fun groupedStats(
        outcomes: List<BenchmarkTaskOutcome>,
        key: (BenchmarkTaskOutcome) -> String,
    ): Map<String, BenchmarkGroupStats> = outcomes.groupBy(key).toSortedMap().mapValues { (_, group) -> stats(group) }

    private fun stats(outcomes: List<BenchmarkTaskOutcome>): BenchmarkGroupStats {
        if (outcomes.isEmpty()) return BenchmarkGroupStats(0, 0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val passed = outcomes.count { it.passed }
        val totalCost = outcomes.sumOf { it.costUsd }
        val durations = outcomes.map { it.durationMs }.sorted()
        val middle = durations.size / 2
        val median =
            if (durations.size % 2 == 0) {
                (durations[middle - 1].toDouble() + durations[middle].toDouble()) / 2.0
            } else {
                durations[middle].toDouble()
            }
        return BenchmarkGroupStats(
            totalTasks = outcomes.size,
            passedTasks = passed,
            passRatePct = passed.toDouble() * 100.0 / outcomes.size,
            totalCostUsd = totalCost,
            avgCostUsd = totalCost / outcomes.size,
            avgDurationMs = durations.average(),
            medianDurationMs = median,
        )
    }
}
