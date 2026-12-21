package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WO-KVCACHE-01: pilot-v6 ran about 80% of its turns on qwen.qwen3-coder-next (Bedrock, 0% cache) because every
 * tpm_headroom or 429 on the warm Azure DeepSeek primary overflowed there. A cached primary now never overflows to an
 * uncached model; it is paced instead. Only a primary marked unavailable may fall back to an uncached model.
 */
class UncachedOverflowBlockTest {
    private var nowMs = 5_000_000L

    private val primary =
        VpsModelBinding(role = "worker", provider = "azure", model = "DeepSeek-V4.1-Flash-1017", baseUrl = "https://azure.test/openai/v1", apiKey = "k")
    private val bedrockQwen =
        VpsModelBinding(
            role = "overflow",
            provider = "aws_bedrock",
            model = "qwen.qwen3-coder-next",
            baseUrl = "https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1",
            apiKey = "k",
        )
    private val cachedFallback =
        VpsModelBinding(role = "worker", provider = "amd_tokenlab", model = "DeepSeek-V4.1-Flash", baseUrl = "https://amd.test/v1", apiKey = "k")

    private fun scheduler() = ModelRateBudgetScheduler(clockMs = { nowMs }, cacheAwarePin = { true })

    @Test
    fun warmPrimaryShortOfHeadroomIsPacedInsteadOfOverflowingToUncached() {
        val s = scheduler()
        s.recordFailure(primary.provider, primary.model, httpStatus = 429, retryAfterSec = 30)
        val sel = s.selectCandidate(primary, listOf(bedrockQwen), estimatedTokens = 18_000)
        assertEquals(primary, sel.binding)
        assertFalse(sel.routed)
        assertTrue("the caller paces the primary", s.waitMsBeforeCall(primary, 18_000) > 0L)
    }

    @Test
    fun aCachedFallbackIsStillUsed() {
        val s = scheduler()
        s.recordFailure(primary.provider, primary.model, httpStatus = 429, retryAfterSec = 30)
        val sel = s.selectCandidate(primary, listOf(bedrockQwen, cachedFallback), estimatedTokens = 18_000)
        assertEquals(cachedFallback, sel.binding)
        assertTrue(sel.routed)
    }

    @Test
    fun aModelThatKeepsReturningZeroCacheCountsAsUncached() {
        val s = scheduler()
        assertTrue(s.servesPromptCache(cachedFallback))
        s.recordCacheObservation(cachedFallback.provider, cachedFallback.model, inputTokens = 20_000, cachedTokens = 0)
        assertTrue("one cold call is normal", s.servesPromptCache(cachedFallback))
        s.recordCacheObservation(cachedFallback.provider, cachedFallback.model, inputTokens = 20_000, cachedTokens = 0)
        assertFalse(s.servesPromptCache(cachedFallback))

        s.recordFailure(primary.provider, primary.model, httpStatus = 429, retryAfterSec = 30)
        val sel = s.selectCandidate(primary, listOf(cachedFallback), estimatedTokens = 18_000)
        assertEquals(primary, sel.binding)

        // A cache hit clears the mark.
        s.recordCacheObservation(cachedFallback.provider, cachedFallback.model, inputTokens = 20_000, cachedTokens = 15_000)
        assertTrue(s.servesPromptCache(cachedFallback))
    }

    @Test
    fun smallCallsDoNotCount() {
        val s = scheduler()
        repeat(5) { s.recordCacheObservation(cachedFallback.provider, cachedFallback.model, inputTokens = 900, cachedTokens = 0) }
        assertTrue(s.servesPromptCache(cachedFallback))
    }

    @Test
    fun anUnavailablePrimaryMayStillFallBackToUncached() {
        val s = scheduler()
        s.recordModelUnavailable(primary.provider, primary.model)
        val sel = s.selectCandidate(primary, listOf(bedrockQwen), estimatedTokens = 18_000)
        assertEquals(bedrockQwen, sel.binding)
    }

    @Test
    fun anUncachedPrimaryKeepsTheOldOverflowBehaviour() {
        val s = scheduler()
        s.recordFailure(bedrockQwen.provider, bedrockQwen.model, httpStatus = 429, retryAfterSec = 30)
        val sel = s.selectCandidate(bedrockQwen, listOf(primary), estimatedTokens = 18_000)
        assertEquals(primary, sel.binding)
    }
}
