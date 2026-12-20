package com.suarez.coder.vps.budget

import java.util.Locale

/**
 * P29f: checks the job budget before an LLM call is sent, not after it returns.
 *
 * In `speed-v4a`, jobs with a $0.50 cap spent $0.52 to $0.67 because the budget was checked only after each call had
 * finished. This guard estimates the cost of the next call from its token counts and blocks the call when the
 * projected total would pass the cap, with a safety margin kept below the cap.
 *
 * Rules:
 * - A cap that is not a finite number above zero means the job is uncapped. [checkBeforeCall] allows the call.
 * - Blocks when `spentUsd >= maxBudgetUsd`.
 * - Blocks when `projectedTotalUsd > maxBudgetUsd * (1.0 - safetyMarginPct)`. A projection equal to the limit passes.
 * - Other inputs are sanitized rather than rejected: a non-finite or negative spend counts as `0.0`, a negative token
 *   count counts as `0`, a non-finite or negative price counts as `0.0`, and a non-finite safety margin falls back to
 *   [DEFAULT_SAFETY_MARGIN_PCT]. The margin is clamped to `0.0..1.0`.
 *
 * Stateless and deterministic. It has no I/O and never throws.
 */
object PreCallBudgetGuard {
    /** Safety margin used when the caller passes a non-finite value. */
    const val DEFAULT_SAFETY_MARGIN_PCT: Double = 0.05

    /** Feature flag for the runner's pre-call check (P30a). Default OFF. */
    const val ENV_FLAG: String = "TESSERA_PRE_CALL_BUDGET_GUARD"

    /**
     * Output-token estimate for a call whose output size is unknown. Matches the `maxOutputTokens` default of
     * `ModelRateBudgetScheduler.estimateTokens`.
     */
    const val DEFAULT_OUTPUT_TOKEN_ESTIMATE: Int = 2048

    /** True only when the flag value is exactly `on` (case-insensitive, surrounding whitespace ignored). */
    fun isEnabled(flagValue: String?): Boolean = flagValue?.trim()?.equals("on", ignoreCase = true) == true

    private const val TOKENS_PER_MILLION: Double = 1_000_000.0

    /**
     * Result of one pre-call check.
     *
     * @property allow true when the next call may be sent.
     * @property estimatedNextCallUsd estimated cost of the next call, from its input and output token estimates.
     * @property projectedTotalUsd `spentUsd` plus [estimatedNextCallUsd].
     * @property remainingUsd cap minus `spentUsd`, floored at `0.0`. [Double.POSITIVE_INFINITY] when uncapped.
     * @property reason short explanation for logs and telemetry.
     */
    data class Decision(
        val allow: Boolean,
        val estimatedNextCallUsd: Double,
        val projectedTotalUsd: Double,
        val remainingUsd: Double,
        val reason: String,
    )

    /**
     * Decides whether the next LLM call fits the job budget.
     *
     * @param spentUsd cost already spent by the job.
     * @param maxBudgetUsd job cap in USD. A value that is not finite or is not above zero means uncapped.
     * @param estimatedInputTokens estimated prompt tokens for the next call.
     * @param estimatedOutputTokens estimated completion tokens for the next call.
     * @param inputUsdPer1M price per one million input tokens, in USD.
     * @param outputUsdPer1M price per one million output tokens, in USD.
     * @param safetyMarginPct fraction of the cap kept free. Clamped to `0.0..1.0`.
     */
    fun checkBeforeCall(
        spentUsd: Double,
        maxBudgetUsd: Double,
        estimatedInputTokens: Int,
        estimatedOutputTokens: Int,
        inputUsdPer1M: Double,
        outputUsdPer1M: Double,
        safetyMarginPct: Double = DEFAULT_SAFETY_MARGIN_PCT,
    ): Decision {
        val spent = nonNegativeFinite(spentUsd)
        val nextCall = estimateCallUsd(
            inputTokens = estimatedInputTokens,
            outputTokens = estimatedOutputTokens,
            inputUsdPer1M = inputUsdPer1M,
            outputUsdPer1M = outputUsdPer1M,
        )
        val projected = spent + nextCall

        if (!maxBudgetUsd.isFinite() || maxBudgetUsd <= 0.0) {
            return Decision(
                allow = true,
                estimatedNextCallUsd = nextCall,
                projectedTotalUsd = projected,
                remainingUsd = Double.POSITIVE_INFINITY,
                reason = "uncapped: maxBudgetUsd is not a finite value above zero",
            )
        }

        val remaining = (maxBudgetUsd - spent).coerceAtLeast(0.0)
        val margin = sanitizeMargin(safetyMarginPct)
        val limit = maxBudgetUsd * (1.0 - margin)

        return when {
            spent >= maxBudgetUsd -> Decision(
                allow = false,
                estimatedNextCallUsd = nextCall,
                projectedTotalUsd = projected,
                remainingUsd = remaining,
                reason = "blocked: spent ${usd(spent)} USD is at or above the ${usd(maxBudgetUsd)} USD cap",
            )
            projected > limit -> Decision(
                allow = false,
                estimatedNextCallUsd = nextCall,
                projectedTotalUsd = projected,
                remainingUsd = remaining,
                reason = "blocked: projected ${usd(projected)} USD exceeds ${usd(limit)} USD " +
                    "(cap ${usd(maxBudgetUsd)} USD minus ${String.format(Locale.ROOT, "%.0f", margin * 100.0)}% margin)",
            )
            else -> Decision(
                allow = true,
                estimatedNextCallUsd = nextCall,
                projectedTotalUsd = projected,
                remainingUsd = remaining,
                reason = "allowed: projected ${usd(projected)} USD is within the ${usd(maxBudgetUsd)} USD cap",
            )
        }
    }

    /**
     * Estimates the input tokens of one call from its message characters plus its serialized tool schema characters.
     * Tool definitions are sent on every call, so leaving them out understates the cost.
     */
    fun estimateInputTokens(messageChars: Long, toolSchemaChars: Long): Int {
        val messages = messageChars.coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong())
        val tools = toolSchemaChars.coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong())
        // Each part is clamped first, so the sum cannot overflow Long.
        return estimateTokensFromChars((messages + tools).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    /**
     * Estimates the token count of text from its character count, as `ceil(charCount / 3.5)`.
     *
     * Uses integer arithmetic (`ceil(2 * chars / 7)`), so the result is the same on every platform. Negative counts
     * return `0`. Counts that would exceed [Int.MAX_VALUE] are capped at [Int.MAX_VALUE].
     */
    fun estimateTokensFromChars(charCount: Int): Int {
        if (charCount <= 0) return 0
        val numerator = charCount.toLong() * 2L
        val tokens = (numerator + 6L) / 7L
        return tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun estimateCallUsd(
        inputTokens: Int,
        outputTokens: Int,
        inputUsdPer1M: Double,
        outputUsdPer1M: Double,
    ): Double {
        val inTokens = inputTokens.coerceAtLeast(0).toDouble()
        val outTokens = outputTokens.coerceAtLeast(0).toDouble()
        val inPrice = nonNegativeFinite(inputUsdPer1M)
        val outPrice = nonNegativeFinite(outputUsdPer1M)
        return (inTokens * inPrice + outTokens * outPrice) / TOKENS_PER_MILLION
    }

    private fun nonNegativeFinite(value: Double): Double =
        if (value.isFinite() && value > 0.0) value else 0.0

    private fun sanitizeMargin(value: Double): Double =
        if (value.isFinite()) value.coerceIn(0.0, 1.0) else DEFAULT_SAFETY_MARGIN_PCT

    private fun usd(value: Double): String = String.format(Locale.ROOT, "%.4f", value)
}
