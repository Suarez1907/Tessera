package com.suarez.coder.llm

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * The one place that turns a provider's back-off signal into a wait. Used by the Anthropic and OpenAI-compatible
 * clients on the phone and by the VPS runner, so all three read Retry-After the same way.
 */
object RetryPolicy {
    /** Status codes worth retrying: rate limit, overload (Anthropic 529) and server errors. */
    fun isTransientStatus(code: Int): Boolean = code == 408 || code == 429 || code == 529 || code in 500..599

    /**
     * A 429 caused by an exhausted account/plan will not recover with back-off. Callers must rotate or escalate
     * immediately instead of spending the job budget retrying the same provider.
     */
    fun isQuotaExhausted(code: Int, body: String): Boolean {
        if (code != 429) return false
        val text = body.lowercase()
        return text.contains("insufficient_quota") ||
            text.contains("quota has been exhausted") ||
            text.contains("token-plan") ||
            text.contains("billing")
    }

    /**
     * Retry-After as milliseconds, capped at [capMs]. Accepts whole or fractional seconds and the HTTP-date form
     * (RFC 9110). Null when absent, negative or unreadable, so the caller falls back to its own schedule.
     */
    fun retryAfterMs(header: String?, capMs: Long, nowMs: Long = System.currentTimeMillis()): Long? {
        val h = header?.trim().orEmpty()
        if (h.isEmpty()) return null
        h.toDoubleOrNull()?.let { secs ->
            if (!secs.isFinite() || secs < 0) return null
            return (secs * 1000.0).toLong().coerceAtMost(capMs)
        }
        val at = runCatching { ZonedDateTime.parse(h, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            ?: return null
        return (at - nowMs).coerceAtLeast(0L).coerceAtMost(capMs)
    }

    /** base * 2^(attempt-1), capped. [attempt] starts at 1. */
    fun exponentialMs(attempt: Int, baseMs: Long, capMs: Long): Long {
        val shift = (attempt - 1).coerceIn(0, 30)
        return (baseMs * (1L shl shift)).coerceAtMost(capMs)
    }
}
