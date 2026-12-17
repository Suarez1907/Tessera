package com.suarez.coder.execution

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * `GET /v2/jobs` istemci sözleşmesi: iş özetlerinin temiz parse'ı, `limit` clamp'i,
 * 404'te %100 geriye uyumluluk (null → "desteklenmiyor") ve HTTP hatalarının sınıflanması.
 */
class PersistentVpsRunnerClientListJobsTest {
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

    private val jobsBody =
        """{"ok":true,"jobs":[
            {"jobId":"job-yeni","repo":"Suarez1907/Tessera","baseBranch":"main","newBranch":"feat/vps-x",
             "status":"running","terminal":false,"createdAtMs":2000,"startedAtMs":2100,"finishedAtMs":0,
             "promptPreview":"yeni iş"},
            {"jobId":"job-eski","repo":"Suarez1907/Tessera","baseBranch":"main","newBranch":"feat/vps-y",
             "status":"completed","terminal":true,"createdAtMs":1000,"startedAtMs":1100,"finishedAtMs":1900,
             "promptPreview":"eski iş"}
        ]}"""

    @Test
    fun listJobs_parses_summaries_newest_first_with_auth() =
        runBlocking {
            server.enqueue(json(200, jobsBody))
            val jobs = client.listJobs(limit = 20)
            assertEquals(2, jobs?.size)
            val first = jobs!!.first()
            assertEquals("job-yeni", first.jobId)
            assertEquals("Suarez1907/Tessera", first.repo)
            assertEquals("main", first.baseBranch)
            assertEquals("feat/vps-x", first.newBranch)
            assertEquals("running", first.status)
            assertEquals(false, first.terminal)
            assertEquals(2000L, first.createdAtMs)
            assertEquals(2100L, first.startedAtMs)
            assertEquals(0L, first.finishedAtMs)
            assertEquals("yeni iş", first.promptPreview)
            assertEquals("", first.lastError)
            assertTrue(jobs[1].isTerminalState)

            val recorded = server.takeRequest()
            assertEquals("/v2/jobs?limit=20", recorded.path)
            assertEquals("Bearer test-token", recorded.getHeader("Authorization"))
        }

    @Test
    fun listJobs_passes_limit_through_without_hard_cap() =
        runBlocking {
            // P6: istemci tarafında hard cap yok; sunucu kalıcı TAM geçmişi döner.
            server.enqueue(json(200, """{"ok":true,"jobs":[]}"""))
            val jobs = client.listJobs(limit = 999)
            assertTrue(jobs!!.isEmpty())
            assertEquals("/v2/jobs?limit=999", server.takeRequest().path)

            // limit=0 → sunucuya "tümü" isteği aynen iletilir.
            server.enqueue(json(200, """{"ok":true,"jobs":[]}"""))
            client.listJobs(limit = 0)
            assertEquals("/v2/jobs?limit=0", server.takeRequest().path)

            // Negatif limit 0'a çekilir (tümü).
            server.enqueue(json(200, """{"ok":true,"jobs":[]}"""))
            client.listJobs(limit = -5)
            assertEquals("/v2/jobs?limit=0", server.takeRequest().path)
        }

    @Test
    fun listJobs_returns_null_on_404_for_old_runners() =
        runBlocking {
            server.enqueue(json(404, """{"ok":false,"error":"Bilinmeyen uç nokta: /v2/jobs"}"""))
            assertNull("Eski koşucu 404 dönerse liste null olmalı (geriye uyumlu)", client.listJobs())
        }

    @Test
    fun listJobs_skips_items_without_jobId() =
        runBlocking {
            server.enqueue(json(200, """{"ok":true,"jobs":[{"repo":"o/r"},{"jobId":"job-ok","status":"queued"}]}"""))
            val jobs = client.listJobs()
            assertEquals(listOf("job-ok"), jobs?.map { it.jobId })
        }

    @Test
    fun listJobs_throws_on_server_error() {
        server.enqueue(json(500, """{"ok":false}"""))
        try {
            runBlocking { client.listJobs() }
            fail("500 yanıtı PersistentRunnerException fırlatmalı")
        } catch (e: PersistentVpsRunnerClient.PersistentRunnerException) {
            assertEquals(500, e.code)
        }
    }

    @Test
    fun jobSummary_fromJson_reads_wire_field_names() {
        val summary =
            PersistentVpsRunnerClient.JobSummary.fromJson(
                JSONObject()
                    .put("jobId", "job-1")
                    .put("repo", "o/r")
                    .put("baseBranch", "main")
                    .put("newBranch", "feat/x")
                    .put("status", "error")
                    .put("terminal", true)
                    .put("createdAtMs", 5L)
                    .put("startedAtMs", 6L)
                    .put("finishedAtMs", 7L)
                    .put("promptPreview", "önizleme"),
            )!!
        assertEquals("job-1", summary.jobId)
        assertEquals(7L, summary.finishedAtMs)
        assertTrue(summary.isTerminalState)
        assertNull(PersistentVpsRunnerClient.JobSummary.fromJson(JSONObject().put("repo", "o/r")))
    }
    @Test
    fun lastError_parsed() {
        val o = JSONObject().put("jobId", "j1").put("status", "error").put("terminal", true).put("lastError", "  err  ")
        val sum = PersistentVpsRunnerClient.JobSummary.fromJson(o)!!
        assertEquals("err", sum.lastError)
    }

    @Test
    fun lastError_defaults_empty() {
        val o = JSONObject().put("jobId", "j2").put("status", "cancelled").put("terminal", true)
        val sum = PersistentVpsRunnerClient.JobSummary.fromJson(o)!!
        assertEquals("", sum.lastError)
    }

}
