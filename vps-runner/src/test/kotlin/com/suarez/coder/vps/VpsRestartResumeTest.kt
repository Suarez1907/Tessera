package com.suarez.coder.vps

import com.suarez.coder.vps.checkpoint.JobCheckpointStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** BugReport-20261220-02: a job a restart interrupts can continue without the caller rebuilding the request. */
class VpsRestartResumeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

    private class BlockingEngine : VpsJobEngine {
        val started = CountDownLatch(1)
        val prompts = java.util.concurrent.CopyOnWriteArrayList<String>()

        override suspend fun run(ctx: VpsJobContext) {
            prompts += ctx.spec.prompt
            started.countDown()
            kotlinx.coroutines.delay(60_000)
        }
    }

    private fun server(
        dir: File,
        engine: VpsJobEngine,
    ) = VpsHttpServer(
        requestedPort = 0,
        host = "127.0.0.1",
        token = "sekret",
        engine = engine,
        toolWorkspacesRoot = dir,
        jobStoreDir = File(dir, "history"),
        checkpointStore = JobCheckpointStore(File(dir, "job-checkpoints.json")),
    ).also { it.start() }

    private fun post(
        s: VpsHttpServer,
        path: String,
        body: JSONObject,
    ): Pair<Int, JSONObject> {
        val request =
            Request.Builder()
                .url("http://127.0.0.1:${s.port}$path")
                .header("Authorization", "Bearer sekret")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
        client.newCall(request).execute().use { return it.code to JSONObject(it.body!!.string()) }
    }

    private fun jobRequest(withKey: Boolean) =
        JSONObject()
            .put("repo", "owner/repo")
            .put("baseBranch", "main")
            .put("newBranch", "holding/wo-test")
            .put("prompt", "finish the work order")
            .put(
                "modelBindings",
                JSONArray().put(
                    JSONObject()
                        .put("role", "worker")
                        .put("provider", "openai")
                        .put("model", "m")
                        .put("baseUrl", "https://x.example/v1")
                        .apply { if (withKey) put("apiKey", "model_secret_value_9") },
                ),
            )

    @Test
    fun interruptedJobResumesWithTheCallersKeysAndTheStoredRequest() {
        val dir = tmp.newFolder("data")
        val first = BlockingEngine()
        val s1 = server(dir, first)
        val (code, created) = post(s1, "/v2/jobs", jobRequest(withKey = true))
        assertEquals(200, code)
        val oldId = created.getString("jobId")
        assertTrue(first.started.await(5, TimeUnit.SECONDS))
        // The first runner is left as it is, like a process that died: a graceful stop would end its job.
        dir.walkTopDown().filter { it.isFile }.forEach { assertFalse(it.readText().contains("model_secret_value_9")) }

        val second = BlockingEngine()
        val s2 = server(dir, second)
        try {
            val old = s2.registry.jobs[oldId]!!
            assertEquals("interrupted", old.status)
            val data = JSONObject(old.events.last().data)
            assertTrue(data.getBoolean("resumable"))
            assertTrue(data.getBoolean("resumeNeedsSecrets"))
            Thread.sleep(200)
            assertTrue(second.prompts.isEmpty())

            val refill =
                JSONObject().put(
                    "modelBindings",
                    JSONArray().put(
                        JSONObject().put("role", "worker").put("provider", "openai").put("model", "m")
                            .put("baseUrl", "https://x.example/v1").put("apiKey", "fresh_key_1"),
                    ),
                )
            val (rc, resumed) = post(s2, "/v2/jobs/$oldId/resume", refill)
            assertEquals(200, rc)
            val newId = resumed.getString("jobId")
            assertTrue(second.started.await(5, TimeUnit.SECONDS))
            assertEquals("finish the work order", second.prompts.single())
            val spec = s2.registry.jobs[newId]!!.spec
            assertEquals(oldId, spec.resumedFromJobId)
            assertEquals("holding/wo-test", spec.newBranch)
            assertFalse(spec.allowAutoMerge)

            // The stored request moved to the new job, so the old one cannot start twice.
            val (again, _) = post(s2, "/v2/jobs/$oldId/resume", refill)
            assertEquals(404, again)
        } finally {
            s2.stop()
            s1.stop()
        }
    }

    @Test
    fun requestWithoutSecretsIsRequeuedByTheRunnerAfterRestart() {
        val dir = tmp.newFolder("data")
        val first = BlockingEngine()
        val s1 = server(dir, first)
        val (code, _) = post(s1, "/v2/jobs", jobRequest(withKey = false))
        assertEquals(200, code)
        assertTrue(first.started.await(5, TimeUnit.SECONDS))

        val second = BlockingEngine()
        val s2 = server(dir, second)
        try {
            assertTrue(second.started.await(5, TimeUnit.SECONDS))
            assertEquals("finish the work order", second.prompts.single())
        } finally {
            s2.stop()
            s1.stop()
        }
    }
}
