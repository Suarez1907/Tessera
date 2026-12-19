package com.suarez.coder.vps.resilience

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/** What the runner should do after an LLM error was observed. */
enum class CircuitDecision {
    /** The error is new or isolated; the job may continue. */
    CONTINUE,

    /** The exact same error repeated twice in a row inside one job; stop the job now. */
    ABORT_JOB,

    /** The same error hit three distinct jobs within the rolling window; quarantine the provider/model. */
    QUARANTINE_PROVIDER,
}

/**
 * Normalized identity of one LLM error: the provider and model that produced it, the HTTP status, and a stable prefix
 * of the error message. Two errors with the same [ErrorSignature] are the same root cause.
 */
data class ErrorSignature(
    val provider: String,
    val model: String,
    val httpCode: Int,
    val messagePrefix: String,
) {
    /** Stable key for maps and logs: `provider/model:httpCode:prefix`. */
    fun key(): String = "$provider/$model:$httpCode:${'$'}messagePrefix"

    fun toJson(): JSONObject =
        JSONObject()
            .put("provider", provider)
            .put("model", model)
            .put("httpCode", httpCode)
            .put("messagePrefix", messagePrefix)

    companion object {
        /**
         * Builds a signature from a raw error message. The message is lowercased and stripped of volatile tokens
         * (hex/uuid ids, long digit runs, timestamps, file paths) before its first [MESSAGE_PREFIX_CHARS] characters
         * are kept, so the same root cause always maps to the same signature.
         */
        fun normalize(
            provider: String,
            model: String,
            httpCode: Int,
            rawMessage: String,
        ): ErrorSignature {
            val cleaned =
                rawMessage
                    .lowercase(Locale.ROOT)
                    .replace(UUID_RE, "<id>")
                    .replace(TIMESTAMP_RE, "<ts>")
                    .replace(HEX_RE, "<id>")
                    .replace(LONG_DIGITS_RE, "#")
                    .replace(PATH_RE, "<path>")
                    .replace(WHITESPACE_RE, " ")
                    .trim()
            return ErrorSignature(
                provider = provider.trim().lowercase(Locale.ROOT),
                model = model.trim().lowercase(Locale.ROOT),
                httpCode = httpCode,
                messagePrefix = cleaned.take(MESSAGE_PREFIX_CHARS),
            )
        }

        /** Longest message prefix kept in a signature. */
        const val MESSAGE_PREFIX_CHARS = 120

        private val UUID_RE = Regex("""[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}""")
        private val TIMESTAMP_RE = Regex("""\d{4}-\d{2}-\d{2}[t ]\d{2}:\d{2}(?::\d{2})?(?:\.\d+)?(?:z|[+-]\d{2}:?\d{2})?""")
        private val HEX_RE = Regex("""\b[0-9a-f]{8,}\b""")
        private val LONG_DIGITS_RE = Regex("""\d{4,}""")
        private val PATH_RE = Regex("""(?:/[\w.\-]+){2,}""")
        private val WHITESPACE_RE = Regex("""\s+""")
    }
}

/** Outcome of one [RepeatedErrorCircuitBreaker.record] call. */
data class CircuitOutcome(
    val decision: CircuitDecision,
    val signature: ErrorSignature,
    /** Structured `harness_error` lesson entry, set when the decision is [CircuitDecision.ABORT_JOB]. */
    val lesson: JSONObject? = null,
    /** Human-readable alert summary, set when the decision is [CircuitDecision.QUARANTINE_PROVIDER]. */
    val alertSummary: String? = null,
    val quarantineUntilMs: Long = 0L,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("decision", decision.name)
            .put("signature", signature.toJson())
            .apply {
                lesson?.let { put("lesson", it) }
                alertSummary?.let { put("alertSummary", it) }
                if (quarantineUntilMs > 0L) put("quarantineUntilMs", quarantineUntilMs)
            }
}

/**
 * Stops runaway token burn during provider/harness error waves.
 *
 * Two rules, both keyed on the normalized [ErrorSignature]:
 *  - Per job: the exact same signature twice in a row inside one job yields [CircuitDecision.ABORT_JOB] plus a
 *    structured `harness_error` lesson entry, so the job stops in seconds instead of burning tokens for minutes.
 *  - Cross job: the same signature across [quarantineJobThreshold] distinct jobs within [windowMs] quarantines the
 *    `(provider, model)` pair for [cooldownMs] and yields [CircuitDecision.QUARANTINE_PROVIDER] with an alert summary.
 *
 * The clock is injectable ([nowMs]) so unit tests stay deterministic. All methods are synchronized; the breaker is
 * safe to share across job threads.
 */
class RepeatedErrorCircuitBreaker(
    private val nowMs: () -> Long = System::currentTimeMillis,
    val windowMs: Long = DEFAULT_WINDOW_MS,
    val quarantineJobThreshold: Int = DEFAULT_QUARANTINE_JOBS,
    val consecutiveAbortThreshold: Int = DEFAULT_CONSECUTIVE_ABORTS,
    val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private val lock = Any()

    /** Last signature seen per job, plus how many times it repeated in a row. */
    private val perJob = HashMap<String, JobState>()

    /** Distinct job ids per signature key inside the rolling window. */
    private val crossJob = HashMap<String, MutableMap<String, Long>>()

    /** Quarantined `(provider, model)` keys with their expiry timestamps. */
    private val quarantined = HashMap<String, Long>()

    /** Records one LLM error for [jobId] and returns the decision the runner must take. */
    fun record(
        jobId: String,
        signature: ErrorSignature,
    ): CircuitOutcome =
        synchronized(lock) {
            val now = nowMs()
            pruneWindow(now)

            // Quarantine check first: while a pair is quarantined, jobs must not even retry it.
            val pairKey = signature.provider + "/" + signature.model
            val until = quarantined[pairKey]
            if (until != null && until > now) {
                return CircuitOutcome(
                    decision = CircuitDecision.QUARANTINE_PROVIDER,
                    signature = signature,
                    alertSummary = alertSummary(signature, until),
                    quarantineUntilMs = until,
                )
            }
            if (until != null) quarantined.remove(pairKey)

            val state = perJob.getOrPut(jobId) { JobState() }
            val consecutive =
                if (state.lastSignature == signature) {
                    state.consecutive += 1
                    state.consecutive
                } else {
                    state.lastSignature = signature
                    state.consecutive = 1
                    1
                }

            if (consecutive >= consecutiveAbortThreshold) {
                val lesson = harnessErrorLesson(jobId, signature, now)
                return CircuitOutcome(
                    decision = CircuitDecision.ABORT_JOB,
                    signature = signature,
                    lesson = lesson,
                )
            }

            val jobs = crossJob.getOrPut(signature.key()) { LinkedHashMap() }
            jobs[jobId] = now
            if (jobs.size >= quarantineJobThreshold) {
                val quarantineUntil = now + cooldownMs
                quarantined[pairKey] = quarantineUntil
                return CircuitOutcome(
                    decision = CircuitDecision.QUARANTINE_PROVIDER,
                    signature = signature,
                    alertSummary = alertSummary(signature, quarantineUntil),
                    quarantineUntilMs = quarantineUntil,
                )
            }

            CircuitOutcome(decision = CircuitDecision.CONTINUE, signature = signature)
        }

    /** True while `(provider, model)` is quarantined at the current time. */
    fun isQuarantined(
        provider: String,
        model: String,
    ): Boolean =
        synchronized(lock) {
            val until = quarantined[provider.trim().lowercase(Locale.ROOT) + "/" + model.trim().lowercase(Locale.ROOT)]
            until != null && until > nowMs()
        }

    /** Lifts a quarantine early, e.g. after an operator confirms the provider recovered. */
    fun clearQuarantine(
        provider: String,
        model: String,
    ) {
        synchronized(lock) {
            quarantined.remove(provider.trim().lowercase(Locale.ROOT) + "/" + model.trim().lowercase(Locale.ROOT))
        }
    }

    /** Drops all per-job state for [jobId]; call when a job finishes so the maps do not grow. */
    fun forgetJob(jobId: String) {
        synchronized(lock) { perJob.remove(jobId) }
    }

    private fun pruneWindow(now: Long) {
        val cutoff = now - windowMs
        crossJob.values.forEach { jobs -> jobs.values.removeAll { it < cutoff } }
        crossJob.entries.removeAll { it.value.isEmpty() }
    }

    private fun alertSummary(
        signature: ErrorSignature,
        quarantineUntilMs: Long,
    ): String =
        "harness_error: ${signature.provider}/${signature.model} HTTP ${signature.httpCode} " +
            "repeated across $quarantineJobThreshold jobs in ${windowMs / 60_000} min " +
            "(prefix: \"${signature.messagePrefix}\"). Quarantined until ${'$'}quarantineUntilMs."

    private fun harnessErrorLesson(
        jobId: String,
        signature: ErrorSignature,
        now: Long,
    ): JSONObject =
        JSONObject()
            .put("type", "harness_error")
            .put("lessonId", lessonIdFor(signature))
            .put("jobId", jobId)
            .put("provider", signature.provider)
            .put("model", signature.model)
            .put("httpCode", signature.httpCode)
            .put("signature", signature.key())
            .put("messagePrefix", signature.messagePrefix)
            .put("status", "hard_stop")
            .put(
                "guidance",
                "The same LLM error repeated twice in a row; the job was aborted to stop token burn. Fix the provider/harness cause before retrying.",
            ).put("recordedAtMs", now)

    private class JobState {
        var lastSignature: ErrorSignature? = null
        var consecutive: Int = 0
    }

    companion object {
        /** Rolling window for the cross-job quarantine rule. */
        const val DEFAULT_WINDOW_MS = 60L * 60L * 1000L

        /** Distinct jobs sharing one signature inside the window that trigger a quarantine. */
        const val DEFAULT_QUARANTINE_JOBS = 3

        /** Consecutive identical errors inside one job that abort it. */
        const val DEFAULT_CONSECUTIVE_ABORTS = 2

        /** How long a quarantined `(provider, model)` pair stays out of rotation. */
        const val DEFAULT_COOLDOWN_MS = 30L * 60L * 1000L

        private fun lessonIdFor(signature: ErrorSignature): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(signature.key().toByteArray(Charsets.UTF_8))
            return "harness-" + digest.take(6).joinToString("") { "%02x".format(it) }
        }
    }
}
