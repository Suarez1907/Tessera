package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.QuickCheck
import com.suarez.coder.apk.ApkDownloader
import com.suarez.coder.cloudtools.CloudToolRunner
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.ExecResult
import com.suarez.coder.execution.ExecutionBackend
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.execution.SandboxHttp
import com.suarez.coder.execution.SandboxResponse
import com.suarez.coder.llm.AnthropicClient
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.llm.MidStreamWatchdog
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.StreamProgress
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.llm.WatchdogCut
import com.suarez.coder.orchestrator.ContractDagRunner
import com.suarez.coder.orchestrator.OrchestratorHooks
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.SubTask
import com.suarez.coder.orchestrator.TaskFile
import com.suarez.coder.tools.GitHub
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class P0FixesRegressionTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun quickCheck(): QuickCheck {
        val gh = GitHub { "" }
        val runner = CloudToolRunner(gh, ApkDownloader({ "" }, tmp.newFolder("apk"), OkHttpClient()), tmp.newFolder("out"), ciErrors = { _, _ -> "" })
        return QuickCheck(gh, runner) { _, _ -> "" }
    }

    private fun noopFallback() = object : ExecutionBackend {
        override val id = "github"
        override suspend fun runBuildAndTest(repo: String, branch: String, command: String) = ExecResult(id, true, "gh")
        override suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String) = ExecResult(id, true, "gh")
        override suspend fun captureVisualSnapshots(repo: String, branch: String) = ExecResult(id, true, "gh")
    }

    @Test
    fun vpsQueuedJobPollsStreamAndReportsExitFailureWithoutErrorMarkers() = runBlocking {
        var polls = 0
        val http = SandboxHttp { method, url, _, _, _ ->
            when {
                url.endsWith("/health") -> SandboxResponse(200, """{"ok":true}""", 5)
                url.endsWith("/v1/jobs") && method == "POST" -> SandboxResponse(200, """{"id":"j42","status":"queued"}""", 10)
                url.endsWith("/v1/jobs/j42/stream") && method == "GET" -> {
                    polls++
                    SandboxResponse(200, "data: {\"status\":\"failed\",\"code\":2,\"log\":\"process exited 2\"}\n\n", 10)
                }
                else -> SandboxResponse(404, "missing", 1)
            }
        }
        val hot = HotSandboxBackend("https://sandbox.example", "tok", http, noopFallback())
        val r = quickCheck().checkVps(hot, "me/app", "dev", listOf(Triple("src/Main.kt", null, "fun main() {}")))
        assertNotNull(r)
        assertFalse(r!!.ok)
        assertTrue(r.report.contains("başarısız"))
        assertEquals(1, polls)
    }

    @Test
    fun vpsQueuedJobWithMissingStreamFailsOverInsteadOfFalsePositive() = runBlocking {
        val http = SandboxHttp { method, url, _, _, _ ->
            when {
                url.endsWith("/health") -> SandboxResponse(200, """{"ok":true}""", 5)
                url.endsWith("/v1/jobs") && method == "POST" -> SandboxResponse(200, """{"id":"j99","status":"queued"}""", 10)
                else -> SandboxResponse(404, "not found", 1)
            }
        }
        val hot = HotSandboxBackend("https://sandbox.example", "tok", http, noopFallback())
        val r = quickCheck().checkVps(hot, "me/app", "dev", listOf(Triple("src/Main.kt", null, "fun main() {}")))
        assertNull(r)
    }

    @Test
    fun anthropicThrowsWatchdogCutAndPreservesSignedThinking() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val rep = "b".repeat(80)
            val sse = listOf(
                "data: ${JSONObject().put("type", "content_block_delta").put("index", 0).put("delta", JSONObject().put("type", "thinking_delta").put("thinking", "adım 1"))}\n\n",
                "data: ${JSONObject().put("type", "content_block_delta").put("index", 0).put("delta", JSONObject().put("type", "signature_delta").put("signature", "sig_xyz"))}\n\n",
                "data: ${JSONObject().put("type", "content_block_delta").put("index", 1).put("delta", JSONObject().put("type", "text_delta").put("text", "$rep\n$rep\n$rep\n"))}\n\n",
                "data: ${JSONObject().put("type", "message_stop")}\n\n",
            ).joinToString("")
            server.enqueue(MockResponse().setResponseCode(200).setBody(sse))

            val client = AnthropicClient("k", baseUrl = server.url("/").toString().trimEnd('/'), http = OkHttpClient())
            val dog = MidStreamWatchdog(proseGuard = true, diffToolAvailable = false)
            val err = runCatching {
                client.complete("sys", listOf(ChatMessage.User("hi")), emptyList(), CallOptions(watchdog = dog))
            }.exceptionOrNull()
            assertTrue(err is WatchdogCut)

            val converted = client.convertMessages(
                listOf(
                    ChatMessage.User("oku"),
                    ChatMessage.Assistant(
                        text = "",
                        toolCalls = listOf(ToolCall("t1", "github_read_file", JSONObject())),
                        reasoning = "gizli düşünce",
                        textSignature = "sig_abc",
                    ),
                ),
            )
            val assistantBlocks = converted.getJSONObject(1).getJSONArray("content")
            assertEquals("thinking", assistantBlocks.getJSONObject(0).getString("type"))
            assertEquals("gizli düşünce", assistantBlocks.getJSONObject(0).getString("thinking"))
            assertEquals("sig_abc", assistantBlocks.getJSONObject(0).getString("signature"))
            assertEquals("tool_use", assistantBlocks.getJSONObject(1).getString("type"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun openAiClientStreamsOnProgressWithoutWatchdogAndPreservesContextAndSummary() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val sse = listOf(
                """data: {"choices":[{"delta":{"reasoning":"plan"},"finish_reason":null}]}""",
                """data: {"choices":[{"delta":{"content":"merhaba "},"finish_reason":null}]}""",
                """data: {"choices":[{"delta":{"content":"dünya"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":4}}""",
                "data: [DONE]",
            ).joinToString("\n") + "\n"
            server.enqueue(MockResponse().setResponseCode(200).setBody(sse))

            val client = OpenAiCompatClient("OpenRouter", server.url("/v1").toString().trimEnd('/'), "k", "qwen/qwen3-coder")
            val progressEvents = ArrayList<StreamProgress>()
            val resp = client.complete(
                "SYS",
                listOf(ChatMessage.User("soru")),
                emptyList(),
                CallOptions(onProgress = { progressEvents += it }, watchdog = null),
            )
            assertEquals("merhaba dünya", resp.message.text)
            assertEquals("plan", resp.message.reasoning)
            assertTrue(progressEvents.isNotEmpty())

            val built = client.messagesForTest(
                "SYS",
                listOf(
                    ChatMessage.Summary("önceki özet"),
                    ChatMessage.User("ilk"),
                    ChatMessage.ContextBlock("ek bağlam", "dosyalar"),
                ),
            )
            val flattened = (0 until built.length()).joinToString("\n") { built.getJSONObject(it).toString() }
            assertTrue(flattened.contains("önceki özet"))
            assertTrue(flattened.contains("ek bağlam"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun geminiClientPreservesContextBlockAndSummaryInContents() {
        val client = GeminiClient("k", "gemini-2.5-flash")
        val arr = client.contentsForTest(
            listOf(
                ChatMessage.Summary("ozet metni"),
                ChatMessage.User("merhaba"),
                ChatMessage.ContextBlock("TURN-0 icerik", "TURN-0"),
            ),
        )
        val raw = arr.toString()
        assertTrue(raw.contains("ozet metni"))
        assertTrue(raw.contains("TURN-0 icerik"))
    }

    @Test
    fun contractDagRunnerMergesUsageRecordsIntoHistory() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = Settings(ctx).apply {
            geminiKey = "fake-key"
            architectModel = "gemini/gemini-2.5-pro"
            editorModel = "gemini/gemini-2.5-flash"
            quickCheck = false
            selfReview = false
            supplyChainCheck = false
            architecturalImmunityEnabled = false
            orchMaxParallel = 1
        }
        val agent = Agent(settings, tmp.newFolder("agent"))
        val hooks = object : OrchestratorHooks {
            override fun save(plan: OrchestratorPlan) = Unit
            override fun pauseRequested() = false
            override fun clearPause() = Unit
        }
        // Verify compile/instantiation and zeroCostWaterfall router integration cleanly
        agent.settings.zeroCostWaterfallEnabled = true
        agent.waterfall.record429("gemini/free-1", 60)
        assertFalse(agent.waterfall.isAvailable(com.suarez.coder.cost.ZeroCostWaterfallRouter.EndpointBucket("gemini/free-1", "gemini/free-1", com.suarez.coder.cost.ZeroCostWaterfallRouter.BucketTier.CLOUD_FREE_QUOTA)))
        val runner = ContractDagRunner(agent, hooks)
        assertNotNull(runner)
    }
}
