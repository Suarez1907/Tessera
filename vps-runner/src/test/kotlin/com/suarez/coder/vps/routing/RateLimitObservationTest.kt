package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RateLimitObservationTest {
    private var nowMs = 5_000_000L
    private val scheduler = ModelRateBudgetScheduler(clockMs = { nowMs })

    private fun binding(
        provider: String,
        model: String,
    ): VpsModelBinding =
        VpsModelBinding(role = "worker", provider = provider, model = model, baseUrl = "https://$provider.test/v1", apiKey = "k")

    @Test
    fun fromHeadersReadsLimitsRemainingAndTheLongerResetCaseInsensitively() {
        val obs =
            RateLimitObservation.fromHeaders(
                mapOf(
                    "X-RateLimit-Limit-Tokens" to "100000",
                    "x-ratelimit-remaining-tokens" to "4200",
                    "x-ratelimit-limit-requests" to "300",
                    "x-ratelimit-remaining-requests" to "12",
                    "x-ratelimit-reset-tokens" to "6s",
                    "x-ratelimit-reset-requests" to "1m30s",
                ),
            )
        assertEquals(100_000L, obs.limitTokens)
        assertEquals(4_200L, obs.remainingTokens)
        assertEquals(300L, obs.limitRequests)
        assertEquals(12L, obs.remainingRequests)
        assertEquals(90_000L, obs.resetMs)
        assertFalse(obs.isEmpty)
    }

    @Test
    fun fromHeadersWithoutRateLimitHeadersIsEmptyAndIgnoredByTheScheduler() {
        assertTrue(RateLimitObservation.fromHeaders(mapOf("Retry-After" to "3")).isEmpty)
        val worker = binding("azure", "worker-model")
        scheduler.recordRateLimitHeaders(worker.provider, worker.model, RateLimitObservation.fromHeaders(emptyMap()))
        assertEquals(worker, scheduler.selectCandidate(worker, listOf(binding("deepseek", "backup")), 500_000).binding)
    }

    @Test
    fun parseResetMsReadsGoStyleDurationsAndBareSeconds() {
        assertEquals(20L, RateLimitObservation.parseResetMs("20ms"))
        assertEquals(1_000L, RateLimitObservation.parseResetMs("1s"))
        assertEquals(360_000L, RateLimitObservation.parseResetMs("6m0s"))
        assertEquals(90_500L, RateLimitObservation.parseResetMs("1m30.5s"))
        assertEquals(3_600_000L, RateLimitObservation.parseResetMs("1h"))
        assertEquals(2_000L, RateLimitObservation.parseResetMs("2"))
        assertEquals(1_500L, RateLimitObservation.parseResetMs("1.5"))
    }

    @Test
    fun parseResetMsRejectsUnreadableValues() {
        assertNull(RateLimitObservation.parseResetMs(""))
        assertNull(RateLimitObservation.parseResetMs("soon"))
        assertNull(RateLimitObservation.parseResetMs("1h2x"))
        assertNull(RateLimitObservation.parseResetMs("-1s"))
        assertNull(RateLimitObservation.parseResetMs("NaN"))
    }

    @Test
    fun reportedTokenHeadroomBelowTheEstimateRoutesBeforeTheCall() {
        val worker = binding("azure", "worker-model")
        val backup = binding("deepseek", "backup")
        scheduler.recordRateLimitHeaders(
            worker.provider,
            worker.model,
            RateLimitObservation(remainingTokens = 1_000L, resetMs = 60_000L),
        )

        val sel = scheduler.selectCandidate(worker, listOf(backup), estimatedTokens = 5_000)
        assertTrue(sel.routed)
        assertEquals(backup, sel.binding)
        assertEquals("tpm_headroom", sel.reason)
    }

    @Test
    fun usageRecordedAfterTheReportCountsAgainstTheRemainingTokens() {
        val worker = binding("azure", "worker-model")
        val backup = binding("deepseek", "backup")
        scheduler.recordRateLimitHeaders(worker.provider, worker.model, RateLimitObservation(remainingTokens = 1_000L, resetMs = 60_000L))

        nowMs += 1_000L
        scheduler.recordUsage(worker.provider, worker.model, inputTokens = 600L, outputTokens = 100L)

        // 1000 remaining - 700 used since the report leaves 300.
        assertEquals(worker, scheduler.selectCandidate(worker, listOf(backup), estimatedTokens = 250).binding)
        assertEquals("tpm_headroom", scheduler.selectCandidate(worker, listOf(backup), estimatedTokens = 350).reason)
    }

    @Test
    fun reportedRequestExhaustionRoutesUntilTheReportExpires() {
        val worker = binding("azure", "worker-model")
        val backup = binding("deepseek", "backup")
        scheduler.recordRateLimitHeaders(worker.provider, worker.model, RateLimitObservation(remainingRequests = 0L, resetMs = 20_000L))

        assertEquals("rpm_headroom", scheduler.selectCandidate(worker, listOf(backup), 100).reason)

        nowMs += 61_000L
        assertEquals(worker, scheduler.selectCandidate(worker, listOf(backup), 100).binding)
    }

    @Test
    fun reportedCeilingReplacesTheStaticLimitForThatModel() {
        val worker = binding("acme", "unlisted-model")
        val backup = binding("deepseek", "backup")
        // Unknown models get a huge static ceiling. The provider says this key only gets 2000 tokens per minute.
        scheduler.recordRateLimitHeaders(worker.provider, worker.model, RateLimitObservation(limitTokens = 2_000L))

        // 90% of 2000 is 1800, so 1900 no longer fits.
        assertEquals("tpm_headroom", scheduler.selectCandidate(worker, listOf(backup), estimatedTokens = 1_900).reason)
        assertEquals(worker, scheduler.selectCandidate(worker, listOf(backup), estimatedTokens = 1_000).binding)
    }
}
