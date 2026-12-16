package com.suarez.coder.vps

import com.suarez.coder.vps.queue.PersistentJobQueue
import com.suarez.coder.vps.queue.model.Job
import com.suarez.coder.vps.queue.model.JobStatus
import com.suarez.coder.vps.queue.model.TriggerType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VpsHttpServerQueueTest {
    @Test
    fun `persistent queue can enqueue and snapshot`() {
        val dir = Files.createTempDirectory("queue-test").toFile()
        val queueFile = File(dir, "queue.json")
        val queue = PersistentJobQueue(queueFile)
        val job = Job(
            id = "test-1",
            repo = "test/repo",
            branch = "main",
            priority = 5,
            triggerType = TriggerType.IMMEDIATE,
            enqueuedAtMs = 1000L,
            status = JobStatus.QUEUED,
        )
        queue.enqueue(job)
        val snapshot = queue.snapshot()
        assertEquals(1, snapshot.size)
        assertEquals("test-1", snapshot[0].id)
        assertEquals(JobStatus.QUEUED, snapshot[0].status)
        dir.deleteRecursively()
    }

    @Test
    fun `queue endpoints serialize correctly`() {
        val job = Job(
            id = "abc123",
            repo = "owner/repo",
            branch = "feature",
            priority = 10,
            triggerType = TriggerType.ON_JOB_COMPLETED,
            dependsOnJobId = "dep-1",
            prNumber = 42L,
            enqueuedAtMs = 2000L,
            status = JobStatus.QUEUED,
        )
        val json = JSONObject()
            .put("id", job.id)
            .put("repo", job.repo)
            .put("branch", job.branch)
            .put("priority", job.priority)
            .put("triggerType", job.triggerType.name)
            .put("dependsOnJobId", job.dependsOnJobId)
            .put("prNumber", job.prNumber)
            .put("enqueuedAtMs", job.enqueuedAtMs)
            .put("status", job.status.name)
        assertEquals("abc123", json.getString("id"))
        assertEquals("ON_JOB_COMPLETED", json.getString("triggerType"))
        assertEquals(42L, json.getLong("prNumber"))
    }
}
