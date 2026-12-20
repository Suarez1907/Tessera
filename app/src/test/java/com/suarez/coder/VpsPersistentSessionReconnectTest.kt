package com.suarez.coder

import com.suarez.coder.ui.activeVpsJobStreamForTest
import com.suarez.coder.ui.controlActiveVpsJob
import com.suarez.coder.ui.reconnectActiveVpsJob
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
    fun rejectedCancelKeepsActiveJobAndShowsError() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = ChatViewModel(app)
        vm.settings.sandboxUrl = server.url("/").toString().trimEnd('/')
        vm.activeVpsJobId = "job-cancel"
        vm.running = true
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"ok":false}"""))
        vm.controlActiveVpsJob(PersistentVpsRunnerClient.JobControlAction.CANCEL)
        repeat(200) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (vm.runError != null) return@repeat
            delay(10)
        }
        assertEquals("job-cancel", vm.activeVpsJobId)
        assertTrue(vm.running)
        assertTrue(vm.runError.orEmpty().contains("409"))
        vm.settings.sandboxUrl = ""
    }

    @Test
    fun acceptedCancelKeepsTrackingUntilTerminalEvent() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = ChatViewModel(app)
        vm.settings.sandboxUrl = server.url("/").toString().trimEnd('/')
        vm.activeVpsJobId = "job-cancel"
        vm.running = true
        server.enqueue(MockResponse().setBody("""{"ok":true,"status":"cancelling"}"""))
        vm.controlActiveVpsJob(PersistentVpsRunnerClient.JobControlAction.CANCEL)
        repeat(200) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (vm.status != "VPS iptali bekleniyor…") delay(10)
        }
        assertEquals("job-cancel", vm.activeVpsJobId)
        assertTrue(vm.running)
        assertEquals("VPS iptali bekleniyor…", vm.status)
        vm.settings.sandboxUrl = ""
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
    fun sessionStore_roundTripsTargetMetadata_andPreservesItOnOrdinaryUpdates() {
        val chatsDir = tmp.newFolder("chats-target-meta")
        val store = SessionStore(chatsDir)
        val firstMessages = listOf(ChatMessage.User("First session"))
        val secondMessages = listOf(ChatMessage.User("Second session"))

        store.save("sess-a", firstMessages, "org/repo-a", 0.01, branch = "feature/a", projectId = "project-a")
        store.save("sess-b", secondMessages, "org/repo-b", 0.02, branch = "feature/b", projectId = "project-b")

        // Null optional arguments leave the stored target intact during a normal message save.
        store.save("sess-a", firstMessages + ChatMessage.Assistant("Reply"), "org/repo-a", 0.03)
        store.updateVpsJob("sess-a", "job-a", "event-a", "org/repo-a")
        val preserved = store.getMeta("sess-a")!!
        assertEquals("org/repo-a", preserved.repo)
        assertEquals("feature/a", preserved.branch)
        assertEquals("project-a", preserved.projectId)

        // Explicit empty values clear optional target fields; non-empty values can then be updated per-session.
        store.save(
            "sess-a",
            firstMessages + ChatMessage.Assistant("Reply") + ChatMessage.Notice("Target cleared"),
            "org/repo-a",
            0.04,
            branch = "",
            projectId = "",
        )
        store.updateTarget("sess-a", "org/repo-a-renamed", "release/a", "project-a2")

        val isolated = store.getMeta("sess-b")!!
        assertEquals("org/repo-b", isolated.repo)
        assertEquals("feature/b", isolated.branch)
        assertEquals("project-b", isolated.projectId)

        val reloaded = SessionStore(chatsDir)
        val savedTarget = reloaded.getMeta("sess-a")!!
        assertEquals("org/repo-a-renamed", savedTarget.repo)
        assertEquals("release/a", savedTarget.branch)
        assertEquals("project-a2", savedTarget.projectId)
        assertEquals("job-a", savedTarget.vpsJobId)
        assertEquals("event-a", savedTarget.lastVpsEventId)
        assertEquals("feature/b", reloaded.getMeta("sess-b")?.branch)
        assertEquals("project-b", reloaded.getMeta("sess-b")?.projectId)
    }

    @Test
    fun sessionStore_legacyIndexMissingTargetKeys_defaultsThemToBlank() {
        val chatsDir = tmp.newFolder("chats-legacy-meta")
        File(chatsDir, "index.json").writeText(
            """[{"id":"legacy","title":"Old chat","repo":"org/old","created":1,"updated":2,"cost":0.0}]""",
        )

        val store = SessionStore(chatsDir)
        val legacyMeta = store.getMeta("legacy")!!
        assertEquals("org/old", legacyMeta.repo)
        assertEquals("", legacyMeta.branch)
        assertEquals("", legacyMeta.projectId)

        store.updateTarget("legacy", "org/new", "main", "project-new")
        val reloaded = SessionStore(chatsDir).getMeta("legacy")!!
        assertEquals("org/new", reloaded.repo)
        assertEquals("main", reloaded.branch)
        assertEquals("project-new", reloaded.projectId)
    }

    @Test
    fun sessionStore_saveCanPersistTargetForAnEmptySession() {
        val chatsDir = tmp.newFolder("chats-empty-target")
        val store = SessionStore(chatsDir)

        store.save("empty", emptyList(), "org/empty", 0.0, branch = "main", projectId = "project-empty")

        val reloaded = SessionStore(chatsDir).getMeta("empty")!!
        assertEquals("org/empty", reloaded.repo)
        assertEquals("main", reloaded.branch)
        assertEquals("project-empty", reloaded.projectId)
        assertTrue(store.load("empty").isEmpty())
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
            awaitWhileIdlingMain(streamJob!!)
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
            awaitWhileIdlingMain(stallJob!!)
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

    @Test
    fun chatViewModel_reconnectAdvancesLiveStepCountAndLastProgressFromToolAndStepEvents() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val chatsDir = File(app.filesDir, "chats").apply { deleteRecursively(); mkdirs() }
        val settings = Settings(app).apply {
            sandboxUrl = server.url("/").toString().trimEnd('/')
            sandboxToken = "tok-step-reconnect"
            executionMode = ExecutionMode.VPS_PERSISTENT
        }
        val store = SessionStore(chatsDir)
        var observedStepDuringRun = 0
        var observedProgressMsDuringRun = 0L

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/health" ->
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"persistent_runner":true}""")
                    p.startsWith("/v1/events") ->
                        MockResponse().setResponseCode(200).setBody("""{"events":[]}""")
                    p == "/v2/jobs/job-live-steps/events" -> {
                        val pipe = okio.Buffer()
                        pipe.writeUtf8(
                            "id: e1\nevent: status\ndata: {\"message\":\"Basladi\"}\n\n" +
                                "id: e2\nevent: tool\ndata: {\"step\":5,\"tool\":\"read_file\",\"message\":\"Adım 5 · read_file(Main.kt)\"}\n\n" +
                                "id: e3\nevent: step\ndata: {\"step\":6,\"tool\":\"patch_file\",\"message\":\"Adım 6 · patch_file(Main.kt)\"}\n\n" +
                                "id: e4\nevent: completed\ndata: {\"message\":\"Bitti\",\"terminal\":true}\n\n",
                        )
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody(pipe)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        try {
            store.save("sess-live-steps", listOf(ChatMessage.User("Fix Main.kt")), "Suarez1907/Tessera", 0.0)
            store.updateVpsJob("sess-live-steps", "job-live-steps", "e0", "Suarez1907/Tessera")
            ChatViewModel.testPersistentRunnerFactoryOverride = { baseUrl, token ->
                PersistentVpsRunnerClient(baseUrl, token, http = OkHttpClient(), maxReconnectAttempts = 1, reconnectBackoffMs = 5L)
            }

            val vm = ChatViewModel(app)
            var streamJob = vm.activeVpsJobStreamForTest("sess-live-steps")
            var waits = 0
            while (streamJob == null && waits < 100) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(15L)
                streamJob = vm.activeVpsJobStreamForTest("sess-live-steps")
                waits++
            }
            assertNotNull(streamJob)
            awaitWhileIdlingMain(streamJob!!)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            observedStepDuringRun = vm.liveStepCount
            observedProgressMsDuringRun = vm.lastMeaningfulProgressMs

            assertTrue("Expected liveStepCount >= 6 after reconnected tool/step events, was $observedStepDuringRun", observedStepDuringRun >= 6)
            assertTrue("Expected lastMeaningfulProgressMs to be populated after reconnect", observedProgressMsDuringRun > 0L)
            assertTrue("Expected runStartedAtMs to be initialized on reconnect", vm.runStartedAtMs > 0L)
        } finally {
            chatsDir.deleteRecursively()
            settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
            settings.sandboxUrl = ""
            settings.sandboxToken = ""
        }
    }

    @Test
    fun chatViewModel_launch_reattachesEveryWaitingVpsJob_andDropsJobsTheRunnerForgot() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val chatsDir = File(app.filesDir, "chats").apply { deleteRecursively(); mkdirs() }
        val settings = Settings(app).apply {
            sandboxUrl = server.url("/").toString().trimEnd('/')
            sandboxToken = "tok-all"
            executionMode = ExecutionMode.VPS_PERSISTENT
        }
        val store = SessionStore(chatsDir)
        val streamed = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/health" -> MockResponse().setResponseCode(200).setBody("""{"ok":true,"persistent_runner":true}""")
                    p.startsWith("/v1/events") -> MockResponse().setResponseCode(200).setBody("""{"events":[]}""")
                    p == "/v2/jobs/job-a/events" || p == "/v2/jobs/job-b/events" -> {
                        streamed += p
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody("id: e2\nevent: completed\ndata: {\"message\":\"bitti\",\"terminal\":true}\n\n")
                    }
                    p == "/v2/jobs/job-gone/events" -> {
                        streamed += p
                        MockResponse().setResponseCode(404).setBody("no such job")
                    }
                    else -> MockResponse().setResponseCode(404).setBody("unexpected: $p")
                }
            }
        }
        try {
            for ((sid, job) in listOf("sess-a" to "job-a", "sess-b" to "job-b", "sess-gone" to "job-gone")) {
                store.save(id = sid, messages = listOf(ChatMessage.User("görev $sid")), repo = "o/r", costUsd = 0.0)
                store.updateVpsJob(sid, job, "e1", "o/r")
            }
            ChatViewModel.testPersistentRunnerFactoryOverride = { baseUrl, token ->
                PersistentVpsRunnerClient(baseUrl, token, http = OkHttpClient(), maxReconnectAttempts = 1, reconnectBackoffMs = 5L)
            }
            ChatViewModel(app)
            val deadline = System.currentTimeMillis() + 20_000L
            while (System.currentTimeMillis() < deadline &&
                (streamed.size < 3 || listOf("sess-a", "sess-b", "sess-gone").any { store.getMeta(it)?.vpsJobId != null })
            ) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20L)
            }
            assertEquals(setOf("/v2/jobs/job-a/events", "/v2/jobs/job-b/events", "/v2/jobs/job-gone/events"), streamed.toSet())
            assertNull(store.getMeta("sess-a")?.vpsJobId)
            assertNull(store.getMeta("sess-b")?.vpsJobId)
            assertNull("a job the runner no longer knows is dropped", store.getMeta("sess-gone")?.vpsJobId)
        } finally {
            chatsDir.deleteRecursively()
            settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
            settings.sandboxUrl = ""
            settings.sandboxToken = ""
        }
    }

    /** SSE olayları ana iş parçacığında işlenir: beklerken Robolectric ana döngüsü çalıştırılmalı. */
    private suspend fun awaitWhileIdlingMain(job: kotlinx.coroutines.Job, timeoutMs: Long = 20_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            delay(10L)
        }
        assertTrue("SSE akışı zamanında bitmedi", job.isCompleted)
    }
}
