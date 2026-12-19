package com.suarez.coder.vps.telemetry

import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * P25c: records Gemini Decision 2 side-task invocations and derives aggregate stats.
 * Thread-safe and fail-open: [record] and [toJson] never throw.
 */
class Decision2TelemetryTracker {

    data class Invocation(
        val taskKind: String,
        val latencyMs: Long,
        val succeeded: Boolean,
        val fellBackToBaseline: Boolean,
        val estimatedTokensSaved: Long,
    )

    private val invocations = CopyOnWriteArrayList<Invocation>()

    fun record(
        taskKind: String,
        latencyMs: Long,
        succeeded: Boolean,
        fellBackToBaseline: Boolean,
        estimatedTokensSaved: Long = 0L,
    ) {
        try {
            invocations.add(
                Invocation(
                    taskKind = taskKind,
                    latencyMs = latencyMs.coerceAtLeast(0L),
                    succeeded = succeeded,
                    fellBackToBaseline = fellBackToBaseline,
                    estimatedTokensSaved = estimatedTokensSaved.coerceAtLeast(0L),
                ),
            )
        } catch (_: Throwable) {
            // fail-open: telemetry must never affect the caller
        }
    }

    fun snapshot(): List<Invocation> = invocations.toList()

    fun count(): Int = invocations.size

    fun p50LatencyMs(): Long = percentile(50)

    fun p95LatencyMs(): Long = percentile(95)

    fun successRate(): Double = rate { it.succeeded }

    fun fallbackRate(): Double = rate { it.fellBackToBaseline }

    fun totalTokensSaved(): Long = snapshot().sumOf { it.estimatedTokensSaved }

    /** Nearest-rank percentile over recorded latencies; 0 when empty. */
    private fun percentile(p: Int): Long {
        val sorted = snapshot().map { it.latencyMs }.sorted()
        if (sorted.isEmpty()) return 0L
        val rank = Math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private fun rate(pred: (Invocation) -> Boolean): Double {
        val s = snapshot()
        if (s.isEmpty()) return 0.0
        return s.count(pred).toDouble() / s.size
    }

    fun toJson(): JSONObject {
        val out = JSONObject()
        try {
            val s = snapshot()
            out.put("count", s.size)
            out.put("p50LatencyMs", percentileOf(s, 50))
            out.put("p95LatencyMs", percentileOf(s, 95))
            out.put("successRate", if (s.isEmpty()) 0.0 else s.count { it.succeeded }.toDouble() / s.size)
            out.put("fallbackRate", if (s.isEmpty()) 0.0 else s.count { it.fellBackToBaseline }.toDouble() / s.size)
            out.put("totalTokensSaved", s.sumOf { it.estimatedTokensSaved })
            val byKind = JSONObject()
            s.groupBy { it.taskKind }.toSortedMap().forEach { (k, v) -> byKind.put(k, v.size) }
            out.put("byTaskKind", byKind)
        } catch (_: Throwable) {
            // fail-open: return whatever was built
        }
        return out
    }

    private fun percentileOf(s: List<Invocation>, p: Int): Long {
        val sorted = s.map { it.latencyMs }.sorted()
        if (sorted.isEmpty()) return 0L
        val rank = Math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }
}
