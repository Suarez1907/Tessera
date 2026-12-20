package com.suarez.coder.vps.telemetry

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Decision2TelemetryTrackerTest {
    @Test
    fun boundedSamplesKeepLifetimeCountersAndDoNotCrossTrackers() {
        val tracker = Decision2TelemetryTracker()
        repeat(Decision2TelemetryTracker.MAX_SAMPLES + 100) {
            tracker.record("kind-$it", it.toLong(), it % 2 == 0, it % 2 != 0, 2)
        }
        val count = Decision2TelemetryTracker.MAX_SAMPLES + 100
        val json = tracker.toJson()
        assertEquals(count, tracker.count())
        assertEquals(Decision2TelemetryTracker.MAX_SAMPLES, tracker.snapshot().size)
        assertEquals(Decision2TelemetryTracker.MAX_SAMPLES, json.getInt("latencySampleCount"))
        assertEquals(count * 2L, tracker.totalTokensSaved())
        assertEquals(0.5, tracker.successRate(), 0.0)
        assertEquals(Decision2TelemetryTracker.MAX_KINDS, json.getJSONObject("byTaskKind").length())
        assertEquals(0, Decision2TelemetryTracker().count())
    }

    @Test
    fun emptyState() {
        val t = Decision2TelemetryTracker()
        assertEquals(0, t.count())
        assertEquals(0L, t.p50LatencyMs())
        assertEquals(0L, t.p95LatencyMs())
        assertEquals(0.0, t.successRate(), 0.0)
        assertEquals(0.0, t.fallbackRate(), 0.0)
        assertEquals(0L, t.totalTokensSaved())
        assertEquals(0, t.toJson().getInt("count"))
    }

    @Test
    fun concurrentRecording() {
        val t = Decision2TelemetryTracker()
        val threads = 8
        val per = 500
        val pool = Executors.newFixedThreadPool(threads)
        val done = CountDownLatch(threads)
        repeat(threads) {
            pool.execute {
                repeat(per) { t.record("summarize", 10L, true, false, 2L) }
                done.countDown()
            }
        }
        assertEquals(true, done.await(30, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(threads * per, t.count())
        assertEquals((threads * per * 2).toLong(), t.totalTokensSaved())
    }

    @Test
    fun percentilesNearestRank() {
        val t = Decision2TelemetryTracker()
        for (i in 1..100) t.record("k", i.toLong(), true, false)
        assertEquals(50L, t.p50LatencyMs())
        assertEquals(95L, t.p95LatencyMs())
    }

    @Test
    fun rates() {
        val t = Decision2TelemetryTracker()
        t.record("a", 1, true, false, 100)
        t.record("a", 1, false, true, 0)
        t.record("b", 1, true, false, 50)
        t.record("b", 1, false, true, 0)
        assertEquals(0.5, t.successRate(), 1e-9)
        assertEquals(0.5, t.fallbackRate(), 1e-9)
        assertEquals(150L, t.totalTokensSaved())
    }

    @Test
    fun jsonSerialization() {
        val t = Decision2TelemetryTracker()
        t.record("a", 10, true, false, 5)
        t.record("b", 30, false, true, 0)
        val j = t.toJson()
        assertEquals(2, j.getInt("count"))
        assertEquals(10L, j.getLong("p50LatencyMs"))
        assertEquals(30L, j.getLong("p95LatencyMs"))
        assertEquals(0.5, j.getDouble("successRate"), 1e-9)
        assertEquals(0.5, j.getDouble("fallbackRate"), 1e-9)
        assertEquals(5L, j.getLong("totalTokensSaved"))
        assertEquals(1, j.getJSONObject("byTaskKind").getInt("a"))
    }
}
