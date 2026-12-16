package com.suarez.coder.llm

/** Critic calls always have a bounded wall-clock timeout and reject empty answers. */
class CriticExecutor(
    timeoutMs: Long = DEFAULT_ROLE_TIMEOUT_MS,
    maxAttemptsPerProvider: Int = 2,
    policy: ProviderEscalationPolicy = ProviderEscalationPolicy(cascadeAfterFailures = maxAttemptsPerProvider),
    providerTracker: ProviderEscalationTracker? = null,
) : RoleLlmCallExecutor("Critic", timeoutMs, maxAttemptsPerProvider, policy, providerTracker)
