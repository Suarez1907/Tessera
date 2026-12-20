package com.suarez.coder.llm

/** Planner calls always have a bounded wall-clock timeout and reject empty answers. */
class PlannerExecutor(
    timeoutMs: Long = DEFAULT_ROLE_TIMEOUT_MS,
    maxAttemptsPerProvider: Int = 2,
    policy: ProviderEscalationPolicy = ProviderEscalationPolicy(cascadeAfterFailures = maxAttemptsPerProvider),
    providerTracker: ProviderEscalationTracker? = null,
    retryBaseBackoffMs: Long = RoleLlmCallExecutor.DEFAULT_RETRY_BASE_BACKOFF_MS,
    retryMaxBackoffMs: Long = RoleLlmCallExecutor.DEFAULT_RETRY_MAX_BACKOFF_MS,
) : RoleLlmCallExecutor("Planner", timeoutMs, maxAttemptsPerProvider, policy, providerTracker, retryBaseBackoffMs, retryMaxBackoffMs)
