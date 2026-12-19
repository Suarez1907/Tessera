package com.suarez.coder.vps.resilience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunShellLoopNudgePolicyTest {
    private fun shellCalls(
        policy: RunShellLoopNudgePolicy,
        n: Int,
    ): List<RunShellLoopNudgePolicy.Action> = (1..n).map { policy.onToolCall("run_shell") }

    @Test
    fun streakIncrementsOnRunShell() {
        val policy = RunShellLoopNudgePolicy()
        assertEquals(0, policy.currentStreak())
        repeat(5) {
            assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("run_shell"))
        }
        assertEquals(5, policy.currentStreak())
    }

    @Test
    fun softNudgeExactlyAtTen() {
        val policy = RunShellLoopNudgePolicy()
        val actions = shellCalls(policy, 10)
        repeat(9) { assertTrue(actions[it] is RunShellLoopNudgePolicy.Action.CONTINUE) }
        val tenth = actions[9]
        assertTrue(tenth is RunShellLoopNudgePolicy.Action.SOFT_NUDGE)
        assertTrue((tenth as RunShellLoopNudgePolicy.Action.SOFT_NUDGE).message.contains("read_file"))
        assertEquals(10, policy.currentStreak())
    }

    @Test
    fun urgentNudgeExactlyAtEighteen() {
        val policy = RunShellLoopNudgePolicy()
        val actions = shellCalls(policy, 18)
        repeat(17) {
            assertTrue(
                "call ${it + 1} should not be urgent",
                actions[it] is RunShellLoopNudgePolicy.Action.CONTINUE ||
                    actions[it] is RunShellLoopNudgePolicy.Action.SOFT_NUDGE,
            )
        }
        val eighteenth = actions[17]
        assertTrue(eighteenth is RunShellLoopNudgePolicy.Action.URGENT_NUDGE)
        assertTrue(
            (eighteenth as RunShellLoopNudgePolicy.Action.URGENT_NUDGE).message.contains("write_file"),
        )
    }

    @Test
    fun hardStopExactlyAtTwentyFour() {
        val policy = RunShellLoopNudgePolicy()
        val actions = shellCalls(policy, 24)
        repeat(23) {
            assertTrue(
                "call ${it + 1} should not be hard stop",
                actions[it] !is RunShellLoopNudgePolicy.Action.HARD_STOP,
            )
        }
        assertTrue(actions[23] is RunShellLoopNudgePolicy.Action.HARD_STOP)
    }

    @Test
    fun fileMutationResetsStreak() {
        val policy = RunShellLoopNudgePolicy()
        shellCalls(policy, 12)
        assertEquals(12, policy.currentStreak())
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("write_file"))
        assertEquals(0, policy.currentStreak())
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("patch_file"))
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("edit_file"))
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("apply_patch"))
        assertEquals(0, policy.currentStreak())
        // Explicit isFileMutation flag also resets even for shell-named tools.
        shellCalls(policy, 3)
        assertEquals(3, policy.currentStreak())
        assertEquals(
            RunShellLoopNudgePolicy.Action.CONTINUE,
            policy.onToolCall("run_shell", isFileMutation = true),
        )
        assertEquals(0, policy.currentStreak())
    }

    @Test
    fun nonShellReadToolsDoNotIncrementStreak() {
        val policy = RunShellLoopNudgePolicy()
        repeat(30) {
            assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("read_file"))
            assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("list_files"))
            assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("rg_search"))
        }
        assertEquals(0, policy.currentStreak())
    }

    @Test
    fun customThresholds() {
        val policy =
            RunShellLoopNudgePolicy(
                softNudgeThreshold = 3,
                urgentNudgeThreshold = 5,
                hardStopThreshold = 7,
            )
        val actions = shellCalls(policy, 7)
        assertTrue(actions[2] is RunShellLoopNudgePolicy.Action.SOFT_NUDGE)
        assertTrue(actions[4] is RunShellLoopNudgePolicy.Action.URGENT_NUDGE)
        assertTrue(actions[6] is RunShellLoopNudgePolicy.Action.HARD_STOP)
    }

    @Test
    fun resetClearsStreak() {
        val policy = RunShellLoopNudgePolicy()
        shellCalls(policy, 15)
        policy.reset()
        assertEquals(0, policy.currentStreak())
        assertTrue(policy.onToolCall("run_shell") is RunShellLoopNudgePolicy.Action.CONTINUE)
    }

    @Test
    fun failOpenOnBlankAndWeirdToolNames() {
        val policy = RunShellLoopNudgePolicy()
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall(""))
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("   "))
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("\u0000\u0001"))
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall("RUN_SHELL"))
        assertEquals(1, policy.currentStreak())
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onToolCall(" run_shell "))
        assertEquals(2, policy.currentStreak())
    }
}
