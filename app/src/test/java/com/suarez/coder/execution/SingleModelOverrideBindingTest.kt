package com.suarez.coder.execution

import com.suarez.coder.ui.buildVpsCreateJobRequest
import com.suarez.coder.ui.send
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.RoleRoutingMatrix
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.selectArchitect
import com.suarez.coder.ui.selectEditor
import com.suarez.coder.ui.selectSingle
import com.suarez.coder.ui.setArchitectMode
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SingleModelOverrideBindingTest {
    private val servers = ArrayList<MockWebServer>()

    @After
    fun tearDown() {
        ChatViewModel.testPersistentRunnerFactoryOverride = null
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
    }

    private fun app(): Application = ApplicationProvider.getApplicationContext()

    private fun createVm(): ChatViewModel =
        ChatViewModel(app()).apply {
            settings.roleRoutingMatrix = RoleRoutingMatrix()
            settings.architectMode = false
            settings.geminiKey = "gem-key"
            settings.awsBedrockKey = "bedrock-key"
            settings.awsBedrockBaseUrl = "https://bedrock-mantle.us-east-1.api.aws/v1"
            settings.defaultRepo = "Suarez1907/Tessera"
            settings.defaultBranch = "main"
            settings.tier0Classify = false
            settings.tier0Redact = false
            settings.specApproval = false
            settings.smartRouting = false
            settings.pipelining = false
            settings.quickCheck = false
            settings.useDecision1 = false
            settings.modelPresetsEnabled = false
            settings.contextualRouting = false
            settings.similarTasks = false
            settings.docsLookup = false
            settings.repoMapForArchitect = false
            messages.clear()
            refreshSettings()
        }

    private fun pump(stopWhen: () -> Boolean) {
        var ticks = 0
        while (!stopWhen() && ticks++ < 400) {
            Thread.sleep(10)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun tekModelSelectBindsImplementerWorkerAndPlannerToSelectedModelWithoutFakeArchitectLock() {
        val vm = createVm()
        val chosen = ModelRef(Provider.AWS_BEDROCK, "global.amazon.ergo-1.0")
        vm.selectSingle(chosen)
        vm.settings.budgetUsd = 2.5

        val req =
            vm.buildVpsCreateJobRequest(
                a = vm.agent,
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                prompt = "Tek model test",
            )

        val byRole = req.modelBindings.associateBy { it.role }
        assertEquals(2.5, req.maxBudgetUsd, 0.0)
        assertEquals(2.5, PersistentVpsRunnerClient("https://example.com").buildCreateJobPayload(req).getDouble("maxBudgetUsd"), 0.0)
        assertEquals("global.amazon.ergo-1.0", byRole.getValue("implementer").model)
        assertEquals("AWS_BEDROCK", byRole.getValue("implementer").provider)
        assertEquals("bedrock-key", byRole.getValue("implementer").apiKey)
        assertEquals("global.amazon.ergo-1.0", byRole.getValue("worker").model)
        assertEquals("AWS_BEDROCK", byRole.getValue("worker").provider)
        assertEquals("global.amazon.ergo-1.0", byRole.getValue("planner").model)
        assertEquals("AWS_BEDROCK", byRole.getValue("planner").provider)
        assertEquals("global.amazon.ergo-1.0", byRole.getValue("agent").model)

        assertEquals("", req.redLines.lockedArchitectModel)
        assertFalse(req.redLines.allowAutoMerge)
        assertTrue(req.redLines.blockMain)
        assertFalse(byRole.getValue("architect").locked)
        assertFalse(
            "critic must not be overwritten with single-model override",
            byRole.getValue("critic").model == "global.amazon.ergo-1.0",
        )
    }

    @Test
    fun singleModelOverrideRespectsExplicitlyLockedRolesAndLockedArchitect() {
        val vm = createVm()
        vm.settings.anthropicKey = "ant-key"
        vm.settings.deepseekKey = "ds-key"
        vm.settings.setRoleBinding(
            AgentRole.ARCHITECT,
            RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-4-6", locked = true),
        )
        vm.settings.setRoleBinding(
            AgentRole.PLANNER,
            RoleEndpointBinding(Provider.DEEPSEEK, "deepseek-reasoner", locked = true),
        )
        vm.selectSingle(ModelRef(Provider.AWS_BEDROCK, "global.amazon.ergo-1.0"))

        val req =
            vm.buildVpsCreateJobRequest(
                a = vm.agent,
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                prompt = "Locked roles test",
            )
        val byRole = req.modelBindings.associateBy { it.role }
        // Unlocked implementer/worker follows Tek Model override
        assertEquals("global.amazon.ergo-1.0", byRole.getValue("implementer").model)
        assertEquals("global.amazon.ergo-1.0", byRole.getValue("worker").model)
        // Explicitly locked PLANNER and ARCHITECT are never overwritten
        assertEquals("deepseek-reasoner", byRole.getValue("planner").model)
        assertTrue(byRole.getValue("planner").locked)
        assertEquals("claude-opus-4-6", byRole.getValue("architect").model)
        assertTrue(byRole.getValue("architect").locked)
        assertEquals("anthropic/claude-opus-4-6", req.redLines.lockedArchitectModel)
    }

    @Test
    fun architectModePreservesSeparateRolesAndArchitectLock() {
        val vm = createVm()
        vm.setArchitectMode(true)
        vm.selectArchitect(ModelRef(Provider.GEMINI, "gemini-4-neon"))
        vm.selectEditor(ModelRef(Provider.DEEPSEEK, "deepseek-chat"))

        val req =
            vm.buildVpsCreateJobRequest(
                a = vm.agent,
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                prompt = "Architect mode test",
            )
        val byRole = req.modelBindings.associateBy { it.role }
        assertEquals("deepseek-chat", byRole.getValue("implementer").model)
        assertEquals("gemini-4-neon", byRole.getValue("architect").model)
        assertEquals("gemini/gemini-4-neon", req.redLines.lockedArchitectModel)
    }

    @Test
    fun sendInVpsPersistentWithTekModelPostsSingleModelBindingsOverHttp() {
        val postedPayloads = CopyOnWriteArrayList<String>()
        val server =
            MockWebServer().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val p = request.path.orEmpty()
                            return when {
                                p == "/health" -> {
                                    MockResponse().setResponseCode(200).setBody("""{"ok":true,"persistent_runner":true}""")
                                }

                                p == "/v2/jobs/health" -> {
                                    MockResponse().setResponseCode(200).setBody("""{"ok":true,"installedTools":[]}""")
                                }

                                p == "/v2/jobs" && request.method == "POST" -> {
                                    postedPayloads += request.body.readUtf8()
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody("""{"jobId":"job-tek-1","status":"queued","branch":"fix/tek-1"}""")
                                }

                                p == "/v2/jobs/job-tek-1/events" -> {
                                    val terminal =
                                        JSONObject()
                                            .put("type", "completed")
                                            .put("terminal", true)
                                            .put("message", "Tamamlandı")
                                            .put("model", "global.amazon.ergo-1.0")
                                            .put("inputTokens", 1_000L)
                                            .put("outputTokens", 200L)
                                            .put("estimatedUsd", 0.0016)
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setHeader("Content-Type", "text/event-stream")
                                        .setBody("id: 1\nevent: completed\ndata: $terminal\n\n")
                                }

                                else -> {
                                    MockResponse().setResponseCode(200).setBody("""{"events":[]}""")
                                }
                            }
                        }
                    }
                start()
            }
        servers += server
        ChatViewModel.testPersistentRunnerFactoryOverride = { baseUrl, token ->
            PersistentVpsRunnerClient(baseUrl, token, http = OkHttpClient(), maxReconnectAttempts = 1, reconnectBackoffMs = 5L)
        }

        val vm =
            createVm().apply {
                settings.executionMode = ExecutionMode.VPS_PERSISTENT
                settings.sandboxUrl = server.url("/").toString().trimEnd('/')
                settings.sandboxToken = "tok-tek-test"
                selectSingle(ModelRef(Provider.AWS_BEDROCK, "global.amazon.ergo-1.0"))
            }

        vm.send("Ergo modeli ile düzelt")
        pump { !vm.running && vm.messages.any { it is ChatMessage.Assistant } }

        assertEquals(1, postedPayloads.size)
        val payload = JSONObject(postedPayloads.single())
        assertFalse(payload.getJSONObject("redLines").getBoolean("allowAutoMerge"))
        assertFalse(payload.getJSONObject("redLines").has("lockedArchitectModel"))
        val arr = payload.getJSONArray("modelBindings")
        val roles =
            (0 until arr.length()).associate { i ->
                val o = arr.getJSONObject(i)
                o.getString("role") to o.getString("model")
            }
        assertEquals("global.amazon.ergo-1.0", roles["implementer"])
        assertEquals("global.amazon.ergo-1.0", roles["worker"])
        assertEquals("global.amazon.ergo-1.0", roles["planner"])
    }
}
