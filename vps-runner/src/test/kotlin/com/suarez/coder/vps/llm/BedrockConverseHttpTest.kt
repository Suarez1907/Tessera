package com.suarez.coder.vps.llm

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class BedrockConverseHttpTest {
    private lateinit var server: MockWebServer
    private val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** OpenAI-shaped history: system, one stable user/assistant pair, then the newest user turn. */
    private fun openAiMessages(): JSONArray =
        JSONArray()
            .put(JSONObject().put("role", "system").put("content", "You are a helpful assistant."))
            .put(JSONObject().put("role", "user").put("content", "first question"))
            .put(JSONObject().put("role", "assistant").put("content", "first answer"))
            .put(JSONObject().put("role", "user").put("content", "newest question"))

    private fun hasCachePoint(blocks: JSONArray): Boolean {
        for (i in 0 until blocks.length()) {
            val block = blocks.optJSONObject(i) ?: continue
            if (block.has("cachePoint")) return true
        }
        return false
    }

    @Test
    fun converse_request_hits_converse_endpoint_with_cache_points() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val model = "us.amazon.nova-2-lite-v1:0"
        val body =
            BedrockConverseClient.buildRequestBody(
                model = model,
                messages = openAiMessages(),
                tools = null,
                maxTokens = 512,
                temperature = 0.2,
            )
        val request =
            Request
                .Builder()
                .url(BedrockConverseClient.converseUrl(server.url("/openai/v1").toString(), model))
                .header("Authorization", "Bearer test-key")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()

        client.newCall(request).execute().use { res ->
            assertEquals(200, res.code)
        }

        val recorded = server.takeRequest()
        assertTrue(
            "path was ${recorded.path}",
            recorded.path!!.endsWith("/model/us.amazon.nova-2-lite-v1%3A0/converse-stream"),
        )
        assertEquals("Bearer test-key", recorded.getHeader("Authorization"))

        val sent = JSONObject(recorded.body.readUtf8())
        assertTrue("system carries a cachePoint block", hasCachePoint(sent.getJSONArray("system")))

        val converseMessages = sent.getJSONArray("messages")
        // The last stable message is the user turn before the assistant reply; assistant turns never carry one.
        val assistant = converseMessages.getJSONObject(converseMessages.length() - 2)
        assertEquals("assistant", assistant.getString("role"))
        assertFalse("assistant turn carries no cachePoint", hasCachePoint(assistant.getJSONArray("content")))
        val stable = converseMessages.getJSONObject(converseMessages.length() - 3)
        assertEquals("user", stable.getString("role"))
        assertFalse("older user turn does not carry rolling cachePoint", hasCachePoint(stable.getJSONArray("content")))
        val newest = converseMessages.getJSONObject(converseMessages.length() - 1)
        assertEquals("user", newest.getString("role"))
        assertTrue("newest user turn carries rolling cachePoint", hasCachePoint(newest.getJSONArray("content")))
    }

    @Test
    fun converse_response_is_mapped_to_openai_shape() {
        val converseResponse =
            JSONObject()
                .put(
                    "output",
                    JSONObject().put(
                        "message",
                        JSONObject()
                            .put("role", "assistant")
                            .put(
                                "content",
                                JSONArray().put(JSONObject().put("text", "ok")),
                            ),
                    ),
                ).put("stopReason", "end_turn")
                .put(
                    "usage",
                    JSONObject()
                        .put("inputTokens", 100)
                        .put("cacheReadInputTokens", 900)
                        .put("outputTokens", 5),
                ).toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(converseResponse),
        )

        val model = "us.amazon.nova-2-lite-v1:0"
        val body =
            BedrockConverseClient.buildRequestBody(
                model = model,
                messages = openAiMessages(),
                tools = null,
                maxTokens = 512,
                temperature = null,
            )
        val request =
            Request
                .Builder()
                .url(BedrockConverseClient.converseUrl(server.url("/openai/v1").toString(), model))
                .header("Authorization", "Bearer test-key")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()

        val raw =
            client.newCall(request).execute().use { res ->
                assertEquals(200, res.code)
                res.body!!.string()
            }

        val openAi = JSONObject(BedrockConverseClient.toOpenAiShape(raw))
        val choice = openAi.getJSONArray("choices").getJSONObject(0)
        assertEquals("stop", choice.getString("finish_reason"))
        assertEquals("ok", choice.getJSONObject("message").getString("content"))
        val usage = openAi.getJSONObject("usage")
        assertEquals(1000, usage.getInt("prompt_tokens"))
        assertEquals(5, usage.getInt("completion_tokens"))
        assertEquals(1005, usage.getInt("total_tokens"))
        assertEquals(900, usage.getJSONObject("prompt_tokens_details").getInt("cached_tokens"))
    }

    @Test
    fun ergo_model_never_sends_temperature() {
        val body =
            BedrockConverseClient.buildRequestBody(
                model = "us.amazon.ergo-1.0",
                messages = openAiMessages(),
                tools = null,
                maxTokens = 512,
                temperature = 0.7,
            )
        val inference = body.getJSONObject("inferenceConfig")
        assertEquals(512, inference.getInt("maxTokens"))
        assertFalse("ergo must not receive temperature", inference.has("temperature"))
    }
}
