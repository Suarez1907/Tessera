package com.suarez.coder.llm

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun textPlusParallelToolCallsStampsOnlyFirstFunctionCall() {
        val arr = client().contentsForTest(
            listOf(
                ChatMessage.User("kontrol et"),
                ChatMessage.Assistant(
                    text = "Bakiyorum",
                    toolCalls = listOf(
                        ToolCall("c1", "read_file", JSONObject().put("path", "A.kt")),
                        ToolCall("c2", "read_file", JSONObject().put("path", "B.kt")),
                    ),
                ),
            ),
        )
        val parts = arr.getJSONObject(1).getJSONArray("parts")
        assertFalse(parts.getJSONObject(0).has("thoughtSignature"))
        assertEquals(GeminiClient.SKIP_THOUGHT_SIGNATURE, parts.getJSONObject(1).getString("thoughtSignature"))
        assertFalse(parts.getJSONObject(2).has("thoughtSignature"))
    }

    @Test
    fun clampsMaxOutputTokensTo65536CeilingAnd8192ThinkingFloor() {
        val g4 = GeminiClient("k", "gemini-4-neon")
        val highBody = g4.requestBodyForTest("SYS", listOf(ChatMessage.User("hi")), options = CallOptions(maxOutputTokens = 131_072))
        assertEquals(65_536, highBody.getJSONObject("generationConfig").getInt("maxOutputTokens"))

        val lowBody = g4.requestBodyForTest("SYS", listOf(ChatMessage.User("hi")), options = CallOptions(maxOutputTokens = 600))
        assertEquals(8_192, lowBody.getJSONObject("generationConfig").getInt("maxOutputTokens"))
    }

    @Test
    fun maxTokensTruncationRetriesWithAtLeast16384() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val sseTruncated = """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"yarim"}]},"finishReason":"MAX_TOKENS"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":100}}""" + "\n\n"
            val sseDone = """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"tamam"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":20}}""" + "\n\n"
            server.enqueue(MockResponse().setResponseCode(200).setBody(sseTruncated))
            server.enqueue(MockResponse().setResponseCode(200).setBody(sseDone))

            val client = GeminiClient("k", "gemini-4-hydrogen", baseUrl = server.url("/").toString().trimEnd('/'))
            val resp = client.complete("SYS", listOf(ChatMessage.User("kod yaz")), emptyList(), CallOptions(maxOutputTokens = 600))

            assertFalse(resp.truncated)
            assertEquals("tamam", resp.message.text)
            assertEquals(2, server.requestCount)
            val req1 = JSONObject(server.takeRequest().body.readUtf8())
            val req2 = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(8_192, req1.getJSONObject("generationConfig").getInt("maxOutputTokens"))
            val retryCap = req2.getJSONObject("generationConfig").getInt("maxOutputTokens")
            assertTrue("Expected retry maxOutputTokens >= 16384, got $retryCap", retryCap >= 16_384)
        } finally {
            server.shutdown()
        }
    }
}
