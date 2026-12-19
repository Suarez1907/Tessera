package com.suarez.coder.vps.resilience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HypothesisResetTrackerTest {
    private fun tracker(
        env: String? = "on",
        threshold: Int = HypothesisResetTracker.DEFAULT_THRESHOLD,
    ) = HypothesisResetTracker(envProvider = { env }, threshold = threshold)

    @Test
    fun `flag off by default - recordFailure is a no-op`() {
        val t = tracker(env = null)
        assertFalse(t.enabled())
        assertNull(t.recordFailure("FooTest", "expected true but was false"))
        assertNull(t.recordFailure("FooTest", "expected true but was false"))
        assertEquals(0, t.currentStreak())
    }

    @Test
    fun `flag on enables tracker`() {
        assertTrue(tracker(env = "on").enabled())
        assertTrue(tracker(env = "ON").enabled())
        assertTrue(tracker(env = " on ").enabled())
        assertFalse(tracker(env = "off").enabled())
        assertFalse(tracker(env = "yes").enabled())
        assertFalse(tracker(env = "").enabled())
    }

    @Test
    fun `consecutive repeat of same failure triggers card at threshold`() {
        val t = tracker()
        val err = "FooTest > bar FAILED: expected 42 but was 7"
        assertNull(t.recordFailure("FooTest", err))
        val card = t.recordFailure("FooTest", err, previousDiffSummary = "changed Foo.kt")
        assertNotNull("card expected on second identical failure", card)
        card!!
        assertEquals(2, card.repeatCount)
        assertTrue(card.failureSignature.startsWith("FooTest#"))
        assertEquals("changed Foo.kt", card.previousDiffSummary)
        assertTrue(card.steeringPrompt.contains("HYPOTHESIS RESET"))
        assertTrue(card.steeringPrompt.contains("FooTest"))
        // Streak resets after emitting so the worker is not nagged every turn.
        assertEquals(0, t.currentStreak())
    }

    @Test
    fun `volatile tokens do not change the signature`() {
        val t = tracker()
        val err1 = "FooTest failed at /home/user/work/src/Foo.kt line 12345 uuid 550e8400-e29b-41d4-a716-446655440000"
        val err2 = "FooTest failed at /home/user/work/src/Foo.kt line 99999 uuid 123e4567-e89b-12d3-a456-426614174000"
        assertNull(t.recordFailure("FooTest", err1))
        assertNotNull(t.recordFailure("FooTest", err2))
    }

    @Test
    fun `different error resets streak`() {
        val t = tracker()
        assertNull(t.recordFailure("FooTest", "expected 42 but was 7"))
        // Different error: streak restarts at 1, no card.
        assertNull(t.recordFailure("FooTest", "expected 43 but was 8"))
        // Back to the first error: still only 1 in a row, no card.
        assertNull(t.recordFailure("FooTest", "expected 42 but was 7"))
        // Second consecutive occurrence of the first error triggers.
        assertNotNull(t.recordFailure("FooTest", "expected 42 but was 7"))
    }

    @Test
    fun `different test name resets streak`() {
        val t = tracker()
        val err = "expected 42 but was 7"
        assertNull(t.recordFailure("FooTest", err))
        assertNull(t.recordFailure("BarTest", err))
        assertNull(t.recordFailure("FooTest", err))
        assertNotNull(t.recordFailure("FooTest", err))
    }

    @Test
    fun `recordPass resets streak`() {
        val t = tracker()
        val err = "expected 42 but was 7"
        assertNull(t.recordFailure("FooTest", err))
        t.recordPass()
        assertEquals(0, t.currentStreak())
        // After a pass, the same failure must build the streak up again.
        assertNull(t.recordFailure("FooTest", err))
        assertNotNull(t.recordFailure("FooTest", err))
    }

    @Test
    fun `custom threshold is honored`() {
        val t = tracker(threshold = 3)
        val err = "compile error: unresolved reference"
        assertNull(t.recordFailure("Foo.kt", err))
        assertNull(t.recordFailure("Foo.kt", err))
        val card = t.recordFailure("Foo.kt", err)
        assertNotNull(card)
        assertEquals(3, card!!.repeatCount)
    }

    @Test
    fun `fail-open - env provider throwing returns null and never propagates`() {
        val t = HypothesisResetTracker(envProvider = { throw IllegalStateException("boom") })
        assertFalse(t.enabled())
        assertNull(t.recordFailure("FooTest", "some error"))
        assertEquals(0, t.currentStreak())
        // recordPass must not throw either.
        t.recordPass()
    }

    @Test
    fun `fail-open - blank test name still works`() {
        val t = tracker()
        assertNull(t.recordFailure("", "error text"))
        assertNotNull(t.recordFailure("", "error text"))
    }
}
