package com.suarez.coder.vps.resilience

import com.suarez.coder.vps.VpsWheelJobRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunShellLoopNudgeInjectorTest {
    private fun injector(): RunShellLoopNudgeInjector = RunShellLoopNudgeInjector(RunShellLoopNudgePolicy())

    /** Feeds guard counts 1..n, as the runner does after each run_shell call. */
    private fun runShellCalls(
        injector: RunShellLoopNudgeInjector,
        n: Int,
        output: String = "exit=0",
    ): List<RunShellLoopNudgeInjector.Outcome> = (1..n).map { injector.onToolResult(it, output) }

    @Test
    fun softNudgeIsAppendedOnlyOnTheTwelfthCall() {
        val injector = injector()
        val outcomes = runShellCalls(injector, 13, output = "RESULT")

        outcomes.take(11).forEach { outcome ->
            assertNull(outcome.nudge)
            assertEquals("RESULT", outcome.modelOutput)
        }
        val twelfth = outcomes[11]
        assertEquals(RunShellLoopNudgeInjector.Nudge.Level.SOFT, twelfth.nudge!!.level)
        assertEquals(12, twelfth.nudge!!.streak)
        assertTrue(twelfth.modelOutput.startsWith("RESULT\n\nSOFT NUDGE:"))
        assertTrue(twelfth.modelOutput.endsWith(twelfth.nudge!!.message))
        // The thirteenth call must not repeat the nudge.
        assertNull(outcomes[12].nudge)
        assertEquals("RESULT", outcomes[12].modelOutput)
    }

    @Test
    fun urgentNudgeIsAppendedOnlyOnTheEighteenthCall() {
        val injector = injector()
        val outcomes = runShellCalls(injector, 24)

        assertEquals(RunShellLoopNudgeInjector.Nudge.Level.SOFT, outcomes[11].nudge!!.level)
        assertNull(outcomes[16].nudge)
        val eighteenth = outcomes[17]
        assertEquals(RunShellLoopNudgeInjector.Nudge.Level.URGENT, eighteenth.nudge!!.level)
        assertEquals(18, eighteenth.nudge!!.streak)
        assertTrue(eighteenth.modelOutput.contains("URGENT NUDGE:"))
        // Calls 19 to 24 get no further nudges; the guard's hard stop handles the rest.
        assertTrue(outcomes.drop(18).all { it.nudge == null })
        assertEquals(2, outcomes.count { it.nudge != null })
    }

    @Test
    fun nudgeNamesTheGuardHardStopLimit() {
        val outcomes = runShellCalls(injector(), 18)
        assertTrue(outcomes[11].modelOutput.contains("stopped at 24 counted calls"))
        assertTrue(outcomes[17].modelOutput.contains("stopped at 24 counted calls"))
    }

    @Test
    fun buildAndTestRunsNeverTriggerTheNudge() {
        val guard = VpsWheelJobRunner.RunShellLoopGuard()
        val injector = injector()
        repeat(40) { i ->
            val command = if (i % 2 == 0) "./gradlew :vps-runner:test" else "cd vps-runner && gradle test"
            guard.onToolCall(toolName = "run_shell", didEditFile = false, command = command, exitCode = 0)
            val outcome = injector.onToolResult(guard.consecutiveShellCalls, "BUILD OK")
            assertNull(outcome.nudge)
            assertEquals("BUILD OK", outcome.modelOutput)
        }
    }

    @Test
    fun fileEditResetsTheGuardCountSoNudgeStartsOver() {
        val injector = injector()
        runShellCalls(injector, 11)

        val edit = injector.onToolResult(0, "wrote 1 file")
        assertNull(edit.nudge)
        assertEquals("wrote 1 file", edit.modelOutput)

        val afterEdit = runShellCalls(injector, 11)
        assertTrue(afterEdit.all { it.nudge == null })
        val twelfthAfterEdit = injector.onToolResult(12, "exit=0")
        assertEquals(RunShellLoopNudgeInjector.Nudge.Level.SOFT, twelfthAfterEdit.nudge!!.level)
        assertEquals(12, twelfthAfterEdit.nudge!!.streak)
    }

    @Test
    fun nonShellToolsLeaveTheOutputAloneWhileTheCountIsLow() {
        val guard = VpsWheelJobRunner.RunShellLoopGuard()
        val injector = injector()
        repeat(50) {
            guard.onToolCall(toolName = "read_file", didEditFile = false)
            val outcome = injector.onToolResult(guard.consecutiveShellCalls, "file body")
            assertNull(outcome.nudge)
            assertEquals("file body", outcome.modelOutput)
        }
    }
}
