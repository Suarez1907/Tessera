package com.suarez.coder.vps.chat

import com.suarez.coder.vps.VpsHttpServer
import com.suarez.coder.vps.VpsJobContext
import com.suarez.coder.vps.VpsJobEngine
import com.suarez.coder.vps.evolution.JobLessonLog
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Runs a real [VpsHttpServer] and creates jobs through `POST /v2/jobs`. Checks that each job shows up as its own chat
 * thread with a status card that follows the job, and that a failed job writes its lesson.
 */
class VpsJobChatMirrorHttpTest {
    private var server: VpsHttpServer? = null
    private val root: File = Files.createTempDirectory("vps-job-mirror-").toFile()
    private val client =
        OkHttpClient.Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

    @After
    fun tearDown() {
        server?.stop()
        server = null
        root.deleteRecursively()
    }

    private fun start(engine: VpsJobEngine): VpsHttpServer {
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = TOKEN,
                engine = engine,
                keepAliveMs = 100L,
                toolWorkspacesRoot = root,
                chatModel = null,
            )
        s.start()
        server = s
        return s
    }

    private fun call(
        s: VpsHttpServer,
        method: String,
        path: String,
        body: String? = null,
    ): Pair<Int, String> {
        val builder =
            Request.Builder()
                .url("http://127.0.0.1:${s.port}$path")
                .header("Authorization", "Bearer $TOKEN")
        builder.method(method, body?.toRequestBody("application/json".toMediaType()))
        client.newCall(builder.build()).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    private fun createJob(s: VpsHttpServer): String {
        val payload =
            JSONObject()
                .put("repo", "Suarez1907/Tessera")
                .put("baseBranch", "main")
                .put("newBranch", "feat/mirror-http")
                .put("prompt", "Mirror the job into chat")
                .put("modelBindings", org.json.JSONArray())
                .put("redLines", JSONObject().put("allowAutoMerge", false).put("blockMain", true))
        val (code, body) = call(s, "POST", "/v2/jobs", payload.toString())
        assertEquals(body, 200, code)
        return JSONObject(body).getString("jobId")
    }

    /** Polls the job's thread until its visible text contains [needle]. Returns the session body. */
    private fun awaitThread(
        s: VpsHttpServer,
        sessionId: String,
        needle: String,
    ): String {
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val (code, body) = call(s, "GET", "/v2/chat/sessions/$sessionId")
            if (code == 200 && body.contains(needle)) return body
            Thread.sleep(25)
        }
        fail("thread $sessionId never showed \"$needle\"")
        error("unreachable")
    }

    @Test
    fun a_job_is_a_chat_thread_that_follows_its_lifecycle_and_records_a_failure_lesson() {
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    throw IllegalStateException("LLM HTTP 404 (planner): model not found")
                }
            }
        val s = start(engine)

        val jobId = createJob(s)
        val sessionId = "job-" + jobId.removePrefix("job-")

        val thread = awaitThread(s, sessionId, "Job $jobId: error")
        assertTrue(thread.contains("Repo: Suarez1907/Tessera"))
        assertTrue(thread.contains("Last error: LLM HTTP 404"))

        val (listCode, listBody) = call(s, "GET", "/v2/chat/sessions?limit=200")
        assertEquals(200, listCode)
        assertTrue(listBody, listBody.contains("\"$sessionId\""))

        val lessons = File(root, JobLessonLog.RELATIVE_PATH)
        awaitFile(lessons)
        val line = lessons.readLines().single()
        assertTrue(line, line.contains("\"category\":\"HTTP_404_MODEL_NOT_FOUND\""))
        assertTrue(line.contains("\"jobId\":\"$jobId\""))
    }

    @Test
    fun a_clean_job_thread_shows_completed_and_writes_no_lesson() {
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    ctx.emit("noop", JSONObject().put("message", "hazır"))
                }
            }
        val s = start(engine)

        val jobId = createJob(s)
        val sessionId = "job-" + jobId.removePrefix("job-")

        awaitThread(s, sessionId, "Job $jobId: completed")
        val (code, _) = call(s, "GET", "/v2/chat/sessions/$sessionId")
        assertEquals(200, code)
        assertFalse(File(root, JobLessonLog.RELATIVE_PATH).exists())
    }

    private fun awaitFile(file: File) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!file.isFile && System.currentTimeMillis() < deadline) Thread.sleep(25)
        assertTrue("lesson file was not written: $file", file.isFile)
    }

    private companion object {
        const val TOKEN = "sekret"
    }
}
