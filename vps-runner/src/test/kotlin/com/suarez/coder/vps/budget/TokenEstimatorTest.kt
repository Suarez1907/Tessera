package com.suarez.coder.vps.budget

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** B13: one estimator for the scheduler and the pre-call guard. */
class TokenEstimatorTest {
    @Test
    fun tokensFromCharsIsCeilingOfCharsOver3point5() {
        assertEquals(0L, TokenEstimator.tokensFromChars(0))
        assertEquals(1L, TokenEstimator.tokensFromChars(1))
        assertEquals(10L, TokenEstimator.tokensFromChars(35))
        assertEquals(11L, TokenEstimator.tokensFromChars(36))
    }

    @Test
    fun json_escapes_are_counted_as_the_characters_they_stand_for() {
        // The decoded text is a newline and a quote: 2 characters. The old toString() count was 5 with escapes.
        val msg = JSONObject().put("role", "user").put("content", "\n\"")
        assertEquals(2L, TokenEstimator.messageChars(msg.opt("content")))
        // The role string "user" (4) is message text too, so the whole message counts 4 + 2.
        assertEquals(6L, TokenEstimator.messagesChars(listOf(msg)))
    }

    @Test
    fun tool_call_arguments_are_counted() {
        val msg = JSONObject()
            .put("role", "assistant")
            .put("content", JSONObject.NULL)
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject().put("id", "c1").put("function", JSONObject().put("name", "run").put("arguments", "{\"cmd\":\"ls\"}")),
                ),
            )
        // String values only: role "assistant" (9) + id "c1" (2) + name "run" (3) + arguments {"cmd":"ls"} (12) = 26.
        // Keys and JSON NULL add nothing.
        assertEquals(26L, TokenEstimator.messagesChars(listOf(msg)))
    }

    @Test
    fun schema_chars_count_keys_and_values() {
        val schema = JSONObject().put("type", "object").put("required", JSONArray().put("path"))
        // "type"(4)+"object"(6)+"required"(8)+"path"(4) = 22
        assertEquals(22L, TokenEstimator.schemaChars(schema))
    }

    @Test
    fun without_an_anchor_the_estimate_covers_messages_and_tool_schema() {
        assertEquals(TokenEstimator.tokensFromChars(35 + 350).toInt(), TokenEstimator.estimateInputTokens(35, 350, null))
    }

    @Test
    fun with_an_anchor_the_estimate_is_real_input_plus_new_characters_only() {
        val anchor = TokenEstimator.Anchor(inputTokens = 10_000L, sentChars = 2_000L)
        // 1_000 new characters since the anchored call. The tool schema is already inside the real count.
        assertEquals(10_000 + TokenEstimator.tokensFromChars(1_000).toInt(), TokenEstimator.estimateInputTokens(3_000, 999_999, anchor))
    }

    @Test
    fun call_estimate_adds_the_output_reserve() {
        assertEquals(2_048 + 10, TokenEstimator.estimateCallTokens(35, 0, null, 2048))
    }

    @Test
    fun prompt_anchor_keeps_the_last_real_usage_and_cache_ratio() {
        val a = PromptTokenAnchor()
        assertEquals(null, a.current())
        assertEquals(0.0, a.cacheHitRatio(), 1e-9)

        a.record(inputTokens = 8_000L, cachedTokens = 6_000L, sentChars = 20_000L)
        assertEquals(TokenEstimator.Anchor(8_000L, 20_000L), a.current())
        assertEquals(0.75, a.cacheHitRatio(), 1e-9)

        // A call with no usage figure keeps the previous anchor.
        a.record(inputTokens = 0L, cachedTokens = 0L, sentChars = 99L)
        assertEquals(TokenEstimator.Anchor(8_000L, 20_000L), a.current())
    }
}
