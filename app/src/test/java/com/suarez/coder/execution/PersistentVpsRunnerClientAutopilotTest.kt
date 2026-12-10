package com.suarez.coder.execution

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class PersistentVpsRunnerClientAutopilotTest {
    private lateinit var server: MockWebServer
    private lateinit var client: PersistentVpsRunnerClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val http =
            OkHttpClient
                .Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build()
        client =
            PersistentVpsRunnerClient(
                baseUrl = server.url("/").toString().trimEnd('/'),
                token = "test-token",
                http = http,
            )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun json(
        code: Int,
        body: String,
    ): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private val statusBody =
        """{"ok":true,"paused":false,"pauseReason":"","cooldownMs":3600000,"maxActivePerRepo":3,""" +
            """"totalEntries":2,"activeEntries":1,"recentEntries":1,"allowAutoMerge":false,"blockMain":true,""" +
            """"entries":[{"repo":"Suarez1907/Tessera","fingerprint":"0123456789abcdef","jobId":"job-1",""" +
            """"startedAtMs":1000,"completedAtMs":null,"status":"active"},""" +
            """{"repo":"Suarez1907/Tessera","fingerprint":"fedcba9876543210","jobId":"job-0",""" +
            """"startedAtMs":500,"completedAtMs":900,"status":"completed"}]}"""

    @Test
    fun fetchAutopilotStatus_parsesSnapshotAndSendsAuth() =
        runBlocking {
            server.enqueue(json(200, statusBody))
            val snap = client.fetchAutopilotStatus()
            assertFalse(snap.paused)
            assertEquals("", snap.pauseReason)
            assertEquals(1, snap.activeCount)
            assertEquals(1, snap.recentEntries)
            assertEquals(2, snap.totalEntries)
            assertEquals(3_600_000L, snap.cooldownMs)
            assertFalse(snap.allowAutoMerge)
            assertTrue(snap.blockMain)
            assertEquals(2, snap.entries.size)
            assertEquals("0123456789abcdef", snap.entries[0].fingerprint)
            assertEquals(null, snap.entries[0].completedAtMs)
            assertEquals(900L, snap.entries[1].completedAtMs)
            val req = server.takeRequest()
            assertEquals("GET", req.method)
            assertEquals("/v2/autopilot/status", req.path)
            assertEquals("Bearer test-token", req.getHeader("Authorization"))
        }

    @Test
    fun pauseAutopilot_postsReasonAndParsesSnapshot() =
        runBlocking {
            server.enqueue(
                json(
                    200,
                    statusBody
                        .replace("\"paused\":false", "\"paused\":true")
                        .replace("\"pauseReason\":\"\"", "\"pauseReason\":\"bakım\""),
                ),
            )
            val snap = client.pauseAutopilot("bakım")
            assertTrue(snap.paused)
            assertEquals("bakım", snap.pauseReason)
            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals("/v2/autopilot/pause", req.path)
            assertEquals("bakım", JSONObject(req.body.readUtf8()).optString("reason"))
            assertEquals("Bearer test-token", req.getHeader("Authorization"))
        }

    @Test
    fun resumeAutopilot_postsAndParsesSnapshot() =
        runBlocking {
            server.enqueue(json(200, statusBody))
            val snap = client.resumeAutopilot()
            assertFalse(snap.paused)
            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals("/v2/autopilot/resume", req.path)
        }

    @Test
    fun triggerHeal_202_returnsQueuedAndSendsContractFields() =
        runBlocking {
            server.enqueue(
                json(
                    202,
                    """{"ok":true,"status":"queued","jobId":"job-9","branch":"fix/autopilot-abc",""" +
                        """"fingerprint":"0123456789abcdef","category":"TEST_FAILURE",""" +
                        """"allowAutoMerge":false,"blockMain":true,"draftPr":true}""",
                ),
            )
            val result =
                client.triggerAutopilotHeal(
                    PersistentVpsRunnerClient.AutopilotHealRequest(
                        repo = "Suarez1907/Tessera",
                        baseBranch = "main",
                        log = "AssertionError expected:<1> but was:<2>",
                        commitSha = "abc123",
                        source = "PR_CHECK",
                    ),
                )
            val queued = result as PersistentVpsRunnerClient.AutopilotHealUiResult.Queued
            assertEquals("job-9", queued.jobId)
            assertEquals("fix/autopilot-abc", queued.branch)
            assertEquals("0123456789abcdef", queued.fingerprint)
            assertEquals("TEST_FAILURE", queued.category)
            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals("/v2/autopilot/heal", req.path)
            assertEquals("Bearer test-token", req.getHeader("Authorization"))
            val sent = JSONObject(req.body.readUtf8())
            assertEquals("Suarez1907/Tessera", sent.optString("repo"))
            assertEquals("main", sent.optString("baseBranch"))
            assertEquals("abc123", sent.optString("commitSha"))
            assertEquals("PR_CHECK", sent.optString("source"))
            assertFalse(sent.has("allowAutoMerge"))
            assertFalse(sent.has("blockMain"))
        }

    @Test
    fun triggerHeal_409Cooldown_returnsBlockedWithRetryAfter() =
        runBlocking {
            server.enqueue(
                json(
                    409,
                    """{"ok":false,"status":"COOLDOWN","fingerprint":"0123456789abcdef","retryAfterMs":123000}""",
                ),
            )
            val result =
                client.triggerAutopilotHeal(
                    PersistentVpsRunnerClient.AutopilotHealRequest(repo = "Suarez1907/Tessera", log = "x"),
                )
            val blocked = result as PersistentVpsRunnerClient.AutopilotHealUiResult.Blocked
            assertEquals("COOLDOWN", blocked.status)
            assertEquals(123_000L, blocked.retryAfterMs)
            assertTrue(blocked.message.isNotBlank())
        }

    @Test
    fun triggerHeal_409Paused_returnsBlockedWithReason() =
        runBlocking {
            server.enqueue(json(409, """{"ok":false,"status":"PAUSED","error":"bakım modu"}"""))
            val result =
                client.triggerAutopilotHeal(
                    PersistentVpsRunnerClient.AutopilotHealRequest(repo = "Suarez1907/Tessera", log = "x"),
                )
            val blocked = result as PersistentVpsRunnerClient.AutopilotHealUiResult.Blocked
            assertEquals("PAUSED", blocked.status)
            assertEquals("bakım modu", blocked.message)
        }

    @Test
    fun triggerHeal_422_returnsNotHealable() =
        runBlocking {
            server.enqueue(
                json(
                    422,
                    """{"ok":false,"status":"NOT_HEALABLE","category":"FLAKY_INFRA",""" +
                        """"fingerprint":"fedcba9876543210","error":"geçici altyapı hatası"}""",
                ),
            )
            val result =
                client.triggerAutopilotHeal(
                    PersistentVpsRunnerClient.AutopilotHealRequest(repo = "Suarez1907/Tessera", log = "HTTP 503"),
                )
            val notHealable = result as PersistentVpsRunnerClient.AutopilotHealUiResult.NotHealable
            assertEquals("NOT_HEALABLE", notHealable.status)
            assertEquals("FLAKY_INFRA", notHealable.category)
            assertEquals("geçici altyapı hatası", notHealable.message)
        }

    @Test
    fun triggerHeal_401_returnsFailedWithoutLeakingToken() =
        runBlocking {
            server.enqueue(json(401, """{"ok":false,"error":"Geçersiz veya eksik Bearer token"}"""))
            val result =
                client.triggerAutopilotHeal(
                    PersistentVpsRunnerClient.AutopilotHealRequest(repo = "Suarez1907/Tessera", log = "x"),
                )
            val failed = result as PersistentVpsRunnerClient.AutopilotHealUiResult.Failed
            assertEquals(401, failed.code)
            assertFalse(failed.message.contains("test-token"))
        }

    @Test
    fun fetchAutopilotStatus_401_throwsSafeMessage() =
        runBlocking {
            server.enqueue(json(401, """{"ok":false,"error":"Geçersiz veya eksik Bearer token"}"""))
            try {
                client.fetchAutopilotStatus()
                fail("401 bekleniyordu")
            } catch (e: PersistentVpsRunnerClient.PersistentRunnerException) {
                assertEquals(401, e.code)
                assertFalse(e.message.orEmpty().contains("test-token"))
            }
        }

    @Test
    fun triggerHeal_networkError_returnsFailed() =
        runBlocking {
            server.shutdown()
            val dead =
                PersistentVpsRunnerClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                    token = "test-token",
                    http = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).build(),
                )
            val result =
                dead.triggerAutopilotHeal(
                    PersistentVpsRunnerClient.AutopilotHealRequest(repo = "Suarez1907/Tessera", log = "x"),
                )
            val failed = result as PersistentVpsRunnerClient.AutopilotHealUiResult.Failed
            assertEquals(0, failed.code)
            assertFalse(failed.message.contains("test-token"))
        }
}
