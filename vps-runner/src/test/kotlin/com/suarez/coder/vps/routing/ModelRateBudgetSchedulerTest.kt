package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import com.suarez.coder.vps.budget.TokenEstimator
import org.json.JSONObject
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
        val messages = listOf(
            JSONObject().put("role", "system").put("content", "a".repeat(20)),
            JSONObject().put("role", "user").put("content", "b".repeat(15)),
        )
        // Role strings are message text too: 20 + 15 + "system"(6) + "user"(4) = 45 chars, ceil(45 / 3.5) = 13, plus the 2048 reserve.
        assertEquals(2_061, scheduler.estimateTokens(messages))
        assertEquals(2_048, scheduler.estimateTokens(emptyList()))
    }

    @Test
    fun b13_estimateCountsToolSchemaAndToolCallArgumentsLikeTheGuard() {
        // A tool_calls turn: its arguments are a JSON string that the old estimator never counted.
        val toolCall = JSONObject()
            .put("role", "assistant")
            .put(
                "tool_calls",
                org.json.JSONArray().put(
                    JSONObject().put("id", "c1").put("type", "function").put(
                        "function",
                        JSONObject().put("name", "read_file").put("arguments", "x".repeat(700)),
                    ),
                ),
            )
        val schemaChars = 350L
        val withTools = scheduler.estimateTokens(listOf(toolCall), toolSchemaChars = schemaChars, maxOutputTokens = 0)
        val withoutTools = scheduler.estimateTokens(listOf(toolCall), maxOutputTokens = 0)
        // Message text (role, id, type, name, 700 argument chars) plus the 350 tool-schema chars, divided by 3.5, rounded up.
        val messageText = TokenEstimator.messagesChars(listOf(toolCall))
        assertTrue(messageText >= 700L + "read_file".length)
        assertEquals(TokenEstimator.tokensFromChars(messageText + schemaChars).toInt(), withTools)
        assertTrue(withTools > withoutTools)
        assertTrue(withoutTools >= TokenEstimator.tokensFromChars(700L).toInt())
    }

    @Test
    fun b14_previewCandidateMatchesSelectionWithoutMutatingPins() {
        val primary = binding("Kimi-K2.7-Code")
        val fallback = binding("Kimi-K3.1-Pro")
        val estimated = scheduler.estimateTokens(listOf(JSONObject().put("role", "user").put("content", "u".repeat(60_000))))
        val preview = scheduler.previewCandidate(primary, listOf(fallback), estimated)
        val selected = scheduler.selectCandidate(primary, listOf(fallback), estimated)
        assertEquals(selected.binding, preview)
    }

    @Test
    fun largeContextRoutesFromLowTpmToHigherTpmCandidate() {
        val primary = binding("Kimi-K2.7-Code")
        val fallback = binding("Kimi-K3.1-Pro")
        val estimated = scheduler.estimateTokens(
            listOf(
                JSONObject().put("role", "system").put("content", "s".repeat(60_000)),
                JSONObject().put("role", "user").put("content", "u".repeat(5_000)),
            ),
        )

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
    @Test
    fun pacingWaitIsZeroWhenCallFitsOrModelIsUnknown() {
        val kimi = binding("Kimi-K3.1-Pro")
        assertEquals(0L, scheduler.waitMsBeforeCall(kimi, estimatedTokens = 50_000))
        scheduler.recordUsage(kimi.provider, kimi.model, inputTokens = 30_000, outputTokens = 0)
        assertEquals(0L, scheduler.waitMsBeforeCall(kimi, estimatedTokens = 50_000))

        val unknown = binding("gpt-5.4")
        // B2: the unknown default is 2M TPM (90% ceiling 1.8M), so 1M used + 500K estimate still fits.
        scheduler.recordUsage(unknown.provider, unknown.model, inputTokens = 1_000_000, outputTokens = 0)
        assertEquals(0L, scheduler.waitMsBeforeCall(unknown, estimatedTokens = 500_000))
    }

    @Test
    fun pacingWaitsUntilEnoughTokensAgeOutOfTheMinuteWindow() {
        val kimi = binding("Kimi-K3.1-Pro") // 100K TPM -> 90K ceiling
        scheduler.recordUsage(kimi.provider, kimi.model, inputTokens = 40_000, outputTokens = 0) // t=0
        nowMs += 20_000
        scheduler.recordUsage(kimi.provider, kimi.model, inputTokens = 40_000, outputTokens = 0) // t=20s
        nowMs += 10_000 // t=30s, 80K used in window

        // 30K more does not fit; the first call (40K) leaves the window at t=60s.
        assertEquals(30_000L, scheduler.waitMsBeforeCall(kimi, estimatedTokens = 30_000))
        // 60K needs both earlier calls gone: second leaves at t=80s.
        assertEquals(50_000L, scheduler.waitMsBeforeCall(kimi, estimatedTokens = 60_000))
        // A call bigger than the whole ceiling can never fit; do not wait for nothing.
        assertEquals(0L, scheduler.waitMsBeforeCall(kimi, estimatedTokens = 95_000))

        nowMs += 30_000 // t=60s, first call aged out
        assertEquals(0L, scheduler.waitMsBeforeCall(kimi, estimatedTokens = 30_000))
    }

    @Test
    fun cacheReadsDoNotUseUpTheTokensPerMinuteOfBedrock() {
        val ergo = binding("us.amazon.ergo-1.0").copy(provider = "bedrock")
        // Twenty calls a minute on a 120K prompt that is almost all cached: 2.4M tokens sent, 40K counted.
        repeat(20) { scheduler.recordUsage(ergo.provider, ergo.model, inputTokens = 120_000, outputTokens = 500, cachedTokens = 118_500) }
        assertEquals(0L, scheduler.waitMsBeforeCall(ergo, estimatedTokens = 120_000))

        val other = binding("gpt-5.4")
        repeat(20) { scheduler.recordUsage(other.provider, other.model, inputTokens = 120_000, outputTokens = 500, cachedTokens = 118_500) }
        assertTrue("others count the whole prompt", scheduler.waitMsBeforeCall(other, estimatedTokens = 120_000) > 0L)
    }

    @Test
    fun pacingHonorsCooldownAfter429AndIsCapped() {
        val kimi = binding("Kimi-K3.1-Pro")
        scheduler.recordFailure(kimi.provider, kimi.model, httpStatus = 429, retryAfterSec = 30)
        assertEquals(30_000L, scheduler.waitMsBeforeCall(kimi, estimatedTokens = 1_000))
        assertEquals(10_000L, scheduler.waitMsBeforeCall(kimi, estimatedTokens = 1_000, maxWaitMs = 10_000))
        nowMs += 30_000
        assertEquals(0L, scheduler.waitMsBeforeCall(kimi, estimatedTokens = 1_000))
    }
}
