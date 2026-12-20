package com.suarez.coder.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class HarnessThresholdsTest {

    @Test
    fun `defaults equal the values the harness used before the policy existed`() {
        val d = HarnessThresholds.DEFAULT
        assertEquals(2, d.semanticChordThreshold)
        assertEquals(2, d.autoRecoveryWorkerRounds)
        assertEquals(1, d.autoRecoveryArchitectRounds)
        assertEquals(6, d.autoRecoveryBuildWorkerRounds)
        assertEquals(12, d.runShellSteerThreshold)
        assertEquals(24, d.runShellHardStopThreshold)
        assertEquals(2, d.readRepeatThreshold)
        assertEquals(3, d.toolCallLoopThreshold)
        assertEquals(20, d.explorationWarnSteps)
        assertEquals(40, d.explorationBlockSteps)
        assertEquals(32_000, d.compactorHighWatermarkTokens)
        assertEquals(18_000, d.compactorTargetTokens)
        assertEquals(3, d.compactorCooldownTurns)
        assertEquals(180_000L, d.watchdogHeavyToolIdleMs)
        assertEquals(180_000L, d.watchdogArchitectGraceMs)
        assertEquals(900_000L, d.watchdogHardStopMs)
        assertEquals(60_000L, d.stickyRoutePinMs)
        assertEquals(2_000, d.gradleOutputCapChars)
    }

    @Test
    fun `DEFAULT is the no-argument instance`() {
        assertEquals(HarnessThresholds(), HarnessThresholds.DEFAULT)
    }

    @Test
    fun `null, blank and malformed input return DEFAULT itself`() {
        assertSame(HarnessThresholds.DEFAULT, HarnessThresholds.fromJson(null))
        assertSame(HarnessThresholds.DEFAULT, HarnessThresholds.fromJson(""))
        assertSame(HarnessThresholds.DEFAULT, HarnessThresholds.fromJson("   "))
        assertSame(HarnessThresholds.DEFAULT, HarnessThresholds.fromJson("not json at all"))
        assertSame(HarnessThresholds.DEFAULT, HarnessThresholds.fromJson("{\"toolCallLoopThreshold\":"))
        assertSame(HarnessThresholds.DEFAULT, HarnessThresholds.fromJson("[1,2,3]"))
        assertSame(HarnessThresholds.DEFAULT, HarnessThresholds.fromJson("42"))
    }

    @Test
    fun `a partial object overrides only its keys`() {
        val t = HarnessThresholds.fromJson("""{"toolCallLoopThreshold":5,"stickyRoutePinMs":1000}""")
        assertEquals(5, t.toolCallLoopThreshold)
        assertEquals(1_000L, t.stickyRoutePinMs)
        assertEquals(HarnessThresholds.DEFAULT.copy(toolCallLoopThreshold = 5, stickyRoutePinMs = 1_000L), t)
    }

    @Test
    fun `unknown keys are ignored`() {
        assertEquals(HarnessThresholds.DEFAULT, HarnessThresholds.fromJson("""{"noSuchKnob":9,"alsoUnknown":"x"}"""))
    }

    @Test
    fun `non-numeric, fractional, non-positive and out-of-range values fall back to the default`() {
        val d = HarnessThresholds.DEFAULT
        assertEquals(d.toolCallLoopThreshold, HarnessThresholds.fromJson("""{"toolCallLoopThreshold":0}""").toolCallLoopThreshold)
        assertEquals(d.toolCallLoopThreshold, HarnessThresholds.fromJson("""{"toolCallLoopThreshold":-4}""").toolCallLoopThreshold)
        assertEquals(d.toolCallLoopThreshold, HarnessThresholds.fromJson("""{"toolCallLoopThreshold":"7"}""").toolCallLoopThreshold)
        assertEquals(d.toolCallLoopThreshold, HarnessThresholds.fromJson("""{"toolCallLoopThreshold":2.5}""").toolCallLoopThreshold)
        assertEquals(d.toolCallLoopThreshold, HarnessThresholds.fromJson("""{"toolCallLoopThreshold":null}""").toolCallLoopThreshold)
        assertEquals(d.toolCallLoopThreshold, HarnessThresholds.fromJson("""{"toolCallLoopThreshold":true}""").toolCallLoopThreshold)
        assertEquals(d.toolCallLoopThreshold, HarnessThresholds.fromJson("""{"toolCallLoopThreshold":999}""").toolCallLoopThreshold)
        assertEquals(d.compactorTargetTokens, HarnessThresholds.fromJson("""{"compactorTargetTokens":1e12}""").compactorTargetTokens)
        assertEquals(d.watchdogHardStopMs, HarnessThresholds.fromJson("""{"watchdogHardStopMs":-1}""").watchdogHardStopMs)
    }

    @Test
    fun `a valid in-range value is accepted at both ends of its range`() {
        assertEquals(2, HarnessThresholds.fromJson("""{"toolCallLoopThreshold":2}""").toolCallLoopThreshold)
        assertEquals(20, HarnessThresholds.fromJson("""{"toolCallLoopThreshold":20}""").toolCallLoopThreshold)
        assertEquals(600_000L, HarnessThresholds.fromJson("""{"watchdogHardStopMs":600000}""").watchdogHardStopMs)
    }

    @Test
    fun `an exploration block below the warn step is clamped up to it`() {
        val t = HarnessThresholds.fromJson("""{"explorationWarnSteps":50}""")
        assertEquals(50, t.explorationWarnSteps)
        assertEquals(50, t.explorationBlockSteps)
    }

    @Test
    fun `a run_shell hard stop below the steer threshold is clamped up to it`() {
        val t = HarnessThresholds.fromJson("""{"runShellSteerThreshold":30}""")
        assertEquals(30, t.runShellSteerThreshold)
        assertEquals(30, t.runShellHardStopThreshold)
    }
}
