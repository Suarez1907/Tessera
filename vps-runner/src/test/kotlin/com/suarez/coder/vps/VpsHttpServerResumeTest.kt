package com.suarez.coder.vps

import com.suarez.coder.vps.checkpoint.JobCheckpoint
import com.suarez.coder.vps.checkpoint.JobCheckpointStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

class VpsHttpServerResumeTest {
    @get:Rule val tmp = TemporaryFolder()
    private var server: VpsHttpServer? = null
    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

    @After fun tearDown() = server?.stop() ?: Unit

    private fun start(store: JobCheckpointStore): VpsHttpServer {
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    ctx.emit("resumed", JSONObject().put("message", "resume job ran"))
                }
            }
        return VpsHttpServer(
            requestedPort = 0,
            host = "127.0.0.1",
            token = "sekret",
            engine = engine,
            toolWorkspacesRoot = tmp.newFolder("http-data"),
            checkpointStore = store,
        ).also {
            it.start()
            server = it
        }
    }

    private fun post(server: VpsHttpServer, jobId: String): Pair<Int, JSONObject> {
        val request =
            Request.Builder()
                .url("http://127.0.0.1:${server.port}/v2/jobs/$jobId/resume")
                .header("Authorization", "Bearer sekret")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
        client.newCall(request).execute().use { return it.code to JSONObject(it.body!!.string()) }
    }

    @Test
    fun missingCheckpointReturns404Json() {
        val server = start(JobCheckpointStore(tmp.newFile("missing-checkpoints.json")))
        val (code, body) = post(server, "does-not-exist")
        assertEquals(404, code)
        assertFalse(body.getBoolean("ok"))
        assertEquals("checkpoint_not_found", body.getString("error"))
    }

    @Test
    fun checkpointStartsResumedJobAndReturnsLineage() {
        val store = JobCheckpointStore(tmp.newFile("checkpoints.json"))
        store.save(
            JobCheckpoint(
                jobId = "job-original",
                repo = "owner/repo",
                baseBranch = "main",
                branch = "feat/auto-wip",
                headSha = "abc1234",
                turn = 4,
                worktreePath = tmp.newFolder("old-worktree").absolutePath,
                prompt = "continue me",
            ),
        )
        val server = start(store)
        val (code, body) = post(server, "job-original")
        assertEquals(200, code)
        assertTrue(body.getBoolean("ok"))
        assertEquals("job-original", body.getString("resumedFromJobId"))
        assertEquals("feat/auto-wip", body.getString("branch"))
        assertEquals("abc1234", body.getString("headSha"))
        val newId = body.getString("jobId")
        assertTrue(newId.isNotBlank())
        val spec = server.registry.jobs[newId]!!.spec
        assertEquals("job-original", spec.resumedFromJobId)
        assertEquals("abc1234", spec.resumeHeadSha)
        assertFalse(spec.allowAutoMerge)
        assertTrue(spec.prompt.contains("continue me"))
    }
}
