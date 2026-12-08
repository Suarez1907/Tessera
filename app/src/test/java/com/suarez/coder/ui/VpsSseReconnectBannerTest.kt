package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Provider
import com.suarez.coder.data.SessionStore
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.ui.shader.AgslQualityMode
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class VpsSseReconnectBannerTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var server: MockWebServer
    private lateinit var chatsDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val app = ApplicationProvider.getApplicationContext<Application>()
        chatsDir =
            File(app.filesDir, "chats").apply {
                deleteRecursively()
                mkdirs()
            }
    }

    @After
    fun tearDown() {
        ChatViewModel.testPersistentRunnerFactoryOverride = null
        runCatching { server.shutdown() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        com.suarez.coder.data.Settings(app).apply {
            executionMode = ExecutionMode.HYBRID_PHONE_VPS
            sandboxUrl = ""
            sandboxToken = ""
        }
        chatsDir.deleteRecursively()
    }

    private fun pumpLooperAndCompose(
        maxTicks: Int = 120,
        stopWhen: () -> Boolean,
    ) {
        var ticks = 0
        while (!stopWhen() && ticks++ < maxTicks) {
            Thread.sleep(20)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    @Test
    fun sseReconnectAndReplayAdvancesStepCountLastProgressTimestampAndLiveBannerUi() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = SessionStore(chatsDir)
        val sid = "sess-sse-reconnect-banner"
        store.save(
            id = sid,
            messages =
                listOf(
                    ChatMessage.User("Fix SSE reconnect banner freeze"),
                    ChatMessage.Notice("Adım 2 · read_file(Pricing.kt)"),
                ),
            repo = "Suarez1907/Tessera",
            costUsd = 0.0,
        )
        store.updateVpsJob(sid, "job-sse-banner-1", "1", "Suarez1907/Tessera")

        val fakeNowMs = AtomicLong(1_000_000L)
        val streamCalls = AtomicInteger(0)
        val recordedEventRequests = CopyOnWriteArrayList<RecordedRequest>()
        val finishLatch = CountDownLatch(1)

        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val p = request.path.orEmpty()
                    return when {
                        p == "/health" -> {
                            MockResponse().setResponseCode(200).setBody("""{"ok":true,"persistent_runner":true}""")
                        }

                        p.startsWith("/v1/events") -> {
                            MockResponse().setResponseCode(200).setBody("""{"events":[]}""")
                        }

                        p == "/v2/jobs/job-sse-banner-1/events" -> {
                            recordedEventRequests += request
                            val attempt = streamCalls.incrementAndGet()
                            val buf = okio.Buffer()
                            when (attempt) {
                                1 -> {
                                    fakeNowMs.set(1_010_000L)
                                    val ev1 =
                                        "{\"step\":3,\"tool\":\"patch_file\"," +
                                            "\"message\":\"Adım 3 · patch_file\"}"
                                    buf.writeUtf8("id: 2\nevent: step\ndata: $ev1\n\n")
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setHeader("Content-Type", "text/event-stream")
                                        .setBody(buf)
                                }

                                2 -> {
                                    fakeNowMs.set(1_055_000L)
                                    val ev3 =
                                        "{\"step\":4,\"tool\":\"read_file\"," +
                                            "\"message\":\"Adım 4 · read_file\"}"
                                    val ev6 =
                                        "{\"step\":7,\"tool\":\"run_gradle\"," +
                                            "\"message\":\"Adım 7 · run_gradle\"}"
                                    buf.writeUtf8(
                                        "id: 3\nevent: tool\ndata: $ev3\n\n" +
                                            "id: 4\nevent: status\ndata: {\"message\":\"Tur 5 · doğrulama\"}\n\n" +
                                            "id: 5\nevent: step\ndata: {\"tool\":\"run_gradle\",\"message\":\"Doğrulama sürüyor\"}\n\n" +
                                            "id: 6\nevent: step\ndata: $ev6\n\n",
                                    )
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setHeader("Content-Type", "text/event-stream")
                                        .setBody(buf)
                                }

                                else -> {
                                    finishLatch.await(15, TimeUnit.SECONDS)
                                    buf.writeUtf8(
                                        "id: 7\nevent: completed\ndata: {\"message\":\"SSE reconnect verified.\",\"terminal\":true}\n\n",
                                    )
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setHeader("Content-Type", "text/event-stream")
                                        .setBody(buf)
                                }
                            }
                        }

                        else -> {
                            MockResponse().setResponseCode(404).setBody("unexpected: $p")
                        }
                    }
                }
            }

        ChatViewModel.testPersistentRunnerFactoryOverride = { baseUrl, token ->
            PersistentVpsRunnerClient(
                baseUrl,
                token,
                http = OkHttpClient(),
                maxReconnectAttempts = 3,
                reconnectBackoffMs = 10L,
            )
        }

        val vm =
            ChatViewModel(app).apply {
                clockMs = { fakeNowMs.addAndGet(500L) }
                settings.themeMode = "spatial"
                settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
                settings.executionMode = ExecutionMode.VPS_PERSISTENT
                settings.sandboxUrl = server.url("/").toString().trimEnd('/')
                settings.sandboxToken = "tok-sse-banner"
                settings.provider = Provider.DEEPSEEK
                settings.deepseekKey = "test-key"
                settings.defaultRepo = "Suarez1907/Tessera"
                refreshSettings()
            }

        compose.setContent {
            CoderTheme("spatial") {
                ChatScreen(vm = vm, onOpenSettings = {})
            }
        }
        compose.waitForIdle()

        vm.openSession(sid)
        val initialProgressBeforeReplay = 1_000_000L
        pumpLooperAndCompose(maxTicks = 180) {
            vm.liveStepCount >= 7 && vm.lastMeaningfulProgressMs >= 1_055_000L && vm.liveToolName == "run_gradle"
        }

        try {
            assertTrue("Expected SSE reconnect attempt 2+, saw ${recordedEventRequests.size}", recordedEventRequests.size >= 2)
            assertEquals("1", recordedEventRequests[0].getHeader("Last-Event-ID"))
            assertEquals("2", recordedEventRequests[1].getHeader("Last-Event-ID"))

            assertEquals("liveStepCount must never stick at 1 after reconnect", 7, vm.liveStepCount)
            assertTrue(
                "lastMeaningfulProgressMs (${vm.lastMeaningfulProgressMs}) must advance past $initialProgressBeforeReplay",
                vm.lastMeaningfulProgressMs >= 1_055_000L,
            )
            assertEquals("run_gradle", vm.liveToolName)

            compose.onNodeWithTag("chat_running_row").assertIsDisplayed()
            compose
                .onNode(
                    hasTestTag("chat_running_row") and
                        hasAnyDescendant(hasText("Adım 7", substring = true)),
                ).assertIsDisplayed()
            compose
                .onNode(
                    hasTestTag("chat_running_row") and
                        hasAnyDescendant(hasText("Son ilerleme", substring = true)),
                ).assertIsDisplayed()
        } finally {
            finishLatch.countDown()
        }

        pumpLooperAndCompose(maxTicks = 120) { !vm.running }
        assertFalse(vm.running)
        assertTrue(vm.messages.any { it is ChatMessage.Assistant && it.text.contains("SSE reconnect verified.") })
    }
}
