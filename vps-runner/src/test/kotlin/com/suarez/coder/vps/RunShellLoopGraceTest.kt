package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunShellLoopGraceTest {
    private fun guard() = VpsWheelJobRunner.RunShellLoopGuard(threshold = 16, hardStopThreshold = 24)

    private fun read(g: VpsWheelJobRunner.RunShellLoopGuard, i: Int) =
        g.onToolCall("run_shell", didEditFile = false, command = "sed -n '$i,${i + 40}p' src/A.kt", exitCode = 0)

    @Test
    fun hardStopsAfterTheLimitWithoutGrace() {
        val g = guard()
        val decisions = (1..24).map { read(g, it) }
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.HARD_STOP, decisions.last().action)
        assertFalse(g.graceUsed)
    }

    @Test
    fun graceRestartsTheCounterWithAShorterLimitOnlyOnce() {
        val g = guard()
        repeat(24) { read(g, it) }
        g.grantGrace()
        assertTrue(g.graceUsed)
        assertEquals(0, g.consecutiveShellCalls)
        // A third of the limit (8) after the grace, then a hard stop again.
        val after = (1..8).map { read(g, 100 + it) }
        assertTrue(after.dropLast(1).none { it.action == VpsWheelJobRunner.RunShellLoopGuard.Action.HARD_STOP })
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.HARD_STOP, after.last().action)
    }

    @Test
    fun anEditStillResetsTheCounterAfterGrace() {
        val g = guard()
        repeat(24) { read(g, it) }
        g.grantGrace()
        repeat(5) { read(g, 200 + it) }
        g.onToolCall("patch_file", didEditFile = true)
        assertEquals(0, g.consecutiveShellCalls)
    }

    @Test
    fun graceMessageTellsAWorkerWithoutChangesToWriteTheChange() {
        val noDiff = VpsWheelJobRunner.shellLoopGraceMessage(hasDiff = false)
        assertTrue(noDiff.contains("Yeterince aradın"))
        assertTrue(noDiff.contains("patch_file"))
        val withDiff = VpsWheelJobRunner.shellLoopGraceMessage(hasDiff = true)
        assertTrue(withDiff.contains("run_gradle"))
    }

    @Test
    fun steerAtTheThresholdTellsTheWorkerToStopSearching() {
        val g = guard()
        val steer = (1..16).map { read(g, it) }.last()
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.STEER, steer.action)
        assertTrue(steer.message.contains("Yeterince aradın"))
    }
}
