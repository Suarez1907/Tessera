package com.suarez.coder.llm

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.mesh.MicroConsultChannel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThinkingModelFloorAndRetryTest {

    private val thinkingModels = listOf(
        "gemini-4-hydrogen",
        "gemini-4-neon",
        "deepseek/deepseek-v4-pro",
        "deepseek/deepseek-v4.1-flash",
        "qwen4-max",
        "anthropic/claude-opus-4.6",
        "anthropic/claude-sonnet-4.6",
    )

    @Test
    fun outputDietAndMicroConsultNeverDropBelow8192OnThinkingModels() {
        for (model in thinkingModels) {
            assertTrue("Expected supportsThinking=true for $model", ModelPresetRegistry.supportsThinking(model))
            val plan = OutputDietController.plan(
                difficulty = OutputDietController.Difficulty.SIMPLE,
                targetLines = 10,
                defaultMaxTokens = 4_096,
                manualThinkingOverride = "low",
                modelId = model,
            )
            assertTrue(
                "OutputDietController dropped below 8192 for $model: ${plan.maxOutputTokens}",
                plan.maxOutputTokens >= 8_192,
            )
            val mcCap = MicroConsultChannel.resolveMaxOutputTokens(model, requested = 320)
            assertTrue("MicroConsultChannel dropped below 8192 for $model: $mcCap", (mcCap ?: 0) >= 8_192)
            val expanded = OutputDietController.expandOnLengthTruncation(
                currentMaxTokens = 4_096,
                truncated = true,
                alreadyExpanded = false,
                hardCeiling = 65_536,
                modelId = model,
            )
            assertTrue("Truncation retry must be >= 16384 for $model, got $expanded", (expanded ?: 0) >= 16_384)
        }
    }

    @Test
    fun openAiCompatEnforces8192FloorAndRetriesLengthWithAtLeast16384() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val truncatedBody = JSONObject()
                .put("choices", JSONArray().put(JSONObject().put("finish_reason", "length").put("message", JSONObject().put("content", "yarim"))))
                .put("usage", JSONObject().put("prompt_tokens", 12).put("completion_tokens", 8192))
                .toString()
            val okBody = JSONObject()
                .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", "tamam"))))
                .put("usage", JSONObject().put("prompt_tokens", 12).put("completion_tokens", 200))
                .toString()
            server.enqueue(MockResponse().setResponseCode(200).setBody(truncatedBody))
            server.enqueue(MockResponse().setResponseCode(200).setBody(okBody))

            val client = OpenAiCompatClient(
                name = "DeepSeek",
                baseUrl = server.url("/").toString().trimEnd('/'),
                apiKey = "k",
                model = "deepseek/deepseek-v4-pro",
                reasoning = true,
            )
            val resp = client.complete("SYS", listOf(ChatMessage.User("kisa yaz")), emptyList(), CallOptions(maxOutputTokens = 600))
            assertFalse(resp.truncated)
            assertEquals("tamam", resp.message.text)

            val req1 = JSONObject(server.takeRequest().body.readUtf8())
            val req2 = JSONObject(server.takeRequest().body.readUtf8())
            assertTrue("First call must send >= 8192 max_tokens, got ${req1.getInt("max_tokens")}", req1.getInt("max_tokens") >= 8_192)
            assertTrue("Retry call must send >= 16384 max_tokens, got ${req2.getInt("max_tokens")}", req2.getInt("max_tokens") >= 16_384)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun agentCallModelEnforces8192FloorEvenWithLowMaxOutAndOutputDiet() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    JSONObject()
                        .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", "ok"))))
                        .put("usage", JSONObject().put("prompt_tokens", 10).put("completion_tokens", 5))
                        .toString(),
                ),
            )
            val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
            val settings = Settings(ctx).apply {
                deepseekKey = "k"
                deepseekBaseUrl = server.url("/").toString().trimEnd('/')
                provider = Provider.DEEPSEEK
                outputDietEnabled = true
                maxOutAgent = 600
                maxOutEditor = 640
                maxOutArchitect = 600
            }
            val agent = Agent(settings)
            val ui = object : AgentUi {
                override fun update() {}
                override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
            }
            val history = mutableListOf<ChatMessage>()
            agent.callModel(
                history = history,
                messages = listOf(ChatMessage.User("cevapla")),
                ref = ModelRef(Provider.DEEPSEEK, "deepseek/deepseek-v4.1-flash"),
                role = "architect",
                system = "Kisa yanit ver.",
                toolSpecs = emptyList(),
                ui = ui,
                useCache = false,
                maxOut = 600,
                thinking = "high",
            )
            val req = JSONObject(server.takeRequest().body.readUtf8())
            assertTrue("Agent sent max_tokens < 8192: ${req.getInt("max_tokens")}", req.getInt("max_tokens") >= 8_192)
        } finally {
            server.shutdown()
        }
    }
}
