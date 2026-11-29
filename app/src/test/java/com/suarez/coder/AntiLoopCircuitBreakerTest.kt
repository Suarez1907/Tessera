package com.suarez.coder

import com.suarez.coder.evolution.AntiLoopCircuitBreaker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AntiLoopCircuitBreakerTest {

    private val error = "e: file: app/src/A.kt:12:5 Unresolved reference: legacyName"

    @Test
    fun firstOccurrenceIsNotAnIntervention() {
        val breaker = AntiLoopCircuitBreaker()
        val first = breaker.observe("app/src/A.kt", error, fileLines = 900)
        assertFalse(first.isIntervention)
        assertEquals(AntiLoopCircuitBreaker.Action.NONE, first.action)
    }

    @Test
    fun secondOccurrenceSwitchesStrategy() {
        val breaker = AntiLoopCircuitBreaker(wholeFileRewriteMaxLines = 400)
        breaker.observe("app/src/A.kt", error, fileLines = 900)
        val second = breaker.observe("app/src/A.kt", error, fileLines = 900)
        assertEquals(AntiLoopCircuitBreaker.Action.SWITCH_STRATEGY, second.action)
        assertEquals(AntiLoopCircuitBreaker.Strategy.REPLACE_LINES, second.strategy)
        assertNull(second.nudge)
    }

    @Test
    fun secondOccurrencePrefersWholeFileWhenSmall() {
        val breaker = AntiLoopCircuitBreaker(wholeFileRewriteMaxLines = 400)
        breaker.observe("app/src/A.kt", error, fileLines = 120)
        val second = breaker.observe("app/src/A.kt", error, fileLines = 120)
        assertEquals(AntiLoopCircuitBreaker.Strategy.WHOLE_FILE, second.strategy)
    }

    @Test
    fun thirdOccurrenceAsksLockedArchitectForFiveLineNudge() {
        val breaker = AntiLoopCircuitBreaker(freeOnlyMode = false, architectModel = "gemini-4-hydrogen")
        repeat(2) { breaker.observe("app/src/A.kt", error, fileLines = 900) }
        val third = breaker.observe("app/src/A.kt", error, fileLines = 900)
        assertEquals(AntiLoopCircuitBreaker.Action.ARCHITECT_NUDGE, third.action)
        val nudge = third.nudge
        assertNotNull(nudge)
        assertEquals("gemini-4-hydrogen", nudge!!.model)
        assertEquals(400, nudge.maxOut)
        assertEquals("low", nudge.thinking)
        assertTrue(nudge.instruction.lines().filter { it.isNotBlank() }.size <= AntiLoopCircuitBreaker.MAX_NUDGE_LINES)
        assertEquals("gemini-4-hydrogen", breaker.lockedArchitectModel)
    }

    @Test
    fun freeOnlyModeNeverEscalatesToPaidArchitect() {
        val breaker = AntiLoopCircuitBreaker(freeOnlyMode = true, architectModel = "gemini-4-hydrogen")
        repeat(2) { breaker.observe("app/src/A.kt", error, fileLines = 900) }
        val third = breaker.observe("app/src/A.kt", error, fileLines = 900)
        assertEquals(AntiLoopCircuitBreaker.Action.FREE_ALT, third.action)
        assertNull(third.nudge)
        assertTrue(third.message.contains("freeOnlyMode"))
    }

    @Test
    fun differentErrorResetsThePairCounter() {
        val breaker = AntiLoopCircuitBreaker()
        breaker.observe("app/src/A.kt", error, fileLines = 900)
        val other = breaker.observe("app/src/A.kt", "e: file: app/src/A.kt:3:1 Expecting closing brace", fileLines = 900)
        assertFalse(other.isIntervention)
    }

    @Test
    fun differentFileStartsFresh() {
        val breaker = AntiLoopCircuitBreaker()
        val first = breaker.observe("app/src/A.kt", error, fileLines = 900)
        val otherFile = breaker.observe("app/src/B.kt", error, fileLines = 900)
        assertFalse(first.isIntervention)
        assertFalse(otherFile.isIntervention)
        assertEquals(AntiLoopCircuitBreaker.Action.NONE, otherFile.action)
    }
}
