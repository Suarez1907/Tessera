package com.suarez.coder.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StickyCacheAffinityTrackerTest {
    @Test
    fun verifiesExactSpecConstantsAndProviderColdWindows() {
        assertEquals(1024L, StickyCacheAffinityTracker.CACHE_WORTH_TOKENS)
        assertEquals(5L * 60_000L, StickyCacheAffinityTracker.CACHE_COLD_MS)
        assertEquals(60L * 60_000L, StickyCacheAffinityTracker.DEEPSEEK_COLD_MS)
        assertEquals(60L * 60_000L, StickyCacheAffinityTracker.CHATGPT_COLD_MS)
        assertEquals(30L * 24L * 60L * 60_000L, StickyCacheAffinityTracker.STICK_KEEP_MS)
        assertEquals(4096, StickyCacheAffinityTracker.STICKS_KEPT)

        assertEquals(60L * 60_000L, StickyCacheAffinityTracker.coldWindowMs("deepseek/deepseek-v4-pro", "openrouter"))
        assertEquals(60L * 60_000L, StickyCacheAffinityTracker.coldWindowMs("custom-model", "deepseek"))
        assertEquals(60L * 60_000L, StickyCacheAffinityTracker.coldWindowMs("gpt-5.4", "azure_ai"))
        assertEquals(60L * 60_000L, StickyCacheAffinityTracker.coldWindowMs("openai/o3", "openrouter"))
        assertEquals(5L * 60_000L, StickyCacheAffinityTracker.coldWindowMs("anthropic/claude-sonnet-4.6", "anthropic"))
    }

    @Test
    fun writtenCountsAsReadBelowThresholdDoesNotPinAndColdExpiryRespectsWindows() {
        var now = 1_000_000L
        val tracker = StickyCacheAffinityTracker(clock = { now })

        // 1) Below 1024 tokens: does not create a warm stick.
        val tiny =
            tracker.recordTurn(
                sessionKey = "job-1:abc",
                routeKey = "anthropic|https://api.anthropic.com|claude-sonnet-4-6",
                model = "claude-sonnet-4-6",
                provider = "anthropic",
                inputTokens = 500L,
                cachedReadTokens = 0L,
                cacheWrittenTokens = 512L,
                nowMs = now,
            )
        assertNull(tiny)
        assertFalse(tracker.resolve("job-1:abc", nowMs = now).isWarm)

        // 2) Explicit cache write >= 1024 counts as read and pins route immediately.
        val pinned =
            tracker.recordTurn(
                sessionKey = "job-1:abc",
                routeKey = "anthropic|https://api.anthropic.com|claude-sonnet-4-6",
                model = "claude-sonnet-4-6",
                provider = "anthropic",
                inputTokens = 1200L,
                cachedReadTokens = 0L,
                cacheWrittenTokens = 1024L,
                nowMs = now,
            )
        assertNotNull(pinned)

        now += 4L * 60_000L
        val stillWarm = tracker.resolve("job-1:abc", nowMs = now)
        assertTrue(stillWarm.isWarm)
        assertEquals("anthropic|https://api.anthropic.com|claude-sonnet-4-6", stillWarm.stickyRouteKey)

        // Default 5m cold window expires at +5m
        now += 61_000L
        val cooledDefault = tracker.resolve("job-1:abc", nowMs = now)
        assertFalse(cooledDefault.isWarm)
        assertTrue(cooledDefault.withinStickKeep)

        // 3) DeepSeek and ChatGPT keep 1h warm windows
        tracker.recordTurn(
            sessionKey = "job-ds",
            routeKey = "deepseek|https://api.deepseek.com|deepseek-chat",
            model = "deepseek-chat",
            provider = "deepseek",
            inputTokens = 4096L,
            nowMs = now,
        )
        now += 50L * 60_000L
        assertTrue("DeepSeek stick must remain warm at 50m", tracker.resolve("job-ds", nowMs = now).isWarm)
        now += 15L * 60_000L
        assertFalse("DeepSeek stick must cool after 1h", tracker.resolve("job-ds", nowMs = now).isWarm)

        // 4) 30d stickKeep evicts stale stick completely
        now += StickyCacheAffinityTracker.STICK_KEEP_MS + 1_000L
        val evictedDecision = tracker.resolve("job-ds", nowMs = now)
        assertNull(evictedDecision.stickyRouteKey)
        assertFalse(evictedDecision.withinStickKeep)
    }

    @Test
    fun enforces4096LruCapacityCap() {
        var now = 10_000L
        val tracker = StickyCacheAffinityTracker(clock = { now })
        val total = StickyCacheAffinityTracker.STICKS_KEPT + 25
        for (i in 0 until total) {
            tracker.recordTurn(
                sessionKey = "sess-$i",
                routeKey = "openai|https://api.openai.com|gpt-5.4",
                model = "gpt-5.4",
                provider = "openai",
                inputTokens = 2048L,
                nowMs = now++,
            )
        }
        assertEquals(StickyCacheAffinityTracker.STICKS_KEPT, tracker.size())
        // Earliest 25 entries were evicted; most recent entry remains warm.
        assertNull(tracker.resolve("sess-0", nowMs = now).stickyRouteKey)
        assertTrue(tracker.resolve("sess-${total - 1}", nowMs = now).isWarm)
    }
}
