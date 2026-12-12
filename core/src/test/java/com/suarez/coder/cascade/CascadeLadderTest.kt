package com.suarez.coder.cascade

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CascadeLadderTest {
    @Test fun staysCheapWhileGreenAndClimbsOnlyAfterRepeatedReds() {
        val l = CascadeLadder(listOf("flash", "pro", "frontier"), escalateAfterRed = 2)
        assertEquals("flash", l.current)
        assertNull(l.onRed("compile"))
        val e = l.onRed("compile")
        assertNotNull(e)
        assertEquals(0, e!!.fromTier); assertEquals(1, e.toTier)
        assertEquals("pro", l.current)
        assertEquals(0, l.redsOnTier)
        l.onGreen()
        assertEquals(1, l.solvedTier)
        assertEquals(2, l.totalReds)
    }

    @Test fun neverClimbsPastTheTopAndFirstGreenWins() {
        val l = CascadeLadder(listOf("a", "b"), escalateAfterRed = 1)
        assertNotNull(l.onRed())
        assertTrue(l.atTop)
        repeat(5) { assertNull(l.onRed()) }
        assertEquals("b", l.current)
        l.onGreen(); l.onGreen()
        assertEquals(1, l.solvedTier)
    }

    @Test fun disabledOrSingleModelLaddersNeverEscalate() {
        val off = CascadeLadder(listOf("a", "b"), escalateAfterRed = 1, enabled = false)
        repeat(4) { assertNull(off.onRed()) }
        assertFalse(off.active)
        val same = CascadeLadder(listOf("m@x", "M@x"), 1, sameModel = { a, b -> a.equals(b, ignoreCase = true) })
        assertEquals(1, same.tiers.size)
        assertNull(same.onRed())
    }

    @Test fun thresholdIsClampedAndSummaryIsSerializable() {
        val l = CascadeLadder(listOf("a", "b"), escalateAfterRed = 99)
        assertEquals(CascadeLadder.MAX_ESCALATE_AFTER_RED, l.escalateAfterRed)
        val o = l.toJson { it }
        assertEquals(2, o.getJSONArray("tiers").length())
        assertEquals(-1, o.getInt("solvedTier"))
    }
}
