package com.suarez.coder.llm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OpenAiMessageSanitizerTest {
    private fun msg(role: String, content: String = "x") = JSONObject().put("role", role).put("content", content)

    private fun asst(vararg ids: String, content: String = "") =
        msg("assistant", content).put(
            "tool_calls",
            JSONArray().also { a -> ids.forEach { a.put(JSONObject().put("id", it).put("type", "function")) } },
        )

    private fun tool(id: String) = msg("tool").put("tool_call_id", id)

    private fun roles(l: List<JSONObject>) = l.map { it.getString("role") }

    @Test
    fun leadingOrphanToolDropped() {
        val r = OpenAiMessageSanitizer.sanitize(listOf(msg("system"), tool("a"), msg("user")))
        assertEquals(listOf("system", "user"), roles(r))
    }

    @Test
    fun toolAfterPlainAssistantDropped() {
        val r = OpenAiMessageSanitizer.sanitize(listOf(msg("user"), msg("assistant"), tool("a"), msg("user")))
        assertEquals(listOf("user", "assistant", "user"), roles(r))
    }

    @Test
    fun validSequenceUnchanged() {
        val l = listOf(msg("user"), asst("a", "b"), tool("a"), tool("b"), msg("assistant"))
        assertEquals(l, OpenAiMessageSanitizer.sanitize(l))
    }

    @Test
    fun unansweredCallStrippedAndEmptyAssistantDropped() {
        val r = OpenAiMessageSanitizer.sanitize(listOf(msg("user"), asst("a", content = ""), msg("user")))
        assertEquals(listOf("user", "user"), roles(r))
    }

    @Test
    fun partiallyAnsweredCallsRepaired() {
        val input = listOf(msg("user"), asst("a", "b"), tool("b"), tool("zzz"))
        val r = OpenAiMessageSanitizer.sanitize(input)
        assertEquals(listOf("user", "assistant", "tool"), roles(r))
        assertEquals(1, r[1].getJSONArray("tool_calls").length())
        assertEquals("b", r[1].getJSONArray("tool_calls").getJSONObject(0).getString("id"))
        assertEquals(2, input[1].getJSONArray("tool_calls").length()) // input not mutated
    }

    @Test
    fun unansweredCallKeepsAssistantTextWithoutToolCalls() {
        val r = OpenAiMessageSanitizer.sanitize(listOf(asst("a", content = "thinking")))
        assertEquals(1, r.size)
        assertFalse(r[0].has("tool_calls"))
    }

    @Test
    fun compactionCutLeavesToolAtHeadDropped() {
        val r = OpenAiMessageSanitizer.sanitize(listOf(msg("system"), msg("user"), tool("a"), tool("b"), asst("c"), tool("c")))
        assertEquals(listOf("system", "user", "assistant", "tool"), roles(r))
    }
}
