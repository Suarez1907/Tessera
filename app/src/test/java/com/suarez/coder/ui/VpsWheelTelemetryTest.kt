package com.suarez.coder.ui

import com.suarez.coder.wheel.WheelRing
import com.suarez.coder.wheel.WheelTelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Saf VPS çark indirgeyicisi ([reduceVpsWheelEvent]) testleri.
 * Android/JSON bağımlılığı yoktur; [ChatViewModel.applyVpsWheelEvent] JSON'u bu delta'ya çevirir.
 */
class VpsWheelTelemetryTest {
    private fun reduce(
        state: WheelTelemetrySnapshot,
        kind: String,
        delta: VpsWheelDelta,
        input: Long = 0L,
        hit: Long = 0L,
    ) = reduceVpsWheelEvent(state, input, hit, kind, delta)

    @Test
    fun prefixUpdatesActivePrefixHashAndMarksFromVps() {
        val result =
            reduce(
                WheelTelemetrySnapshot(),
                "prefix",
                VpsWheelDelta(activePrefixHash = "  abc123def456  "),
            )
        assertEquals("abc123def456", result.state.activePrefixHash)
        assertTrue(result.fromVps)
        assertFalse(result.failureChord)
    }

    @Test
    fun blankPrefixKeepsExistingHash() {
        val before = WheelTelemetrySnapshot(activePrefixHash = "keepme")
        val result = reduce(before, "prefix", VpsWheelDelta(activePrefixHash = "   "))
        assertEquals("keepme", result.state.activePrefixHash)
        assertFalse(result.fromVps)
    }

    @Test
    fun sequentialCacheEventsComputeWeightedCumulativeRate() {
        val first =
            reduce(
                WheelTelemetrySnapshot(),
                "cache",
                VpsWheelDelta(cacheInputTokens = 100L, cacheHitTokens = 50L, cachePctFallback = 50),
            )
        assertEquals(100L, first.cacheInputTokens)
        assertEquals(50L, first.cacheHitTokens)
        assertEquals(0.5, first.state.prefixCacheReuseRate, 1e-9)
        assertTrue(first.fromVps)

        val second =
            reduce(
                first.state,
                "cache",
                VpsWheelDelta(cacheInputTokens = 300L, cacheHitTokens = 270L, cachePctFallback = 90),
                input = first.cacheInputTokens,
                hit = first.cacheHitTokens,
            )
        assertEquals(400L, second.cacheInputTokens)
        assertEquals(320L, second.cacheHitTokens)
        // Ağırlıklı kümülatif: 320 / 400 = 0.8 (son olayın %90'ı değil).
        assertEquals(0.8, second.state.prefixCacheReuseRate, 1e-9)
    }

    @Test
    fun cacheWithZeroInputFallsBackToCachePct() {
        val result =
            reduce(
                WheelTelemetrySnapshot(),
                "cache",
                VpsWheelDelta(cacheInputTokens = 0L, cacheHitTokens = 0L, cachePctFallback = 73),
            )
        assertEquals(0L, result.cacheInputTokens)
        assertEquals(0.73, result.state.prefixCacheReuseRate, 1e-9)
        assertTrue(result.fromVps)
    }

    @Test
    fun cacheRateIsClampedToUnitRange() {
        val result =
            reduce(
                WheelTelemetrySnapshot(),
                "cache",
                VpsWheelDelta(cacheInputTokens = 10L, cacheHitTokens = 25L),
            )
        assertEquals(1.0, result.state.prefixCacheReuseRate, 1e-9)
    }

    @Test
    fun failureChordIncrementsCountAndSwitchesToInnerStrategy() {
        val before = WheelTelemetrySnapshot(failureChordCount = 2, activeRing = WheelRing.SINGLE_TRACK)
        val result = reduce(before, "failure_chord", VpsWheelDelta())
        assertEquals(3, result.state.failureChordCount)
        assertEquals(WheelRing.INNER_STRATEGY, result.state.activeRing)
        assertTrue(result.failureChord)
        assertTrue(result.fromVps)
    }

    @Test
    fun swarmPlanThenMergeUpdatesAndResetsParallelWorkerCount() {
        val planned =
            reduce(
                WheelTelemetrySnapshot(),
                "swarm_plan",
                VpsWheelDelta(parallelWorkerCount = 3),
            )
        assertEquals(3, planned.state.parallelWorkerCount)
        assertEquals(WheelRing.OUTER_PARALLEL_WORKERS, planned.state.activeRing)
        assertTrue(planned.fromVps)

        val merged = reduce(planned.state, "swarm_merge", VpsWheelDelta())
        assertEquals(1, merged.state.parallelWorkerCount)
        assertTrue(merged.fromVps)
    }

    @Test
    fun swarmWorkerCountClampsToOneThroughThree() {
        val over =
            reduce(
                WheelTelemetrySnapshot(),
                "swarm_subtask",
                VpsWheelDelta(parallelWorkerCount = 9),
            )
        assertEquals(3, over.state.parallelWorkerCount)

        val under =
            reduce(
                WheelTelemetrySnapshot(activeRing = WheelRing.INNER_STRATEGY),
                "swarm_subtask_done",
                VpsWheelDelta(parallelWorkerCount = 0),
            )
        assertEquals(1, under.state.parallelWorkerCount)
        // Tek işçide halka korunur (görev tanımı: >1 ise dış halka).
        assertEquals(WheelRing.INNER_STRATEGY, under.state.activeRing)
    }

    @Test
    fun unknownKindIsNoOp() {
        val before = WheelTelemetrySnapshot(activePrefixHash = "h", parallelWorkerCount = 2)
        val result = reduce(before, "something_else", VpsWheelDelta(parallelWorkerCount = 3))
        assertEquals(before, result.state)
        assertFalse(result.fromVps)
        assertFalse(result.failureChord)
    }
}
