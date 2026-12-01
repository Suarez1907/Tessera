package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.CredentialPoolManager
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.llm.NvidiaNimProvider
import com.suarez.coder.llm.OpenAiCompatClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NvidiaNimProviderTest {

    private lateinit var server: MockWebServer
    private lateinit var settings: Settings

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        CredentialPoolManager.clear()
        NvidiaNimProvider.clearCache()
        settings = Settings(ApplicationProvider.getApplicationContext()).apply {
            nvidiaNimBaseUrl = server.url("/v1").toString()
            nvidiaNimKey = "nvapi-key-one, nvapi-key-two"
            nvidiaNimModel = "nvidia/llama-3.3-nemotron-super-49b-v1.5"
            nvidiaNimCatalog = emptyList()
            nvidiaNimCatalogAt = 0L
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialPoolManager.clear()
        NvidiaNimProvider.clearCache()
    }

    @Test
    fun `default base url and nvapi prefix validation`() {
        val fresh = Settings(ApplicationProvider.getApplicationContext()).apply {
            nvidiaNimBaseUrl = ""
        }
        assertEquals("https://integrate.api.nvidia.com/v1", NvidiaNimProvider.DEFAULT_BASE_URL)
        assertTrue(NvidiaNimProvider.isNvapiKey("nvapi-abc123"))
        assertFalse(NvidiaNimProvider.isNvapiKey("sk-invalid"))
        assertTrue(NvidiaNimProvider.hasValidNvapiKey("sk-other, nvapi-real"))
        assertEquals("https://integrate.api.nvidia.com/v1", NvidiaNimProvider.normalizeBaseUrl("   "))
        assertEquals("https://custom.nim.local/v1", NvidiaNimProvider.normalizeBaseUrl("https://custom.nim.local/v1/"))
        assertEquals(NvidiaNimProvider.DEFAULT_BASE_URL, fresh.nvidiaNimBaseUrl)
    }

    @Test
    fun `429 retry-after triggers cooldown and rotates nvapi backup key`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "90")
                .setBody("""{"error":{"message":"rate limit"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"finish_reason":"stop","message":{"content":"OK_ROTATED"}}],"usage":{"prompt_tokens":10,"completion_tokens":2}}"""),
        )

        val client = NvidiaNimProvider.buildClient(settings, backoffMs = emptyList())
        val response = client.complete(
            system = "Test",
            history = listOf(ChatMessage.User("ping")),
            tools = emptyList(),
        )
        assertEquals("OK_ROTATED", response.message.text)
        assertEquals(2, server.requestCount)

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertEquals("Bearer nvapi-key-one", req1.getHeader("Authorization"))
        assertEquals("Bearer nvapi-key-two", req2.getHeader("Authorization"))
        assertEquals(1, CredentialPoolManager.healthyCount(Provider.NVIDIA_NIM, settings.nvidiaNimKey))
    }

    @Test
    fun `live models catalog fetches on IO and caches within TTL`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"qwen/qwen3-coder-480b-a35b-instruct"},{"id":"nvidia/llama-3.3-nemotron-super-49b-v1.5"}]}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"meta/llama-3.3-70b-instruct"}]}"""),
        )

        val first = NvidiaNimProvider.fetchModels(settings, forceRefresh = false, nowMs = 10_000L, backoffMs = emptyList())
        assertEquals(
            listOf("nvidia/llama-3.3-nemotron-super-49b-v1.5", "qwen/qwen3-coder-480b-a35b-instruct"),
            first,
        )
        // Cached hit does not consume second response
        val cached = NvidiaNimProvider.fetchModels(settings, forceRefresh = false, nowMs = 20_000L, backoffMs = emptyList())
        assertEquals(first, cached)
        assertEquals(1, server.requestCount)

        // Forced refresh hits server again
        val refreshed = NvidiaNimProvider.fetchModels(settings, forceRefresh = true, nowMs = 25_000L, backoffMs = emptyList())
        assertEquals(listOf("meta/llama-3.3-70b-instruct"), refreshed)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `sse streaming tool calls and progress work on nvidia nim client`() = runBlocking {
        val sseBody = listOf(
            """data: {"choices":[{"delta":{"content":"Merhaba "}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_nim_1","function":{"name":"github_read_file","arguments":"{\"path\":\"A.kt\"}"}}]}}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":20,"completion_tokens":8}}""",
            "data: [DONE]",
        ).joinToString("\n") + "\n"

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(sseBody),
        )

        var sawProgress = false
        val client = NvidiaNimProvider.buildClient(settings, backoffMs = emptyList())
        val resp = client.complete(
            system = "Sys",
            history = listOf(ChatMessage.User("read")),
            tools = emptyList(),
            options = CallOptions(onProgress = { sawProgress = true }),
        )
        assertTrue(sawProgress)
        assertEquals("Merhaba ", resp.message.text)
        assertEquals(1, resp.message.toolCalls.size)
        assertEquals("github_read_file", resp.message.toolCalls.first().name)
        assertEquals("A.kt", resp.message.toolCalls.first().args.optString("path"))
    }

    @Test
    fun `model preset registry normalizes nvidia nim prefixes`() {
        val p1 = ModelPresetRegistry.resolve("nvidia_nim/nvidia/llama-3.3-nemotron-super-49b-v1.5")
        assertEquals("nvidia/nemotron-3-ultra", p1.id)
        val p2 = ModelPresetRegistry.resolve("nim/meta/llama-3.3-70b-instruct")
        assertEquals("meta-llama/llama-3.3-70b-instruct", p2.id)
        val p3 = ModelPresetRegistry.defaultNvidiaNimPreset("nvidia/nemotron-custom-next")
        assertTrue(p3.contextWindow >= 131_072)
    }
}
