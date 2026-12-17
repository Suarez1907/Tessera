package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRateBudgetSchedulerTest {
    private var nowMs = 1_000_000L
    private val scheduler = ModelRateBudgetScheduler(clockMs = { nowMs })

    private fun binding(
        model: String,
        provider: String = "test-provider",
    ): VpsModelBinding = VpsModelBinding(role = "worker", provider = provider, model = model, baseUrl = "https://example.test/v1")

    @Test
    fun normalSelectionReturnsPrimaryWithinLimits() {
        val primary = binding("Kimi-K2.7-Code")
        val fallback = binding("Kimi-K3.1-Pro")
        scheduler.recordUsage(primary.provider, primary.model, inputTokens = 1_000, outputTokens = 500)

        val result = scheduler.selectCandidate(primary, listOf(fallback), estimatedTokens = 2_000)

        assertFalse(result.routed)
        assertEquals(primary, result.binding)
        assertNull(result.reason)
    }

    @Test
    fun estimateTokensUsesCharacterHeuristicAndOutputReserve() {
        assertEquals(2_058, scheduler.estimateTokens("a".repeat(20), "b".repeat(15)))
        assertEquals(2_048, scheduler.estimateTokens("", ""))
    }

    @Test
    fun largeContextRoutesFromLowTpmToHigherTpmCandidate() {
        val primary = binding("Kimi-K2.7-Code")
        val fallback = binding("Kimi-K3.1-Pro")
        val estimated = scheduler.estimateTokens(systemPrompt = "s".repeat(60_000), userPrompt = "u".repeat(5_000))

        val result = scheduler.selectCandidate(primary, listOf(fallback), estimated)

        assertTrue(result.routed)
        assertEquals(fallback, result.binding)
        assertEquals("tpm_headroom", result.reason)
        assertTrue(result.message.isNotBlank())
    }

    @Test
    fun largeContextCanRouteToFiveHundredKTokenCandidate() {
        val primary = binding("grok-4.6")
        val fallback = binding("MAI-Thinking-1")

        val result = scheduler.selectCandidate(primary, listOf(fallback), estimatedTokens = 50_000)

        assertTrue(result.routed)
        assertEquals(fallback, result.binding)
        assertEquals("tpm_headroom", result.reason)
    }

    @Test
    fun http429WithoutRetryAfterFailsOverAndPrimaryRecoversAfter45Seconds() {
        val primary = binding("Kimi-K2.7-Code")
        val fallback = binding("Kimi-K3.1-Pro")
        scheduler.recordFailure(primary.provider, primary.model, httpStatus = 429)

        val routed = scheduler.selectCandidate(primary, listOf(fallback), estimatedTokens = 100)
        assertTrue(routed.routed)
        assertEquals(fallback, routed.binding)
        assertEquals("cooldown", routed.reason)

        nowMs += 44_999L
        assertEquals("cooldown", scheduler.selectCandidate(primary, listOf(fallback), 100).reason)
        nowMs += 1L
        val recovered = scheduler.selectCandidate(primary, listOf(fallback), estimatedTokens = 100)
        assertFalse(recovered.routed)
        assertEquals(primary, recovered.binding)
    }

    @Test
    fun http429HonorsBoundedRetryAfter() {
        val primary = binding("Kimi-K2.7-Code")
        val fallback = binding("Kimi-K3.1-Pro")
        scheduler.recordFailure(primary.provider, primary.model, httpStatus = 429, retryAfterSec = 7)

        assertEquals(fallback, scheduler.selectCandidate(primary, listOf(fallback), 100).binding)
        nowMs += 7_000L
        assertEquals(primary, scheduler.selectCandidate(primary, listOf(fallback), 100).binding)

        scheduler.recordFailure(primary.provider, primary.model, httpStatus = 429, retryAfterSec = 1)
        nowMs += 4_999L
        assertTrue(scheduler.selectCandidate(primary, listOf(fallback), 100).routed)
        nowMs += 1L
        assertFalse(scheduler.selectCandidate(primary, listOf(fallback), 100).routed)
    }

    @Test
    fun http500And503UseTwentySecondCooldownAndFailOverImmediately() {
        for (status in listOf(500, 503)) {
            val primary = binding("Kimi-K2.7-Code", provider = "provider-$status")
            val fallback = binding("Kimi-K3.1-Pro", provider = "provider-$status")
            scheduler.recordFailure(primary.provider, primary.model, httpStatus = status)

            val routed = scheduler.selectCandidate(primary, listOf(fallback), estimatedTokens = 100)
            assertTrue(routed.routed)
            assertEquals(fallback, routed.binding)
            assertEquals("cooldown", routed.reason)

            nowMs += 19_999L
            assertTrue(scheduler.selectCandidate(primary, listOf(fallback), 100).routed)
            nowMs += 1L
            assertFalse(scheduler.selectCandidate(primary, listOf(fallback), 100).routed)
        }
    }

    @Test
    fun rollingWindowEvictionRestoresTpmHeadroom() {
        val primary = binding("Kimi-K2.7-Code")
        val fallback = binding("Kimi-K3.1-Pro")
        scheduler.recordUsage(primary.provider, primary.model, inputTokens = 17_500, outputTokens = 0)

        assertEquals("tpm_headroom", scheduler.selectCandidate(primary, listOf(fallback), 1_000).reason)
        nowMs += 60_000L

        val restored = scheduler.selectCandidate(primary, listOf(fallback), estimatedTokens = 1_000)
        assertFalse(restored.routed)
        assertEquals(primary, restored.binding)
    }

    @Test
    fun rollingWindowEvictionRestoresRpmHeadroom() {
        val primary = binding("DeepSeek-V4-Pro")
        val fallback = binding("Kimi-K3.1-Pro")
        repeat(20) {
            scheduler.recordUsage(primary.provider, primary.model, inputTokens = 1, outputTokens = 1)
        }

        val limited = scheduler.selectCandidate(primary, listOf(fallback), estimatedTokens = 10)
        assertTrue(limited.routed)
        assertEquals("rpm_headroom", limited.reason)

        nowMs += 60_000L
        assertFalse(scheduler.selectCandidate(primary, listOf(fallback), 10).routed)
    }

    @Test
    fun saturatedPoolFallsBackToPrimaryWithoutThrowing() {
        val primary = binding("Kimi-K2.7-Code")
        val fallback = binding("grok-4.6")
        scheduler.recordFailure(primary.provider, primary.model, 429)
        scheduler.recordFailure(fallback.provider, fallback.model, 503)

        val result = scheduler.selectCandidate(primary, listOf(primary, fallback), estimatedTokens = 100)

        assertFalse(result.routed)
        assertEquals(primary, result.binding)
    }
}
