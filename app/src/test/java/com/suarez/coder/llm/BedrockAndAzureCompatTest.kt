package com.suarez.coder.llm

import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class BedrockAndAzureCompatTest {

    private lateinit var server: MockWebServer

    private val localHostDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByName("127.0.0.1"))
    }

    private fun testHttp(): OkHttpClient = OkHttpClient.Builder().dns(localHostDns).build()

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
    fun anthropicClient_bedrockRuntimeUrl_usesBearerAuthAndOmitsXApiKey() = runBlocking {
        val sse = listOf(
            "event: message_start\ndata: ${JSONObject().put("type", "message_start").put("message", JSONObject().put("usage", JSONObject().put("input_tokens", 12)))}\n\n",
            "event: content_block_delta\ndata: ${JSONObject().put("type", "content_block_delta").put("index", 0).put("delta", JSONObject().put("type", "text_delta").put("text", "Bedrock OK"))}\n\n",
            "event: message_delta\ndata: ${JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", "end_turn")).put("usage", JSONObject().put("output_tokens", 4))}\n\n",
            "event: message_stop\ndata: ${JSONObject().put("type", "message_stop")}\n\n",
        ).joinToString("")
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                JSONObject().put("data", JSONArray().put(JSONObject().put("id", "anthropic.claude-opus-5-5-v1:0"))).toString(),
            ),
        )

        val client = AnthropicClient(
            apiKey = "bedrock-bearer-tok-123",
            model = "anthropic.claude-opus-5-5-v1:0",
            baseUrl = "http://bedrock-runtime.us-east-1.amazonaws.com:${server.port}/anthropic",
            http = testHttp(),
        )

        val resp = client.complete("SYS", listOf(ChatMessage.User("selam")), emptyList(), CallOptions(thinkingLevel = "high"))
        assertEquals("Bedrock OK", resp.message.text)

        val msgReq = server.takeRequest()
        assertEquals("/anthropic/v1/messages", msgReq.path)
        assertEquals("Bearer bedrock-bearer-tok-123", msgReq.getHeader("Authorization"))
        assertNull("x-api-key must NOT be sent to Amazon Bedrock", msgReq.getHeader("x-api-key"))
        assertEquals(AnthropicClient.ANTHROPIC_VERSION, msgReq.getHeader("anthropic-version"))
        val sentBody = JSONObject(msgReq.body.readUtf8())
        assertTrue(sentBody.has("thinking"))

        val models = client.listModels()
        assertEquals(listOf("anthropic.claude-opus-5-5-v1:0"), models)
        val modelsReq = server.takeRequest()
        assertEquals("/anthropic/v1/models", modelsReq.path)
        assertEquals("Bearer bedrock-bearer-tok-123", modelsReq.getHeader("Authorization"))
        assertNull(modelsReq.getHeader("x-api-key"))
    }

    @Test
    fun anthropicClient_amazonawsUrl_usesBearerAuth_andStandardAnthropicKeepsXApiKey() = runBlocking {
        assertTrue(AnthropicClient.isBedrockEndpoint("https://bedrock-runtime.eu-central-1.amazonaws.com/anthropic"))
        assertTrue(AnthropicClient.isBedrockEndpoint("https://custom-proxy.amazonaws.com/v1"))
        assertFalse(AnthropicClient.isBedrockEndpoint("https://api.anthropic.com"))
        assertTrue(AnthropicClient.supportsThinking("claude-opus-5-5"))
        assertTrue(AnthropicClient.supportsThinking("claude-sonnet-5-5"))

        val sse = "event: content_block_delta\ndata: ${JSONObject().put("type", "content_block_delta").put("index", 0).put("delta", JSONObject().put("type", "text_delta").put("text", "OK"))}\n\nevent: message_stop\ndata: ${JSONObject().put("type", "message_stop")}\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))

        // Trailing /v1 on amazonaws URL should not double up to /v1/v1/messages
        val awsClient = AnthropicClient(
            apiKey = "aws-tok",
            model = "claude-sonnet-5-5",
            baseUrl = "http://gateway.amazonaws.com:${server.port}/anthropic/v1",
            http = testHttp(),
        )
        awsClient.complete("SYS", listOf(ChatMessage.User("test")), emptyList(), CallOptions())
        val awsReq = server.takeRequest()
        assertEquals("/anthropic/v1/messages", awsReq.path)
        assertEquals("Bearer aws-tok", awsReq.getHeader("Authorization"))
        assertNull(awsReq.getHeader("x-api-key"))

        // Standard Anthropic keeps x-api-key without Authorization
        val directClient = AnthropicClient(
            apiKey = "sk-ant-direct",
            model = "claude-sonnet-4-6",
            baseUrl = server.url("/").toString().trimEnd('/'),
            http = testHttp(),
        )
        directClient.complete("SYS", listOf(ChatMessage.User("test")), emptyList(), CallOptions())
        val directReq = server.takeRequest()
        assertEquals("/v1/messages", directReq.path)
        assertEquals("sk-ant-direct", directReq.getHeader("x-api-key"))
        assertNull(directReq.getHeader("Authorization"))
    }

    @Test
    fun openAiCompatClient_azureAiFoundry_sendsApiKeyAndBearerHeaders() = runBlocking {
        assertTrue(OpenAiCompatClient.isAzureEndpoint("https://my-resource.services.ai.azure.com/models"))
        assertTrue(OpenAiCompatClient.isAzureEndpoint("https://my-openai.openai.azure.com/openai/deployments/gpt"))
        assertFalse(OpenAiCompatClient.isAzureEndpoint("https://api.deepseek.com"))

        val jsonResp = JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("role", "assistant").put("content", "Azure Foundry OK")).put("finish_reason", "stop")))
            .put("usage", JSONObject().put("prompt_tokens", 8).put("completion_tokens", 3))
            .toString()
        val sseResp = "data: ${JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject().put("content", "Azure Stream"))))}\n\ndata: [DONE]\n\n"
        val modelsResp = JSONObject().put("data", JSONArray().put(JSONObject().put("id", "gpt-5.4"))).toString()

        server.enqueue(MockResponse().setResponseCode(200).setBody(jsonResp))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sseResp))
        server.enqueue(MockResponse().setResponseCode(200).setBody(modelsResp))
        server.enqueue(MockResponse().setResponseCode(200).setBody(jsonResp))

        val foundryClient = OpenAiCompatClient(
            name = "AzureFoundry",
            baseUrl = "http://my-ai.services.ai.azure.com:${server.port}/models?api-version=2024-05-01-preview",
            apiKey = "azure-secret-key",
            model = "gpt-5.4",
            http = testHttp(),
        )
        val r1 = foundryClient.complete("SYS", listOf(ChatMessage.User("hi")), emptyList(), CallOptions())
        assertEquals("Azure Foundry OK", r1.message.text)
        val req1 = server.takeRequest()
        assertEquals("/models/chat/completions?api-version=2024-05-01-preview", req1.path)
        assertEquals("azure-secret-key", req1.getHeader("api-key"))
        assertEquals("Bearer azure-secret-key", req1.getHeader("Authorization"))

        // Streaming against openai.azure.com
        val azureOpenAi = OpenAiCompatClient(
            name = "AzureOpenAI",
            baseUrl = "http://my-oai.openai.azure.com:${server.port}/openai/v1",
            apiKey = "oai-azure-key",
            model = "gpt-5.4",
            http = testHttp(),
        )
        val streamed = azureOpenAi.complete(
            "SYS",
            listOf(ChatMessage.User("hi")),
            emptyList(),
            CallOptions(onProgress = {}),
        )
        assertEquals("Azure Stream", streamed.message.text)
        val req2 = server.takeRequest()
        assertEquals("/openai/v1/chat/completions", req2.path)
        assertEquals("oai-azure-key", req2.getHeader("api-key"))
        assertEquals("Bearer oai-azure-key", req2.getHeader("Authorization"))

        // /models on Azure
        assertEquals(listOf("gpt-5.4"), azureOpenAi.listModels())
        val req3 = server.takeRequest()
        assertEquals("/openai/v1/models", req3.path)
        assertEquals("oai-azure-key", req3.getHeader("api-key"))
        assertEquals("Bearer oai-azure-key", req3.getHeader("Authorization"))

        // Non-Azure must NOT send api-key header
        val nonAzure = OpenAiCompatClient(
            name = "DeepSeek",
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            apiKey = "ds-key",
            model = "deepseek-chat",
            http = testHttp(),
        )
        nonAzure.complete("SYS", listOf(ChatMessage.User("hi")), emptyList(), CallOptions())
        val req4 = server.takeRequest()
        assertEquals("Bearer ds-key", req4.getHeader("Authorization"))
        assertNull(req4.getHeader("api-key"))
    }

    @Test
    fun openAiCompatClient_bedrockMantle_listsModelsAndStreamsChatCompletions() = runBlocking {
        assertTrue(OpenAiCompatClient.isBedrockMantleEndpoint("https://bedrock-mantle.us-east-1.api.aws/v1"))

        val modelsPayload = JSONObject().put(
            "data",
            JSONArray()
                .put(JSONObject().put("id", "anthropic.claude-opus-5-5"))
                .put(JSONObject().put("id", "qwen.qwen3-coder")),
        ).toString()
        val unsupportedStreamOpts = JSONObject().put(
            "error",
            JSONObject().put("message", "Unknown field: stream_options"),
        ).toString()
        val sseOk = "data: ${JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject().put("content", "Mantle streamed"))))}\n\ndata: [DONE]\n\n"

        server.enqueue(MockResponse().setResponseCode(200).setBody(modelsPayload))
        server.enqueue(MockResponse().setResponseCode(400).setBody(unsupportedStreamOpts))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sseOk))

        // Base URL without /v1 should auto-append /v1 for bedrock-mantle
        val mantle = OpenAiCompatClient(
            name = "BedrockMantle",
            baseUrl = "http://bedrock-mantle.us-east-1.api.aws:${server.port}",
            apiKey = "mantle-token",
            model = "anthropic.claude-opus-5-5",
            backoffMs = emptyList(),
            http = testHttp(),
        )

        val models = mantle.listModels()
        assertEquals(listOf("anthropic.claude-opus-5-5", "qwen.qwen3-coder"), models)
        val modelsReq = server.takeRequest()
        assertEquals("/v1/models", modelsReq.path)
        assertEquals("Bearer mantle-token", modelsReq.getHeader("Authorization"))

        val resp = mantle.complete(
            "SYS",
            listOf(ChatMessage.User("merhaba")),
            emptyList(),
            CallOptions(onProgress = {}),
        )
        assertEquals("Mantle streamed", resp.message.text)

        val streamReq1 = server.takeRequest()
        val streamReq2 = server.takeRequest()
        assertEquals("/v1/chat/completions", streamReq1.path)
        assertEquals("/v1/chat/completions", streamReq2.path)
        assertEquals("text/event-stream", streamReq2.getHeader("Accept"))
        assertTrue(JSONObject(streamReq1.body.readUtf8()).has("stream_options"))
        assertFalse(JSONObject(streamReq2.body.readUtf8()).has("stream_options"))
    }
}
