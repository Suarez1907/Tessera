package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P33a: a sticky 429 pin to a target without a prompt cache (AWS Bedrock open-weight overflow) must not keep the job
 * there once the primary is available again. Reproduces gate2c (Dec 19): job-ebe1151b54c3 stayed on
 * qwen.qwen3-coder-next for 104 sticky selections with a 1.9% cache hit rate while Azure DeepSeek had about 70%.
 */
class CacheAwarePinTest {
    private var nowMs = 9_000_000L
    private var flag = true

    private val primary =
        VpsModelBinding(
            role = "worker",
            provider = "azure",
            model = "DeepSeek-V4.1-Flash-1017",
            baseUrl = "https://azure.test/openai/v1",
            apiKey = "k",
        )
    private val bedrock =
        VpsModelBinding(
            role = "overflow",
            provider = "aws_bedrock",
            model = "qwen.qwen3-coder-next",
            baseUrl = "https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1",
            apiKey = "k",
        )
    private val cachedFallback =
        VpsModelBinding(role = "worker", provider = "azure", model = "grok-4-1-fast-reasoning", baseUrl = "https://azure.test/v1", apiKey = "k")

    private fun scheduler() = ModelRateBudgetScheduler(clockMs = { nowMs }, cacheAwarePin = { flag })

    @Test
    fun pinToCachelessTargetEndsWhenPrimaryCoolsDown() {
        val s = scheduler()
        s.recordFailure(primary.provider, primary.model, httpStatus = 429, retryAfterSec = 60)
        s.pinFailover(primary, bedrock)

        val during = s.selectCandidate(primary, listOf(bedrock), estimatedTokens = 25_000)
        assertEquals(bedrock, during.binding)
        assertEquals("sticky_failover_429", during.reason)

        nowMs += 60_000L
        val after = s.selectCandidate(primary, listOf(bedrock), estimatedTokens = 25_000)
        assertEquals(primary, after.binding)
        assertFalse(after.routed)
        assertEquals("cache_aware_return", after.reason)
        assertFalse(s.isPinned(primary))
    }

    @Test
    fun turnsLeftDoNotHoldACachelessPin() {
        val s = scheduler()
        // No cooldown recorded: the primary is available, only the 3-turn minimum would keep the pin.
        s.pinFailover(primary, bedrock, minTurns = 3, minMs = 0L)
        assertEquals(primary, s.selectCandidate(primary, listOf(bedrock), 25_000).binding)
    }

    @Test
    fun pinToCachedTargetKeepsTodaysStickyBehavior() {
        val s = scheduler()
        s.pinFailover(primary, cachedFallback, minTurns = 3, minMs = 0L)
        repeat(3) {
            val r = s.selectCandidate(primary, listOf(cachedFallback), 25_000)
            assertEquals(cachedFallback, r.binding)
            assertEquals("sticky_failover_429", r.reason)
        }
        assertEquals(primary, s.selectCandidate(primary, listOf(cachedFallback), 25_000).binding)
    }

    @Test
    fun flagOffKeepsTheOldPin() {
        flag = false
        val s = scheduler()
        s.pinFailover(primary, bedrock, minTurns = 3, minMs = 0L)
        assertEquals(bedrock, s.selectCandidate(primary, listOf(bedrock), 25_000).binding)
        assertTrue(s.isPinned(primary))
    }

    @Test
    fun flagThatThrowsFallsBackToTheOldPin() {
        val s = ModelRateBudgetScheduler(clockMs = { nowMs }, cacheAwarePin = { error("env read failed") })
        s.pinFailover(primary, bedrock, minTurns = 3, minMs = 0L)
        assertEquals(bedrock, s.selectCandidate(primary, listOf(bedrock), 25_000).binding)
    }

    @Test
    fun bedrockIsCachelessAndAzureIsNot() {
        val s = scheduler()
        assertFalse(s.hasPromptCache(bedrock))
        assertFalse(s.hasPromptCache(bedrock.copy(provider = "bedrock")))
        assertTrue(s.hasPromptCache(primary))
        assertTrue(s.hasPromptCache(cachedFallback))
    }

    @Test
    fun allBedrockModelsReturnFalseForStickyPromptCache() {
        val s = scheduler()
        assertFalse(s.hasPromptCache(bedrock.copy(model = "deepseek.v3.2")))
        assertFalse(s.hasPromptCache(bedrock.copy(provider = "bedrock", model = "DEEPSEEK.V3.2")))
        assertFalse(s.hasPromptCache(bedrock.copy(model = "qwen.qwen3-coder-next")))
        assertFalse(s.hasPromptCache(bedrock.copy(model = "openai.gpt-oss-120b-1:0")))
    }

    @Test
    fun pinsAreScopedToTheJobThatCreatedThem() {
        val s = scheduler()
        s.pinFailover(primary, cachedFallback, minTurns = 3, minMs = 60_000L, scope = "job-a")

        assertTrue(s.isPinned(primary, scope = "job-a"))
        assertFalse(s.isPinned(primary, scope = "job-b"))
        // Job B is not redirected by job A's pin and keeps the primary.
        assertEquals(primary, s.selectCandidate(primary, listOf(cachedFallback), 25_000, scope = "job-b").binding)
        assertEquals(cachedFallback, s.selectCandidate(primary, listOf(cachedFallback), 25_000, scope = "job-a").binding)
    }

    @Test
    fun oneRecentPrimaryFailureDoesNotPullTheJobBackEarly() {
        val s = scheduler()
        s.recordFailure(primary.provider, primary.model, httpStatus = 429, retryAfterSec = 5)
        s.pinFailover(primary, bedrock, minTurns = 0, minMs = 120_000L)

        // Primary cooldown (5 s) is over, but the primary failed only 10 s ago.
        nowMs += 10_000L
        val stillPinned = s.selectCandidate(primary, listOf(bedrock), 25_000)
        assertEquals(bedrock, stillPinned.binding)
        assertEquals("sticky_failover_429", stillPinned.reason)

        // Quiet for the full recovery window: the job goes back to the warm primary.
        nowMs += 50_000L
        val back = s.selectCandidate(primary, listOf(bedrock), 25_000)
        assertEquals(primary, back.binding)
        assertEquals("cache_aware_return", back.reason)
    }

    @Test
    fun pinToBedrockDeepseekReturnsToWarmPrimaryAfterCooldown() {
        val deepseek = bedrock.copy(model = "deepseek.v3.2")
        val s = scheduler()
        s.recordFailure(primary.provider, primary.model, httpStatus = 429, retryAfterSec = 60)
        s.pinFailover(primary, deepseek)

        nowMs += 60_000L
        // Bedrock serverless has replica-lottery cache, so once primary cooldown expires we return to warm primary.
        val after = s.selectCandidate(primary, listOf(deepseek), estimatedTokens = 25_000)
        assertEquals(primary, after.binding)
        assertEquals("cache_aware_return", after.reason)
        assertFalse(s.isPinned(primary))
    }
}
