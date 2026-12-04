package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.WatchdogStagnationException
import com.suarez.coder.data.Provider
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.CompletableDeferred
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bayat `runError` ("Çalışma yarıda kaldı") kartı regresyon testleri:
 * - Yeni görev başlarken (send / VPS Persistent) önceki çalışmadan kalan runError temizlenir.
 * - Başarılı tamamlanmada (completed / done) runError null kalır.
 * - Gerçekten hata ile biten görevde runError gösterilmeye devam eder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RunErrorClearOnSuccessTest {

    private val servers = ArrayList<MockWebServer>()

    @After
    fun tearDown() {
        ChatViewModel.testPersistentRunnerFactoryOverride = null
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
    }

    private fun app(): Application = ApplicationProvider.getApplicationContext()

    private fun pump(app: Application, maxTicks: Int = 400, stopWhen: () -> Boolean) {
        var ticks = 0
        while (!stopWhen() && ticks++ < maxTicks) {
            Thread.sleep(10)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun baseVm(app: Application, llmBaseUrl: String = ""): ChatViewModel =
        ChatViewModel(app).apply {
            settings.executionMode = ExecutionMode.ZERO_VPS_ACTIONS
            settings.sandboxUrl = ""
            settings.sandboxToken = ""
            settings.provider = Provider.DEEPSEEK
            settings.deepseekKey = "test-local-key"
            settings.deepseekModel = "deepseek-chat"
            settings.deepseekBaseUrl = llmBaseUrl.trimEnd('/')
            settings.defaultRepo = ""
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

    /** Önceki görevden kalan bayat runError'u gerçek bir hata akışıyla üretir. */
    private fun seedStaleRunError(vm: ChatViewModel, app: Application, msg: String = "Önceki görev koptu") {
        val job = vm.launchRunForTest { _, _ -> throw IllegalStateException(msg) }
        assertNotNull(job)
        pump(app) { job?.isCompleted == true && !vm.running }
        assertTrue("Hata ile biten görev runError üretmeli", vm.runError.orEmpty().contains(msg))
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

    @Test
    fun newRunStartClearsStaleRunErrorAndSuccessfulCompletionKeepsItNull() {
        val app = app()
        val vm = baseVm(app)
        seedStaleRunError(vm, app)

        val gate = CompletableDeferred<Unit>()
        val job = vm.launchRunForTest { work, _ ->
            gate.await()
            work += ChatMessage.Assistant("Yeni görev başarıyla tamamlandı")
        }
        assertNotNull(job)
        pump(app, maxTicks = 40) { vm.running }
        assertTrue(vm.running)
        assertNull("Yeni görev başlarken bayat runError temizlenmeli", vm.runError)

        gate.complete(Unit)
        pump(app) { job?.isCompleted == true && !vm.running }
        assertTrue("İkinci görev çalışmalı", job?.isCompleted == true)
        assertFalse(vm.running)
        assertNull("Başarılı tamamlanmada runError null kalmalı", vm.runError)
    }

    @Test
    fun failedRunStillShowsRunErrorAfterCompletion() {
        val app = app()
        val vm = baseVm(app)

        // 1. Generic exception: hata kartı görünür kalmalı.
        seedStaleRunError(vm, app, "Gerçek hata mesajı")
        assertFalse(vm.running)
        assertTrue(vm.runError.orEmpty().contains("Gerçek hata mesajı"))

        // 2. Watchdog Level-3: hata kartı korunmalı ve güncellenmeli.
        val wdJob = vm.launchRunForTest { _, _ ->
            throw WatchdogStagnationException(
                summary3Lines = "Watchdog Durdurdu: 6 dk boyunca gerçek ilerleme yok.\nKök neden: test.\nKorunan temiz iş: Yok.",
                stagnantMs = 360_000L,
            )
        }
        pump(app) { wdJob?.isCompleted == true && !vm.running }
        assertFalse(vm.running)
        assertTrue(
            "Hata ile biten görevde runError gösterilmeye devam etmeli",
            vm.runError.orEmpty().contains("Watchdog Durdurdu"),
        )
    }

    @Test
    fun sendClearsStaleRunErrorAndSuccessfulHybridRunLeavesItNull() {
        val app = app()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(openAiOkJson("Hibrit görev tamamlandı"))
            }
            start()
        }
        servers += server
        val vm = baseVm(app, server.url("/").toString())
        seedStaleRunError(vm, app)

        vm.send("Yeni hibrit görev başlat")
        assertNull("send başlangıcında bayat runError temizlenmeli", vm.runError)

        pump(app) {
            !vm.running && vm.messages.any { it is ChatMessage.Assistant && it.text.contains("Hibrit görev tamamlandı") }
        }
        assertFalse(vm.running)
        assertTrue(
            "Hibrit görev başarıyla tamamlanmalı",
            vm.messages.any { it is ChatMessage.Assistant && it.text.contains("Hibrit görev tamamlandı") },
        )
        assertNull("Başarılı hibrit görev sonrası bayat runError ekranda kalmamalı", vm.runError)
    }

    @Test
    fun vpsPersistentCompletedTerminalClearsStaleRunErrorButFailedTerminalStillShowsIt() {
        val app = app()
        File(app.filesDir, "chats").apply { deleteRecursively(); mkdirs() }
        val createCalls = AtomicInteger(0)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val p = request.path.orEmpty()
                    return when {
                        p == "/health" ->
                            MockResponse().setResponseCode(200).setBody("""{"ok":true,"persistent_runner":true}""")
                        p.startsWith("/v1/events") ->
                            MockResponse().setResponseCode(200).setBody("""{"events":[]}""")
                        p == "/v2/jobs" && request.method == "POST" -> {
                            val jobId = if (createCalls.incrementAndGet() == 1) "job-ok-1" else "job-fail-2"
                            MockResponse().setResponseCode(200)
                                .setBody(JSONObject().put("jobId", jobId).put("status", "queued").toString())
                        }
                        p == "/v2/jobs/job-ok-1/events" ->
                            MockResponse().setResponseCode(200)
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody(
                                    "id: evt-11\nevent: progress\ndata: {\"message\":\"Testler geçti\"}\n\n" +
                                        "id: evt-12\nevent: completed\ndata: {\"message\":\"VPS görevi PR hazırladı\",\"terminal\":true}\n\n",
                                )
                        p == "/v2/jobs/job-fail-2/events" ->
                            MockResponse().setResponseCode(200)
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody(
                                    "id: evt-21\nevent: failed\ndata: {\"message\":\"HARD_STOP: VPS görevi gerçekten başarısız\",\"terminal\":true}\n\n",
                                )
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

        val vm = baseVm(app).apply {
            settings.executionMode = ExecutionMode.VPS_PERSISTENT
            settings.sandboxUrl = server.url("/").toString().trimEnd('/')
            settings.sandboxToken = "tok-run-error-test"
            settings.defaultRepo = "Suarez1907/coder"
            settings.defaultBranch = "ccr-cb1cf617-73w6ci"
            refreshSettings()
        }
        try {
            seedStaleRunError(vm, app)

            // 1. completed terminal: bayat runError temizlenmeli.
            vm.send("VPS persistent görev başlat")
            assertNull("VPS Persistent başlangıcında bayat runError temizlenmeli", vm.runError)
            pump(app) {
                !vm.running && vm.messages.any { it is ChatMessage.Assistant && it.text.contains("VPS görevi PR hazırladı") }
            }
            assertFalse(vm.running)
            assertTrue(
                "VPS Persistent görevi başarıyla tamamlanmalı",
                vm.messages.any { it is ChatMessage.Assistant && it.text.contains("VPS görevi PR hazırladı") },
            )
            assertNull("completed terminal sonrası bayat runError ekranda kalmamalı", vm.runError)

            // 2. failed terminal: gerçek hata akışı bozulmamalı, runError görünmeli.
            vm.send("VPS persistent hata görevi başlat")
            pump(app) { !vm.running && vm.runError != null }
            assertFalse(vm.running)
            assertTrue(
                "Hata ile biten VPS görevinde runError gösterilmeye devam etmeli",
                vm.runError.orEmpty().contains("HARD_STOP"),
            )
        } finally {
            vm.settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
            vm.settings.sandboxUrl = ""
            vm.settings.sandboxToken = ""
        }
    }
}
