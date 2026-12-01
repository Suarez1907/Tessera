package com.suarez.coder.llm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Cross-provider history: a tool call produced by qwen/DeepSeek/NIM/Claude has no Gemini thought signature. */
class GeminiThoughtSignatureTest {
    private fun client() = GeminiClient("k", "gemini-2.5-flash")

    @Test
    fun foreignToolCallWithoutSignatureGetsOfficialPassThrough() {
        val arr: JSONArray = client().contentsForTest(
            listOf(
                ChatMessage.User("hava nasil"),
                ChatMessage.Assistant("", toolCalls = listOf(ToolCall("call_1", "read_file", JSONObject().put("path", "a.kt")))),
                ChatMessage.ToolResult("call_1", "read_file", "ok"),
            ),
        )
        val model = arr.getJSONObject(1)
        assertEquals("model", model.getString("role"))
        val first = model.getJSONArray("parts").getJSONObject(0)
        assertEquals(GeminiClient.SKIP_THOUGHT_SIGNATURE, first.getString("thoughtSignature"))
        assertEquals("skip_thought_signature_validator", first.getString("thoughtSignature"))
        // functionResponse parçalarına dokunulmaz.
        val user = arr.getJSONObject(2)
        assertFalse(user.getJSONArray("parts").getJSONObject(0).has("thoughtSignature"))
    }

    @Test
    fun validSignatureIsPreservedAndParallelSiblingsStayUntouched() {
        val arr = client().contentsForTest(
            listOf(
                ChatMessage.User("iki dosya"),
                ChatMessage.Assistant(
                    "",
                    toolCalls = listOf(
                        ToolCall("call_1", "read_file", JSONObject(), signature = "sig-valid"),
                        ToolCall("call_2", "read_file", JSONObject()),
                    ),
                ),
            ),
        )
        val parts = arr.getJSONObject(1).getJSONArray("parts")
        assertEquals("sig-valid", parts.getJSONObject(0).getString("thoughtSignature"))
        assertFalse(parts.getJSONObject(1).has("thoughtSignature"))
    }

    @Test
    fun textOnlyTurnGetsNoMarker() {
        val arr = client().contentsForTest(listOf(ChatMessage.User("merhaba"), ChatMessage.Assistant("selam")))
        assertFalse(arr.getJSONObject(1).getJSONArray("parts").getJSONObject(0).has("thoughtSignature"))
    }
}
