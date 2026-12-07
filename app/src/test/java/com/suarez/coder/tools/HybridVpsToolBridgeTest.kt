package com.suarez.coder.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentPrompts
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ToolCall
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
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
class HybridVpsToolBridgeTest {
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

    private fun settings(
        mode: ExecutionMode = ExecutionMode.HYBRID_PHONE_VPS,
        url: String = server.url("/").toString().trimEnd('/'),
    ) = Settings(ApplicationProvider.getApplicationContext<Context>()).apply {
        executionMode = mode
        sandboxUrl = url
        sandboxToken = "bridge-test-token"
        githubToken = ""
        lazyToolSchemas = false
    }

    private val bridgeTools = setOf("vps_run_shell", "vps_verify_web_ui", "vps_security_gate")

    @Test
    fun bridgeSpecsOnlyAppearInConfiguredHybridWriterSpecs() {
        val hybrid = ToolRegistry(settings())
        assertTrue(hybrid.specs.map { it.name }.containsAll(bridgeTools))
        assertFalse(hybrid.readOnlySpecs.any { it.name in bridgeTools })
        assertFalse(hybrid.activeSpecs(writer = false).any { it.name in bridgeTools })

        assertFalse(ToolRegistry(settings(ExecutionMode.ZERO_VPS_ACTIONS)).specs.any { it.name in bridgeTools })
        assertFalse(ToolRegistry(settings(ExecutionMode.VPS_PERSISTENT)).specs.any { it.name in bridgeTools })
        assertFalse(ToolRegistry(settings(url = "")).specs.any { it.name in bridgeTools })

        val researcher =
            ToolRegistry(settings()).apply {
                activeBotProfile = BotProfile(name = "ResearcherBot", roleInstruction = "Read only research", readOnly = true)
            }
        assertFalse(researcher.specs.any { it.name in bridgeTools })
        assertFalse(researcher.readOnlySpecs.any { it.name in bridgeTools })
        val forcedReadOnlyAgent = Agent(settings()).apply { forcedReadOnly = true }
        assertFalse(forcedReadOnlyAgent.tools.readOnlySpecs.any { it.name in bridgeTools })
        assertFalse(forcedReadOnlyAgent.tools.activeSpecs(writer = false).any { it.name in bridgeTools })
        assertTrue(bridgeTools.all { it in ToolRegistry.WRITE_TOOLS })
        assertTrue(ToolRegistry.accessError("vps_run_shell", null, readOnly = true, allowOps = false) != null)
    }

    @Test
    fun bridgeCallsUseAuthenticatedV2EndpointsAndForwardToolArguments() =
        runBlocking {
            val cases =
                listOf(
                    Triple(
                        "vps_run_shell",
                        "/v2/jobs/tools/shell",
                        JSONObject()
                            .put("repo", "acme/app")
                            .put("branch", "feat/tool")
                            .put("command", "printf hello")
                            .put("timeoutSec", 25),
                    ),
                    Triple(
                        "vps_verify_web_ui",
                        "/v2/jobs/tools/verify-web-ui",
                        JSONObject()
                            .put("repo", "acme/app")
                            .put("branch", "feat/ui")
                            .put("target", "http://localhost:3000")
                            .put("captureOcr", true),
                    ),
                    Triple(
                        "vps_security_gate",
                        "/v2/jobs/tools/security-gate",
                        JSONObject().put("repo", "acme/app").put("branch", "feat/security"),
                    ),
                )
            cases.forEachIndexed { index, case ->
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"output":"remote-$index"}"""))
                val result = ToolRegistry(settings()).execute(ToolCall("bridge-$index", case.first, case.third))
                assertEquals("remote-$index", result)
                val request: RecordedRequest = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals(case.second, request.path)
                assertEquals("Bearer bridge-test-token", request.getHeader("Authorization"))
                val forwarded = JSONObject(request.body.readUtf8())
                val keys = case.third.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    assertEquals(case.third.opt(key), forwarded.opt(key))
                }
                assertEquals(case.third.length(), forwarded.length())
            }
        }

    @Test
    fun unavailableVpsReturnsGracefulMessageAndDoesNotRunLocalShell() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(503).setBody("runner unavailable"))
            val output =
                ToolRegistry(settings()).execute(
                    ToolCall(
                        "bridge-offline",
                        "vps_run_shell",
                        JSONObject()
                            .put("repo", "acme/app")
                            .put("branch", "feat/offline")
                            .put("command", "echo must-not-run-locally")
                            .put("timeoutSec", 25),
                    ),
                )
            assertTrue(output.contains("unavailable"))
            assertTrue(output.contains("no local shell or fallback was attempted"))
            val request = server.takeRequest()
            assertEquals("/v2/jobs/tools/shell", request.path)
            assertEquals("Bearer bridge-test-token", request.getHeader("Authorization"))
        }

    @Test
    fun successfulHealthRefreshReplacesCachedInstalledTools() =
        runBlocking {
            PersistentVpsRunnerClient.rememberInstalledTools(listOf("stale-tool"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"installedTools":["ktlint","playwright"]}"""))
            val client = PersistentVpsRunnerClient(server.url("/").toString().trimEnd('/'), "bridge-test-token")

            assertEquals(listOf("ktlint", "playwright"), client.refreshInstalledTools())
            assertEquals(listOf("ktlint", "playwright"), PersistentVpsRunnerClient.installedTools())
            assertFalse(PersistentVpsRunnerClient.installedToolsCacheIsStale())
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/v2/jobs/health", request.path)
            assertEquals("Bearer bridge-test-token", request.getHeader("Authorization"))
        }

    @Test
    fun hybridPromptUsesCachedToolkitLineButReadOnlyAndPersistentPromptsHideIt() {
        PersistentVpsRunnerClient.rememberInstalledTools(listOf(" ktlint ", "gh", "ktlint"))
        val hybrid = AgentPrompts(Agent(settings())).header()
        val toolkitLine = PersistentVpsRunnerClient.installedToolkitNote()
        // Deterministik KV-cache öneki: tool listesi ada göre alfabetik sıralanır (gh,ktlint).
        assertEquals("VPS toolkit: gh,ktlint. hints=ktlint,gh", toolkitLine)
        assertTrue(hybrid.contains(toolkitLine))

        val forcedReadOnly = Agent(settings()).apply { forcedReadOnly = true }
        assertFalse(AgentPrompts(forcedReadOnly).header().contains("VPS toolkit:"))

        val botReadOnly =
            Agent(settings()).apply {
                botProfile = BotProfile(name = "ResearcherBot", roleInstruction = "Read only research", readOnly = true)
            }
        assertFalse(AgentPrompts(botReadOnly).header().contains("VPS toolkit:"))
        assertFalse(AgentPrompts(Agent(settings(ExecutionMode.VPS_PERSISTENT))).header().contains("VPS toolkit:"))
    }
}
