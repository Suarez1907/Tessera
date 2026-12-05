package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.context.HybridCodeRetriever
import com.suarez.coder.context.NpuSemanticBriefBuilder
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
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

/**
 * NPU-Guided Hybrid Bridge — Hibrit mod entegrasyonu:
 * - VPS sağlıklıyken `npu_semantic_hints` /v2/jobs gövdesine eklenir ve yürütme VPS'e devredilir.
 * - VPS ulaşılamazsa veya bayrak kapalıysa mevcut telefon-içi Hibrit akışına sessizce geri düşülür.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NpuGuidedHybridBridgeTest {

    private val servers = ArrayList<MockWebServer>()
    private val v2Bodies = CopyOnWriteArrayList<String>()

    @After
    fun tearDown() {
        ChatViewModel.testPersistentRunnerFactoryOverride = null
        ChatViewModel.testNpuSemanticHintsOverride = null
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
        v2Bodies.clear()
    }

    private fun app(): Application = ApplicationProvider.getApplicationContext()

    private fun pump(app: Application, maxTicks: Int = 600, stopWhen: () -> Boolean) {
        var ticks = 0
        while (!stopWhen() && ticks++ < maxTicks) {
            Thread.sleep(10)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun openAiOkJson(text: String): String =
        JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject()
                        .put("message", JSONObject().put("role", "assistant").put("content", text))
                        .put("finish_reason", "stop"),
                ),
            )
            .put("usage", JSONObject().put("prompt_tokens", 12).put("completion_tokens", 6))
            .toString()

    private fun llmServer(text: String): MockWebServer = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(openAiOkJson(text))
        }
        start()
        servers += this
    }

    private fun vpsServer(healthOk: Boolean): MockWebServer = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/health" ->
                        if (healthOk) {
                            MockResponse().setResponseCode(200).setBody("""{"ok":true,"persistent_runner":true}""")
                        } else {
                            MockResponse().setResponseCode(503).setBody("""{"ok":false}""")
                        }
                    p == "/v2/jobs" && request.method == "POST" -> {
                        v2Bodies += request.body.readUtf8()
                        MockResponse().setResponseCode(200)
                            .setBody(JSONObject().put("jobId", "job-npu-1").put("status", "queued").toString())
                    }
                    p == "/v2/jobs/job-npu-1/events" ->
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "id: evt-1\nevent: npu_hints\ndata: {\"message\":\"NPU semantik ipuçları yüklendi: 1 dosya · 42 ms\"}\n\n" +
                                    "id: evt-2\nevent: completed\ndata: {\"message\":\"NPU-guided VPS görevi PR hazırladı\",\"terminal\":true}\n\n",
                            )
                    else -> MockResponse().setResponseCode(404).setBody("unexpected: $p")
                }
            }
        }
        start()
        servers += this
    }

    private fun baseVm(app: Application, llmBaseUrl: String): ChatViewModel =
        ChatViewModel(app).apply {
            settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
            settings.sandboxUrl = ""
            settings.sandboxToken = ""
            settings.provider = Provider.DEEPSEEK
            settings.deepseekKey = "test-local-key"
            settings.deepseekModel = "deepseek-chat"
            settings.deepseekBaseUrl = llmBaseUrl.trimEnd('/')
            settings.defaultRepo = "Suarez1907/coder"
            settings.defaultBranch = "ccr-cb1cf617-73w6ci"
            settings.contextRepo = ""
            settings.githubToken = ""
            settings.architectMode = false
            settings.smartRouting = false
            settings.tier0Classify = false
            settings.specApproval = false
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

    private fun sampleHints(): NpuSemanticBriefBuilder.NpuSemanticHints =
        NpuSemanticBriefBuilder.NpuSemanticHints(
            topFiles = listOf(
                NpuSemanticBriefBuilder.NpuFileHint(
                    path = "app/src/Http.kt",
                    score = 0.031,
                    matchedLineRanges = listOf(HybridCodeRetriever.LineRange(10, 42)),
                ),
            ),
            semanticCapsule = "NPU-seçimli mimari özet: Http retry",
            npuBackend = "BM25 + NPU (768-dim RRF)",
            latencyMs = 42L,
        )

    @Test
    fun npuGuidedVpsExecutionDefaultIsTrue() {
        val app = app()
        assertTrue("npuGuidedVpsExecution varsayılanı true olmalı", Settings(app).npuGuidedVpsExecution)
    }

    @Test
    fun healthyVpsReceivesNpuSemanticHintsAndExecutionDelegatesToVps() {
        val app = app()
        val llm = llmServer("Telefon-içi akış çalışmamalı")
        val vps = vpsServer(healthOk = true)
        ChatViewModel.testPersistentRunnerFactoryOverride = { baseUrl, token ->
            PersistentVpsRunnerClient(baseUrl, token, http = OkHttpClient(), maxReconnectAttempts = 1, reconnectBackoffMs = 5L)
        }
        ChatViewModel.testNpuSemanticHintsOverride = { _, _ -> sampleHints() }
        val vm = baseVm(app, llm.url("/").toString()).apply {
            settings.sandboxUrl = vps.url("/").toString().trimEnd('/')
            settings.sandboxToken = "tok-npu-bridge"
            settings.npuGuidedVpsExecution = true
            refreshSettings()
        }
        try {
            vm.send("Http retry düzelt")
            pump(app) {
                !vm.running && vm.messages.any { it is ChatMessage.Assistant && it.text.contains("NPU-guided VPS görevi PR hazırladı") }
            }
            assertFalse(vm.running)
            assertEquals("Yürütme VPS'e devredilmeli (tek /v2/jobs çağrısı)", 1, v2Bodies.size)
            val body = JSONObject(v2Bodies.first())
            assertTrue("npu_semantic_hints gövdede olmalı", body.has("npu_semantic_hints"))
            val hints = body.getJSONObject("npu_semantic_hints")
            assertEquals("app/src/Http.kt", hints.getJSONArray("topFiles").getJSONObject(0).getString("path"))
            assertEquals(42L, hints.getLong("latencyMs"))
            assertFalse("allowAutoMerge=false korunmalı", body.getJSONObject("redLines").getBoolean("allowAutoMerge"))
            assertTrue(
                "Telefon-içi LLM akışı çalışmamalı",
                vm.messages.none { it is ChatMessage.Assistant && it.text.contains("Telefon-içi akış çalışmamalı") },
            )
            assertTrue(
                "Başlatma bildirimi ipucu sayısını içermeli",
                vm.messages.any { it is ChatMessage.Notice && it.text.contains("NPU-guided VPS görev başlatıldı") },
            )
        } finally {
            vm.settings.sandboxUrl = ""
            vm.settings.sandboxToken = ""
        }
    }

    @Test
    fun unreachableVpsSilentlyFallsBackToPhoneHybridFlow() {
        val app = app()
        val llm = llmServer("Telefon-içi hibrit görev tamamlandı")
        val vps = vpsServer(healthOk = false)
        ChatViewModel.testNpuSemanticHintsOverride = { _, _ -> sampleHints() }
        val vm = baseVm(app, llm.url("/").toString()).apply {
            settings.sandboxUrl = vps.url("/").toString().trimEnd('/')
            settings.npuGuidedVpsExecution = true
            refreshSettings()
        }
        try {
            vm.send("Http retry düzelt")
            pump(app) {
                !vm.running && vm.messages.any { it is ChatMessage.Assistant && it.text.contains("Telefon-içi hibrit görev tamamlandı") }
            }
            assertFalse(vm.running)
            assertTrue("VPS ulaşılamazken /v2/jobs çağrılmamalı", v2Bodies.isEmpty())
            assertTrue(
                "Mevcut telefon-içi Hibrit akışı sessizce çalışmalı",
                vm.messages.any { it is ChatMessage.Assistant && it.text.contains("Telefon-içi hibrit görev tamamlandı") },
            )
        } finally {
            vm.settings.sandboxUrl = ""
        }
    }

    @Test
    fun disabledFlagKeepsExistingPhoneHybridFlowEvenWithHealthyVps() {
        val app = app()
        val llm = llmServer("Bayrak kapalı: telefon akışı")
        val vps = vpsServer(healthOk = true)
        ChatViewModel.testNpuSemanticHintsOverride = { _, _ -> sampleHints() }
        val vm = baseVm(app, llm.url("/").toString()).apply {
            settings.sandboxUrl = vps.url("/").toString().trimEnd('/')
            settings.npuGuidedVpsExecution = false
            refreshSettings()
        }
        try {
            vm.send("Http retry düzelt")
            pump(app) {
                !vm.running && vm.messages.any { it is ChatMessage.Assistant && it.text.contains("Bayrak kapalı: telefon akışı") }
            }
            assertFalse(vm.running)
            assertTrue("Bayrak kapalıyken /v2/jobs çağrılmamalı", v2Bodies.isEmpty())
            assertTrue(
                vm.messages.any { it is ChatMessage.Assistant && it.text.contains("Bayrak kapalı: telefon akışı") },
            )
        } finally {
            vm.settings.sandboxUrl = ""
            vm.settings.npuGuidedVpsExecution = true
        }
    }
}
