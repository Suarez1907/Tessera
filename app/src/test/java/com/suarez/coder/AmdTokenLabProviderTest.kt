package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.cost.FreeTierPoolRouter
import com.suarez.coder.cost.Pricing
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.AmdTokenLabProvider
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.CredentialPoolManager
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.llm.RoleBindingResolver
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AmdTokenLabProviderTest {

    private lateinit var server: MockWebServer
    private lateinit var settings: Settings

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        CredentialPoolManager.clear()
        AmdTokenLabProvider.clearCache()
        settings = Settings(ApplicationProvider.getApplicationContext()).apply {
            amdTokenLabBaseUrl = server.url("/v1").toString()
            amdTokenLabKey = "amd-key-one, amd-key-two"
            amdTokenLabModel = "DeepSeek-V4.1-Flash"
            amdTokenLabCatalog = emptyList()
            amdTokenLabCatalogAt = 0L
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialPoolManager.clear()
        AmdTokenLabProvider.clearCache()
    }

    @Test
    fun `default base url curated models and settings persistence`() {
        val fresh = Settings(ApplicationProvider.getApplicationContext()).apply {
            amdTokenLabBaseUrl = ""
        }
        assertEquals("AMD Token Lab", Provider.AMD_TOKENLAB.label)
        assertEquals("https://api.tokenlab.amd.com/v1", AmdTokenLabProvider.DEFAULT_BASE_URL)
        assertEquals("DeepSeek-V4.1-Flash", AmdTokenLabProvider.DEFAULT_MODEL)
        assertTrue(AmdTokenLabProvider.CURATED_MODELS.contains("DeepSeek-V4.1-Flash"))
        assertTrue(AmdTokenLabProvider.CURATED_MODELS.contains("Gemma-4-31B-IT"))
        assertEquals("https://api.tokenlab.amd.com/v1", AmdTokenLabProvider.normalizeBaseUrl("   "))
        assertEquals("https://custom.amd.local/v1", AmdTokenLabProvider.normalizeBaseUrl("https://custom.amd.local/v1/"))
        assertEquals(AmdTokenLabProvider.DEFAULT_BASE_URL, fresh.amdTokenLabBaseUrl)
        assertEquals(AmdTokenLabProvider.DEFAULT_BASE_URL, RoleBindingResolver.defaultBaseUrl(Provider.AMD_TOKENLAB))
    }

    @Test
    fun `429 retry-after triggers cooldown and rotates backup key`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "90")
                .setBody("""{"error":{"message":"rate limit"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"finish_reason":"stop","message":{"content":"OK_AMD_ROTATED"}}],"usage":{"prompt_tokens":10,"completion_tokens":2}}"""),
        )

        val client = AmdTokenLabProvider.buildClient(settings, backoffMs = emptyList())
        val response = client.complete(
            system = "Test",
            history = listOf(ChatMessage.User("ping")),
            tools = emptyList(),
        )
        assertEquals("OK_AMD_ROTATED", response.message.text)
        assertEquals(2, server.requestCount)

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertEquals("Bearer amd-key-one", req1.getHeader("Authorization"))
        assertEquals("Bearer amd-key-two", req2.getHeader("Authorization"))
        assertEquals(1, CredentialPoolManager.healthyCount(Provider.AMD_TOKENLAB, settings.amdTokenLabKey))
    }

    @Test
    fun `live models catalog fetches on IO caches within 15m TTL and falls back to curated when empty`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"Gemma-4-31B-IT"},{"id":"DeepSeek-V4.1-Flash"}]}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"Qwen3-Coder-30B-A3B"}]}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[]}"""),
        )

        val first = AmdTokenLabProvider.fetchModels(settings, forceRefresh = false, nowMs = 10_000L, backoffMs = emptyList())
        assertEquals(listOf("DeepSeek-V4.1-Flash", "Gemma-4-31B-IT"), first)

        // Cached hit within 15m TTL does not consume second response
        val cached = AmdTokenLabProvider.fetchModels(settings, forceRefresh = false, nowMs = 20_000L, backoffMs = emptyList())
        assertEquals(first, cached)
        assertEquals(1, server.requestCount)

        // Forced refresh hits server again
        val refreshed = AmdTokenLabProvider.fetchModels(settings, forceRefresh = true, nowMs = 25_000L, backoffMs = emptyList())
        assertEquals(listOf("Qwen3-Coder-30B-A3B"), refreshed)
        assertEquals(2, server.requestCount)

        // Empty API list falls back to curated models
        val fallback = AmdTokenLabProvider.fetchModels(settings, forceRefresh = true, nowMs = 30_000L, backoffMs = emptyList())
        assertEquals(AmdTokenLabProvider.CURATED_MODELS, fallback)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `sse streaming tool calls and progress work on amd token lab client`() = runBlocking {
        val sseBody = listOf(
            """data: {"choices":[{"delta":{"content":"Merhaba AMD "}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_amd_1","function":{"name":"github_read_file","arguments":"{\"path\":\"Main.kt\"}"}}]}}]}""",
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
        val client = AmdTokenLabProvider.buildClient(settings, backoffMs = emptyList())
        val resp = client.complete(
            system = "Sys",
            history = listOf(ChatMessage.User("read")),
            tools = emptyList(),
            options = CallOptions(onProgress = { sawProgress = true }),
        )
        assertTrue(sawProgress)
        assertEquals("Merhaba AMD ", resp.message.text)
        assertEquals(1, resp.message.toolCalls.size)
        assertEquals("github_read_file", resp.message.toolCalls.first().name)
        assertEquals("Main.kt", resp.message.toolCalls.first().args.optString("path"))
    }

    @Test
    fun `free tier routing pricing and preset normalization work for amd token lab`() {
        val price = Pricing.defaultFor("amd_tokenlab/DeepSeek-V4.1-Flash")
        assertEquals(0.0, price.input, 1e-9)
        assertEquals(0.0, price.output, 1e-9)
        assertTrue(Pricing.isFreeModel("amd_tokenlab/DeepSeek-V4.1-Flash", price))
        assertTrue(RoleBindingResolver.isFreeEndpoint(settings, Provider.AMD_TOKENLAB, "DeepSeek-V4.1-Flash"))
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier("AMD_TOKENLAB", "Gemma-4-31B-IT"))

        val p1 = ModelPresetRegistry.resolve("amd_tokenlab/DeepSeek-V4.1-Flash")
        assertEquals("deepseek/deepseek-v4.1-flash", p1.id)
        val p2 = ModelPresetRegistry.resolve("tokenlab/Gemma-4-31B-IT")
        assertTrue(p2.contextWindow >= 131_072)
        val p3 = ModelPresetRegistry.defaultAmdTokenLabPreset("amd_tokenlab/custom-model")
        assertTrue(p3.contextWindow >= 131_072)
    }

    @Test
    fun `testConnection reports success and missing key clearly`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"finish_reason":"stop","message":{"content":"OK"}}],"usage":{"prompt_tokens":5,"completion_tokens":1}}"""),
        )
        val okMsg = AmdTokenLabProvider.testConnection(settings)
        assertTrue(okMsg.startsWith("✓ AMD Token Lab (DeepSeek-V4.1-Flash):"))

        settings.amdTokenLabKey = ""
        val missingMsg = AmdTokenLabProvider.testConnection(settings)
        assertTrue(missingMsg.startsWith("✗ AMD Token Lab:"))
    }
}
