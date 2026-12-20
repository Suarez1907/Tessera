package com.suarez.coder.vps.budget

import com.suarez.coder.vps.harness.HarnessWiring
import org.junit.Assert.assertEquals
import org.junit.Test

/** B14: the guard prices the model that will be sent, and applies the previous turn's cache-hit ratio. */
class PreCallBudgetPricingTest {
    private val wiring = HarnessWiring(envProvider = { name -> if (name == PreCallBudgetGuard.ENV_FLAG) "on" else null })

    @Test
    fun previous_turn_cache_hit_ratio_discounts_the_projected_input_cost() {
        // deepseek-chat: $0.14 input, $0.014 cached per 1M. One million input tokens, no output.
        val uncached =
            wiring.preCallBudgetDecision(
                spentUsd = 0.0,
                maxBudgetUsd = 10.0,
                model = "deepseek-chat",
                estimateInputTokens = { 1_000_000 },
                estimatedOutputTokens = 0,
                cacheHitRatio = 0.0,
            )!!
        val cached =
            wiring.preCallBudgetDecision(
                spentUsd = 0.0,
                maxBudgetUsd = 10.0,
                model = "deepseek-chat",
                estimateInputTokens = { 1_000_000 },
                estimatedOutputTokens = 0,
                cacheHitRatio = 1.0,
            )!!
        assertEquals(0.14, uncached.estimatedNextCallUsd, 1e-9)
        assertEquals(0.014, cached.estimatedNextCallUsd, 1e-9)
    }

    @Test
    fun priced_model_is_the_one_passed_in() {
        // anthropic/claude-sonnet-4.6 is $3 input per 1M. The guard must not price the call at a different model's rate.
        val decision =
            wiring.preCallBudgetDecision(
                spentUsd = 0.0,
                maxBudgetUsd = 10.0,
                model = "anthropic/claude-sonnet-4.6",
                estimateInputTokens = { 1_000_000 },
                estimatedOutputTokens = 0,
            )!!
        assertEquals(3.00, decision.estimatedNextCallUsd, 1e-9)
    }

    @Test
    fun unpriced_model_in_a_capped_chain_is_priced_at_the_highest_tier() {
        val decision =
            wiring.preCallBudgetDecision(
                spentUsd = 0.0,
                maxBudgetUsd = 10.0,
                model = "some-unlisted-model-x",
                estimateInputTokens = { 1_000_000 },
                estimatedOutputTokens = 0,
                pricedModels = listOf("some-unlisted-model-x", "anthropic/claude-sonnet-4.6"),
            )!!
        // The chain's highest input rate is claude-sonnet-4.6's $3 per 1M, not the generic fallback.
        assertEquals(3.00, decision.estimatedNextCallUsd, 1e-9)
    }
}
