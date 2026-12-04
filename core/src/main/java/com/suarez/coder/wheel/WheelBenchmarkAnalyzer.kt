package com.suarez.coder.wheel

import kotlin.math.ceil

/** Tessera'nın koşu modları: Hibrit, VPS Persistent ve Sıfır VPS. */
enum class WheelRunMode(val labelTr: String) {
    HYBRID("Hibrit"),
    VPS_PERSISTENT("VPS Persistent"),
    ZERO_VPS("Sıfır VPS"),
}

/**
 * Tek bir wheel koşusunun ham ölçümü. Negatif/NaN alanlar analizde güvenle
 * temizlenir (token/süre 0'a, vites 1..3 aralığına, işçi sayısı en az 1'e çekilir).
 */
data class WheelRunSample(
    val mode: WheelRunMode,
    val gear: Int,
    val durationMs: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cachedTokens: Long,
    val l2PageHits: Int = 0,
    val failureChords: Int = 0,
    val parallelWorkers: Int = 1,
    val costUsd: Double = 0.0,
    val success: Boolean = true,
)

/** Çoklu koşu listesinden deterministik hesaplanan benchmark & FinOps karnesi. */
data class WheelBenchmarkReport(
    val runCount: Int,
    val successCount: Int,
    val successRatePercent: Double,
    val avgCachePercent: Double,
    val p50DurationMs: Long,
    val p95DurationMs: Long,
    val gearDistribution: Map<Int, Int>,
    val totalFailureChords: Int,
    val totalInputTokens: Long,
    val totalOutputTokens: Long,
    val totalCachedTokens: Long,
    val totalL2PageHits: Int,
    val avgParallelWorkers: Double,
    val totalCostUsd: Double,
    val baselineCostUsd: Double,
    val savingsPercent: Double,
    val recommendedMode: WheelRunMode?,
)

/**
 * Wheel Benchmark & FinOps analizörü (saf JVM, yan etkisiz).
 *
 * - p50/p95: en yakın sıra (nearest-rank) yöntemi, `ceil(q * n) - 1` indeksi.
 * - KV-Cache yüzdesi: toplam cache token / toplam giriş token (giriş cache'i kapsar).
 * - Tasarruf: tek-model taban çizgisine göre `(baseline - total) / baseline * 100`,
 *   en fazla %100; taban çizgisi geçersizse (<=0 / NaN / sonsuz) %0.
 * - Öneri: başarılı koşusu olan modlar arasında başarılı koşu başına en düşük
 *   maliyet; eşitlikte enum sırası (HYBRID < VPS_PERSISTENT < ZERO_VPS).
 */
object WheelBenchmarkAnalyzer {

    fun analyze(samples: List<WheelRunSample>, singleModelBaselineUsd: Double = 0.0): WheelBenchmarkReport {
        val clean = samples.map { sanitize(it) }
        val n = clean.size
        val successes = clean.count { it.success }
        val durations = clean.map { it.durationMs }.sorted()
        val totalInput = clean.sumOf { it.inputTokens }
        val totalOutput = clean.sumOf { it.outputTokens }
        val totalCached = clean.sumOf { it.cachedTokens }
        val totalCost = clean.sumOf { it.costUsd }
        val baseline = sanitizeDouble(singleModelBaselineUsd).coerceAtLeast(0.0)
        val gearDist = linkedMapOf(1 to 0, 2 to 0, 3 to 0)
        clean.forEach { gearDist[it.gear] = (gearDist[it.gear] ?: 0) + 1 }
        return WheelBenchmarkReport(
            runCount = n,
            successCount = successes,
            successRatePercent = if (n == 0) 0.0 else successes * 100.0 / n,
            avgCachePercent = if (totalInput <= 0L) 0.0 else totalCached * 100.0 / totalInput,
            p50DurationMs = percentile(durations, 0.50),
            p95DurationMs = percentile(durations, 0.95),
            gearDistribution = gearDist,
            totalFailureChords = clean.sumOf { it.failureChords },
            totalInputTokens = totalInput,
            totalOutputTokens = totalOutput,
            totalCachedTokens = totalCached,
            totalL2PageHits = clean.sumOf { it.l2PageHits },
            avgParallelWorkers = if (n == 0) 0.0 else clean.sumOf { it.parallelWorkers }.toDouble() / n,
            totalCostUsd = totalCost,
            baselineCostUsd = baseline,
            savingsPercent = if (n == 0) 0.0 else savingsPercent(totalCost, baseline),
            recommendedMode = recommend(clean),
        )
    }

    /** En yakın sıra yüzdeliği; boş listede 0. */
    internal fun percentile(sortedAscending: List<Long>, q: Double): Long {
        if (sortedAscending.isEmpty()) return 0L
        val rank = ceil(q * sortedAscending.size).toInt().coerceIn(1, sortedAscending.size)
        return sortedAscending[rank - 1]
    }

    private fun savingsPercent(totalCost: Double, baseline: Double): Double {
        if (baseline <= 0.0 || baseline.isNaN() || baseline.isInfinite()) return 0.0
        return ((baseline - totalCost) / baseline * 100.0).coerceAtMost(100.0)
    }

    private fun recommend(clean: List<WheelRunSample>): WheelRunMode? {
        val byMode = clean.filter { it.success }.groupBy { it.mode }
        if (byMode.isEmpty()) return null
        return WheelRunMode.entries
            .filter { byMode.containsKey(it) }
            .minByOrNull { mode ->
                val runs = byMode.getValue(mode)
                runs.sumOf { it.costUsd } / runs.size
            }
    }

    private fun sanitize(s: WheelRunSample): WheelRunSample {
        val input = s.inputTokens.coerceAtLeast(0L)
        return s.copy(
            gear = s.gear.coerceIn(1, 3),
            durationMs = s.durationMs.coerceAtLeast(0L),
            inputTokens = input,
            outputTokens = s.outputTokens.coerceAtLeast(0L),
            cachedTokens = s.cachedTokens.coerceIn(0L, input),
            l2PageHits = s.l2PageHits.coerceAtLeast(0),
            failureChords = s.failureChords.coerceAtLeast(0),
            parallelWorkers = s.parallelWorkers.coerceAtLeast(1),
            costUsd = sanitizeDouble(s.costUsd).coerceAtLeast(0.0),
        )
    }

    private fun sanitizeDouble(v: Double): Double = if (v.isNaN() || v.isInfinite()) 0.0 else v
}
