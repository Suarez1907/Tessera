package com.suarez.coder.benchmark

/**
 * İki koşunun (A = taban, B = yeni) yan yana karşılaştırması.
 *
 * Yüzde alanları YUVARLANMAMIŞ ham değerlerdir; `null` "hesaplanamaz" demektir
 * (A sıfırken B sıfırdan farklıysa). Biçimlendirme/yuvarlama yalnızca
 * [BenchmarkMarkdownExporter] sorumluluğundadır.
 */
data class BenchmarkComparison(
    val a: SessionBenchmarkRecord,
    val b: SessionBenchmarkRecord,
    val elapsedDeltaPct: Double?,
    val stepsDeltaPct: Double?,
    val inputTokensDeltaPct: Double?,
    val outputTokensDeltaPct: Double?,
    val costDeltaPct: Double?,
) {
    /** Sabit sıralı, deterministik delta listesi (UI ve export aynı sırayı kullanır). */
    fun deltas(): List<Pair<String, Double?>> =
        listOf(
            "elapsedMs" to elapsedDeltaPct,
            "totalSteps" to stepsDeltaPct,
            "inputTokens" to inputTokensDeltaPct,
            "outputTokens" to outputTokensDeltaPct,
            "actualCostUsd" to costDeltaPct,
        )
}

/**
 * Saf, deterministik A→B delta matematiği.
 *
 * Kural: `delta = (B - A) / abs(A) * 100`
 *  - `A == 0 && B == 0` → `0.0`
 *  - `A == 0 && B != 0` → `null` (sonsuz/NaN üretilmez; Markdown'da `N/A`)
 *  - Negatif A'da mutlak değer kullanılır; işaret B-A farkından gelir.
 * Sonuçlar yuvarlanmaz.
 */
object BenchmarkComparator {
    fun compare(
        a: SessionBenchmarkRecord,
        b: SessionBenchmarkRecord,
    ): BenchmarkComparison =
        BenchmarkComparison(
            a = a,
            b = b,
            elapsedDeltaPct = deltaPct(a.elapsedMs, b.elapsedMs),
            stepsDeltaPct = deltaPct(a.totalSteps.toLong(), b.totalSteps.toLong()),
            inputTokensDeltaPct = deltaPct(a.inputTokens, b.inputTokens),
            outputTokensDeltaPct = deltaPct(a.outputTokens, b.outputTokens),
            costDeltaPct = deltaPct(a.actualCostUsd, b.actualCostUsd),
        )

    /** Ham (yuvarlanmamış) yüzde farkı; sıfıra bölme güvenlidir. */
    fun deltaPct(
        a: Double,
        b: Double,
    ): Double? {
        val from = SessionBenchmarkRecord.finite(a)
        val to = SessionBenchmarkRecord.finite(b)
        if (from == 0.0) return if (to == 0.0) 0.0 else null
        return (to - from) / kotlin.math.abs(from) * 100.0
    }

    /** Tam sayı metrikleri için aynı kural (Long → Double dönüşümü kayıpsız aralıkta). */
    fun deltaPct(
        a: Long,
        b: Long,
    ): Double? = deltaPct(a.toDouble(), b.toDouble())
}
