package com.suarez.coder.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpinBreakerDetectorTest {
    private fun detector(
        threshold: Int = 3,
        enforce: Boolean = false,
        maxHandoffs: Int = 2,
    ) = SpinBreakerDetector(threshold = threshold, enforce = enforce, maxHandoffs = maxHandoffs)

    @Test
    fun `signature ignores paths line numbers timestamps ansi and daemon noise`() {
        val d = detector()
        val a =
            d.normalizeFailureSignature(
                "\u001B[31m/home/user/proj/Foo.kt:42:7 error: Unresolved reference foo @2024-01-01T10:00:00Z Gradle daemon pid=12345",
                listOf("com.example.FooTest.bar"),
            )
        val b =
            d.normalizeFailureSignature(
                "/opt/work/Foo.kt:99:1 error: Unresolved reference foo 2025-06-01T00:00:00Z daemon pid 99999",
                listOf("com.example.FooTest.bar"),
            )
        assertEquals(a, b)
        assertEquals(16, a.length)
    }

    @Test
    fun `signature differs for different errors and sorts failing tests`() {
        val d = detector()
        val a = d.normalizeFailureSignature("error A", listOf("t2", "t1"))
        val b = d.normalizeFailureSignature("error A", listOf("t1", "t2", "t1"))
        val c = d.normalizeFailureSignature("error B", listOf("t1", "t2"))
        assertEquals(a, b)
        assertFalse(a == c)
    }

    @Test
    fun `shadow mode trips candidate but never stops`() {
        val d = detector(threshold = 3, enforce = false)
        var action = SpinAction.NONE
        repeat(4) {
            action = d.recordTurnProgress("same error", emptyList(), 5, "tree1")
        }
        assertEquals(SpinAction.SHADOW_CANDIDATE, action)
        assertEquals(1, d.candidateTrips)
        assertEquals(0, d.handoffCount)
        assertTrue(d.consecutiveNoProgressTurns >= 3)
    }

    @Test
    fun `enforce mode hands off then stops incomplete`() {
        val d = detector(threshold = 2, enforce = true, maxHandoffs = 1)
        val actions = mutableListOf<SpinAction>()
        repeat(6) {
            actions += d.recordTurnProgress("same error", emptyList(), 3, "tree1")
        }
        assertTrue(actions.contains(SpinAction.ARCHITECT_HANDOFF))
        assertEquals(SpinAction.STOP_INCOMPLETE, actions.last())
        assertEquals(1, d.handoffCount)
    }

    @Test
    fun `error count decrease clears counter`() {
        val d = detector(threshold = 3)
        d.recordTurnProgress("err", emptyList(), 5, "tree1")
        d.recordTurnProgress("err", emptyList(), 5, "tree1")
        assertEquals(1, d.consecutiveNoProgressTurns)
        d.recordTurnProgress("err", emptyList(), 2, "tree1")
        assertEquals(0, d.consecutiveNoProgressTurns)
    }

    @Test
    fun `new signature with changed tree clears counter`() {
        val d = detector(threshold = 3)
        d.recordTurnProgress("err A", emptyList(), 5, "tree1")
        d.recordTurnProgress("err A", emptyList(), 5, "tree1")
        assertEquals(1, d.consecutiveNoProgressTurns)
        d.recordTurnProgress("err B", emptyList(), 5, "tree2")
        assertEquals(0, d.consecutiveNoProgressTurns)
    }

    @Test
    fun `changed tree alone does not count as no-progress`() {
        val d = detector(threshold = 3)
        d.recordTurnProgress("err", emptyList(), null, "tree1")
        d.recordTurnProgress("err", emptyList(), null, "tree2")
        assertEquals(0, d.consecutiveNoProgressTurns)
    }

    @Test
    fun `oscillation A B A counts as no progress`() {
        val d = detector(threshold = 3)
        d.recordTurnProgress("err A", emptyList(), 4, "tree1")
        d.recordTurnProgress("err B", emptyList(), 4, "tree1")
        d.recordTurnProgress("err A", emptyList(), 4, "tree1")
        assertTrue(d.consecutiveNoProgressTurns >= 1)
    }

    @Test
    fun `blank failure resolves candidate within three turns`() {
        val d = detector(threshold = 2, enforce = false)
        d.recordTurnProgress("err", emptyList(), 1, "tree1")
        d.recordTurnProgress("err", emptyList(), 1, "tree1")
        d.recordTurnProgress("err", emptyList(), 1, "tree1")
        assertEquals(1, d.candidateTrips)
        val action = d.recordTurnProgress(null, emptyList(), 0, "tree1")
        assertEquals(SpinAction.NONE, action)
        assertEquals(0, d.consecutiveNoProgressTurns)
        assertEquals(1, d.resolvedWithinThreeTurnsAfterCandidate)
    }

    @Test
    fun `duplicate read is advisory only on third identical read`() {
        val d = detector()
        assertFalse(d.recordRead("A.kt", 1, 10, "sha1").isDuplicate)
        assertFalse(d.recordRead("A.kt", 1, 10, "sha1").isDuplicate)
        val third = d.recordRead("A.kt", 1, 10, "sha1")
        assertTrue(third.isDuplicate)
        assertEquals(SpinAction.NONE, d.lastAction)
        assertEquals(0, d.consecutiveNoProgressTurns)
        // Changed content resets the key.
        assertFalse(d.recordRead("A.kt", 1, 10, "sha2").isDuplicate)
    }

    @Test
    fun `threshold is clamped`() {
        assertEquals(2, detector(threshold = 1).threshold)
        assertEquals(6, detector(threshold = 99).threshold)
        assertEquals(3, detector().threshold)
    }

    @Test
    fun `telemetry json is compact and contains counters`() {
        val d = detector(threshold = 2, enforce = true, maxHandoffs = 1)
        d.recordTurnProgress("err", listOf("t1"), 2, "tree1")
        val json = d.toTelemetryJson()
        assertTrue(json.contains("\"mode\":\"enforce\""))
        assertTrue(json.contains("\"candidateTrips\""))
        assertTrue(json.contains("\"failureSignatureHash\""))
        assertFalse(json.contains("err"))
    }
}
