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

    @Test
    fun failoverFrom429StaysPinnedForMinTurnsAndWindowThenReturnsToPrimary() {
        val primary = binding("azure", "deepseek-v4-pro")
        val grok = binding("xai", "grok-4.6")
        scheduler.recordFailure(primary.provider, primary.model, httpStatus = 429, retryAfterSec = 5)
        scheduler.pinFailover(primary, grok)

        // Primary cooldown (5s) expired, but the 60s window still pins the role to grok.
        nowMs += 6_000L
        repeat(4) {
            val sel = scheduler.selectCandidate(primary, listOf(grok), 500)
            assertTrue(sel.routed)
            assertEquals(grok, sel.binding)
            assertEquals("sticky_failover_429", sel.reason)
            nowMs += 1_000L
        }
        assertTrue(scheduler.isPinned(primary))

        nowMs += 60_000L
        // Window over and 3 turns used: back to the primary.
        val back = scheduler.selectCandidate(primary, listOf(grok), 500)
        assertFalse(back.routed)
        assertEquals(primary, back.binding)
        assertFalse(scheduler.isPinned(primary))
    }

    @Test
    fun pinKeepsMinTurnsEvenAfterWindowExpires() {
        val primary = binding("azure", "deepseek-v4-pro")
        val grok = binding("xai", "grok-4.6")
        scheduler.pinFailover(primary, grok)
        nowMs += 120_000L
        repeat(3) { assertEquals(grok, scheduler.selectCandidate(primary, listOf(grok), 500).binding) }
        assertEquals(primary, scheduler.selectCandidate(primary, listOf(grok), 500).binding)
    }

    /**
     * Changed for B1 hysteresis: this test used to expect the pin to drop after one 429 on the target. That made the job
     * flap between primary and target on every blip. The pin now drops only after two 429s in a row.
     */
    @Test
    fun pinIsDroppedWhenFailoverTargetIsRateLimitedRepeatedly() {
        val primary = binding("azure", "deepseek-v4-pro")
        val grok = binding("xai", "grok-4.6")
        scheduler.pinFailover(primary, grok)
        scheduler.recordFailure(grok.provider, grok.model, httpStatus = 429, retryAfterSec = 30)
        scheduler.recordFailure(grok.provider, grok.model, httpStatus = 429, retryAfterSec = 30)

        val sel = scheduler.selectCandidate(primary, listOf(grok), 500)
        assertEquals(primary, sel.binding)
        assertFalse(scheduler.isPinned(primary))
    }

    @Test
    fun singleRateLimitBlipOnPinTargetKeepsThePin() {
        val primary = binding("azure", "deepseek-v4-pro")
        val grok = binding("xai", "grok-4.6")
        scheduler.pinFailover(primary, grok)
        scheduler.recordFailure(grok.provider, grok.model, httpStatus = 429, retryAfterSec = 30)

        val sel = scheduler.selectCandidate(primary, listOf(grok), 500)
        assertEquals(grok, sel.binding)
        assertEquals("sticky_failover_429", sel.reason)
        assertTrue(scheduler.isPinned(primary))
    }

    @Test
    fun modelUnavailableOnPinTargetReleasesThePinAtOnce() {
        val primary = binding("azure", "deepseek-v4-pro")
        val grok = binding("xai", "grok-4.6")
        scheduler.pinFailover(primary, grok)
        scheduler.recordModelUnavailable(grok.provider, grok.model)

        assertEquals(primary, scheduler.selectCandidate(primary, listOf(grok), 500).binding)
        assertFalse(scheduler.isPinned(primary))
    }
}
