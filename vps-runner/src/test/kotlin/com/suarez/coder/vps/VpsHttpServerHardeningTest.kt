package com.suarez.coder.vps

import kotlinx.coroutines.CompletableDeferred
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class VpsHttpServerHardeningTest {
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

    private fun startServer(engine: VpsJobEngine): VpsHttpServer =
        VpsHttpServer(
            requestedPort = 0,
            host = "127.0.0.1",
            token = "sekret",
            toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-tools-").toFile(),
            engine = engine,
            keepAliveMs = 100L,
        ).also {
            it.start()
            server = it
        }

    private fun post(
        s: VpsHttpServer,
        path: String,
        body: String,
    ): Pair<Int, String> {
        val req =
            Request
                .Builder()
                .url("http://127.0.0.1:${s.port}$path")
                .header("Authorization", "Bearer sekret")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
        client.newCall(req).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    private fun get(
        s: VpsHttpServer,
        path: String,
    ): Pair<Int, String> {
        val req =
            Request
                .Builder()
                .url("http://127.0.0.1:${s.port}$path")
                .header("Authorization", "Bearer sekret")
                .build()
        client.newCall(req).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    @Test
    fun unknownEndpointsDoNotReflectPaths() {
            val s = startServer(object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {}
            })
            for (path in listOf("/v2/jobs/private-sentinel/unrecognized", "/v2/chat/sessions/private-sentinel/unknown")) {
                val (code, body) = get(s, path)
                assertEquals(404, code)
                assertFalse(body.contains("private-sentinel"))
            }
        }

    @Test
    fun postJobsRejectsPayloadOver4MbWith413() {
        val s =
            startServer(
                object : VpsJobEngine {
                    override suspend fun run(ctx: VpsJobContext) {}
                },
            )
        val hugePrompt = "x".repeat(VpsHttpServer.MAX_JOB_BODY_BYTES + 2048)
        val payload =
            JSONObject()
                .put("repo", "Suarez1907/Tessera")
                .put("baseBranch", "main")
                .put("newBranch", "feat/oversized")
                .put("prompt", hugePrompt)
                .toString()

        val (code, raw) = post(s, "/v2/jobs", payload)
        assertEquals(413, code)
        assertFalse(JSONObject(raw).getBoolean("ok"))
        assertTrue(JSONObject(raw).getString("error").contains("büyük"))
        assertTrue(s.registry.jobs.isEmpty())
    }

    @Test
    fun postJobsRejectsDuplicateActiveRepoAndBranchWith409AndAllowsRestartAfterCompletion() {
        val gate = CompletableDeferred<Unit>()
        val s =
            startServer(
                object : VpsJobEngine {
                    override suspend fun run(ctx: VpsJobContext) {
                        gate.await()
                        ctx.complete("completed", JSONObject().put("summary", "done"))
                    }
                },
            )

        fun jobJson(branch: String) =
            JSONObject()
                .put("repo", "Suarez1907/Tessera")
                .put("baseBranch", "main")
                .put("newBranch", branch)
                .put("prompt", "work on $branch")
                .put("modelBindings", JSONArray())
                .toString()

        val (c1, b1) = post(s, "/v2/jobs", jobJson("fix/dup-branch"))
        assertEquals(200, c1)
        val firstJobId = JSONObject(b1).getString("jobId")

        // Duplicate while active must return 409 with the existing jobId
        val (cDup, bDup) = post(s, "/v2/jobs", jobJson("fix/dup-branch"))
        assertEquals(409, cDup)
        val dupObj = JSONObject(bDup)
        assertFalse(dupObj.getBoolean("ok"))
        assertEquals(firstJobId, dupObj.getString("jobId"))

        // Different branch on the same repo succeeds immediately
        val (cOther, _) = post(s, "/v2/jobs", jobJson("fix/other-branch"))
        assertEquals(200, cOther)

        // Release and await completion of the first job
        gate.complete(Unit)
        val firstJob = s.registry.jobs[firstJobId]!!
        val deadline = System.currentTimeMillis() + 5_000L
        while (!firstJob.terminal && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(firstJob.terminal)

        // After terminal, the same repo + newBranch is allowed again
        val (cAfter, bAfter) = post(s, "/v2/jobs", jobJson("fix/dup-branch"))
        assertEquals(200, cAfter)
        val thirdJobId = JSONObject(bAfter).getString("jobId")
        assertNotEquals(firstJobId, thirdJobId)
    }

    @Test
    fun createJobErrorHandlerMasksAllBindingApiKeysAndGithubTokenEvenAfterWipe() {
        val ghSecret = "custom_gh_cred_alpha_987654321"
        val planKey = "custom_plan_secret_key_112233"
        val workKey = "custom_work_secret_key_445566"
        val fallbackKey = "custom_fallback_secret_778899"

        val s =
            startServer(
                object : VpsJobEngine {
                    override suspend fun run(ctx: VpsJobContext) {
                        val msg =
                            "leaked gh=${ctx.spec.githubToken} plan=${ctx.spec.bindings[0].apiKey} " +
                                "work=${ctx.spec.bindings[1].apiKey} fallback=${ctx.spec.apiKey}"
                        // Simulate runner wiping spec secrets in its own finally before rethrowing
                        ctx.spec.wipeSecrets()
                        throw IllegalStateException(msg)
                    }
                },
            )

        val payload =
            JSONObject()
                .put("repo", "Suarez1907/Tessera")
                .put("baseBranch", "main")
                .put("newBranch", "fix/mask-bindings")
                .put("prompt", "mask test")
                .put("githubToken", ghSecret)
                .put("apiKey", fallbackKey)
                .put(
                    "modelBindings",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put(
                                    "role",
                                    "planner",
                                ).put("provider", "openai")
                                .put("model", "m1")
                                .put("baseUrl", "https://api.example/v1")
                                .put("apiKey", planKey),
                        ).put(
                            JSONObject()
                                .put(
                                    "role",
                                    "implementer",
                                ).put("provider", "azure")
                                .put("model", "m2")
                                .put("baseUrl", "https://az.example/v1")
                                .put("apiKey", workKey),
                        ),
                ).toString()

        val (code, body) = post(s, "/v2/jobs", payload)
        assertEquals(200, code)
        val jobId = JSONObject(body).getString("jobId")

        val job = s.registry.jobs[jobId]!!
        val deadline = System.currentTimeMillis() + 5_000L
        while (!job.terminal && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(job.terminal)

        val (_, sse) = get(s, "/v2/jobs/$jobId/events")
        assertTrue(sse.contains("event: error"))
        assertTrue(sse.contains("***REDACTED***"))
        assertFalse("ghToken leaked in SSE", sse.contains(ghSecret))
        assertFalse("planner apiKey leaked in SSE", sse.contains(planKey))
        assertFalse("worker apiKey leaked in SSE", sse.contains(workKey))
        assertFalse("fallback apiKey leaked in SSE", sse.contains(fallbackKey))
    }
}
