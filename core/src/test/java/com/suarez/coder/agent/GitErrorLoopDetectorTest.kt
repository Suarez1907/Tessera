package com.suarez.coder.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitErrorLoopDetectorTest {
    @Test
    fun injectsRecoveryHintAfterThreeIdenticalNonZeroGitErrorsAndResetsOnSuccessOrEdit() {
        val detector = GitErrorLoopDetector(threshold = 3)
        val fetchCmd1 = "git fetch origin feat/task-2:feat/task-2"
        val err1 =
            "exit=128 duration_ms=12\n" +
                "fatal: refusing to fetch into branch 'refs/heads/feat/task-2' checked out at '/opt/workspaces/worktrees/job-101'"
        val err2 =
            "exit=128 duration_ms=48\n" +
                "fatal: refusing to fetch into branch 'refs/heads/feat/task-2' checked out at '/opt/workspaces/worktrees/job-202'"

        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err1))
        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err2))

        val hint = detector.recordShellOutcome(fetchCmd1, 128, err1)
        assertNotNull("Expected recovery hint on 3rd identical git exit=128 failure", hint)
        assertEquals(128, hint!!.exitCode)
        assertEquals(3, hint.count)
        assertTrue(hint.message.contains("git fetch origin <branch>", ignoreCase = true))

        // Streak restarts cleanly after firing and resets on exit=0
        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err1))
        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err1))
        assertNull(detector.recordShellOutcome("git status", 0, "exit=0 duration_ms=5\nclean"))
        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err1))

        // Non-git failure or explicit reset() also clears consecutive git error count
        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err1))
        assertNull(detector.recordShellOutcome("ls /missing", 2, "exit=2\nNo such file"))
        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err1))

        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err1))
        detector.reset()
        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err1))
        assertNull(detector.recordShellOutcome(fetchCmd1, 128, err1))
        assertNotNull(detector.recordShellOutcome(fetchCmd1, 128, err1))
    }
}
