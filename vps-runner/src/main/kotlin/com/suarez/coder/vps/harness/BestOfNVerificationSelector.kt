package com.suarez.coder.vps.harness

/**
 * One finished attempt at a job, with the verification results the selector ranks on.
 *
 * [costUsd] is the spend for that attempt. [isZeroCostModel] marks models billed at $0 (for example a local or
 * free-tier model), which lets a second attempt run without any budget check.
 */
data class CandidateAttempt(
    val attemptId: String,
    val compilePassed: Boolean,
    val testsPassed: Boolean,
    val failedTestCount: Int,
    val diffLinesChanged: Int,
    val lintWarnings: Int,
    val costUsd: Double,
    val isZeroCostModel: Boolean,
) {
    /** An attempt is verified only when it compiles and its tests pass. */
    val passedVerification: Boolean get() = compilePassed && testsPassed
}

/**
 * P23b: best-of-2 verification selector.
 *
 * Gives a cheap or $0 model a second, clean attempt after a failed verification. The pass@2 gain costs nothing extra
 * for $0 models, and already-passing runs never launch a second attempt, so they do not slow down.
 *
 * - [select] picks the best attempt. Ranking order: tests passed, then compile passed, then fewest failed tests, then
 *   smallest diff, then fewest lint warnings, then lowest cost, then attempt id. The last key makes the result
 *   deterministic.
 * - [shouldLaunchSecondAttempt] returns true only when the first attempt failed verification and either the model is
 *   $0 or the remaining budget reaches [DEFAULT_MIN_BUDGET_THRESHOLD_USD] (or the explicit threshold passed in).
 *
 * Behind the `TESSERA_BEST_OF_N=on` env flag (default OFF). With the flag off, [select] returns the first candidate and
 * [shouldLaunchSecondAttempt] returns false, so behavior matches the code without the selector. The class is 100%
 * fail-open: any exception falls back to the first candidate, or to "no second attempt".
 */
object BestOfNVerificationSelector {
    const val ENV_FLAG = "TESSERA_BEST_OF_N"
    const val FLAG_ON = "on"

    /** Minimum remaining budget (USD) for a paid model to get a second attempt. Assumed value, to be tuned. */
    const val DEFAULT_MIN_BUDGET_THRESHOLD_USD = 0.10

    private val RANKING: Comparator<CandidateAttempt> =
        compareByDescending<CandidateAttempt> { it.testsPassed }
            .thenByDescending { it.compilePassed }
            .thenBy { it.failedTestCount }
            .thenBy { it.diffLinesChanged }
            .thenBy { it.lintWarnings }
            .thenBy { it.costUsd }
            .thenBy { it.attemptId }

    /** True only when `TESSERA_BEST_OF_N` is exactly `on` (case-insensitive). Default OFF. */
    fun isEnabled(env: Map<String, String> = System.getenv()): Boolean =
        try {
            env[ENV_FLAG]?.trim()?.equals(FLAG_ON, ignoreCase = true) == true
        } catch (_: Exception) {
            false
        }

    /**
     * Returns the candidates best first. Returns the input order unchanged if ranking throws. Ranking runs whether or
     * not the flag is on, so callers can inspect the order.
     */
    fun rank(candidates: List<CandidateAttempt>): List<CandidateAttempt> =
        try {
            candidates.sortedWith(RANKING)
        } catch (_: Exception) {
            candidates
        }

    /**
     * Returns the best candidate, or null when [candidates] is empty.
     *
     * With the flag off, returns the first candidate without ranking. On any exception, returns the first candidate
     * (fail-open).
     */
    fun select(
        candidates: List<CandidateAttempt>,
        env: Map<String, String> = System.getenv(),
    ): CandidateAttempt? =
        try {
            if (isEnabled(env)) candidates.sortedWith(RANKING).firstOrNull() else candidates.firstOrNull()
        } catch (_: Exception) {
            firstOrNullSafe(candidates)
        }

    /**
     * True when a second, clean attempt should run after [firstAttempt].
     *
     * - Flag off: false.
     * - [firstAttempt] passed verification: false, so passing runs stay fast.
     * - [firstAttempt] failed and is a $0 model: true, with no budget check.
     * - Otherwise: true only when [remainingBudgetUsd] is at least [minBudgetThresholdUsd].
     *
     * Any exception returns false, so the job keeps its single attempt.
     */
    fun shouldLaunchSecondAttempt(
        firstAttempt: CandidateAttempt,
        remainingBudgetUsd: Double,
        minBudgetThresholdUsd: Double = DEFAULT_MIN_BUDGET_THRESHOLD_USD,
        env: Map<String, String> = System.getenv(),
    ): Boolean =
        try {
            when {
                !isEnabled(env) -> false
                firstAttempt.passedVerification -> false
                firstAttempt.isZeroCostModel -> true
                else -> remainingBudgetUsd >= minBudgetThresholdUsd
            }
        } catch (_: Exception) {
            false
        }

    private fun firstOrNullSafe(candidates: List<CandidateAttempt>): CandidateAttempt? =
        try {
            candidates.firstOrNull()
        } catch (_: Exception) {
            null
        }
}
