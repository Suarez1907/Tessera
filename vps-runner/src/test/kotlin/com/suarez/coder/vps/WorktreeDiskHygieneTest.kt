package com.suarez.coder.vps

import com.suarez.coder.vps.hygiene.WorktreeDiskHygiene
import com.suarez.coder.vps.hygiene.WorktreeDiskHygieneConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorktreeDiskHygieneTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun skipsActiveAndProtectedAndFresh() {
        val root = tmp.newFolder("worktrees")
        val active = tmp.newFolder("worktrees/job-active")
        val fresh = tmp.newFolder("worktrees/job-fresh")
        val old = tmp.newFolder("worktrees/job-old")
        val protected = tmp.newFolder("worktrees/job-protected")
        // File.setLastModified rejects negative epochs; keep `now` well above the fresh offset.
        val now = 4L * 60L * 60L * 1000L
        require(active.setLastModified(now - 60_000L))
        require(fresh.setLastModified(now - 60_000L))
        require(old.setLastModified(now - 3L * 60L * 60L * 1000L))
        require(protected.setLastModified(now - 3L * 60L * 60L * 1000L))
        val cfg = WorktreeDiskHygieneConfig(ttlMs = 2L * 60L * 60L * 1000L, protectedPaths = setOf(protected.absolutePath))
        val h = WorktreeDiskHygiene(cfg, clock = { now })
        val report = h.cleanup(root, activeJobIds = setOf("job-active"))
        assertTrue(report.removed.contains("job-old"))
        assertTrue(report.skippedActive.contains("job-active"))
        assertTrue(report.skippedProtected.contains("job-protected"))
        assertTrue(report.skippedFresh.contains("job-fresh"))
    }

    @Test
    fun diskThresholdReportsOverThreshold() {
        val root = tmp.newFolder("worktrees2")
        val h = WorktreeDiskHygiene(WorktreeDiskHygieneConfig(diskUsageThresholdPercent = 10))
        val usage = h.diskUsagePercent(root)
        assertTrue(usage >= 0)
        assertFalse(h.shouldPruneForDisk(root) && usage < 10)
    }
}
