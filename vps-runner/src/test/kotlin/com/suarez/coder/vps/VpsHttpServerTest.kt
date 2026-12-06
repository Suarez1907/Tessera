package com.suarez.coder.vps

import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Port 0 üzerinde GERÇEK [VpsHttpServer] ayağa kaldırır ve `/v2/jobs*` sözleşmesini
 * (health, main engeli, auth, Last-Event-ID replay, keepalive, pause/resume/cancel) doğrular.
 */
class VpsHttpServerTest {

    private var server: VpsHttpServer? = null
    private val client = OkHttpClient.Builder()
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    private fun start(engine: VpsJobEngine, token: String = "sekret", keepAliveMs: Long = 100L): VpsHttpServer {
        val s = VpsHttpServer(requestedPort = 0, host = "127.0.0.1", token = token, engine = engine, keepAliveMs = keepAliveMs)
        s.start()
        server = s
        return s
    }

    private fun url(s: VpsHttpServer, path: String) = "http://127.0.0.1:${s.port}$path"

    private fun get(s: VpsHttpServer, path: String, auth: String? = "Bearer sekret", lastEventId: String? = null): Pair<Int, String> {
        val b = Request.Builder().url(url(s, path))
        if (auth != null) b.header("Authorization", auth)
        if (lastEventId != null) b.header("Last-Event-ID", lastEventId)
        client.newCall(b.build()).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    private fun post(s: VpsHttpServer, path: String, body: String, auth: String? = "Bearer sekret"): Pair<Int, String> {
        val b = Request.Builder().url(url(s, path))
            .post(body.toRequestBody("application/json".toMediaType()))
        if (auth != null) b.header("Authorization", auth)
        client.newCall(b.build()).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    private fun jobBody(baseBranch: String = "ccr-cb1cf617-73w6ci"): String = JSONObject()
        .put("repo", "Suarez1907/coder")
        .put("baseBranch", baseBranch)
        .put("prompt", "test işi")
        .put("modelBindings", org.json.JSONArray())
        .put("redLines", JSONObject().put("allowAutoMerge", false).put("blockMain", true))
        .toString()

    private fun awaitTerminal(s: VpsHttpServer, jobId: String, timeoutMs: Long = 8_000L) {
        val job = s.registry.jobs[jobId]!!
        val t0 = System.currentTimeMillis()
        while (!job.terminal && System.currentTimeMillis() - t0 < timeoutMs) Thread.sleep(20)
        assertTrue("İş zamanında sonlanmadı", job.terminal)
    }

    private val idleEngine = object : VpsJobEngine {
        override suspend fun run(ctx: VpsJobContext) {
            ctx.emit("noop", JSONObject().put("message", "hazır"))
        }
    }

    @Test
    fun health_ve_bearer_auth() {
        val s = start(idleEngine)
        val (noAuthCode, _) = get(s, "/v2/jobs/health", auth = null)
        assertEquals(401, noAuthCode)
        val (wrongCode, _) = get(s, "/v2/jobs/health", auth = "Bearer yanlis")
        assertEquals(401, wrongCode)
        val (code, body) = get(s, "/v2/jobs/health")
        assertEquals(200, code)
        val o = JSONObject(body)
        assertTrue(o.getBoolean("ok"))
        assertEquals("vps_persistent", o.getString("mode"))
        assertEquals("kotlin_core", o.getString("engine"))
        assertEquals(4, o.getInt("version"))
        assertEquals(0, o.getInt("activeJobs"))
        assertTrue(o.has("installedTools"))
        assertTrue(o.getJSONArray("installedTools").length() >= 0)
    }

    @Test
    fun main_dali_engellenir() {
        val s = start(idleEngine)
        // baseBranch=main serbest: main'den feat/vps-* dalına Draft PR açılabilir.
        val (baseCode, baseBody) = post(
            s, "/v2/jobs",
            JSONObject(jobBody(baseBranch = "main")).put("newBranch", "feat/vps-test").toString(),
        )
        assertEquals(200, baseCode)
        assertEquals("feat/vps-test", JSONObject(baseBody).getString("branch"))
        // newBranch=main/master hâlâ engellenir.
        val (code2, _) = post(s, "/v2/jobs", JSONObject(jobBody()).put("newBranch", "main").toString())
        assertEquals(400, code2)
        val (code3, _) = post(s, "/v2/jobs", JSONObject(jobBody()).put("newBranch", "master").toString())
        assertEquals(400, code3)
        assertEquals(1, s.registry.jobs.size)
    }

    @Test
    fun last_event_id_ile_sse_tekrar_oynatma() {
        val engine = object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                ctx.emit("progress", JSONObject().put("message", "adım-1"))
                ctx.emit("progress", JSONObject().put("message", "adım-2"))
                ctx.complete("completed", JSONObject().put("summary", "bitti"))
            }
        }
        val s = start(engine)
        val (code, body) = post(s, "/v2/jobs", jobBody())
        assertEquals(200, code)
        val jobId = JSONObject(body).getString("jobId")
        awaitTerminal(s, jobId)

        // Tüm akış: id'ler artan, terminal olay akışı kapatır.
        val (fullCode, full) = get(s, "/v2/jobs/$jobId/events")
        assertEquals(200, fullCode)
        assertTrue(full.contains("id: 1\n"))
        assertTrue(full.contains("event: completed"))
        assertTrue(full.contains("\"terminal\":true"))

        // Last-Event-ID: 2 → yalnızca 3+ olaylar tekrar oynatılır.
        val (replayCode, replay) = get(s, "/v2/jobs/$jobId/events", lastEventId = "2")
        assertEquals(200, replayCode)
        assertFalse(replay.contains("id: 1\n"))
        assertFalse(replay.contains("id: 2\n"))
        assertTrue(replay.contains("id: 3\n"))
        assertTrue(replay.contains("event: completed"))

        val (missing, _) = get(s, "/v2/jobs/yok/events")
        assertEquals(404, missing)
    }

    @Test
    fun keepalive_yorumu_gonderilir() {
        val engine = object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                delay(450)
                ctx.complete("completed", JSONObject().put("summary", "yavaş iş"))
            }
        }
        val s = start(engine, keepAliveMs = 100L)
        val (_, body) = post(s, "/v2/jobs", jobBody())
        val jobId = JSONObject(body).getString("jobId")
        val (code, stream) = get(s, "/v2/jobs/$jobId/events")
        assertEquals(200, code)
        assertTrue("keepalive bekleniyordu:\n$stream", stream.contains(": keepalive"))
        assertTrue(stream.contains("event: completed"))
    }

    @Test
    fun pause_resume_cancel_kontrolu() {
        val ticks = AtomicInteger(0)
        val engine = object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                while (true) {
                    ctx.checkpoint()
                    ticks.incrementAndGet()
                    delay(20)
                }
            }
        }
        val s = start(engine)
        val (_, body) = post(s, "/v2/jobs", jobBody())
        val jobId = JSONObject(body).getString("jobId")
        Thread.sleep(150)
        assertTrue(ticks.get() > 0)

        // pause → sayaç durur
        val (pauseCode, pauseBody) = post(s, "/v2/jobs/$jobId/control", """{"action":"pause"}""")
        assertEquals(200, pauseCode)
        assertEquals("paused", JSONObject(pauseBody).getString("status"))
        Thread.sleep(120)
        val frozen = ticks.get()
        Thread.sleep(150)
        assertEquals("pause sırasında ilerleme olmamalı", frozen, ticks.get())

        // resume → sayaç yeniden artar
        val (resumeCode, resumeBody) = post(s, "/v2/jobs/$jobId/control", """{"action":"resume"}""")
        assertEquals(200, resumeCode)
        assertEquals("running", JSONObject(resumeBody).getString("status"))
        Thread.sleep(150)
        assertTrue(ticks.get() > frozen)

        // cancel → terminal cancelled olayı SSE'den okunur
        val (cancelCode, cancelBody) = post(s, "/v2/jobs/$jobId/control", """{"action":"cancel"}""")
        assertEquals(200, cancelCode)
        assertEquals("cancelled", JSONObject(cancelBody).getString("status"))
        awaitTerminal(s, jobId)
        val (_, stream) = get(s, "/v2/jobs/$jobId/events")
        assertTrue(stream.contains("event: cancelled"))

        // Bilinmeyen komut / iş
        val (badAction, _) = post(s, "/v2/jobs/$jobId/control", """{"action":"uç"}""")
        assertEquals(400, badAction)
        val (badJob, _) = post(s, "/v2/jobs/yok/control", """{"action":"pause"}""")
        assertEquals(404, badJob)
    }

    @Test
    fun token_bos_ise_auth_devre_disi() {
        val s = start(idleEngine, token = "")
        val (code, _) = get(s, "/v2/jobs/health", auth = null)
        assertEquals(200, code)
    }
}
