package com.suarez.coder

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.SessionStore
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.ui.ChatViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VpsPersistentSessionReconnectTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        ChatViewModel.testPersistentRunnerFactoryOverride = null
        server.shutdown()
    }

    @Test
    fun settings_executionMode_defaultsToHybrid_andSyncsLegacyExecutionBackend() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefsName = app.packageName + "_preferences"
        app.getSharedPreferences(prefsName, android.content.Context.MODE_PRIVATE).edit().clear().commit()

        val s = Settings(app)
        // Fresh default mode must be HYBRID_PHONE_VPS
        assertEquals(ExecutionMode.HYBRID_PHONE_VPS, s.executionMode)

        s.executionMode = ExecutionMode.VPS_PERSISTENT
        assertEquals(ExecutionMode.VPS_PERSISTENT, Settings(app).executionMode)
        assertEquals("sandbox", s.executionBackend)

        s.executionMode = ExecutionMode.ZERO_VPS_ACTIONS
        assertEquals(ExecutionMode.ZERO_VPS_ACTIONS, Settings(app).executionMode)
        assertEquals("github", s.executionBackend)

        s.executionBackend = "sandbox"
        assertEquals(ExecutionMode.HYBRID_PHONE_VPS, Settings(app).executionMode)
    }

    @Test
    fun sessionStore_persistsVpsJobIdAndLastEventId_acrossNormalSaves() {
        val chatsDir = tmp.newFolder("chats-vps-meta")
        val store = SessionStore(chatsDir)
        val msgs = listOf(ChatMessage.User("Kalıcı VPS görevi başlat"))
        store.save("sess-1", msgs, "Suarez1907/coder", 0.05)

        store.updateVpsJob("sess-1", "job-abc-123", "evt-42", "Suarez1907/coder")
        val meta1 = store.getMeta("sess-1")
        assertNotNull(meta1)
        assertEquals("job-abc-123", meta1!!.vpsJobId)
        assertEquals("evt-42", meta1.lastVpsEventId)

        // Subsequent message save must NOT wipe vpsJobId / lastVpsEventId
        store.save("sess-1", msgs + ChatMessage.Assistant("İlerliyor"), "Suarez1907/coder", 0.07)
        val meta2 = store.getMeta("sess-1")
        assertEquals("job-abc-123", meta2?.vpsJobId)
        assertEquals("evt-42", meta2?.lastVpsEventId)
        assertEquals(1, store.sessionsWithActiveVpsJob().size)

        store.clearVpsJob("sess-1")
        val meta3 = store.getMeta("sess-1")
        assertNull(meta3?.vpsJobId)
        assertNull(meta3?.lastVpsEventId)
        assertEquals(0, store.sessionsWithActiveVpsJob().size)
    }

    @Test
    fun chatViewModel_relaunchesActiveVpsJob_reconnectsWithLastEventId_andNotifiesOnCompleteAndStall() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val chatsDir = File(app.filesDir, "chats").apply { deleteRecursively(); mkdirs() }
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.cancelAll()

        val settings = Settings(app).apply {
            sandboxUrl = server.url("/").toString().trimEnd('/')
            sandboxToken = "tok-reconnect"
            executionMode = ExecutionMode.VPS_PERSISTENT
        }
        val store = SessionStore(chatsDir)

        val recordedV2 = java.util.Collections.synchronizedList(mutableListOf<RecordedRequest>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/health" ->
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"persistent_runner":true}""")
                    p.startsWith("/v1/events") ->
                        MockResponse().setResponseCode(200).setBody("""{"events":[]}""")
                    p == "/v2/jobs/job-resume-1/events" -> {
                        recordedV2 += request
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "id: evt-11\nevent: progress\ndata: {\"message\":\"Testler geçti\"}\n\n" +
                                    "id: evt-12\nevent: completed\ndata: {\"message\":\"PR hazirlandı\",\"terminal\":true}\n\n",
                            )
                    }
                    p == "/v2/jobs/job-stall-2/events" -> {
                        recordedV2 += request
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "id: evt-100\nevent: watchdog_stagnation\ndata: {\"message\":\"6 dk ilerleme yok\",\"terminal\":true}\n\n",
                            )
                    }
                    else -> MockResponse().setResponseCode(404).setBody("unexpected: $p")
                }
            }
        }

        try {
            // 1. Persisted session with active vpsJobId + lastVpsEventId before app relaunch
            store.save(
                id = "sess-resume-ok",
                messages = listOf(ChatMessage.User("Login bugunu duzelt")),
                repo = "Suarez1907/coder",
                costUsd = 0.01,
            )
            store.updateVpsJob("sess-resume-ok", "job-resume-1", "evt-10", "Suarez1907/coder")

            ChatViewModel.testPersistentRunnerFactoryOverride = { baseUrl, token ->
                PersistentVpsRunnerClient(baseUrl, token, http = OkHttpClient(), maxReconnectAttempts = 1, reconnectBackoffMs = 5L)
            }

            val vm = ChatViewModel(app)
            var streamJob = vm.activeVpsJobStreamForTest("sess-resume-ok")
            var waited = 0
            while (streamJob == null && waited < 100) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20L)
                streamJob = vm.activeVpsJobStreamForTest("sess-resume-ok")
                waited++
            }
            assertNotNull("Expected ChatViewModel init to auto-reconnect persisted vpsJobId", streamJob)
            streamJob!!.join()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val req1 = recordedV2.first { it.path == "/v2/jobs/job-resume-1/events" }
            assertEquals("evt-10", req1.getHeader("Last-Event-ID"))

            // Job cleared on completion and completion notification dispatched
            assertNull(store.getMeta("sess-resume-ok")?.vpsJobId)
            assertTrue(vm.messages.filterIsInstance<ChatMessage.Assistant>().any { it.text.contains("PR hazirlandı") })

            val notifs1 = Shadows.shadowOf(nm).allNotifications
            assertTrue(
                notifs1.any {
                    it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().contains("Görev tamamlandı")
                },
            )

            // 2. Second active job stalls (watchdog_stagnation) -> sends watchdog Android notification
            nm.cancelAll()
            store.save(
                id = "sess-resume-stall",
                messages = listOf(ChatMessage.User("Zorlu refactor")),
                repo = "Suarez1907/coder",
                costUsd = 0.02,
            )
            store.updateVpsJob("sess-resume-stall", "job-stall-2", "evt-99", "Suarez1907/coder")

            val stallJob = vm.reconnectActiveVpsJob("sess-resume-stall", "job-stall-2", "evt-99")
            assertNotNull(stallJob)
            stallJob!!.join()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val req2 = recordedV2.first { it.path == "/v2/jobs/job-stall-2/events" }
            assertEquals("evt-99", req2.getHeader("Last-Event-ID"))
            assertNull(store.getMeta("sess-resume-stall")?.vpsJobId)

            val notifs2 = Shadows.shadowOf(nm).allNotifications
            assertTrue(
                notifs2.any {
                    it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().contains("Watchdog durdurdu")
                },
            )
        } finally {
            chatsDir.deleteRecursively()
            nm.cancelAll()
            settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
            settings.sandboxUrl = ""
            settings.sandboxToken = ""
        }
    }
}
