package com.suarez.coder.vps

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

class VpsHttpScopedTokenTest {
    private val adminToken = "admin-token-admin-token-admin-token-0001"
    private val jobsToken = "jobs-token-jobs-token-jobs-token-00002"
    private val readToken = "read-token-read-token-read-token-0003"
    private var server: VpsHttpServer? = null
    private val client =
        OkHttpClient
            .Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    private fun startServer(): VpsHttpServer =
        VpsHttpServer(
            requestedPort = 0,
            host = "127.0.0.1",
            token = adminToken,
            toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-tools-").toFile(),
            readToken = readToken,
            jobsToken = jobsToken,
            engine =
                object : VpsJobEngine {
                    override suspend fun run(ctx: VpsJobContext) {}
                },
            keepAliveMs = 100L,
        ).also {
            it.start()
            server = it
        }

    /** Returns the HTTP status for a request made with [token] (null sends no Authorization header). */
    private fun status(
        s: VpsHttpServer,
        method: String,
        path: String,
        token: String?,
    ): Int {
        val body = if (method == "GET") null else "{}".toRequestBody("application/json".toMediaType())
        val b = Request.Builder().url("http://127.0.0.1:${s.port}$path").method(method, body)
        if (token != null) b.header("Authorization", "Bearer $token")
        client.newCall(b.build()).execute().use { return it.code }
    }

    @Test
    fun requiredScopeClassifiesReadJobsAndAdminRoutes() {
        val cases =
            listOf(
                Triple("GET", "/v2/jobs", TokenScope.READ),
                Triple("GET", "/v2/jobs/abc", TokenScope.READ),
                Triple("GET", "/v2/jobs/abc/events", TokenScope.READ),
                Triple("GET", "/v2/jobs/abc/pictures/3", TokenScope.READ),
                Triple("GET", "/v2/jobs/abc/report", TokenScope.READ),
                Triple("GET", "/v2/queue", TokenScope.READ),
                Triple("GET", "/v2/rooms/status", TokenScope.READ),
                Triple("GET", "/health", TokenScope.READ),
                Triple("POST", "/v2/jobs", TokenScope.JOBS),
                Triple("POST", "/v2/jobs/go-back", TokenScope.JOBS),
                Triple("POST", "/v2/jobs/abc/control", TokenScope.JOBS),
                Triple("POST", "/v2/jobs/abc/messages", TokenScope.JOBS),
                Triple("POST", "/v2/jobs/abc/resume", TokenScope.JOBS),
                Triple("POST", "/v2/jobs/tools/shell", TokenScope.ADMIN),
                Triple("POST", "/v2/jobs/tools/verify-web-ui", TokenScope.ADMIN),
                Triple("POST", "/v2/jobs/tools/security-gate", TokenScope.ADMIN),
                Triple("POST", "/v2/pulls/merge", TokenScope.ADMIN),
                Triple("POST", "/v2/releases/publish", TokenScope.ADMIN),
                Triple("POST", "/v2/autopilot/heal", TokenScope.ADMIN),
                Triple("POST", "/v2/gardener/run", TokenScope.ADMIN),
                Triple("POST", "/v2/chat/sessions", TokenScope.ADMIN),
                Triple("DELETE", "/v2/jobs/abc", TokenScope.ADMIN),
                Triple("GET", "/v2/jobs/abc/future-route", TokenScope.ADMIN),
                Triple("POST", "/v2/jobs/abc/future-route", TokenScope.ADMIN),
            )
        for ((method, path, expected) in cases) {
            assertEquals("$method $path", expected, VpsHttpServer.requiredScope(method, path))
        }
    }

    @Test
    fun readTokenReachesReadRoutesOnly() {
        val s = startServer()
        assertNotEquals(401, status(s, "GET", "/v2/jobs", readToken))
        assertNotEquals(401, status(s, "GET", "/v2/queue", readToken))
        assertEquals(401, status(s, "POST", "/v2/jobs", readToken))
        assertEquals(401, status(s, "POST", "/v2/jobs/tools/shell", readToken))
        assertEquals(401, status(s, "POST", "/v2/pulls/merge", readToken))
    }

    @Test
    fun jobsTokenCreatesAndControlsJobsButNeverRunsAdminRoutes() {
        val s = startServer()
        assertNotEquals(401, status(s, "GET", "/v2/jobs", jobsToken))
        assertNotEquals(401, status(s, "POST", "/v2/jobs", jobsToken))
        assertNotEquals(401, status(s, "POST", "/v2/jobs/abc/control", jobsToken))
        assertEquals(401, status(s, "POST", "/v2/jobs/tools/shell", jobsToken))
        assertEquals(401, status(s, "POST", "/v2/jobs/tools/verify-web-ui", jobsToken))
        assertEquals(401, status(s, "POST", "/v2/jobs/tools/security-gate", jobsToken))
        assertEquals(401, status(s, "POST", "/v2/pulls/merge", jobsToken))
        assertEquals(401, status(s, "POST", "/v2/releases/publish", jobsToken))
        assertEquals(401, status(s, "POST", "/v2/gardener/run", jobsToken))
        assertEquals(401, status(s, "POST", "/v2/chat/sessions", jobsToken))
        assertEquals(401, status(s, "GET", "/v2/jobs/abc/future-route", jobsToken))
    }

    @Test
    fun adminTokenReachesEveryRoute() {
        val s = startServer()
        assertNotEquals(401, status(s, "GET", "/v2/jobs", adminToken))
        assertNotEquals(401, status(s, "POST", "/v2/jobs", adminToken))
        assertNotEquals(401, status(s, "POST", "/v2/jobs/tools/shell", adminToken))
        assertNotEquals(401, status(s, "POST", "/v2/pulls/merge", adminToken))
    }

    @Test
    fun missingWrongOrRevokedTokensAreRejected() {
        val s = startServer()
        assertEquals(401, status(s, "GET", "/v2/jobs", null))
        assertEquals(401, status(s, "GET", "/v2/jobs", "not-a-token"))
        assertEquals(401, status(s, "POST", "/v2/jobs/tools/shell", null))
    }

    @Test
    fun blankScopedTokensGrantNothing() {
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = adminToken,
                toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-tools-").toFile(),
                engine = object : VpsJobEngine { override suspend fun run(ctx: VpsJobContext) {} },
                keepAliveMs = 100L,
            ).also {
                it.start()
                server = it
            }
        // Without scoped tokens configured, a blank "" bearer must not match a blank token.
        assertEquals(401, status(s, "GET", "/v2/jobs", ""))
        assertEquals(401, status(s, "GET", "/v2/jobs", null))
        assertNotEquals(401, status(s, "GET", "/v2/jobs", adminToken))
    }
}
