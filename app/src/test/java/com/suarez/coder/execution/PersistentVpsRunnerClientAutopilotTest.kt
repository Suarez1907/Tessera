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

    private fun bindingJson(
        role: String,
        apiKey: String,
        locked: Boolean = false,
    ): JSONObject =
        PersistentVpsRunnerClient
            .ModelBindingPayload(
                role = role,
                provider = "deepseek",
                model = "deepseek-chat",
                baseUrl = "https://api.deepseek.com",
                apiKey = apiKey,
                locked = locked,
            ).toJson()

    @Test
    fun healRequest_serializesCredentialsAndBindings() {
        val request =
            PersistentVpsRunnerClient.AutopilotHealRequest(
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                log = "AssertionError",
                commitSha = "abc123",
                source = "STACKTRACE",
                githubToken = "gh-secret-token",
                apiKey = "llm-secret-key",
                baseUrl = "https://api.deepseek.com",
                model = "deepseek-chat",
                bindings =
                    listOf(
                        bindingJson("implementer", "llm-secret-key"),
                        bindingJson("architect", "arch-secret-key", locked = true),
                    ),
            )
        val sent = request.toJson()
        assertEquals("gh-secret-token", sent.optString("githubToken"))
        assertEquals("llm-secret-key", sent.optString("apiKey"))
        assertEquals("https://api.deepseek.com", sent.optString("baseUrl"))
        assertEquals("deepseek-chat", sent.optString("model"))
        val bindings = sent.optJSONArray("bindings")
        assertEquals(2, bindings.length())
        assertEquals("implementer", bindings.optJSONObject(0).optString("role"))
        assertEquals("llm-secret-key", bindings.optJSONObject(0).optString("apiKey"))
        assertEquals("architect", bindings.optJSONObject(1).optString("role"))
        assertTrue(bindings.optJSONObject(1).optBoolean("locked"))
        assertEquals("arch-secret-key", bindings.optJSONObject(1).optString("apiKey"))
    }

    @Test
    fun healRequest_omitsBindingsWhenEmpty() {
        val sent =
            PersistentVpsRunnerClient
                .AutopilotHealRequest(
                    repo = "Suarez1907/Tessera",
                    log = "x",
                ).toJson()
        assertFalse(sent.has("bindings"))
        assertFalse(sent.has("githubToken"))
        assertFalse(sent.has("apiKey"))
    }

    @Test
    fun healRequest_prCheck_emptyLogWithCommitSha() {
        val sent =
            PersistentVpsRunnerClient
                .AutopilotHealRequest(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    log = "",
                    commitSha = "deadbeefcafe",
                    source = "PR_CHECK",
                    githubToken = "gh-secret-token",
                    apiKey = "llm-secret-key",
                    baseUrl = "https://api.deepseek.com",
                    model = "deepseek-chat",
                ).toJson()
        assertEquals("", sent.optString("log"))
        assertEquals("deadbeefcafe", sent.optString("commitSha"))
        assertEquals("PR_CHECK", sent.optString("source"))
        assertEquals("gh-secret-token", sent.optString("githubToken"))
        assertEquals("llm-secret-key", sent.optString("apiKey"))
    }

    @Test
    fun triggerHeal_prCheck_sendsEmptyLogAndCredentials() =
        runBlocking {
            server.enqueue(
                json(
                    202,
                    """{"ok":true,"status":"queued","jobId":"job-10","branch":"fix/autopilot-abc",""" +
                        """"fingerprint":"0123456789abcdef","category":"TEST_FAILURE"}""",
                ),
            )
            val result =
                client.triggerAutopilotHeal(
                    PersistentVpsRunnerClient.AutopilotHealRequest(
                        repo = "Suarez1907/Tessera",
                        baseBranch = "main",
                        log = "",
                        commitSha = "deadbeefcafe",
                        source = "PR_CHECK",
                        githubToken = "gh-secret-token",
                        apiKey = "llm-secret-key",
                        baseUrl = "https://api.deepseek.com",
                        model = "deepseek-chat",
                        bindings = listOf(bindingJson("implementer", "llm-secret-key")),
                    ),
                )
            assertTrue(result is PersistentVpsRunnerClient.AutopilotHealUiResult.Queued)
            val sent = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("", sent.optString("log"))
            assertEquals("deadbeefcafe", sent.optString("commitSha"))
            assertEquals("PR_CHECK", sent.optString("source"))
            assertEquals("gh-secret-token", sent.optString("githubToken"))
            assertEquals("llm-secret-key", sent.optString("apiKey"))
            assertEquals(1, sent.optJSONArray("bindings").length())
        }

    @Test
    fun triggerHeal_errorBodyEchoingSecrets_isRedacted() =
        runBlocking {
            server.enqueue(
                json(
                    422,
                    """{"ok":false,"status":"NOT_HEALABLE","category":"UNKNOWN",""" +
                        """"error":"bad key llm-secret-key with gh-secret-token"}""",
                ),
            )
            val result =
                client.triggerAutopilotHeal(
                    PersistentVpsRunnerClient.AutopilotHealRequest(
                        repo = "Suarez1907/Tessera",
                        log = "",
                        commitSha = "deadbeefcafe",
                        source = "PR_CHECK",
                        githubToken = "gh-secret-token",
                        apiKey = "llm-secret-key",
                        bindings = listOf(bindingJson("architect", "arch-secret-key", locked = true)),
                    ),
                )
            val notHealable = result as PersistentVpsRunnerClient.AutopilotHealUiResult.NotHealable
            assertFalse(notHealable.message.contains("llm-secret-key"))
            assertFalse(notHealable.message.contains("gh-secret-token"))
            assertFalse(notHealable.message.contains("arch-secret-key"))
            assertTrue(notHealable.message.contains("***"))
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
