package com.suarez.coder.vps

import com.suarez.coder.vps.queue.PersistentJobQueue
import com.suarez.coder.vps.queue.model.Job
import com.suarez.coder.vps.queue.model.JobStatus
import com.suarez.coder.vps.queue.model.TriggerType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PersistentJobQueueTest {
    private fun queue(): Pair<PersistentJobQueue, java.io.File> {
        val dir = Files.createTempDirectory("pjq").toFile()
        val file = java.io.File(dir, "jobs.json")
        return PersistentJobQueue(file) to file
    }

    private fun job(
        id: String,
        priority: Int = 0,
        trigger: TriggerType = TriggerType.IMMEDIATE,
        dependsOn: String? = null,
        pr: Long? = null,
        repo: String = "o/r",
        at: Long = 0L,
        status: JobStatus = JobStatus.QUEUED,
    ) = Job(
        id = id,
        repo = repo,
        branch = "main",
        priority = priority,
        triggerType = trigger,
        dependsOnJobId = dependsOn,
        prNumber = pr,
        enqueuedAtMs = at,
        status = status,
    )

    @Test
    fun enqueueDequeuePrefersPriorityThenAge() {
        val (q, _) = queue()
        q.enqueue(job("low", priority = 1, at = 1))
        q.enqueue(job("oldHigh", priority = 5, at = 10))
        q.enqueue(job("newHigh", priority = 5, at = 20))
        val first = q.dequeueNextReady(activeCount = 0, maxConcurrent = 2)
        assertEquals("oldHigh", first?.id)
        assertEquals(JobStatus.RUNNING, first?.status)
        val second = q.dequeueNextReady(activeCount = 1, maxConcurrent = 2)
        assertEquals("newHigh", second?.id)
        assertNull(q.dequeueNextReady(activeCount = 2, maxConcurrent = 2))
    }

    @Test
    fun dependsOnJobIdReadyAfterCompletion() {
        val (q, _) = queue()
        q.enqueue(job("parent", trigger = TriggerType.IMMEDIATE, at = 1))
        q.enqueue(
            job(
                "child",
                trigger = TriggerType.ON_JOB_COMPLETED,
                dependsOn = "parent",
                at = 2,
            ),
        )
        assertEquals("parent", q.dequeueNextReady(0, 4)?.id)
        assertNull(q.dequeueNextReady(0, 4))
        q.onJobCompleted("parent")
        val child = q.dequeueNextReady(0, 4)
        assertEquals("child", child?.id)
    }

    @Test
    fun onPrMergedTriggersMatchingJobs() {
        val (q, _) = queue()
        q.enqueue(
            job("prA", trigger = TriggerType.ON_PR_MERGED, pr = 7, repo = "o/r", at = 1),
        )
        q.enqueue(
            job("prB", trigger = TriggerType.ON_PR_MERGED, pr = 8, repo = "o/r", at = 2),
        )
        q.enqueue(
            job("other", trigger = TriggerType.ON_PR_MERGED, pr = 7, repo = "x/y", at = 3),
        )
        assertNull(q.dequeueNextReady(0, 4))
        q.onPrMerged("o/r", 7)
        val ready = q.dequeueNextReady(0, 4)
        assertEquals("prA", ready?.id)
        assertNull(q.dequeueNextReady(0, 4))
    }

    @Test
    fun atomicWriteUsesTempThenRename() {
        val (q, file) = queue()
        q.enqueue(job("a", at = 1))
        assertTrue(file.isFile)
        assertTrue(file.readText().contains("\"id\":\"a\""))
        val tmp = java.io.File(file.parentFile, file.name + ".tmp")
        assertTrue(!tmp.exists())
    }

    @Test
    fun restartReloadsState() {
        val dir = Files.createTempDirectory("pjq-rt").toFile()
        val file = java.io.File(dir, "jobs.json")
        val first = PersistentJobQueue(file)
        first.enqueue(job("keep", priority = 3, at = 9))
        first.enqueue(
            job("waitPr", trigger = TriggerType.ON_PR_MERGED, pr = 11, at = 10),
        )
        first.onPrMerged("o/r", 11)
        first.restart()
        val afterRestart = first.dequeueNextReady(0, 2)
        assertNotNull(afterRestart)
        assertEquals("keep", afterRestart?.id)

        val second = PersistentJobQueue(file)
        val snap = second.snapshot()
        assertTrue(snap.any { it.id == "waitPr" && it.status == JobStatus.QUEUED })
        val prJob = second.dequeueNextReady(0, 4)
        assertEquals("waitPr", prJob?.id)
    }
}
