package com.suarez.coder.vps.harness

/**
 * Cheap-tier gate for the P23 helpers ([AtomicMicroPlanBuilder], [BestOfNVerificationSelector]).
 *
 * A worker passes only when its model name contains a cheap, small, or free marker (`amd-`, `qwen`, `gemma`,
 * `deepseek`, `haiku`, `mini`, `flash`, `ergo`, `nova`), or when its endpoint has zero marginal cost. Frontier names are refused
 * first, so a Frontier model never runs these helpers even when the env flag is on. Unknown names are refused.
 *
 * The gate reads only the model name and the zero-cost flag. The runner's model binding has no per-token price, so the
 * `costPerMillionInputUsd <= 1.0` rule cannot be applied here.
 */
object CheapTierGate {
    /** Substring markers. `mini`, `ergo` and `nova` are matched as whole words, because `mini` is a substring of `gemini`. */
    private val CHEAP_MARKERS = listOf("amd-", "qwen", "gemma", "deepseek", "haiku", "flash")
    private val CHEAP_WORD = Regex("""(?<![a-z])(?:mini|ergo|nova)(?![a-z])""")

    /** Claude Opus and Sonnet, GPT-5 other than mini or nano, and Gemini Pro. */
    private val FRONTIER_PATTERNS =
        listOf(
            Regex("""opus|sonnet"""),
            Regex("""gpt-5(?!.*(?:mini|nano))"""),
            Regex("""gemini.*pro"""),
        )

    /** True for Frontier model names. */
    fun isFrontier(model: String): Boolean {
        val m = model.trim().lowercase()
        return FRONTIER_PATTERNS.any { it.containsMatchIn(m) }
    }

    /** True only for cheap, small, free, or zero-marginal-cost workers that are not Frontier. */
    fun isCheapTier(model: String, zeroMarginalCost: Boolean): Boolean {
        if (isFrontier(model)) return false
        if (zeroMarginalCost) return true
        val m = model.trim().lowercase()
        return CHEAP_MARKERS.any { m.contains(it) } || CHEAP_WORD.containsMatchIn(m)
    }
}
