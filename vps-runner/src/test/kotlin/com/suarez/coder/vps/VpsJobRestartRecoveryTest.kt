package com.suarez.coder.vps

import com.suarez.coder.vps.checkpoint.JobCheckpoint
import com.suarez.coder.vps.checkpoint.JobCheckpointStore
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VpsJobRestartRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun queuedJobsAndInterruptedCheckpointsBecomeTerminalWithoutRunningOrPersistingSecrets() {
        val dataDir = tmp.newFolder("runner-data")
        val githubSecret = "request_github_secret_12345"
        val modelSecret = "request_model_secret_67890"
        val spec =
            VpsJobSpec(
                repo = "owner/repo",
                baseBranch = "main",
                newBranch = "feature/queued",
                prompt = "work on the requested task",
                githubToken = githubSecret,
                apiKey = modelSecret,
            )
        val originalJob = VpsJobRegistry.Job("job-queued", spec)
        val pendingFile = File(dataDir, "pending-jobs.json")
        VpsPendingJobStore(pendingFile).save(originalJob)

        val persisted = pendingFile.readText()
        assertTrue(persisted.contains("job-queued"))
        assertFalse(persisted.contains(githubSecret))
        assertFalse(persisted.contains(modelSecret))
        assertEquals(1, VpsPendingJobStore(pendingFile).snapshot().size)

        val checkpointStore = JobCheckpointStore(File(dataDir, "job-checkpoints.json"))
        checkpointStore.save(
            JobCheckpoint(
                jobId = "job-checkpointed",
                repo = "owner/repo",
                baseBranch = "main",
                branch = "feature/checkpoint",
                status = "running",
                worktreePath = "/work/job-checkpointed",
                headSha = "abc1234",
                prompt = "continue task",
            ),
        )

        val runs = AtomicInteger()
        val server =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = "test-token",
                engine = object : VpsJobEngine {
                    override suspend fun run(ctx: VpsJobContext) {
                        runs.incrementAndGet()
                    }
                },
                toolWorkspacesRoot = dataDir,
                jobStoreDir = File(dataDir, "history"),
                checkpointStore = checkpointStore,
            )
        try {
            server.start()

            listOf("job-queued", "job-checkpointed").forEach { id ->
                val job = server.registry.jobs[id]!!
                assertEquals("interrupted", job.status)
                assertTrue(job.terminal)
                assertEquals("interrupted", job.events.last().type)
                assertTrue(job.events.last().terminal)
                assertEquals(
                    "runner restarted; resubmit the job",
                    JSONObject(job.events.last().data).getString("message"),
                )
                assertTrue(server.registry.readPersistedEvents(id)!!.last().terminal)
                assertTrue(server.registry.eventStore!!.read(id).last().terminal)
            }
            assertEquals(JobCheckpointStore.STATUS_INTERRUPTED_RESTART, checkpointStore.get("job-checkpointed")!!.status)
            val recoveredQueue = VpsPendingJobStore(pendingFile).snapshot()
            assertEquals(2, recoveredQueue.size)
            assertTrue(recoveredQueue.all { it.status == "interrupted" })

            val request =
                Request.Builder()
                    .url("http://127.0.0.1:${server.port}/v2/queue")
                    .header("Authorization", listOf("Bearer", "test-token").joinToString(" "))
                    .build()
            OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build().newCall(request).execute().use {
                assertEquals(200, it.code)
                assertEquals(2, JSONObject(it.body!!.string()).getJSONArray("jobs").length())
            }
            Thread.sleep(100)
            assertEquals(0, runs.get())
        } finally {
            server.stop()
        }
    }
}
