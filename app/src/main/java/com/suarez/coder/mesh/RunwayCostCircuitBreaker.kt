package com.suarez.coder.mesh

/**
 * 10. RunwayCostCircuitBreaker (İlerleme-Bilinçli Maliyet Sigortası).
 *
 * Görev başına harcanan bütçeyi (`spentUsd / budgetUsd`) ve somut ilerlemeyi
 * (`newPassingTests`, `resolvedErrors`, `uniqueFilesCompleted`) izler.
 * Üst üste [ZERO_PROGRESS_LIMIT] (2) tur sıfır ilerleme kaydedilir ve bütçenin %70'i
 * aşılırsa boşa kota yakmayı durdurur; `Kilitli Mimara Devret / Durdur / Devam Et`
 * kararı için yapılandırılmış tetik döner.
 */
class RunwayCostCircuitBreaker(
    private val budgetUsd: Double,
    private val budgetRatioThreshold: Double = 0.70,
    private val zeroProgressLimit: Int = 2,
) {
    data class ProgressSnapshot(
        val newPassingTests: Int = 0,
        val resolvedErrors: Int = 0,
        val uniqueFilesCompleted: Int = 0,
        val spentUsd: Double = 0.0,
    )

    data class CheckDecision(
        val tripped: Boolean,
        val zeroProgressStreak: Int,
        val spentRatio: Double,
        val summary: String,
    ) {
        val actions: List<String> get() = listOf("Kilitli Mimara Devret", "Durdur", "Devam Et")
    }

    private var prevTests = 0
    private var prevResolved = 0
    private val completedFiles = HashSet<String>()
    private var zeroProgressStreak = 0
    private var lastTrippedAtStreak = -1

    fun observeTurn(
        newPassingTests: Int,
        resolvedErrors: Int,
        newlyCompletedFiles: Collection<String>,
        spentUsd: Double,
    ): CheckDecision {
        val beforeFiles = completedFiles.size
        newlyCompletedFiles.filter { it.isNotBlank() }.forEach { completedFiles += it }

        val madeProgress = newPassingTests > prevTests ||
            resolvedErrors > prevResolved ||
            completedFiles.size > beforeFiles

        prevTests = maxOf(prevTests, newPassingTests)
        prevResolved = maxOf(prevResolved, resolvedErrors)

        zeroProgressStreak = if (madeProgress) 0 else zeroProgressStreak + 1
        val ratio = if (budgetUsd > 0.0) (spentUsd / budgetUsd).coerceAtLeast(0.0) else 0.0
        val shouldTrip = budgetUsd > 0.0 &&
            ratio >= budgetRatioThreshold &&
            zeroProgressStreak >= zeroProgressLimit &&
            lastTrippedAtStreak != zeroProgressStreak

        if (shouldTrip) lastTrippedAtStreak = zeroProgressStreak

        val summary = if (shouldTrip) {
            "Maliyet sigortası tetiklendi: son $zeroProgressStreak turda sıfır ilerleme ve bütçe %${(ratio * 100).toInt()} dolu."
        } else {
            ""
        }
        return CheckDecision(
            tripped = shouldTrip,
            zeroProgressStreak = zeroProgressStreak,
            spentRatio = ratio,
            summary = summary,
        )
    }

    fun reset() {
        prevTests = 0
        prevResolved = 0
        completedFiles.clear()
        zeroProgressStreak = 0
        lastTrippedAtStreak = -1
    }
}
