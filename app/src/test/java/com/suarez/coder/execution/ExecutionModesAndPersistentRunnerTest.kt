package com.suarez.coder.execution

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class ExecutionModesAndPersistentRunnerTest {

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

    private class CountingBackend : ExecutionBackend {
        override val id: String = "github"
        var calls = 0
        override suspend fun runBuildAndTest(repo: String, branch: String, command: String): ExecResult =
            ExecResult(id, true, "gh").also { calls++ }
        override suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String): ExecResult =
            ExecResult(id, true, "gh").also { calls++ }
        override suspend fun captureVisualSnapshots(repo: String, branch: String): ExecResult =
            ExecResult(id, true, "gh").also { calls++ }
    }

    @Test
    fun executionModeResolver_zeroVpsActions_neverTouchesVps() = runBlocking {
        var httpCalls = 0
        val http = SandboxHttp { _, _, _, _, _ ->
            httpCalls++
            SandboxResponse(200, """{"ok":true}""", 5)
        }
        val hot = HotSandboxBackend("https://vps.example", "tok", http, CountingBackend(), wakeUrl = "https://wake.example")

        val res = ExecutionModeResolver.resolve(
            requested = ExecutionMode.ZERO_VPS_ACTIONS,
            sandboxUrl = "https://vps.example",
            sandboxWakeUrl = "https://wake.example",
            hotBackend = hot,
        )

        assertEquals(ExecutionMode.ZERO_VPS_ACTIONS, res.effective)
        assertFalse(res.fellBack)
        assertEquals(listOf(ExecutionMode.ZERO_VPS_ACTIONS), res.fallbackChain)
        assertEquals(0, httpCalls)
    }

    @Test
    fun executionModeResolver_hybridMode_staysOrFallsBackToZeroVps() = runBlocking {
        // 1. Healthy VPS stays HYBRID_PHONE_VPS
        val okHot = HotSandboxBackend(
            baseUrl = "https://vps.example",
            token = "tok",
            http = SandboxHttp { _, url, _, _, timeoutMs ->
                assertTrue(url.endsWith("/health"))
                assertEquals(HotSandboxBackend.RESOLVER_HEALTH_TIMEOUT_MS, timeoutMs)
                SandboxResponse(200, """{"ok":true}""", 18)
            },
            fallback = CountingBackend(),
        )
        val okRes = ExecutionModeResolver.resolve(ExecutionMode.HYBRID_PHONE_VPS, "https://vps.example", hotBackend = okHot)
        assertEquals(ExecutionMode.HYBRID_PHONE_VPS, okRes.effective)
        assertFalse(okRes.fellBack)

        // 2. Unreachable VPS falls back cleanly to ZERO_VPS_ACTIONS
        val downHot = HotSandboxBackend(
            baseUrl = "https://vps.example",
            token = "tok",
            http = SandboxHttp { _, _, _, _, _ -> throw IOException("down") },
            fallback = CountingBackend(),
        )
        val fbRes = ExecutionModeResolver.resolve(ExecutionMode.HYBRID_PHONE_VPS, "https://vps.example", hotBackend = downHot)
        assertEquals(ExecutionMode.ZERO_VPS_ACTIONS, fbRes.effective)
        assertTrue(fbRes.fellBack)
        assertEquals(listOf(ExecutionMode.HYBRID_PHONE_VPS, ExecutionMode.ZERO_VPS_ACTIONS), fbRes.fallbackChain)
        assertTrue(fbRes.notice.orEmpty().contains("Sıfır VPS"))
    }

    @Test
    fun executionModeResolver_vpsPersistent_checks3sHealth_wakesAndFallsBackCleanly() = runTest {
        // Case A: Initial 3s health fails -> wakeUrl wakes VPS + updates URL -> stays VPS_PERSISTENT
        val seenCalls = mutableListOf<Pair<String, Long>>()
        var healthCount = 0
        val wakeUrl = "https://wake.run.app"
        val wokenBase = "https://woken-vps.example"
        var persistedUrl = ""
        val wakeHot = HotSandboxBackend(
            baseUrl = "https://cold-vps.example",
            token = "tok",
            http = SandboxHttp { method, url, _, _, timeoutMs ->
                seenCalls += url to timeoutMs
                when {
                    url == wakeUrl && method == "POST" ->
                        SandboxResponse(200, """{"status":"started","url":"$wokenBase"}""", 80)
                    url.endsWith("/health") -> {
                        healthCount++
                        if (healthCount == 1) throw IOException("cold")
                        SandboxResponse(200, """{"ok":true,"persistent_runner":true}""", 25)
                    }
                    else -> SandboxResponse(404, "unexpected", 1)
                }
            },
            fallback = CountingBackend(),
            wakeUrl = wakeUrl,
            wakePollIntervalMs = 5L,
            wakeMaxWaitMs = 200L,
            onUrlUpdated = { persistedUrl = it },
        )
        val wokeRes = ExecutionModeResolver.resolve(
            requested = ExecutionMode.VPS_PERSISTENT,
            sandboxUrl = "https://cold-vps.example",
            sandboxWakeUrl = wakeUrl,
            hotBackend = wakeHot,
        )
        assertEquals(ExecutionMode.VPS_PERSISTENT, wokeRes.effective)
        assertFalse(wokeRes.fellBack)
        assertTrue(wokeRes.wokeVps)
        assertEquals(wokenBase, wokeRes.resolvedSandboxUrl)
        assertEquals(wokenBase, persistedUrl)
        assertEquals(HotSandboxBackend.RESOLVER_HEALTH_TIMEOUT_MS, seenCalls.first().second)

        // Case B: Healthy v1-only VPS (persistent_runner=false) -> falls back 1 step to HYBRID_PHONE_VPS
        val v1OnlyHot = HotSandboxBackend(
            baseUrl = "https://v1.example",
            token = "tok",
            http = SandboxHttp { _, _, _, _, _ ->
                SandboxResponse(200, """{"ok":true,"persistent_runner":false}""", 15)
            },
            fallback = CountingBackend(),
        )
        val v1Res = ExecutionModeResolver.resolve(ExecutionMode.VPS_PERSISTENT, "https://v1.example", hotBackend = v1OnlyHot)
        assertEquals(ExecutionMode.HYBRID_PHONE_VPS, v1Res.effective)
        assertTrue(v1Res.fellBack)
        assertEquals(listOf(ExecutionMode.VPS_PERSISTENT, ExecutionMode.HYBRID_PHONE_VPS), v1Res.fallbackChain)
        assertTrue(v1Res.notice.orEmpty().contains("Hibrit"))

        // Case C: Both health and wake fail -> graceful fallback chain VPS_PERSISTENT -> HYBRID_PHONE_VPS -> ZERO_VPS_ACTIONS
        val deadHot = HotSandboxBackend(
            baseUrl = "https://dead.example",
            token = "tok",
            http = SandboxHttp { method, url, _, _, _ ->
                if (url == wakeUrl && method == "POST") throw IOException("wake timeout")
                throw IOException("unreachable")
            },
            fallback = CountingBackend(),
            wakeUrl = wakeUrl,
            wakePollIntervalMs = 5L,
            wakeMaxWaitMs = 30L,
        )
        val deadRes = ExecutionModeResolver.resolve(
            requested = ExecutionMode.VPS_PERSISTENT,
            sandboxUrl = "https://dead.example",
            sandboxWakeUrl = wakeUrl,
            hotBackend = deadHot,
        )
        assertEquals(ExecutionMode.ZERO_VPS_ACTIONS, deadRes.effective)
        assertTrue(deadRes.fellBack)
        assertTrue(deadRes.wokeVps)
        assertEquals(
            listOf(ExecutionMode.VPS_PERSISTENT, ExecutionMode.HYBRID_PHONE_VPS, ExecutionMode.ZERO_VPS_ACTIONS),
            deadRes.fallbackChain,
        )
        assertFalse(deadRes.notice.isNullOrBlank())
    }

    @Test
    fun vpsFirstExecutionSeam_forMode_respectsZeroVpsVsHybridAndPersistent() = runBlocking {
        var hotCalls = 0
        var ghCalls = 0
        val hot = VpsHotExecutor { _, _ ->
            hotCalls++
            WorkspaceExecutionSeam.ExecResult(true, "vps", "vps-ok")
        }
        val gh = GitHubActionsSeam { _, _ ->
            ghCalls++
            WorkspaceExecutionSeam.ExecResult(true, "github", "gh-ok")
        }

        val zeroSeam = VpsFirstExecutionSeam.forMode(ExecutionMode.ZERO_VPS_ACTIONS, "https://vps.example", hot, gh)
        val r0 = zeroSeam.runBuildAndTest(WorkspaceExecutionSeam.ExecRequest("Suarez1907/coder", "ccr"))
        assertEquals("github", r0.backend)
        assertEquals(0, hotCalls)
        assertEquals(1, ghCalls)

        val hybridSeam = VpsFirstExecutionSeam.forMode(ExecutionMode.HYBRID_PHONE_VPS, "https://vps.example", hot, gh)
        val r1 = hybridSeam.runBuildAndTest(WorkspaceExecutionSeam.ExecRequest("Suarez1907/coder", "ccr"))
        assertEquals("vps", r1.backend)
        assertEquals(1, hotCalls)
        assertEquals(1, ghCalls)

        val persistentSeam = VpsFirstExecutionSeam.forMode(ExecutionMode.VPS_PERSISTENT, "https://vps.example", hot, gh)
        val r2 = persistentSeam.runQuickCheck(WorkspaceExecutionSeam.ExecRequest("Suarez1907/coder", "ccr"))
        assertEquals("vps", r2.backend)
        assertEquals(2, hotCalls)
    }

    @Test
    fun persistentVpsRunnerClient_createJob_enforcesAllowAutoMergeFalseAndRedLines() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody("""{"jobId":"job-v2-101","status":"queued","branch":"feat/x"}"""),
        )

        val client = PersistentVpsRunnerClient(
            baseUrl = server.url("/").toString().trimEnd('/'),
            token = "vps-secret-tok",
            http = OkHttpClient(),
        )
        val req = PersistentVpsRunnerClient.CreateJobRequest(
            repo = "Suarez1907/coder",
            baseBranch = "ccr-cb1cf617-73w6ci",
            prompt = "Implement persistent runner",
            modelBindings = listOf(
                PersistentVpsRunnerClient.ModelBindingPayload(
                    role = "architect",
                    provider = "ANTHROPIC",
                    model = "claude-opus-5-5",
                    baseUrl = "https://api.anthropic.com",
                    apiKey = "sk-ant-mem-only",
                    locked = true,
                ),
                PersistentVpsRunnerClient.ModelBindingPayload(
                    role = "critic",
                    provider = "NVIDIA_NIM",
                    model = "nemotron-3-ultra-550b",
                    baseUrl = "https://integrate.api.nvidia.com/v1",
                    apiKey = "nvapi-critic-mem-only",
                    locked = true,
                ),
            ),
            // Caller tries to set unsafe values -> must be overridden by red-line guard!
            redLines = PersistentVpsRunnerClient.RedLines(
                allowAutoMerge = true,
                blockMain = false,
                lockedArchitectModel = "anthropic/claude-opus-5-5",
            ),
        )

        val created = client.createJob(req)
        assertEquals("job-v2-101", created.jobId)
        assertEquals("queued", created.status)
        assertEquals("feat/x", created.branch)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v2/jobs", recorded.path)
        assertEquals("Bearer vps-secret-tok", recorded.getHeader("Authorization"))

        val bodyJson = JSONObject(recorded.body.readUtf8())
        assertEquals("Suarez1907/coder", bodyJson.getString("repo"))
        assertEquals("ccr-cb1cf617-73w6ci", bodyJson.getString("baseBranch"))
        assertEquals("Implement persistent runner", bodyJson.getString("prompt"))
        assertTrue(bodyJson.getBoolean("enableCriticReview"))
        assertEquals(2, bodyJson.getInt("maxCriticReviewCycles"))

        val redLines = bodyJson.getJSONObject("redLines")
        assertFalse("allowAutoMerge MUST always be forced false", redLines.getBoolean("allowAutoMerge"))
        assertTrue("blockMain MUST always be forced true", redLines.getBoolean("blockMain"))
        assertEquals("anthropic/claude-opus-5-5", redLines.getString("lockedArchitectModel"))

        val bindings = bodyJson.getJSONArray("modelBindings")
        assertEquals(2, bindings.length())
        val arch = bindings.getJSONObject(0)
        assertEquals("architect", arch.getString("role"))
        assertEquals("sk-ant-mem-only", arch.getString("apiKey"))
        assertTrue(arch.getBoolean("locked"))
        val critic = bindings.getJSONObject(1)
        assertEquals("critic", critic.getString("role"))
        assertEquals("nemotron-3-ultra-550b", critic.getString("model"))
        assertEquals("nvapi-critic-mem-only", critic.getString("apiKey"))
        assertTrue(critic.getBoolean("locked"))
    }

    @Test
    fun createJobRejectsInvalidInputsBeforeSending() = runBlocking {
        val client = PersistentVpsRunnerClient(server.url("/").toString())
        val valid = PersistentVpsRunnerClient.CreateJobRequest("owner/repo", "main", "task")
        for (request in listOf(
            valid.copy(repo = " "),
            valid.copy(baseBranch = ""),
            valid.copy(prompt = " "),
            valid.copy(maxBudgetUsd = Double.NaN),
            valid.copy(maxBudgetUsd = -1.0),
        )) {
            try {
                client.createJob(request)
                throw AssertionError("Expected validation failure")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(0, server.requestCount)
        assertTrue(PersistentVpsRunnerClient.JobSummary("job", status = "failed").isTerminalState)
    }

    @Test
    fun cancellingBlockedSseClosesCallPromptly() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val client = PersistentVpsRunnerClient(server.url("/").toString(), http = OkHttpClient())
        val job = launch(Dispatchers.IO) { client.streamEvents("job", onEvent = {}) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        withTimeout(2_000) { job.cancelAndJoin() }
    }

    @Test
    fun persistentVpsRunnerClient_sseReconnectsWithLastEventIdAndSendsControlCommands() = runBlocking {
        // Attempt 1: emits evt-1 and evt-2 then disconnects before terminal event
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                .setBody(
                    "id: evt-1\nevent: progress\ndata: {\"message\":\"Plan hazir\"}\n\n" +
                        "id: evt-2\nevent: progress\ndata: {\"message\":\"Testler calisiyor\",\"step\":2}\n\n",
                ),
        )
        // Attempt 2: reconnects with Last-Event-ID: evt-2 and finishes cleanly
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "id: evt-3\nevent: completed\ndata: {\"message\":\"PR hazir\",\"terminal\":true}\n\n",
                ),
        )
        // Control responses for pause / resume / cancel
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"paused"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"running"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"cancelled"}"""))

        val client = PersistentVpsRunnerClient(
            baseUrl = server.url("/").toString().trimEnd('/'),
            token = "tok-sse",
            http = OkHttpClient(),
            maxReconnectAttempts = 3,
            reconnectBackoffMs = 10L,
        )

        val seenEvents = mutableListOf<PersistentVpsRunnerClient.JobEvent>()
        val reconnectLogs = mutableListOf<String?>()

        val terminal = client.streamEvents(
            jobId = "job-sse-1",
            initialLastEventId = null,
            onEvent = { seenEvents += it },
            onReconnect = { _, lastId, _ -> reconnectLogs += lastId },
        )

        assertNotNull(terminal)
        assertEquals("evt-3", terminal!!.id)
        assertTrue(terminal.isTerminal)
        assertEquals(listOf("evt-1", "evt-2", "evt-3"), seenEvents.map { it.id })
        assertEquals(listOf<String?>("evt-2"), reconnectLogs)

        val sseReq1 = server.takeRequest()
        assertEquals("/v2/jobs/job-sse-1/events", sseReq1.path)
        assertEquals("Bearer tok-sse", sseReq1.getHeader("Authorization"))
        assertNull(sseReq1.getHeader("Last-Event-ID"))

        val sseReq2 = server.takeRequest()
        assertEquals("/v2/jobs/job-sse-1/events", sseReq2.path)
        assertEquals("evt-2", sseReq2.getHeader("Last-Event-ID"))

        val p = client.pause("job-sse-1")
        assertTrue(p.ok)
        assertEquals("paused", p.status)
        val r = client.resume("job-sse-1")
        assertTrue(r.ok)
        assertEquals("running", r.status)
        val c = client.cancel("job-sse-1")
        assertTrue(c.ok)
        assertEquals("cancelled", c.status)

        val pauseReq = server.takeRequest()
        assertEquals("/v2/jobs/job-sse-1/control", pauseReq.path)
        assertEquals("pause", JSONObject(pauseReq.body.readUtf8()).getString("action"))

        val resumeReq = server.takeRequest()
        assertEquals("resume", JSONObject(resumeReq.body.readUtf8()).getString("action"))

        val cancelReq = server.takeRequest()
        assertEquals("cancel", JSONObject(cancelReq.body.readUtf8()).getString("action"))
    }

    @Test
    fun persistentVpsRunnerClient_onReconnected_firesOnceOnFirstLiveSignalAfterReconnect() = runBlocking {
        // Attempt 1: evt-1 gelir, terminal olmadan kopar (erken EOF).
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                .setBody("id: evt-1\nevent: progress\ndata: {\"message\":\"Plan hazir\"}\n\n"),
        )
        // Attempt 2: önce iki keepalive, sonra terminal event. onReconnected yalnızca İLK canlı sinyalde 1 kez.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    ": keepalive\n\n" +
                        ": keepalive\n\n" +
                        "id: evt-2\nevent: completed\ndata: {\"message\":\"PR hazir\",\"terminal\":true}\n\n",
                ),
        )

        val client = PersistentVpsRunnerClient(
            baseUrl = server.url("/").toString().trimEnd('/'),
            token = "tok-keepalive",
            http = OkHttpClient(),
            maxReconnectAttempts = 3,
            reconnectBackoffMs = 5L,
        )

        val reconnectedLogs = mutableListOf<String?>()
        val terminal = client.streamEvents(
            jobId = "job-sse-keepalive",
            onEvent = { },
            onReconnect = { _, _, _ -> },
            onReconnected = { lastId -> reconnectedLogs += lastId },
        )

        assertNotNull(terminal)
        assertEquals("evt-2", terminal!!.id)
        // Her keepalive'da değil: reconnect sonrası ilk canlı sinyalde bir kez, son eventId ile.
        assertEquals(listOf<String?>("evt-1"), reconnectedLogs)

        server.takeRequest() // attempt 1
        val sseReq2 = server.takeRequest()
        assertEquals("evt-1", sseReq2.getHeader("Last-Event-ID"))
    }

    @Test
    fun persistentVpsRunnerClient_onReconnected_neverFiresWithoutReconnect() = runBlocking {
        // Tek bağlantıda keepalive + terminal: hiç reconnect yok -> onReconnected ASLA çağrılmaz.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    ": keepalive\n\n" +
                        "id: evt-1\nevent: completed\ndata: {\"message\":\"bitti\",\"terminal\":true}\n\n",
                ),
        )
        val client = PersistentVpsRunnerClient(
            baseUrl = server.url("/").toString().trimEnd('/'),
            token = "tok-no-reconnect",
            http = OkHttpClient(),
            maxReconnectAttempts = 3,
            reconnectBackoffMs = 5L,
        )
        var reconnectedCalls = 0
        val terminal = client.streamEvents(
            jobId = "job-sse-clean",
            onEvent = { },
            onReconnected = { reconnectedCalls++ },
        )
        assertNotNull(terminal)
        assertEquals(0, reconnectedCalls)
    }
}
