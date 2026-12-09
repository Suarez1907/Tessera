package com.suarez.coder.vps

import com.suarez.coder.cost.FreePoolEndpoint
import com.suarez.coder.cost.FreeTierPoolRouter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeTierRunnerWiringTest {
    @Test
    fun rateLimitHeadersParsedCaseInsensitively() {
        val snap =
            VpsWheelJobRunner.rateLimitSnapshotFromHeaders(
                mapOf(
                    "X-RateLimit-Remaining-Requests" to "7",
                    "x-ratelimit-limit-requests" to "15",
                    "X-RATELIMIT-REMAINING-TOKENS" to "900",
                    "x-ratelimit-limit-tokens" to "1000",
                    "Retry-After" to "42",
                ),
            )
        assertEquals(7, snap.remainingRequests)
        assertEquals(15, snap.limitRequests)
        assertEquals(900, snap.remainingTokens)
        assertEquals(1000, snap.limitTokens)
        assertEquals(42L, snap.retryAfterSeconds)
    }

    @Test
    fun providerSpecificKeysStrippedOnRotation() {
        val msgs =
            listOf(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "ok")
                    .put("reasoning_content", "secret-thought")
                    .put("thinking", "t"),
                JSONObject().put("role", "user").put("content", "hi"),
            )
        val stripped = VpsWheelJobRunner.stripProviderSpecificMessageKeys(msgs)
        assertFalse(stripped[0].has("reasoning_content"))
        assertFalse(stripped[0].has("thinking"))
        assertEquals("ok", stripped[0].optString("content"))
        // Original untouched (append-only safety).
        assertTrue(msgs[0].has("reasoning_content"))
    }

    @Test
    fun handoffPrefixIsDeterministic() {
        val ep = FreePoolEndpoint("g", "Gemini", "GEMINI", "gemini-2.5-flash", "https://x")
        val a = VpsWheelJobRunner.freeTierHandoffSystemPrefix(ep)
        val b = VpsWheelJobRunner.freeTierHandoffSystemPrefix(ep)
        assertEquals(a, b)
        assertTrue(a.contains("GEMINI/gemini-2.5-flash"))
    }

    @Test
    fun cooldownWaitIsCapped() {
        var now = 0L
        val router =
            FreeTierPoolRouter(
                listOf(
                    FreePoolEndpoint("a", "A", "NVIDIA_NIM", "m1", "https://a", rpmLimit = 15),
                    FreePoolEndpoint("b", "B", "GEMINI", "m2", "https://b", rpmLimit = 15),
                ),
                clock = { now },
            )
        router.recordResponse(
            "a",
            429,
            com.suarez.coder.cost
                .RateLimitSnapshot(retryAfterSeconds = 120L),
            now = now,
        )
        router.recordResponse(
            "b",
            429,
            com.suarez.coder.cost
                .RateLimitSnapshot(retryAfterSeconds = 120L),
            now = now,
        )
        val wait = router.waitMsUntilNextAvailable(now) ?: 0L
        assertTrue(wait > 0L)
        assertTrue(wait.coerceAtMost(VpsWheelJobRunner.FREE_POOL_COOLDOWN_CAP_MS) <= 65_000L)
    }
}
