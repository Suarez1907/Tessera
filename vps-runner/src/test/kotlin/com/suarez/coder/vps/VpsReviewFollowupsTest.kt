package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsReviewFollowupsTest {
    @Test
    fun deletedProtectionCandidatesAreCapped() {
        val diff =
            buildString {
                appendLine("diff --git a/src/A.kt b/src/A.kt")
                appendLine("--- a/src/A.kt")
                appendLine("+++ b/src/A.kt")
                repeat(200) { appendLine("-    val x$it = y$it ?: 0") }
            }
        val candidates = VpsAdversarialReviewer().deletedProtectionCandidates(diff)
        assertEquals(VpsAdversarialReviewer.MAX_PROTECTION_CANDIDATES, candidates.size)
    }

    @Test
    fun resumingAQueuedJobKeepsItQueued_andAStartedPausedJobStaysPaused() {
        val registry = VpsJobRegistry()
        val spec = VpsJobSpec.fromJson(
            org.json.JSONObject()
                .put("repo", "Suarez1907/Tessera")
                .put("baseBranch", "main")
                .put("newBranch", "feat/vps-q")
                .put("prompt", "x"),
            jobId = "job-q",
            envProvider = { null },
        )
        val job = registry.create(spec, "job-q")
        registry.control(job, "pause")
        val resumed = registry.control(job, "resume")
        assertEquals("queued", resumed.status)
        assertEquals("queued", job.status)
        registry.control(job, "pause")
        job.markStarted()
        assertEquals("paused", job.status)
        registry.control(job, "resume")
        assertEquals("running", job.status)
        assertTrue(job.started)
    }
}
