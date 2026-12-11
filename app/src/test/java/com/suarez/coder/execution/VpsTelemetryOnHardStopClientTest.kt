package com.suarez.coder.execution

import com.suarez.coder.ui.send
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Provider
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.ui.ChatViewModel
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VpsTelemetryOnHardStopClientTest {

    private val servers = ArrayList<MockWebServer>()

    @After
    fun tearDown() {
        ChatViewModel.testPersistentRunnerFactoryOverride = null
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
    }

    private fun app(): Application = ApplicationProvider.getApplicationContext()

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
    fun clientParsesTelemetrySnapshotAndFormatsConciseFooter() {
        val telemetryEvent = PersistentVpsRunnerClient.JobEvent(
            id = "evt-tel-1",
            type = "telemetry",
            data = "",
            json = JSONObject()
                .put("durationMs", 135_000L)
                .put("inputTokens", 18_400L)
                .put("outputTokens", 1_200L)
                .put("cachedTokens", 14_720L)
                .put("estimatedUsd", 0.08)
                .put("model", "gpt-5.4"),
        )
        assertTrue(telemetryEvent.isTelemetry)
        val snap = telemetryEvent.telemetry
        assertNotNull(snap)
        assertEquals(135_000L, snap!!.durationMs)
        assertEquals(18_400L, snap.inputTokens)
        assertEquals(1_200L, snap.outputTokens)
        assertEquals(14_720L, snap.cachedTokens)
        assertEquals(0.08, snap.estimatedUsd, 1e-6)
        assertEquals("gpt-5.4", snap.model)
        val footer = PersistentVpsRunnerClient.formatTelemetryFooter(snap)
        assertTrue("Unexpected footer: $footer", footer.contains("2dk 15sn") && footer.contains("\$0.08"))
    }

    @Test
    fun chatViewModelFlushesCostPillAndTelemetryFooterOnHardStop() {
        val app = app()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val p = request.path.orEmpty()
                    return when {
                        p == "/health" ->
                            MockResponse().setResponseCode(200).setBody("""{"ok":true,"persistent_runner":true}""")
                        p.startsWith("/v1/events") ->
                            MockResponse().setResponseCode(200).setBody("""{"events":[]}""")
                        p == "/v2/jobs" && request.method == "POST" ->
                            MockResponse().setResponseCode(200)
                                .setBody(JSONObject().put("jobId", "job-hardstop-1").put("status", "queued").put("branch", "fix/wip-1").toString())
                        p == "/v2/jobs/job-hardstop-1/events" -> {
                            val telemetryJson = JSONObject()
                                .put("type", "telemetry")
                                .put("durationMs", 240_000L)
                                .put("inputTokens", 22_000L)
                                .put("outputTokens", 1_500L)
                                .put("cachedTokens", 18_000L)
                                .put("estimatedUsd", 0.14)
                                .put("model", "gpt-5.4")
                                .put("message", "Telemetri (4dk 0sn · 22.0k→1.5k (%81) · \$0.14)")
                            val terminalJson = JSONObject()
                                .put("type", "hard_stop")
                                .put("terminal", true)
                                .put("durationMs", 240_000L)
                                .put("inputTokens", 22_000L)
                                .put("outputTokens", 1_500L)
                                .put("cachedTokens", 18_000L)
                                .put("estimatedUsd", 0.14)
                                .put("model", "gpt-5.4")
                                .put("message", "Watchdog Durdurdu: 15 dk ilerleme yok.")
                            MockResponse().setResponseCode(200)
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody(
                                    "id: 1\nevent: telemetry\ndata: $telemetryJson\n\n" +
                                        "id: 2\nevent: hard_stop\ndata: $terminalJson\n\n",
                                )
                        }
                        else -> MockResponse().setResponseCode(404).setBody("unexpected: $p")
                    }
                }
            }
            start()
        }
        servers += server
        ChatViewModel.testPersistentRunnerFactoryOverride = { baseUrl, token ->
            PersistentVpsRunnerClient(baseUrl, token, http = OkHttpClient(), maxReconnectAttempts = 1, reconnectBackoffMs = 5L)
        }

        val vm = ChatViewModel(app).apply {
            settings.executionMode = ExecutionMode.VPS_PERSISTENT
            settings.sandboxUrl = server.url("/").toString().trimEnd('/')
            settings.sandboxToken = "tok-telemetry-test"
            settings.provider = Provider.DEEPSEEK
            settings.deepseekKey = "test-local-key"
            settings.deepseekModel = "deepseek-chat"
            settings.defaultRepo = "Suarez1907/Tessera"
            settings.defaultBranch = "main"
            settings.tier0Classify = false
            settings.tier0Redact = false
            settings.specApproval = false
            settings.smartRouting = false
            settings.architectMode = false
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

        vm.send("Uzun VPS görevi başlat")
        pump { !vm.running && vm.messages.any { it is ChatMessage.Notice && it.isError } }

        assertFalse(vm.running)
        // Session cost pill must reflect the flushed USD instead of $0
        val recordedCost = vm.agent.sessionCost(vm.messages.toList())
        assertEquals("Expected single non-zero cost record on HARD_STOP", 0.14, recordedCost, 1e-6)
        assertEquals(1, vm.messages.count { it is ChatMessage.UsageRecord && it.role == "vps" })
        // Intermediate telemetry event must NOT clutter chat as a separate Notice card
        assertFalse(vm.messages.any { it is ChatMessage.Notice && !it.isError && it.text.startsWith("Telemetri ") })
        // HARD_STOP notice must include concise (duration · tokens · $cost) footer
        val errorNotice = vm.messages.last { it is ChatMessage.Notice && it.isError } as ChatMessage.Notice
        assertTrue("Expected HARD_STOP message, got: ${errorNotice.text}", errorNotice.text.contains("Watchdog Durdurdu"))
        assertTrue("Expected (4dk · token · $0.14) footer on HARD_STOP card: ${errorNotice.text}", errorNotice.text.contains("4dk 0sn") && errorNotice.text.contains("\$0.14"))
    }
}
