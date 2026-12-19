package com.suarez.coder.vps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** run_gradle loop-breaker keyed by task, with a workspace fingerprint for shell edits. */
class GradleLoopGuardTaskAndFingerprintTest {
    private val failed = VpsLocalTools.GradleResult(1, "e: Calc.kt:2: unresolved reference: world\nFAILURE: Build failed")

    private fun noteShell(
        guard: VpsWheelJobRunner.GradleLoopGuard,
        output: String,
    ) {
        VpsWheelJobRunner.notePotentialFileMutation(
            tool = "run_shell",
            output = output,
            guard = guard,
            path = "",
            clearReads = {},
            invalidatePath = {},
        )
    }

    @Test
    fun sameTaskRepeatWithoutWorkspaceChangeIsShortCircuitedWithFirmDirective() {
        val guard = VpsWheelJobRunner.GradleLoopGuard()
        guard.recordResult(failed, "testDebugUnitTest|", "fp-1")

        assertFalse(guard.shouldRun("testDebugUnitTest|", "fp-1"))
        assertFalse(guard.shouldRun("testDebugUnitTest|", "fp-1"))

        val message = guard.loopBreakerMessage("testDebugUnitTest|")
        assertTrue(message.startsWith(VpsWheelJobRunner.GRADLE_LOOP_BREAKER_PREFIX))
        assertTrue(message.contains("No files were modified since the last identical Gradle run"))
        assertTrue(message.contains("apply a concrete patch_file/write_file edit before re-running Gradle"))
        assertTrue(message.contains("unresolved reference: world"))
        assertTrue(message.contains("exit=1"))
    }

    @Test
    fun differentTaskIsNotBlockedByAnotherTasksCachedFailure() {
        val guard = VpsWheelJobRunner.GradleLoopGuard()
        guard.recordResult(failed, "compileKotlin|", "fp-1")

        assertTrue(guard.shouldRun("test|", "fp-1"))
    }

    @Test
    fun writeToolEditRearmsTheSameTask() {
        val guard = VpsWheelJobRunner.GradleLoopGuard()
        guard.recordResult(failed, "test|", "fp-1")
        assertFalse(guard.shouldRun("test|", "fp-1"))

        guard.onFilesChanged()

        assertTrue(guard.shouldRun("test|", "fp-1"))
    }

    @Test
    fun readOnlyShellCommandsNeverRearmTheGuard() {
        val guard = VpsWheelJobRunner.GradleLoopGuard()
        guard.recordResult(failed, "test|", "fp-1")

        repeat(5) { noteShell(guard, "exit=0 duration_ms=3\nok") }

        assertFalse(guard.shouldRun("test|", "fp-1"))
    }

    @Test
    fun shellEditThatChangesTheFingerprintRearmsTheGuard() {
        val guard = VpsWheelJobRunner.GradleLoopGuard()
        guard.recordResult(failed, "test|", "fp-1")
        assertFalse(guard.shouldRun("test|", "fp-1"))

        // sed -i changes a tracked file, so the fingerprint computed at the next run_gradle differs.
        noteShell(guard, "exit=0 duration_ms=12\nok")

        assertTrue(guard.shouldRun("test|", "fp-2"))
    }

    @Test
    fun blankFingerprintFallsBackToWriteToolEpochOnly() {
        val guard = VpsWheelJobRunner.GradleLoopGuard()
        guard.recordResult(failed, "test|")

        assertFalse(guard.shouldRun("test|"))
        guard.onFilesChanged()
        assertTrue(guard.shouldRun("test|"))
    }

    @Test
    fun runAfterEditIsRecordedAndBlocksAgainUntilTheNextEdit() {
        val guard = VpsWheelJobRunner.GradleLoopGuard()
        guard.recordResult(failed, "test|", "fp-1")
        guard.onFilesChanged()
        assertTrue(guard.shouldRun("test|", "fp-2"))

        guard.recordResult(VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL"), "test|", "fp-2")

        assertFalse(guard.shouldRun("test|", "fp-2"))
        assertTrue(guard.loopBreakerMessage("test|").contains("BUILD SUCCESSFUL"))
    }
}
