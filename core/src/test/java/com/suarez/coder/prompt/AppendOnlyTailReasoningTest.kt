package com.suarez.coder.prompt

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B17: reasoning_content is stripped from older turns at the append that starts a new turn, never later. */
class AppendOnlyTailReasoningTest {
    private fun system() = JSONObject().put("role", "system").put("content", "sys")

    private fun user(text: String) = JSONObject().put("role", "user").put("content", text)

    private fun assistant(text: String, reasoning: String) =
        JSONObject().put("role", "assistant").put("content", text).put("reasoning_content", reasoning)

    @Test
    fun user_append_strips_reasoning_from_earlier_assistant_turns_only() {
        val tail = AppendOnlyTail.of(listOf(system(), user("first")))
        tail.appendStrippingOlderReasoning(assistant("a1", "r1"))
        tail.appendStrippingOlderReasoning(user("second"))
        // Index 2 is the assistant from the earlier turn. Appending "second" ended that turn, so its reasoning was removed.
        assertFalse(tail[2].has("reasoning_content"))
        assertEquals("a1", tail[2].getString("content"))
    }

    @Test
    fun current_turn_keeps_its_reasoning_for_the_tool_round_trip() {
        val tail = AppendOnlyTail.of(listOf(system(), user("first")))
        tail.appendStrippingOlderReasoning(assistant("tool call", "needed"))
        tail.appendStrippingOlderReasoning(JSONObject().put("role", "tool").put("content", "result"))
        tail.appendStrippingOlderReasoning(assistant("next step", "also needed"))
        assertEquals("needed", tail[2].getString("reasoning_content"))
        assertEquals("also needed", tail[4].getString("reasoning_content"))
    }

    @Test
    fun older_turn_bytes_are_stable_after_the_stripping_append() {
        val tail = AppendOnlyTail.of(listOf(system(), user("first")))
        tail.appendStrippingOlderReasoning(assistant("a1", "r1"))
        tail.appendStrippingOlderReasoning(user("second"))
        val frozenBytes = tail[2].toString()
        // Later appends never touch it again, so its bytes (and the cached prefix) stay the same.
        tail.appendStrippingOlderReasoning(assistant("a2", "r2"))
        tail.appendStrippingOlderReasoning(user("third"))
        assertEquals(frozenBytes, tail[2].toString())
        assertTrue(tail.verify().ok)
    }
}
