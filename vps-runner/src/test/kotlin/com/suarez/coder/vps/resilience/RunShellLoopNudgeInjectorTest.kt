package com.suarez.coder.vps.resilience

import com.suarez.coder.vps.harness.HarnessFlagOverrides
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunShellLoopNudgeInjectorTest {
    private val flagName = RunShellLoopNudgeInjector.ENV_FLAG

    private fun envOf(value: String?): (String) -> String? = { key -> if (key == flagName) value else null }

    private fun injectorOn(): RunShellLoopNudgeInjector =
        RunShellLoopNudgeInjector.createIfEnabled(envProvider = envOf("1"))
            ?: error("flag ON must produce an injector")

    private fun runShell(
        injector: RunShellLoopNudgeInjector,
        n: Int,
        output: String = "exit=0",
    ): List<RunShellLoopNudgeInjector.Outcome> = (1..n).map { injector.onToolResult("run_shell", false, output) }

    @Test
    fun flagOffYieldsNoInjector() {
        assertNull(RunShellLoopNudgeInjector.createIfEnabled(envProvider = envOf(null)))
        assertNull(RunShellLoopNudgeInjector.createIfEnabled(envProvider = envOf("")))
        assertNull(RunShellLoopNudgeInjector.createIfEnabled(envProvider = envOf("0")))
        assertNull(RunShellLoopNudgeInjector.createIfEnabled(envProvider = envOf("false")))
        assertNull(RunShellLoopNudgeInjector.createIfEnabled(envProvider = envOf("maybe")))
    }

    @Test
    fun flagOffOverrideBeatsEnvAndFlagOnOverrideWorks() {
        val offOverride = HarnessFlagOverrides(mapOf(flagName to false))
        assertNull(RunShellLoopNudgeInjector.createIfEnabled(offOverride, envOf("1")))

        val onOverride = HarnessFlagOverrides(mapOf(flagName to true))
        assertNotNull(RunShellLoopNudgeInjector.createIfEnabled(onOverride, envOf(null)))
    }

    @Test
    fun flagOnEnvAcceptsTruthyValues() {
        listOf("1", "true", "on", "yes").forEach { value ->
            assertNotNull("value $value", RunShellLoopNudgeInjector.createIfEnabled(envProvider = envOf(value)))
        }
    }

    @Test
    fun flagOnSoftNudgeInjectedExactlyAtTen() {
        val injector = injectorOn()
        val outcomes = runShell(injector, 10, output = "RESULT")

        outcomes.take(9).forEach { outcome ->
            assertNull(outcome.nudge)
            assertEquals("RESULT", outcome.modelOutput)
        }
        val tenth = outcomes[9]
        assertNotNull(tenth.nudge)
        assertEquals(RunShellLoopNudgeInjector.Nudge.Level.SOFT, tenth.nudge!!.level)
        assertEquals(10, tenth.nudge!!.streak)
        assertTrue(tenth.modelOutput.startsWith("RESULT\n\nSOFT NUDGE:"))
        assertTrue(tenth.modelOutput.endsWith(tenth.nudge!!.message))
    }

    @Test
    fun flagOnUrgentNudgeInjectedExactlyAtEighteen() {
        val injector = injectorOn()
        val outcomes = runShell(injector, 18)

        assertEquals(RunShellLoopNudgeInjector.Nudge.Level.SOFT, outcomes[16].nudge!!.level)
        val eighteenth = outcomes[17]
        assertEquals(RunShellLoopNudgeInjector.Nudge.Level.URGENT, eighteenth.nudge!!.level)
        assertEquals(18, eighteenth.nudge!!.streak)
        assertTrue(eighteenth.modelOutput.contains("URGENT NUDGE:"))
    }

    @Test
    fun hardStopIsNeverInjectedAndOutputIsUnchanged() {
        val injector = injectorOn()
        val outcomes = runShell(injector, 24)

        val twentyFourth = outcomes[23]
        assertNull(twentyFourth.nudge)
        assertEquals("exit=0", twentyFourth.modelOutput)
        assertTrue(outcomes.none { it.modelOutput.contains("HARD_STOP") })
    }

    @Test
    fun fileEditResetsStreakSoNudgeStartsOver() {
        val injector = injectorOn()
        runShell(injector, 9)

        val edit = injector.onToolResult("write_file", true, "wrote 1 file")
        assertNull(edit.nudge)
        assertEquals("wrote 1 file", edit.modelOutput)

        val afterEdit = runShell(injector, 9)
        assertTrue(afterEdit.all { it.nudge == null })

        val tenthAfterEdit = injector.onToolResult("run_shell", false, "exit=0")
        assertEquals(RunShellLoopNudgeInjector.Nudge.Level.SOFT, tenthAfterEdit.nudge!!.level)
        assertEquals(10, tenthAfterEdit.nudge!!.streak)
    }

    @Test
    fun nonShellToolsDoNotAdvanceTheStreak() {
        val injector = injectorOn()
        repeat(50) {
            val outcome = injector.onToolResult("read_file", false, "file body")
            assertNull(outcome.nudge)
            assertEquals("file body", outcome.modelOutput)
        }
    }
}
