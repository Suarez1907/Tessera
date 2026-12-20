package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VpsUsageCacheAccountingTest {
    @Test
    fun anthropicShapedUsageCountsCacheReadsAndWritesOutsideInputTokens() {
        val usage =
            VpsWheelJobRunner.parseUsageJson(
                JSONObject()
                    .put("input_tokens", 100L)
                    .put("cache_read_input_tokens", 800L)
                    .put("cache_creation_input_tokens", 200L)
                    .put("output_tokens", 50L),
            )
        // The total prompt is 100 + 800 + 200. Only the 800 reads are KV-cache hits; the 200 writes are billed input, not hits.
        assertEquals(1_100L, usage.input)
        assertEquals(800L, usage.cached)
        assertEquals(50L, usage.output)
    }

    @Test
    fun anthropicCacheWriteOnTheFirstTurnIsNotCountedAsAHit() {
        val usage =
            VpsWheelJobRunner.parseUsageJson(
                JSONObject()
                    .put("input_tokens", 40L)
                    .put("cache_creation_input_tokens", 3_000L)
                    .put("cache_read_input_tokens", 0L)
                    .put("output_tokens", 10L),
            )
        assertEquals(3_040L, usage.input)
        assertEquals(0L, usage.cached)
    }

    @Test
    fun openAiShapedUsageKeepsPromptTokensAsTheTotalAndCountsCachedDetails() {
        val usage =
            VpsWheelJobRunner.parseUsageJson(
                JSONObject()
                    .put("prompt_tokens", 1_000L)
                    .put("completion_tokens", 20L)
                    .put("prompt_tokens_details", JSONObject().put("cached_tokens", 400L)),
            )
        assertEquals(1_000L, usage.input)
        assertEquals(400L, usage.cached)
        assertEquals(20L, usage.output)
    }

    @Test
    fun openAiDetailsWinOverAnthropicCacheReadWhenBothArePresent() {
        val usage =
            VpsWheelJobRunner.parseUsageJson(
                JSONObject()
                    .put("prompt_tokens", 900L)
                    .put("prompt_tokens_details", JSONObject().put("cached_tokens", 300L))
                    .put("cache_read_input_tokens", 500L),
            )
        assertEquals(900L, usage.input)
        assertEquals(300L, usage.cached)
    }

    @Test
    fun openAiPromptTotalIsNotInflatedByCacheFieldsAlongsideIt() {
        val usage =
            VpsWheelJobRunner.parseUsageJson(
                JSONObject()
                    .put("prompt_tokens", 1_000L)
                    .put("cache_read_input_tokens", 250L),
            )
        assertEquals(1_000L, usage.input)
        assertEquals(250L, usage.cached)
    }

    @Test
    fun missingUsageStillParsesToZero() {
        assertNull(VpsWheelJobRunner.parseUsageJson(null).actualUsd)
        assertEquals(0L, VpsWheelJobRunner.parseUsageJson(JSONObject()).cached)
    }
}
