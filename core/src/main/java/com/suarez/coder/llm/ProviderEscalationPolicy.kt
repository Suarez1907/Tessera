package com.suarez.coder.llm

import java.util.concurrent.ConcurrentHashMap

/** What the caller should do after one provider attempt failed. */
enum class EscalationAction {
    RETRY,
    ESCALATE,
    FAIL,
}

data class ProviderEscalationDecision(
    val action: EscalationAction,
    /** Permanent provider failures must not be selected again for the remainder of the job. */
    val exhaustProvider: Boolean = false,
) {
    val retryCurrentProvider: Boolean get() = action == EscalationAction.RETRY
}

/**
 * Provider-level failure policy. Retries and escalation are deliberately separate: a transient failure may be
 * retried, while a missing model or an exhausted permanent quota must move to the next tier immediately.
 */
class ProviderEscalationPolicy(
    val cascadeAfterFailures: Int = 1,
) {
    init {
        require(cascadeAfterFailures >= 1) { "cascadeAfterFailures must be at least 1" }
    }

    fun decision(
        httpCode: Int?,
        errorMessage: String?,
        consecutiveFailures: Int,
        emptyResponse: Boolean = false,
        timedOut: Boolean = false,
    ): ProviderEscalationDecision {
        val message = errorMessage.orEmpty()
        val missingModel = httpCode == 404 || (httpCode in 400..499 && isModelNotFoundFailure(message))
        if (missingModel || isPermanentQuotaFailure(message)) {
            return ProviderEscalationDecision(EscalationAction.ESCALATE, exhaustProvider = true)
        }
        if (emptyResponse || timedOut || httpCode == 429 || httpCode != null && RetryPolicy.isTransientStatus(httpCode)) {
            return ProviderEscalationDecision(
                if (consecutiveFailures >= cascadeAfterFailures) EscalationAction.ESCALATE else EscalationAction.RETRY,
            )
        }
        // An absent status normally means an I/O failure, which is safe to retry. Other HTTP 4xx failures are not.
        if (httpCode == null) {
            return ProviderEscalationDecision(
                if (consecutiveFailures >= cascadeAfterFailures) EscalationAction.ESCALATE else EscalationAction.RETRY,
            )
        }
        return ProviderEscalationDecision(EscalationAction.FAIL)
    }

    companion object {
        private val PERMANENT_QUOTA_PATTERNS =
            listOf(
                "insufficient_quota",
                "insufficient quota",
                "monthly quota exhausted",
                "monthly quota has been exhausted",
                "exceeded your current quota",
                "quota has been exhausted",
                "quota exhausted",
                "billing hard limit",
            )

        private val MODEL_NOT_FOUND_REGEX =
            Regex("""\bmodel[ _](?:not[ _](?:found|exist)|does not exist)""", RegexOption.IGNORE_CASE)

        /** Matches `model_not_found`, "Model not exist", and similar bodies sent with any 4xx status. */
        fun isModelNotFoundFailure(message: String?): Boolean = MODEL_NOT_FOUND_REGEX.containsMatchIn(message.orEmpty())

        fun isPermanentQuotaFailure(message: String?): Boolean {
            val normalized = message.orEmpty().lowercase()
            return PERMANENT_QUOTA_PATTERNS.any(normalized::contains)
        }
    }
}

/**
 * Job-scoped provider state: permanent exhaustion, and temporary cooldowns from a 429 Retry-After. Create a new
 * tracker for each job. Share one tracker across role executors so a cooldown on one provider holds for every role.
 */
class ProviderEscalationTracker(
    private val policy: ProviderEscalationPolicy = ProviderEscalationPolicy(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val exhausted = ConcurrentHashMap.newKeySet<String>()
    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    /** Keeps [provider] out of selection for [durationMs]. Overlapping cooldowns keep the later end time. */
    fun markCooldown(
        provider: String,
        durationMs: Long,
    ) {
        if (durationMs <= 0L) return
        val until = clockMs() + durationMs
        cooldownUntilMs.merge(provider.trim(), until, ::maxOf)
    }

    /** Milliseconds until [provider] may be called again. 0 when it is not cooling down. */
    fun cooldownRemainingMs(provider: String): Long = ((cooldownUntilMs[provider.trim()] ?: 0L) - clockMs()).coerceAtLeast(0L)

    fun recordFailure(
        provider: String,
        httpCode: Int?,
        errorMessage: String?,
        consecutiveFailures: Int,
    ): ProviderEscalationDecision {
        val decision = policy.decision(httpCode, errorMessage, consecutiveFailures)
        if (decision.exhaustProvider) markExhausted(provider)
        return decision
    }

    fun markExhausted(provider: String) {
        exhausted += provider.trim()
    }

    fun isExhausted(provider: String): Boolean = provider.trim() in exhausted

    fun exhaustedProviders(): Set<String> = exhausted.toSet()
}
