package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRateBudgetSchedulerCooldownTest {
    private var nowMs = 5_000_000L
    private val scheduler = ModelRateBudgetScheduler(clockMs = { nowMs })

    private fun binding(
        provider: String,
        model: String,
    ): VpsModelBinding =
        VpsModelBinding(role = "planner", provider = provider, model = model, baseUrl = "https://$provider.test/v1", apiKey = "k")

    @Test
    fun rateLimitedPlannerRoutesToFallbackThenReturnsWhenCooldownExpires() {
        val planner = binding("azure", "planner-limited")
        val fallback = binding("deepseek", "deepseek-v4.1-flash")
        scheduler.recordFailure(planner.provider, planner.model, httpStatus = 429, retryAfterSec = 10)

        val routed = scheduler.selectCandidate(planner, listOf(fallback), estimatedTokens = 500)
        assertTrue(routed.routed)
        assertEquals(fallback, routed.binding)
        assertEquals("cooldown", routed.reason)
        assertEquals(10_000L, scheduler.cooldownRemainingMs(planner.provider, planner.model))

        nowMs += 9_999L
        assertEquals(1L, scheduler.cooldownRemainingMs(planner.provider, planner.model))
        assertEquals(fallback, scheduler.selectCandidate(planner, listOf(fallback), 500).binding)

        nowMs += 1L
        assertEquals(0L, scheduler.cooldownRemainingMs(planner.provider, planner.model))
        val recovered = scheduler.selectCandidate(planner, listOf(fallback), estimatedTokens = 500)
        assertFalse(recovered.routed)
        assertEquals(planner, recovered.binding)
    }

    @Test
    fun laterRateLimitDoesNotShortenAnActiveCooldown() {
        val planner = binding("azure", "planner-limited")
        scheduler.recordFailure(planner.provider, planner.model, httpStatus = 429, retryAfterSec = 60)
        nowMs += 1_000L
        scheduler.recordFailure(planner.provider, planner.model, httpStatus = 429, retryAfterSec = 5)

        assertEquals(59_000L, scheduler.cooldownRemainingMs(planner.provider, planner.model))
    }

    @Test
    fun serverOverloadUsesShortTwentySecondCooldownForCriticCandidates() {
        val critic = binding("openai", "critic-overloaded")
        scheduler.recordFailure(critic.provider, critic.model, httpStatus = 503)

        assertEquals(20_000L, scheduler.cooldownRemainingMs(critic.provider, critic.model))
        nowMs += 20_000L
        assertEquals(0L, scheduler.cooldownRemainingMs(critic.provider, critic.model))
    }

    @Test
    fun http404ModelUnavailableCoolsDownForFifteenMinutes() {
        val missing = binding("azure", "planner-missing")
        val fallback = binding("deepseek", "deepseek-v4.1-flash")
        scheduler.recordFailure(missing.provider, missing.model, httpStatus = 404)

        assertEquals(900_000L, scheduler.cooldownRemainingMs(missing.provider, missing.model))
        assertEquals(fallback, scheduler.selectCandidate(missing, listOf(fallback), 500).binding)

        nowMs += 900_000L
        assertEquals(0L, scheduler.cooldownRemainingMs(missing.provider, missing.model))
    }

    @Test
    fun recordModelUnavailableUsesFifteenMinutesByDefault() {
        val missing = binding("azure", "planner-missing")
        scheduler.recordModelUnavailable(missing.provider, missing.model)

        assertEquals(900_000L, scheduler.cooldownRemainingMs(missing.provider, missing.model))
        nowMs += 899_999L
        assertTrue(scheduler.cooldownRemainingMs(missing.provider, missing.model) > 0L)
    }

    @Test
    fun unknownModelHasNoCooldown() {
        assertEquals(0L, scheduler.cooldownRemainingMs("nobody", "nothing"))
    }
}
