package com.suarez.coder.execution

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class WakeSandboxUrlSyncTest {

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

    @Test
    fun parseWakeSandboxUrl_readsSandboxUrlAliasesThenIp() {
        assertEquals(
            "https://1.1.1.1.sslip.io",
            PersistentVpsRunnerClient.parseWakeSandboxUrl(
                """{"sandbox_url":"https://1.1.1.1.sslip.io/","sandboxUrl":"https://2.2.2.2.sslip.io","url":"https://3.3.3.3.sslip.io","ip":"4.4.4.4"}""",
            ),
        )
        assertEquals(
            "https://2.2.2.2.sslip.io",
            PersistentVpsRunnerClient.parseWakeSandboxUrl(
                """{"sandbox_url":"  ","sandboxUrl":"https://2.2.2.2.sslip.io","url":"https://3.3.3.3.sslip.io","ip":"4.4.4.4"}""",
            ),
        )
        assertEquals(
            "http://34.12.34.56:8080",
            PersistentVpsRunnerClient.parseWakeSandboxUrl(
                """{"url":"http://34.12.34.56:8080","ip":"8.8.8.8"}""",
            ),
        )
        assertEquals(
            "https://34.10.20.30.sslip.io",
            PersistentVpsRunnerClient.parseWakeSandboxUrl("""{"status":"started","ip":"34.10.20.30"}"""),
        )
        assertNull(PersistentVpsRunnerClient.parseWakeSandboxUrl("""{"ip":"999.1.2.3"}"""))
        assertNull(PersistentVpsRunnerClient.parseWakeSandboxUrl("""{"ip":"01.2.3.4"}"""))
        assertNull(PersistentVpsRunnerClient.parseWakeSandboxUrl("""{"sandbox_url":"not a url"}"""))
        assertNull(PersistentVpsRunnerClient.parseWakeSandboxUrl("not-json"))
    }

    @Test
    fun describeWakeUrlChange_notifiesOnlyWhenSslipUrlDiffersFromStored() {
        val changed = PersistentVpsRunnerClient.describeWakeUrlChange(
            """{"sandboxUrl":"https://8.8.8.8.sslip.io"}""",
            "https://1.2.3.4.sslip.io",
        )
        assertEquals("https://8.8.8.8.sslip.io", changed!!.url)
        assertEquals("VPS yeni IP'ye güncellendi: https://8.8.8.8.sslip.io", changed.notice)

        assertNull(
            PersistentVpsRunnerClient.describeWakeUrlChange(
                """{"url":"https://8.8.8.8.sslip.io/"}""",
                "https://8.8.8.8.sslip.io",
            ),
        )

        val legacy = PersistentVpsRunnerClient.describeWakeUrlChange(
            """{"url":"http://34.12.34.56:8080"}""",
            "https://1.2.3.4.sslip.io",
        )
        assertEquals("http://34.12.34.56:8080", legacy!!.url)
        assertNull(legacy.notice)
    }

    @Test
    fun applyWakeResponse_persistsNewSslipUrl_andCreateJobUsesItImmediately() = runBlocking {
        val noticed = PersistentVpsRunnerClient("https://1.2.3.4.sslip.io", "tok")
        val update = noticed.applyWakeResponse("""{"ip":"34.10.20.30"}""")
        assertEquals("https://34.10.20.30.sslip.io", noticed.currentBaseUrl())
        assertEquals("VPS yeni IP'ye güncellendi: https://34.10.20.30.sslip.io", update!!.notice)
        assertNull(noticed.applyWakeResponse("""{"sandbox_url":"https://34.10.20.30.sslip.io"}"""))

        server.enqueue(
            MockResponse().setResponseCode(201).setBody("""{"jobId":"job-new-ip","status":"queued"}"""),
        )
        val fresh = server.url("/").toString().trimEnd('/')
        val client = PersistentVpsRunnerClient("https://1.2.3.4.sslip.io", "tok", http = OkHttpClient())
        val swapped = client.applyWakeResponse("""{"url":"$fresh"}""")
        assertEquals(fresh, swapped!!.url)
        assertEquals(fresh, client.currentBaseUrl())

        val created = client.createJob(
            PersistentVpsRunnerClient.CreateJobRequest(
                repo = "Suarez1907/Tessera",
                baseBranch = "ccr-cb1cf617-73w6ci",
                prompt = "sync ip",
            ),
        )
        assertEquals("job-new-ip", created.jobId)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v2/jobs", recorded.path)
        assertTrue(recorded.requestUrl.toString().startsWith(fresh))
    }

    @Test
    fun postWakeBackoff_isShortExponentialAndCapped() {
        assertEquals(500L, HotSandboxBackend.postWakeBackoffDelayMs(1, 500L, 3_000L))
        assertEquals(1_000L, HotSandboxBackend.postWakeBackoffDelayMs(2, 500L, 3_000L))
        assertEquals(2_000L, HotSandboxBackend.postWakeBackoffDelayMs(3, 500L, 3_000L))
        assertEquals(4_000L, HotSandboxBackend.postWakeBackoffDelayMs(4, 500L, 60_000L))
        assertEquals(10L, HotSandboxBackend.postWakeBackoffDelayMs(2, 500L, 10L))
        assertEquals(0L, HotSandboxBackend.postWakeBackoffDelayMs(1, 0L, 10L))
    }

    @Test
    fun wake_adoptsSslipIp_andProbesV2HealthBeforeThePendingJob() = runBlocking {
        val wakeUrl = "https://wake.example/wake"
        val stored = "https://1.2.3.4.sslip.io"
        val fresh = "https://34.10.20.30.sslip.io"
        val calls = mutableListOf<String>()
        var persisted: String? = null
        val progress = mutableListOf<String>()
        val http = SandboxHttp { method, url, _, _, _ ->
            calls += "$method $url"
            when {
                url == wakeUrl && method == "POST" ->
                    SandboxResponse(200, """{"status":"started","ip":"34.10.20.30"}""", 20)
                url == "$fresh/v2/health" ->
                    SandboxResponse(200, """{"ok":true,"persistent_runner":true}""", 12)
                url == "$fresh/v1/jobs" && method == "POST" ->
                    SandboxResponse(200, """{"status":"ok","code":0,"log":"built"}""", 30)
                else -> SandboxResponse(404, "unexpected $method $url", 1)
            }
        }
        val hot = HotSandboxBackend(
            baseUrl = stored,
            token = "tok",
            http = http,
            fallback = CountingBackend(),
            wakeUrl = wakeUrl,
            wakePollIntervalMs = 1L,
            wakeMaxWaitMs = 5_000L,
            postWakeHealthBackoffMs = 1L,
            onUrlUpdated = { persisted = it },
            onProgress = { progress += it },
        )

        val result = hot.runBuildAndTest("Suarez1907/Tessera", "ccr-cb1cf617-73w6ci", "./gradlew test")

        assertEquals("sandbox", result.backendId)
        assertTrue(result.ok)
        assertNull(result.notice)
        assertEquals(fresh, persisted)
        assertEquals(fresh, hot.currentBaseUrl())
        assertEquals("VPS yeni IP'ye güncellendi: $fresh", hot.urlUpdateNotice())
        assertEquals(listOf("VPS yeni IP'ye güncellendi: $fresh"), progress)
        assertTrue(calls.any { it == "GET $stored/health" })
        assertTrue(calls.any { it == "GET $fresh/v2/health" })
        assertTrue(calls.any { it == "POST $fresh/v1/jobs" })
    }

    @Test
    fun resolver_persistsNewIp_andRetriesV2BeforeHybridFallback() = runBlocking {
        val wakeUrl = "https://wake.example/wake"
        val stored = "https://1.2.3.4.sslip.io"
        val fresh = "https://9.9.9.9.sslip.io"
        var v2 = 0
        var jobs = 0
        var legacy = 0
        var persisted = ""
        val http = SandboxHttp { method, url, _, _, _ ->
            when {
                url == wakeUrl && method == "POST" ->
                    SandboxResponse(200, """{"sandbox_url":"$fresh","ip":"1.1.1.1"}""", 10)
                url.endsWith("/v2/jobs/health") -> {
                    jobs++
                    if (jobs >= 2) SandboxResponse(200, """{"ok":true,"mode":"vps_persistent"}""", 8)
                    else SandboxResponse(503, "booting", 1)
                }
                url.endsWith("/v2/health") -> {
                    v2++
                    SandboxResponse(503, "no-v2-alias", 1)
                }
                url.endsWith("/health") -> {
                    legacy++
                    if (legacy == 1) throw IOException("cold")
                    SandboxResponse(200, """{"ok":true,"persistent_runner":false}""", 5)
                }
                else -> SandboxResponse(404, "unexpected", 1)
            }
        }
        val hot = HotSandboxBackend(
            baseUrl = stored,
            token = "tok",
            http = http,
            fallback = CountingBackend(),
            wakeUrl = wakeUrl,
            wakePollIntervalMs = 60_000L,
            wakeMaxWaitMs = 30_000L,
            postWakeHealthBackoffMs = 1L,
            onUrlUpdated = { persisted = it },
        )

        val res = ExecutionModeResolver.resolve(
            requested = ExecutionMode.VPS_PERSISTENT,
            sandboxUrl = stored,
            sandboxWakeUrl = wakeUrl,
            hotBackend = hot,
        )

        assertEquals(ExecutionMode.VPS_PERSISTENT, res.effective)
        assertFalse(res.fellBack)
        assertTrue(res.wokeVps)
        assertEquals(fresh, res.resolvedSandboxUrl)
        assertEquals(fresh, persisted)
        assertEquals("VPS yeni IP'ye güncellendi: $fresh", res.urlUpdateNotice)
        assertEquals(2, v2)
        assertEquals(2, jobs)
        assertTrue(legacy >= 2)
    }

    @Test
    fun resolver_fallsBackToHybridOnlyAfterThreeV2HealthAttempts() = runBlocking {
        val wakeUrl = "https://wake.example/wake"
        var v2 = 0
        var jobs = 0
        var legacy = 0
        val http = SandboxHttp { method, url, _, _, _ ->
            when {
                url == wakeUrl && method == "POST" ->
                    SandboxResponse(200, """{"url":"https://5.5.5.5.sslip.io"}""", 5)
                url.endsWith("/v2/jobs/health") -> {
                    jobs++
                    SandboxResponse(503, "down", 1)
                }
                url.endsWith("/v2/health") -> {
                    v2++
                    SandboxResponse(503, "down", 1)
                }
                url.endsWith("/health") -> {
                    legacy++
                    if (legacy == 1) throw IOException("cold")
                    SandboxResponse(200, """{"ok":true,"persistent_runner":false}""", 4)
                }
                else -> SandboxResponse(404, "no", 1)
            }
        }
        val hot = HotSandboxBackend(
            baseUrl = "https://1.2.3.4.sslip.io",
            token = "tok",
            http = http,
            fallback = CountingBackend(),
            wakeUrl = wakeUrl,
            wakePollIntervalMs = 60_000L,
            wakeMaxWaitMs = 30_000L,
            postWakeHealthBackoffMs = 1L,
        )

        val res = ExecutionModeResolver.resolve(
            requested = ExecutionMode.VPS_PERSISTENT,
            sandboxUrl = "https://1.2.3.4.sslip.io",
            sandboxWakeUrl = wakeUrl,
            hotBackend = hot,
        )

        assertEquals(ExecutionMode.HYBRID_PHONE_VPS, res.effective)
        assertTrue(res.fellBack)
        assertEquals(HotSandboxBackend.POST_WAKE_HEALTH_ATTEMPTS, v2)
        assertEquals(HotSandboxBackend.POST_WAKE_HEALTH_ATTEMPTS, jobs)
        assertEquals(1 + HotSandboxBackend.POST_WAKE_HEALTH_ATTEMPTS, legacy)
        assertTrue(res.notice.orEmpty().contains("Hibrit"))
        assertEquals("VPS yeni IP'ye güncellendi: https://5.5.5.5.sslip.io", res.urlUpdateNotice)
    }

    private class CountingBackend : ExecutionBackend {
        override val id = "github"
        override suspend fun runBuildAndTest(repo: String, branch: String, command: String) =
            ExecResult(id, true, "github")
        override suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String) =
            ExecResult(id, true, "github")
        override suspend fun captureVisualSnapshots(repo: String, branch: String) =
            ExecResult(id, true, "github")
    }
}
