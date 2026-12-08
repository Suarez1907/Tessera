package com.suarez.coder.benchmark

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Dedup muhasebesi: teslim edilen tekrar ≠ bayt tasarrufu; engellenen tekrar = gerçek kaçınma.
 */
class SessionReadDeduplicatorTest {
    @Test
    fun delivered_repeat_counts_hit_without_byte_savings() {
        val dedup = SessionReadDeduplicator()
        dedup.noteRepeat(2_000L)
        dedup.noteRepeat(2_000L)
        val snap = dedup.snapshot()
        assertEquals(2, snap.hits)
        assertEquals(0, snap.blockedRepeats)
        assertEquals(0L, snap.bytesAvoided)
        assertEquals(4_000L, snap.repeatBytesSeen)
    }

    @Test
    fun blocked_repeat_counts_hit_and_real_avoided_bytes() {
        val dedup = SessionReadDeduplicator()
        dedup.noteBlocked(5_000L)
        val snap = dedup.snapshot()
        assertEquals(1, snap.hits)
        assertEquals(1, snap.blockedRepeats)
        assertEquals(5_000L, snap.bytesAvoided)
    }

    @Test
    fun negative_bytes_are_clamped_and_reset_clears_everything() {
        val dedup = SessionReadDeduplicator()
        dedup.noteBlocked(-10L)
        dedup.noteRepeat(-5L)
        assertEquals(0L, dedup.bytesAvoided)
        assertEquals(0L, dedup.repeatBytesSeen)
        assertEquals(2, dedup.hits)
        dedup.reset()
        assertEquals(SessionReadDeduplicator.Snapshot(0, 0, 0L, 0L), dedup.snapshot())
    }
}
