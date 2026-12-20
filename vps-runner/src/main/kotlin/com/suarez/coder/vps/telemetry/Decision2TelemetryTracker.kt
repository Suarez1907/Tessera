package com.suarez.coder.vps.telemetry

import org.json.JSONObject

/**
 * P25c: records Gemini Decision 2 side-task invocations and derives aggregate stats.
 * Thread-safe and fail-open: [record] and [toJson] never throw. Percentiles use the most recent
 * [MAX_SAMPLES] invocations; counts, rates and token savings cover the entire tracker lifetime.
 */
class Decision2TelemetryTracker {

    data class Invocation(
        val taskKind: String,
        val latencyMs: Long,
        val succeeded: Boolean,
        val fellBackToBaseline: Boolean,
        val estimatedTokensSaved: Long,
    )

    private val lock = Any()
    private val invocations = ArrayDeque<Invocation>()
    private val kinds = LinkedHashMap<String, Int>()
    private var total = 0
    private var successes = 0
    private var fallbacks = 0
    private var tokensSaved = 0L

    fun record(
        taskKind: String,
        latencyMs: Long,
        succeeded: Boolean,
        fellBackToBaseline: Boolean,
        estimatedTokensSaved: Long = 0L,
    ) {
        try {
            synchronized(lock) {
                val name = taskKind.take(MAX_KIND_CHARS)
                val bucket = if (name in kinds || kinds.size < MAX_KINDS - 1) name else OTHER_KIND
                val invocation = Invocation(
                    taskKind = bucket,
                    latencyMs = latencyMs.coerceAtLeast(0L),
                    succeeded = succeeded,
                    fellBackToBaseline = fellBackToBaseline,
                    estimatedTokensSaved = estimatedTokensSaved.coerceAtLeast(0L),
                )
                if (invocations.size == MAX_SAMPLES) invocations.removeFirst()
                invocations.addLast(invocation)
                kinds[bucket] = (kinds[bucket] ?: 0) + 1
                total++
                if (succeeded) successes++
                if (fellBackToBaseline) fallbacks++
                tokensSaved += invocation.estimatedTokensSaved
            }
        } catch (_: Throwable) {
            // fail-open: telemetry must never affect the caller
        }
    }

    fun snapshot(): List<Invocation> = synchronized(lock) { invocations.toList() }

    fun count(): Int = synchronized(lock) { total }

    fun p50LatencyMs(): Long = percentile(50)

    fun p95LatencyMs(): Long = percentile(95)

    fun successRate(): Double = synchronized(lock) { if (total == 0) 0.0 else successes.toDouble() / total }

    fun fallbackRate(): Double = synchronized(lock) { if (total == 0) 0.0 else fallbacks.toDouble() / total }

    fun totalTokensSaved(): Long = synchronized(lock) { tokensSaved }

    /** Nearest-rank percentile over recorded latencies; 0 when empty. */
    private fun percentile(p: Int): Long {
        val sorted = snapshot().map { it.latencyMs }.sorted()
        if (sorted.isEmpty()) return 0L
        val rank = Math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    fun toJson(): JSONObject {
        val out = JSONObject()
        try {
            synchronized(lock) {
                val s = invocations.toList()
                out.put("count", total)
                out.put("p50LatencyMs", percentileOf(s, 50))
                out.put("p95LatencyMs", percentileOf(s, 95))
                out.put("latencySampleCount", s.size)
                out.put("successRate", if (total == 0) 0.0 else successes.toDouble() / total)
                out.put("fallbackRate", if (total == 0) 0.0 else fallbacks.toDouble() / total)
                out.put("totalTokensSaved", tokensSaved)
                val byKind = JSONObject()
                kinds.toSortedMap().forEach { (k, v) -> byKind.put(k, v) }
                out.put("byTaskKind", byKind)
            }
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

    companion object {
        const val MAX_SAMPLES = 1024
        const val MAX_KINDS = 64
        const val MAX_KIND_CHARS = 100
        const val OTHER_KIND = "[other]"
    }
}
