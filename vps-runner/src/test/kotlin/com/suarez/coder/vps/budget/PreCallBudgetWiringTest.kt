package com.suarez.coder.vps.budget

import com.suarez.coder.vps.harness.HarnessWiring
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P30a: the runner's pre-call check through [HarnessWiring.preCallBudgetDecision], behind TESSERA_PRE_CALL_BUDGET_GUARD. */
class PreCallBudgetWiringTest {
    // deepseek-chat is priced in Pricing's table: $0.14 per 1M input tokens, $0.28 per 1M output tokens.
    private val model = "deepseek-chat"

    private fun wiring(flag: String?): HarnessWiring {
        val env: (String) -> String? = { name -> if (name == PreCallBudgetGuard.ENV_FLAG) flag else null }
        return HarnessWiring(envProvider = env)
    }

    @Test
    fun flag_name_is_the_documented_environment_variable() {
        assertEquals("TESSERA_PRE_CALL_BUDGET_GUARD", PreCallBudgetGuard.ENV_FLAG)
    }

    @Test
    fun flag_is_on_only_for_on_ignoring_case_and_whitespace() {
        assertTrue(PreCallBudgetGuard.isEnabled("on"))
        assertTrue(PreCallBudgetGuard.isEnabled(" ON "))
        assertFalse(PreCallBudgetGuard.isEnabled(null))
        assertFalse(PreCallBudgetGuard.isEnabled(""))
        assertFalse(PreCallBudgetGuard.isEnabled("off"))
        assertFalse(PreCallBudgetGuard.isEnabled("true"))
        assertFalse(PreCallBudgetGuard.isEnabled("1"))
        assertFalse(PreCallBudgetGuard.isEnabled("onn"))
    }

    // ---- flag OFF: no-op ---------------------------------------------------------------------------------

    @Test
    fun flag_unset_returns_null_and_never_estimates_even_when_the_cap_is_spent() {
        var estimateCalls = 0
        val decision =
            wiring(flag = null).preCallBudgetDecision(
                spentUsd = 5.0,
                maxBudgetUsd = 0.50,
                model = model,
                estimateInputTokens = {
                    estimateCalls++
                    1_000_000
                },
            )
        assertNull(decision)
        assertEquals(0, estimateCalls)
    }

    @Test
    fun flag_set_to_anything_but_on_is_a_noop() {
        for (value in listOf("off", "false", "0", "", "yes")) {
            var estimateCalls = 0
            val decision =
                wiring(flag = value).preCallBudgetDecision(
                    spentUsd = 5.0,
                    maxBudgetUsd = 0.50,
                    model = model,
                    estimateInputTokens = {
                        estimateCalls++
                        1_000_000
                    },
                )
            assertNull("flag=$value must be a no-op", decision)
            assertEquals(0, estimateCalls)
        }
    }

    // ---- flag ON: pre-call stop ----------------------------------------------------------------------------

    @Test
    fun flag_on_blocks_the_call_when_spend_already_reached_the_cap() {
        val decision =
            wiring(flag = "on").preCallBudgetDecision(
                spentUsd = 0.50,
                maxBudgetUsd = 0.50,
                model = model,
                estimateInputTokens = { 100 },
            )
        assertNotNull(decision)
        assertFalse(decision!!.allow)
        assertTrue(decision.reason, decision.reason.contains("at or above"))
    }

    @Test
    fun flag_on_blocks_the_call_when_the_projected_total_passes_the_cap_minus_margin() {
        // 1M input tokens at $0.14 per 1M is $0.14, which passes the $0.095 limit (cap $0.10 less the 5% margin).
        val decision =
            wiring(flag = "on").preCallBudgetDecision(
                spentUsd = 0.0,
                maxBudgetUsd = 0.10,
                model = model,
                estimateInputTokens = { 1_000_000 },
            )
        assertNotNull(decision)
        assertFalse(decision!!.allow)
        assertTrue(decision.projectedTotalUsd > 0.10)
    }

    @Test
    fun flag_on_allows_the_call_when_it_fits_under_the_cap() {
        val decision =
            wiring(flag = "on").preCallBudgetDecision(
                spentUsd = 0.10,
                maxBudgetUsd = 0.50,
                model = model,
                estimateInputTokens = { 10_000 },
            )
        assertNotNull(decision)
        assertTrue(decision!!.allow)
    }

    @Test
    fun flag_on_allows_uncapped_jobs_and_does_not_block_them() {
        val decision =
            wiring(flag = "on").preCallBudgetDecision(
                spentUsd = 999.0,
                maxBudgetUsd = 0.0,
                model = model,
                estimateInputTokens = { 1_000_000_000 },
            )
        assertNotNull(decision)
        assertTrue(decision!!.allow)
    }

    @Test
    fun flag_on_estimates_only_once_per_check() {
        var estimateCalls = 0
        wiring(flag = "on").preCallBudgetDecision(
            spentUsd = 0.0,
            maxBudgetUsd = 0.50,
            model = model,
            estimateInputTokens = {
                estimateCalls++
                10
            },
        )
        assertEquals(1, estimateCalls)
    }

    // ---- fail open -----------------------------------------------------------------------------------------

    @Test
    fun flag_on_returns_null_when_the_token_estimate_throws() {
        val decision =
            wiring(flag = "on").preCallBudgetDecision(
                spentUsd = 0.0,
                maxBudgetUsd = 0.50,
                model = model,
                estimateInputTokens = { throw IllegalStateException("estimate failed") },
            )
        assertNull(decision)
    }

    @Test
    fun env_provider_that_throws_returns_null_without_blocking_the_call() {
        val broken = HarnessWiring(envProvider = { throw IllegalStateException("env unavailable") })
        val decision =
            broken.preCallBudgetDecision(
                spentUsd = 5.0,
                maxBudgetUsd = 0.50,
                model = model,
                estimateInputTokens = { 1_000_000 },
            )
        assertNull(decision)
    }
}
