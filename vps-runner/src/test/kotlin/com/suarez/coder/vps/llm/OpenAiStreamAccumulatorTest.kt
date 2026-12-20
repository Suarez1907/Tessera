package com.suarez.coder.vps.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiStreamAccumulatorTest {
    private fun chunk(delta: JSONObject?, finish: String? = null): JSONObject {
        val choice = JSONObject().put("index", 0)
        if (delta != null) choice.put("delta", delta)
        if (finish != null) choice.put("finish_reason", finish)
        return JSONObject().put("choices", org.json.JSONArray().put(choice))
    }

    @Test
    fun tool_call_arguments_split_across_chunks_are_joined_by_index() {
        val acc = OpenAiStreamAccumulator()
        acc.add(chunk(JSONObject().put("role", "assistant").put("tool_calls", org.json.JSONArray().put(
            JSONObject().put("index", 0).put("id", "call_1").put("type", "function")
                .put("function", JSONObject().put("name", "read_file").put("arguments", "")),
        ))))
        acc.add(chunk(JSONObject().put("tool_calls", org.json.JSONArray().put(
            JSONObject().put("index", 0).put("function", JSONObject().put("arguments", "{\"pa")),
        ))))
        acc.add(chunk(JSONObject().put("tool_calls", org.json.JSONArray().put(
            JSONObject().put("index", 0).put("function", JSONObject().put("arguments", "th\":\"Pri")),
        ))))
        acc.add(chunk(JSONObject().put("tool_calls", org.json.JSONArray().put(
            JSONObject().put("index", 0).put("function", JSONObject().put("arguments", "cing.kt\"}")),
        )), finish = "tool_calls"))

        val message = acc.toChatCompletion().getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val calls = message.getJSONArray("tool_calls")
        assertEquals(1, calls.length())
        val fn = calls.getJSONObject(0).getJSONObject("function")
        assertEquals("read_file", fn.getString("name"))
        assertEquals("{\"path\":\"Pricing.kt\"}", fn.getString("arguments"))
        assertEquals("call_1", calls.getJSONObject(0).getString("id"))
    }

    @Test
    fun two_parallel_tool_calls_keep_their_own_arguments() {
        val acc = OpenAiStreamAccumulator()
        acc.add(chunk(JSONObject().put("tool_calls", org.json.JSONArray()
            .put(JSONObject().put("index", 0).put("id", "a").put("function", JSONObject().put("name", "read_file").put("arguments", "{\"path\":\"A\"")))
            .put(JSONObject().put("index", 1).put("id", "b").put("function", JSONObject().put("name", "rg_search").put("arguments", "{\"q\":")))
        )))
        acc.add(chunk(JSONObject().put("tool_calls", org.json.JSONArray()
            .put(JSONObject().put("index", 1).put("function", JSONObject().put("arguments", "\"x\"}")))
            .put(JSONObject().put("index", 0).put("function", JSONObject().put("arguments", "}")))
        ), finish = "tool_calls"))
        val calls = acc.toChatCompletion().getJSONArray("choices").getJSONObject(0).getJSONObject("message").getJSONArray("tool_calls")
        assertEquals("{\"path\":\"A\"}", calls.getJSONObject(0).getJSONObject("function").getString("arguments"))
        assertEquals("{\"q\":\"x\"}", calls.getJSONObject(1).getJSONObject("function").getString("arguments"))
    }

    @Test
    fun content_reasoning_and_finish_reason_are_joined() {
        val acc = OpenAiStreamAccumulator()
        acc.add(chunk(JSONObject().put("reasoning_content", "düşünüyor")))
        acc.add(chunk(JSONObject().put("content", "Merhaba ")))
        acc.add(chunk(JSONObject().put("content", "dünya"), finish = "stop"))
        val message = acc.toChatCompletion().getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        assertEquals("Merhaba dünya", message.getString("content"))
        assertEquals("düşünüyor", message.getString("reasoning_content"))
        assertEquals("stop", acc.toChatCompletion().getJSONArray("choices").getJSONObject(0).getString("finish_reason"))
    }

    @Test
    fun final_usage_chunk_is_carried_into_the_answer() {
        val acc = OpenAiStreamAccumulator()
        acc.add(chunk(JSONObject().put("content", "ok"), finish = "stop"))
        acc.add(JSONObject().put("choices", org.json.JSONArray()).put(
            "usage",
            JSONObject().put("prompt_tokens", 1200).put("completion_tokens", 40)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", 900)),
        ))
        val usage = acc.toChatCompletion().getJSONObject("usage")
        assertEquals(1200, usage.getInt("prompt_tokens"))
        assertEquals(900, usage.getJSONObject("prompt_tokens_details").getInt("cached_tokens"))
    }

    @Test
    fun no_usage_chunk_means_no_usage_key() {
        val acc = OpenAiStreamAccumulator()
        acc.add(chunk(JSONObject().put("content", "x"), finish = "stop"))
        assertFalse(acc.toChatCompletion().has("usage"))
        assertTrue(acc.chunks == 1)
    }

    @org.junit.Test
    fun stream_rejection_matches_the_parameter_not_upstream() {
        val r = com.suarez.coder.vps.VpsWheelJobRunner.STREAM_PARAM_REJECTED
        org.junit.Assert.assertTrue(r.containsMatchIn("Unrecognized request argument supplied: stream"))
        org.junit.Assert.assertTrue(r.containsMatchIn("{\"error\":{\"param\":\"stream_options\"}}"))
        org.junit.Assert.assertFalse(r.containsMatchIn("upstream error from provider"))
        org.junit.Assert.assertFalse(r.containsMatchIn("streaming quota exceeded"))
    }
}
