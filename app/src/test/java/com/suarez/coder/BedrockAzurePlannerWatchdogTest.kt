package com.suarez.coder

import com.suarez.coder.ui.hasActiveRunForTest
import com.suarez.coder.ui.launchRunForTest
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.agent.WatchdogStagnationException
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.RoleRoutingMatrix
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.AnthropicClient
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelFamily
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.modelOptionsFor
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BedrockAzurePlannerWatchdogTest {

    private fun freshSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return Settings(ctx).apply {
            roleRoutingMatrix = RoleRoutingMatrix()
            geminiKey = ""
            deepseekKey = ""
            awsBedrockKey = ""
            azureAiKey = ""
            architectModel = "gemini/gemini-2.5-pro"
            awsBedrockRegion = "us-east-1"
            awsBedrockBaseUrl = RoleBindingResolver.BEDROCK_MANTLE_DEFAULT_URL
            awsBedrockModel = "anthropic.claude-sonnet-4-6"
            azureAiBaseUrl = RoleBindingResolver.AZURE_AI_DEFAULT_URL
            azureAiModel = "gpt-5.4"
        }
    }

    @Test
    fun `settings and RoleBindingResolver support AWS_BEDROCK and AZURE_AI defaults`() {
        val s = freshSettings()
        assertEquals(RoleBindingResolver.BEDROCK_MANTLE_DEFAULT_URL, s.baseUrlFor(Provider.AWS_BEDROCK))
        assertEquals(RoleBindingResolver.AZURE_AI_DEFAULT_URL, s.baseUrlFor(Provider.AZURE_AI))
        assertEquals(RoleBindingResolver.BEDROCK_MANTLE_DEFAULT_URL, RoleBindingResolver.defaultBaseUrl(Provider.AWS_BEDROCK))
        assertEquals(RoleBindingResolver.AZURE_AI_DEFAULT_URL, RoleBindingResolver.defaultBaseUrl(Provider.AZURE_AI))

        s.awsBedrockKey = "br-token-1"
        s.azureAiKey = "az-key-1"
        s.setModelFor(Provider.AWS_BEDROCK, "deepseek.r1-v1:0")
        s.setModelFor(Provider.AZURE_AI, "gpt-5.4-pro")

        assertEquals("br-token-1", s.keyFor(Provider.AWS_BEDROCK))
        assertEquals("az-key-1", s.keyFor(Provider.AZURE_AI))
        assertEquals("deepseek.r1-v1:0", s.modelFor(Provider.AWS_BEDROCK))
        assertEquals("gpt-5.4-pro", s.modelFor(Provider.AZURE_AI))
    }

    @Test
    fun `AWS_BEDROCK routes Claude to bedrock-runtime anthropic endpoint and non-Claude to Mantle`() {
        val s = freshSettings().apply {
            awsBedrockKey = "bedrock-bearer-tok"
            awsBedrockRegion = "eu-central-1"
            awsBedrockBaseUrl = "https://bedrock-mantle.eu-central-1.api.aws/v1"
        }

        assertEquals(
            "https://bedrock-runtime.eu-central-1.amazonaws.com/anthropic",
            RoleBindingResolver.bedrockAnthropicBaseUrl(s.awsBedrockBaseUrl, s.awsBedrockRegion),
        )

        val claudeClient = RoleBindingResolver.buildClient(s, ModelRef(Provider.AWS_BEDROCK, "anthropic.claude-sonnet-4-6"))
        assertTrue("Claude on Bedrock must use AnthropicClient", claudeClient is AnthropicClient)

        val mantleClient = RoleBindingResolver.buildClient(s, ModelRef(Provider.AWS_BEDROCK, "deepseek.r1-v1:0"))
        assertTrue("Non-Claude on Bedrock must use OpenAiCompatClient", mantleClient is OpenAiCompatClient)
    }

    @Test
    fun `AZURE_AI client sends both api-key and Authorization Bearer headers`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val body = JSONObject()
                .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("role", "assistant").put("content", "Azure OK")).put("finish_reason", "stop")))
                .put("usage", JSONObject().put("prompt_tokens", 5).put("completion_tokens", 2))
                .toString()
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))

            val s = freshSettings().apply {
                azureAiKey = "az-secret-99"
                azureAiBaseUrl = server.url("/openai/v1").toString().trimEnd('/')
                azureAiModel = "gpt-5.4"
            }
            val client = RoleBindingResolver.buildClient(s, ModelRef(Provider.AZURE_AI, "gpt-5.4"))
            assertTrue(client is OpenAiCompatClient)
            val resp = client.complete("SYS", listOf(ChatMessage.User("selam")), emptyList(), CallOptions())
            assertEquals("Azure OK", resp.message.text)

            val req = server.takeRequest()
            assertEquals("/openai/v1/chat/completions", req.path)
            assertEquals("az-secret-99", req.getHeader("api-key"))
            assertEquals("Bearer az-secret-99", req.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `PLANNER role defaults to gemini-4-neon while respecting explicit bindings`() {
        val s = freshSettings()
        val resolvedDefault = RoleBindingResolver.resolve(s, AgentRole.PLANNER)
        assertEquals(Provider.GEMINI, resolvedDefault.ref.provider)
        assertEquals("gemini-4-neon", resolvedDefault.ref.model)
        assertEquals("gemini/gemini-4-neon", Agent(s).plannerRef().key)

        s.setRoleBinding(AgentRole.PLANNER, RoleEndpointBinding(Provider.AWS_BEDROCK, "anthropic.claude-sonnet-4-6", locked = true))
        val resolvedExplicit = RoleBindingResolver.resolve(s, AgentRole.PLANNER)
        assertEquals(Provider.AWS_BEDROCK, resolvedExplicit.ref.provider)
        assertEquals("anthropic.claude-sonnet-4-6", resolvedExplicit.ref.model)
    }

    @Test
    fun `ModelPresetRegistry resolves AWS Bedrock and Azure AI model IDs`() {
        val bedrockClaude = ModelPresetRegistry.resolve("aws_bedrock/us.anthropic.claude-sonnet-4-6-v1:0")
        assertEquals(ModelFamily.ANTHROPIC, bedrockClaude.family)
        assertTrue(ModelPresetRegistry.supportsThinking("aws_bedrock/anthropic.claude-opus-4-6"))

        val bedrockDeepSeek = ModelPresetRegistry.resolve("bedrock/deepseek.r1-v1:0")
        assertEquals(ModelFamily.DEEPSEEK, bedrockDeepSeek.family)

        val azureGpt = ModelPresetRegistry.resolve("azure_ai/gpt-5.4")
        assertEquals(ModelFamily.OPENAI, azureGpt.family)

        val azureO3 = ModelPresetRegistry.resolve("azure/o3")
        assertEquals(ModelFamily.OPENAI, azureO3.family)
        assertTrue(ModelPresetRegistry.supportsThinking("azure_ai/o3"))
    }

    @Test
    fun `ExecutionWatchdog uses 180s idle timeout for write-patch-gradle tools and keeps 60s for LLM streams`() {
        assertEquals(60_000L, ExecutionWatchdog.STREAM_IDLE_TIMEOUT_MS)
        assertEquals(180_000L, ExecutionWatchdog.HEAVY_TOOL_IDLE_TIMEOUT_MS)

        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("github_write_files"))
        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("patch_file"))
        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("build_apk"))
        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("lint"))
        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("ci_wait"))
        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("run_gradle"))
        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("custom_exec", """{"cmd":"./gradlew testDebugUnitTest"}"""))

        assertEquals(60_000L, ExecutionWatchdog.idleTimeoutForTool("github_read_file"))
        assertEquals(60_000L, ExecutionWatchdog.idleTimeoutForTool("web_search"))
    }

    @Test
    fun `ChatViewModel clears running lock and active job after WatchdogStagnationException so same chat accepts new message`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = ChatViewModel(app)
        val firstSessionId = vm.currentSessionId

        val job = vm.launchRunForTest { _, _ ->
            throw WatchdogStagnationException(
                summary3Lines = "Watchdog Durdurdu: 6 dk boyunca gerçek ilerleme yok.\nKök neden: test stagnation.\nKorunan temiz iş: A.kt.",
                stagnantMs = 360_000L,
            )
        }
        assertNotNull(job)
        // Wait for coroutine completion on main looper
        repeat(40) {
            Shadows.shadowOf(app.mainLooper).idle()
            if (job?.isCompleted == true) return@repeat
            delay(10)
        }
        Shadows.shadowOf(app.mainLooper).idle()

        assertEquals(firstSessionId, vm.currentSessionId)
        assertFalse("running must be false after WatchdogStagnationException", vm.running)
        assertFalse("active run must be removed after WatchdogStagnationException", vm.hasActiveRunForTest(firstSessionId))
        assertTrue(vm.runError.orEmpty().contains("Watchdog Durdurdu"))

        // Same chat must be able to launch another message cleanly
        var secondRan = false
        val job2 = vm.launchRunForTest { work, _ ->
            secondRan = true
            work += ChatMessage.Assistant("İkinci mesaj çalıştı")
        }
        repeat(40) {
            Shadows.shadowOf(app.mainLooper).idle()
            if (job2?.isCompleted == true) return@repeat
            delay(10)
        }
        Shadows.shadowOf(app.mainLooper).idle()

        assertTrue("Second message in same chat must execute after stagnation", secondRan)
        assertFalse(vm.running)
        assertFalse(vm.hasActiveRunForTest(firstSessionId))
    }

    @Test
    fun `ChatViewModel exposes AWS_BEDROCK and AZURE_AI models in modelOptionsFor`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = ChatViewModel(app)
        val bedrockModels = vm.modelOptionsFor(Provider.AWS_BEDROCK)
        val azureModels = vm.modelOptionsFor(Provider.AZURE_AI)
        val geminiModels = vm.modelOptionsFor(Provider.GEMINI)

        assertTrue(bedrockModels.contains("anthropic.claude-sonnet-4-6"))
        assertTrue(azureModels.contains("gpt-5.4"))
        assertTrue(geminiModels.contains("gemini-4-neon"))
    }

    @Test
    fun `SettingsScreen includes LazyColumn RoleRoutingPage, ModalBottomSheet ModelPicker, opaque transitions and 96dp dock spacing`() {
        val candidates = listOf(
            File("src/main/java/com/suarez/coder/ui/SettingsScreen.kt"),
            File("app/src/main/java/com/suarez/coder/ui/SettingsScreen.kt"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("SettingsScreen.kt should exist", file)
        val src = file!!.readText()

        assertTrue(src.contains("private fun ModelPickerBottomSheet"))
        assertTrue(src.contains("ModalBottomSheet("))
        assertTrue(src.contains("private fun RoleBindingAccordionCard"))
        assertTrue(src.contains("AnimatedVisibility(visible = expanded)"))
        assertTrue(src.contains("LazyColumn("))
        assertTrue(src.contains("val opaquePageBg"))
        assertTrue(src.contains("96.dp"))
        assertTrue(src.contains("Provider.AWS_BEDROCK"))
        assertTrue(src.contains("Provider.AZURE_AI"))
    }
}
