package com.suarez.coder.vps.llm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ReasoningFieldTest {
    private fun streamed(vararg deltas: JSONObject): JSONObject {
        val acc = OpenAiStreamAccumulator()
        deltas.forEach { acc.add(JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", it)))) }
        return acc.toChatCompletion().getJSONArray("choices").getJSONObject(0).getJSONObject("message")
    }

    @Test
    fun aStreamKeepsTheReasoningUnderEitherName() {
        assertEquals("read the test", streamed(JSONObject().put("reasoning", "read "), JSONObject().put("reasoning", "the test")).getString("reasoning_content"))
        val both = JSONObject().put("reasoning", "once").put("reasoning_content", "once")
        assertEquals("a server that sends both names repeats itself", "once", streamed(both).getString("reasoning_content"))
        assertFalse(streamed(JSONObject().put("reasoning", JSONObject.NULL).put("content", "x")).has("reasoning_content"))
    }

    @Test
    fun aWholeAnswerIsStoredTheSameWay() {
        fun stored(json: String) = JSONObject(json).also { ReasoningField.store(it) }
        assertEquals("because", stored("""{"content":"x","reasoning":"because"}""").getString("reasoning_content"))
        assertFalse(stored("""{"content":"x","reasoning":"because"}""").has("reasoning"))
        assertEquals("because", stored("""{"content":"x","reasoning":null,"reasoning_content":"because"}""").getString("reasoning_content"))
        assertEquals(setOf("content"), stored("""{"content":"x","reasoning":null,"reasoning_content":null}""").keySet())
    }

    @Test
    fun eachEndpointGetsTheNameItReads() {
        fun sent(
            url: String,
            model: String,
        ) = ReasoningField.forEndpoint(JSONObject("""{"role":"assistant","reasoning_content":"because"}"""), url, model).toString()
        val stored = """{"role":"assistant","reasoning_content":"because"}"""
        assertEquals(JSONObject(stored).toString(), sent("https://api.tokenlab.amd.com/v1", "Qwen4-35B-A3B"))
        assertEquals(JSONObject("""{"role":"assistant","reasoning":"because"}""").toString(), sent("https://openrouter.ai/api/v1", "deepseek/deepseek-v4.1-flash"))
        assertEquals("""{"role":"assistant"}""", sent("https://openrouter.ai/api/v1", "anthropic/claude-sonnet-5.5"))
    }
}
