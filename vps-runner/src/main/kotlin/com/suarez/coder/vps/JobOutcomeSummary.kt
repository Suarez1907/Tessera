package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject

/** One compact, machine-readable outcome card emitted on every terminal job path. */
data class JobOutcomeSummary(
    val status: String,
    val lastError: String? = null,
    val rateLimit429Count: Int = 0,
    val loopBreakerHits: Int = 0,
    val timedOut: Boolean = false,
    val modifiedFiles: List<String> = emptyList(),
    val durationMs: Long = 0L,
    val costUsd: Double = 0.0,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("status", status.ifBlank { "unknown" })
            .put("message", "İş özeti · ${status.ifBlank { "unknown" }} · ${modifiedFiles.distinct().size} dosya")
            .put("lastError", lastError?.take(MAX_ERROR_CHARS) ?: JSONObject.NULL)
            .put("rateLimit429Count", rateLimit429Count.coerceAtLeast(0))
            .put("loopBreakerHits", loopBreakerHits.coerceAtLeast(0))
            .put("timedOut", timedOut)
            .put("modifiedFiles", JSONArray(modifiedFiles.distinct().sorted().take(MAX_FILES)))
            .put("durationMs", durationMs.coerceAtLeast(0L))
            .put("costUsd", if (costUsd.isFinite()) costUsd.coerceAtLeast(0.0) else 0.0)

    private companion object {
        const val MAX_ERROR_CHARS = 1_000
        const val MAX_FILES = 100
    }
}
