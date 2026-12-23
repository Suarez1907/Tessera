package com.suarez.coder.vps

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/**
 * P6 API sözleşmesi: `GET /v2/jobs` kalıcı TAM geçmişi döner (limit=0 → tümü, 3/50 cap yok),
 * `GET /v2/jobs/{id}` ve `/report` zengin detay verir (özet, değişen dosyalar, PR, costUsd,
 * duration, turns, cacheHitPct, token'lar, olay günlüğü) ve geçmiş runner restart'ını atlatır.
 */
class VpsJobsHistoryApiTest {
    @get:Rule
    val tmp = TemporaryFolder()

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

    private val richEngine =
        object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                ctx.emit("step", JSONObject().put("message", "Adım 1 · keşif"))
                ctx.complete(
                    "completed",
                    JSONObject()
                        .put("summary", "Özet rapor metni")
                        .put("whatWasDone", "Ne yapıldı: test işi tamamlandı")
                        .put("prUrl", "https://github.com/Suarez1907/coder/pull/7")
                        .put("prNumber", 7)
                        .put("ciStatus", "success")
                        .put("localTest", "BUILD SUCCESSFUL in 2m")
                        .put("durationMs", 1_500L)
                        .put("estimatedUsd", 0.42)
                        .put("model", "test-model")
                        .put("turns", 7)
                        .put("inputTokens", 1_000L)
                        .put("outputTokens", 200L)
                        .put("cachedTokens", 370L)
                        .put("diffStat", "a.kt | 2 +-\nb.kt | 1 +\n2 files changed, 3 insertions(+)"),
                )
            }
        }

    private fun start(
        storeDir: java.io.File,
        engine: VpsJobEngine = richEngine,
    ): VpsHttpServer {
        server?.stop()
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = "sekret",
                toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-tools-").toFile(),
                engine = engine,
                keepAliveMs = 100L,
                jobStoreDir = storeDir,
            )
        s.start()
        server = s
        return s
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
        client.newCall(req).execute().use { return it.code to (it.body?.string() ?: "") }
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
        client.newCall(req).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    private fun jobBody(i: Int): String =
        JSONObject()
            .put("repo", "Suarez1907/coder")
            .put("baseBranch", "ccr-cb1cf617-hist$i")
            .put("newBranch", "feat/p6-hist-$i")
            .put("prompt", "P6 geçmiş test işi $i")
            .put("modelBindings", org.json.JSONArray())
            .put("redLines", JSONObject().put("allowAutoMerge", false).put("blockMain", true))
            .toString()

    private fun awaitTerminal(
        s: VpsHttpServer,
        jobId: String,
        timeoutMs: Long = 8_000L,
    ) {
        val job = s.registry.jobs[jobId]!!
        val t0 = System.currentTimeMillis()
        while (!job.terminal && System.currentTimeMillis() - t0 < timeoutMs) Thread.sleep(20)
        assertTrue("İş zamanında sonlanmadı: $jobId", job.terminal)
    }

    @Test
    fun full_history_survives_restart_and_detail_report_is_rich() {
        val storeDir = tmp.newFolder("job-history")
        val s1 = start(storeDir)
        val ids = ArrayList<String>()
        (1..5).forEach { i ->
            val (code, body) = post(s1, "/v2/jobs", jobBody(i))
            assertEquals(200, code)
            ids += JSONObject(body).getString("jobId")
        }
        ids.forEach { awaitTerminal(s1, it) }

        // limit=0 → TAMAMı; hard cap yok, 3'e kırpılmıyor.
        val (listCode, listBody) = get(s1, "/v2/jobs?limit=0")
        assertEquals(200, listCode)
        val jobs = JSONObject(listBody).getJSONArray("jobs")
        assertEquals(5, jobs.length())
        // newest-first
        val created = (0 until jobs.length()).map { jobs.getJSONObject(it).getLong("createdAtMs") }
        assertEquals(created.sortedDescending(), created)

        // Zengin detay: /v2/jobs/{id}
        val lastId = jobs.getJSONObject(0).getString("jobId")
        val (dCode, dBody) = get(s1, "/v2/jobs/$lastId")
        assertEquals(200, dCode)
        val detail = JSONObject(dBody).getJSONObject("job")
        assertEquals("completed", detail.getString("status"))
        assertTrue(detail.getBoolean("terminal"))
        assertEquals("Ne yapıldı: test işi tamamlandı", detail.getString("whatWasDone"))
        assertEquals("https://github.com/Suarez1907/coder/pull/7", detail.getString("prUrl"))
        assertEquals(7, detail.getInt("prNumber"))
        assertEquals(0.42, detail.getDouble("costUsd"), 1e-9)
        assertEquals(1_500L, detail.getLong("durationMs"))
        assertEquals(7, detail.getInt("turns"))
        assertEquals(37, detail.getInt("cacheHitPct"))
        assertEquals(1_000L, detail.getLong("inputTokens"))
        assertEquals(200L, detail.getLong("outputTokens"))
        assertEquals(370L, detail.getLong("cachedTokens"))
        assertEquals("success", detail.getString("ciStatus"))
        val files = detail.getJSONArray("changedFiles")
        assertEquals(listOf("a.kt", "b.kt"), (0 until files.length()).map { files.getString(it) })
        val events = detail.getJSONArray("events")
        assertTrue("olay zaman çizelgesi kayıtlı olmalı", events.length() >= 2)

        // /report takma adı aynı payload'ı döner.
        val (rCode, rBody) = get(s1, "/v2/jobs/$lastId/report")
        assertEquals(200, rCode)
        assertEquals(detail.toString(), JSONObject(rBody).getJSONObject("job").toString())

        // Bilinmeyen iş → 404
        assertEquals(404, get(s1, "/v2/jobs/job-yok-boyle").first)

        // RESTART: aynı depo diziniyle yeni sunucu → geçmiş ayakta.
        val idleEngine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    ctx.emit("noop", JSONObject().put("message", "hazır"))
                }
            }
        val s2 = start(storeDir, idleEngine)
        val (rc, rb) = get(s2, "/v2/jobs?limit=0")
        assertEquals(200, rc)
        val rjobs = JSONObject(rb).getJSONArray("jobs")
        assertEquals("geçmiş restart sonrası tam kalmalı", 5, rjobs.length())
        val (rdCode, rdBody) = get(s2, "/v2/jobs/$lastId")
        assertEquals(200, rdCode)
        val rdetail = JSONObject(rdBody).getJSONObject("job")
        assertEquals(0.42, rdetail.getDouble("costUsd"), 1e-9)
        assertEquals("Ne yapıldı: test işi tamamlandı", rdetail.getString("whatWasDone"))
        assertNotNull(rdetail.getJSONArray("events"))
        assertTrue(rdetail.getJSONArray("events").length() >= 2)

        // Varsayılan limit 100 (P6): limit parametresiz istek de tüm geçmişi döner.
        val (dc, db) = get(s2, "/v2/jobs")
        assertEquals(200, dc)
        assertEquals(5, JSONObject(db).getJSONArray("jobs").length())
    }
}
