package com.suarez.coder

import com.suarez.coder.cost.Pricing
import com.suarez.coder.llm.AnthropicClient
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelFamily
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.llm.ToolSpec
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AnthropicAndQwenTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `AnthropicClient sends x-api-key, anthropic-version, cache_control and parses SSE`() = runBlocking {
        val msgStart = JSONObject()
            .put("type", "message_start")
            .put(
                "message",
                JSONObject()
                    .put("id", "msg_1")
                    .put(
                        "usage",
                        JSONObject()
                            .put("input_tokens", 120)
                            .put("cache_read_input_tokens", 80)
                            .put("cache_creation_input_tokens", 20),
                    ),
            )
        val thinkStart = JSONObject()
            .put("type", "content_block_start")
            .put("index", 0)
            .put("content_block", JSONObject().put("type", "thinking").put("thinking", ""))
        val thinkDelta = JSONObject()
            .put("type", "content_block_delta")
            .put("index", 0)
            .put("delta", JSONObject().put("type", "thinking_delta").put("thinking", "planla..."))
        val textStart = JSONObject()
            .put("type", "content_block_start")
            .put("index", 1)
            .put("content_block", JSONObject().put("type", "text").put("text", ""))
        val textDelta = JSONObject()
            .put("type", "content_block_delta")
            .put("index", 1)
            .put("delta", JSONObject().put("type", "text_delta").put("text", "Merhaba"))
        val toolStart = JSONObject()
            .put("type", "content_block_start")
            .put("index", 2)
            .put(
                "content_block",
                JSONObject()
                    .put("type", "tool_use")
                    .put("id", "toolu_01")
                    .put("name", "read_file")
                    .put("input", JSONObject()),
            )
        val toolDelta = JSONObject()
            .put("type", "content_block_delta")
            .put("index", 2)
            .put(
                "delta",
                JSONObject()
                    .put("type", "input_json_delta")
                    .put("partial_json", JSONObject().put("path", "a.kt").toString()),
            )
        val msgDelta = JSONObject()
            .put("type", "message_delta")
            .put("delta", JSONObject().put("stop_reason", "tool_use"))
            .put("usage", JSONObject().put("output_tokens", 45))
        val msgStop = JSONObject().put("type", "message_stop")

        val sseBody = listOf(
            "event: message_start\ndata: $msgStart\n\n",
            "event: content_block_start\ndata: $thinkStart\n\n",
            "event: content_block_delta\ndata: $thinkDelta\n\n",
            "event: content_block_start\ndata: $textStart\n\n",
            "event: content_block_delta\ndata: $textDelta\n\n",
            "event: content_block_start\ndata: $toolStart\n\n",
            "event: content_block_delta\ndata: $toolDelta\n\n",
            "event: message_delta\ndata: $msgDelta\n\n",
            "event: message_stop\ndata: $msgStop\n\n",
        ).joinToString("")

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseBody),
        )

        val client = AnthropicClient(
            apiKey = "sk-ant-test-key",
            model = "claude-sonnet-4-6",
            baseUrl = server.url("/").toString().trimEnd('/'),
            http = OkHttpClient(),
        )
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("path", JSONObject().put("type", "string")))
        val resp = client.complete(
            system = "You are Coder.",
            history = listOf(
                ChatMessage.User("oku"),
                ChatMessage.Assistant(
                    text = "",
                    toolCalls = listOf(ToolCall("toolu_00", "list_files", JSONObject())),
                ),
                ChatMessage.ToolResult("toolu_00", "list_files", "a.kt"),
            ),
            tools = listOf(
                ToolSpec(
                    name = "read_file",
                    description = "Dosya oku",
                    parameters = schema,
                ),
            ),
            options = CallOptions(),
        )

        val req = server.takeRequest()
        assertEquals("/v1/messages", req.path)
        assertEquals("sk-ant-test-key", req.getHeader("x-api-key"))
        assertEquals(AnthropicClient.ANTHROPIC_VERSION, req.getHeader("anthropic-version"))

        val body = JSONObject(req.body.readUtf8())
        assertEquals("claude-sonnet-4-6", body.getString("model"))
        assertTrue(body.getBoolean("stream"))
        val systemArr = body.getJSONArray("system")
        assertEquals("ephemeral", systemArr.getJSONObject(0).getJSONObject("cache_control").getString("type"))
        val toolsArr = body.getJSONArray("tools")
        assertEquals("read_file", toolsArr.getJSONObject(0).getString("name"))
        assertEquals("ephemeral", toolsArr.getJSONObject(0).getJSONObject("cache_control").getString("type"))

        assertEquals("Merhaba", resp.message.text)
        assertEquals("planla...", resp.message.reasoning)
        assertEquals(1, resp.message.toolCalls.size)
        assertEquals("toolu_01", resp.message.toolCalls[0].id)
        assertEquals("read_file", resp.message.toolCalls[0].name)
        assertEquals("a.kt", resp.message.toolCalls[0].args.getString("path"))
        assertEquals(220L, resp.usage.input)
        assertEquals(80L, resp.usage.cached)
        assertEquals(45L, resp.usage.output)
    }

    @Test
    fun `AnthropicClient retries on 429 and succeeds`() = runBlocking {
        val errJson = JSONObject().put("error", JSONObject().put("message", "rate limit")).toString()
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0").setBody(errJson))
        val textDelta = JSONObject()
            .put("type", "content_block_delta")
            .put("index", 0)
            .put("delta", JSONObject().put("type", "text_delta").put("text", "OK"))
        val msgStop = JSONObject().put("type", "message_stop")
        val okSse = "event: content_block_delta\ndata: $textDelta\n\nevent: message_stop\ndata: $msgStop\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(okSse))

        val client = AnthropicClient(
            apiKey = "sk-ant-test",
            baseUrl = server.url("/").toString().trimEnd('/'),
            http = OkHttpClient(),
        )
        val resp = client.complete("sys", listOf(ChatMessage.User("hi")), emptyList(), CallOptions())
        assertEquals("OK", resp.message.text)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `AnthropicClient listModels parses data array`() = runBlocking {
        val payload = JSONObject().put(
            "data",
            JSONArray()
                .put(JSONObject().put("id", "claude-sonnet-4-6"))
                .put(JSONObject().put("id", "claude-opus-4-6")),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(payload.toString()))
        val client = AnthropicClient(
            apiKey = "sk-ant-test",
            baseUrl = server.url("/").toString().trimEnd('/'),
            http = OkHttpClient(),
        )
        val models = client.listModels()
        assertEquals(listOf("claude-sonnet-4-6", "claude-opus-4-6"), models)
    }

    @Test
    fun `Qwen direct client via OpenAiCompatClient calls chat completions with Bearer`() = runBlocking {
        val choice = JSONObject()
            .put("message", JSONObject().put("role", "assistant").put("content", "Selam Qwen"))
            .put("finish_reason", "stop")
        val payload = JSONObject()
            .put("choices", JSONArray().put(choice))
            .put("usage", JSONObject().put("prompt_tokens", 10).put("completion_tokens", 5))
        server.enqueue(MockResponse().setResponseCode(200).setBody(payload.toString()))

        val client = OpenAiCompatClient(
            name = "Qwen",
            baseUrl = server.url("/compatible-mode/v1").toString().trimEnd('/'),
            apiKey = "sk-qwen-test",
            model = "qwen3-coder-plus",
        )
        val resp = client.complete("sys", listOf(ChatMessage.User("hi")), emptyList(), CallOptions())
        val req = server.takeRequest()
        assertEquals("/compatible-mode/v1/chat/completions", req.path)
        assertEquals("Bearer sk-qwen-test", req.getHeader("Authorization"))
        assertEquals("Selam Qwen", resp.message.text)
    }

    @Test
    fun `Pricing and ModelPresetRegistry include Claude and Qwen models`() {
        assertTrue(Pricing.isKnown("claude-sonnet-4-6"))
        assertTrue(Pricing.isKnown("claude-opus-4-6"))
        assertTrue(Pricing.isKnown("qwen3-coder-plus"))
        assertTrue(Pricing.isKnown("qwen3-coder-flash"))

        val claudePresets = ModelPresetRegistry.PRESETS.filter { it.family == ModelFamily.ANTHROPIC }
        assertTrue(claudePresets.isNotEmpty())
        assertTrue(claudePresets.any { "claude-sonnet-4-6" in it.aliases || it.id.contains("claude-sonnet-4") })

        val qwenPresets = ModelPresetRegistry.PRESETS.filter { it.family == ModelFamily.QWEN }
        assertTrue(qwenPresets.isNotEmpty())
        assertTrue(qwenPresets.any { "qwen3-coder-plus" in it.aliases || it.id.contains("qwen3-coder") })
    }
}
