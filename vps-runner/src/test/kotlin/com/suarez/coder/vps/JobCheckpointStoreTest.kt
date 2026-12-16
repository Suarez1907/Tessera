package com.suarez.coder.vps

import com.suarez.coder.vps.checkpoint.JobCheckpoint
import com.suarez.coder.vps.checkpoint.JobCheckpointStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JobCheckpointStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun saveAndLoadPersistsState() {
        val f = tmp.newFile("checkpoints.json")
        val store = JobCheckpointStore(f, clock = { 1000L })
        store.save(JobCheckpoint(jobId = "j1", repo = "r", branch = "b", status = "running", phase = "worker", worktreePath = "/w/j1"))
        val loaded = JobCheckpointStore(f, clock = { 2000L })
        val cp = loaded.get("j1")!!
        assertEquals("running", cp.status)
        assertEquals("worker", cp.phase)
        assertEquals("/w/j1", cp.worktreePath)
    }

    @Test
    fun recoverMarksRunningAsInterruptedWithoutDeletingWorktree() {
        val f = tmp.newFile("checkpoints.json")
        val store = JobCheckpointStore(f, clock = { 1000L })
        store.save(JobCheckpoint(jobId = "j1", status = "running", worktreePath = "/w/j1"))
        store.save(JobCheckpoint(jobId = "j2", status = "queued", worktreePath = "/w/j2"))
        store.save(JobCheckpoint(jobId = "j3", status = "completed", worktreePath = "/w/j3"))
        val recovered = store.recoverInterrupted()
        assertEquals(2, recovered.size)
        assertEquals(JobCheckpointStore.STATUS_INTERRUPTED_RESTART, store.get("j1")!!.status)
        assertEquals(JobCheckpointStore.STATUS_INTERRUPTED_RESTART, store.get("j2")!!.status)
        assertEquals("completed", store.get("j3")!!.status)
    }
}
