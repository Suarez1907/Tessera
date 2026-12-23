package com.suarez.coder.vps

import com.suarez.coder.vps.llm.Picture
import com.suarez.coder.vps.llm.UserMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VpsJobMessagesTest {
    private var server: VpsHttpServer? = null

    @After
    fun stop() {
        server?.stop()
    }

    @Test
    fun runningJobReceivesTheUsersMessageAndAFinishedOneRefusesIt() {
        val got = AtomicReference<List<UserMessage>>(emptyList())
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    val deadline = System.currentTimeMillis() + 5_000
                    while (System.currentTimeMillis() < deadline) {
                        val m = ctx.drainUserMessages()
                        if (m.isNotEmpty()) {
                            got.set(m)
                            return
                        }
                        kotlinx.coroutines.delay(20)
                    }
                }
            }
        val s = VpsHttpServer(requestedPort = 0, host = "127.0.0.1", token = "sekret", toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-tools-").toFile(), engine = engine, envProvider = { null })
        s.start()
        server = s
        val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
        fun post(path: String, body: JSONObject): Pair<Int, JSONObject> =
            client.newCall(
                Request.Builder().url("http://127.0.0.1:${s.port}$path").header("Authorization", "Bearer sekret")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build(),
            ).execute().use { it.code to JSONObject(it.body!!.string()) }

        val (code, created) = post(
            "/v2/jobs",
            JSONObject().put("repo", "o/r").put("baseBranch", "main").put("prompt", "görev")
                .put("githubToken", "x").put("modelBindings", JSONArray()),
        )
        assertEquals(200, code)
        val jobId = created.getString("jobId")
        val job = s.registry.jobs[jobId]!!
        val startDeadline = System.currentTimeMillis() + 5_000
        while (!job.started && System.currentTimeMillis() < startDeadline) Thread.sleep(10)

        assertEquals("a message is refused rather than cut", 413, post("/v2/jobs/$jobId/messages", JSONObject().put("text", "a".repeat(200_001))).first)
        val images = JSONArray().put(JSONObject().put("mime", "image/png").put("data", "iVBORw0KGgo="))
        val (okCode, ok) = post("/v2/jobs/$jobId/messages", JSONObject().put("text", "şunu da ekle").put("images", images))
        assertEquals(200, okCode)
        assertTrue(ok.getBoolean("ok"))

        val endDeadline = System.currentTimeMillis() + 5_000
        while (!job.terminal && System.currentTimeMillis() < endDeadline) Thread.sleep(10)
        assertEquals(listOf(UserMessage("şunu da ekle", listOf(Picture("image/png", "iVBORw0KGgo=")))), got.get())

        val (lateCode, _) = post("/v2/jobs/$jobId/messages", JSONObject().put("text", "geç kaldım"))
        assertEquals(409, lateCode)
        assertEquals(404, post("/v2/jobs/yok/messages", JSONObject().put("text", "x")).first)
    }
}
