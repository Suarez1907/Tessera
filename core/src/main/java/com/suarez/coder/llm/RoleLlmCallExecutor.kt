package com.suarez.coder.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** A successful HTTP response with no assistant text and no tool calls is not a usable role result. */
class EmptyLlmResponseException(
    message: String = "LLM returned an empty response",
) : LlmException(message)

/**
 * Executes a role call with a hard wall-clock bound for every attempt and bounded provider escalation.
 * Permanently exhausted providers are remembered by this executor; inject a shared tracker to scope them to a job.
 */
open class RoleLlmCallExecutor(
    private val role: String,
    private val timeoutMs: Long = DEFAULT_ROLE_TIMEOUT_MS,
    private val maxAttemptsPerProvider: Int = 2,
    private val policy: ProviderEscalationPolicy = ProviderEscalationPolicy(cascadeAfterFailures = maxAttemptsPerProvider),
    providerTracker: ProviderEscalationTracker? = null,
) {
    /** Inject one tracker into all role executors to share exhaustion for the whole job. */
    private val providerTracker = providerTracker ?: ProviderEscalationTracker(policy)

    init {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxAttemptsPerProvider > 0) { "maxAttemptsPerProvider must be positive" }
    }

    suspend fun complete(
        clients: List<LlmClient>,
        system: String,
        history: List<ChatMessage>,
        tools: List<ToolSpec> = emptyList(),
        options: CallOptions = CallOptions(),
    ): LlmResponse {
        require(clients.isNotEmpty()) { "At least one LLM provider tier is required" }
        var lastFailure: Exception? = null

        for (client in clients) {
            if (providerTracker.isExhausted(client.model)) continue
            var failures = 0
            while (failures < maxAttemptsPerProvider && !providerTracker.isExhausted(client.model)) {
                try {
                    val response =
                        withTimeout(timeoutMs) {
                            client.complete(system, history, tools, options)
                        }
                    if (response.message.text.isBlank() && response.message.toolCalls.isEmpty()) {
                        throw EmptyLlmResponseException("$role LLM returned an empty response")
                    }
                    return response
                } catch (e: TimeoutCancellationException) {
                    failures++
                    lastFailure = LlmException("$role LLM call timed out after ${timeoutMs}ms")
                    val decision = policy.decision(null, lastFailure?.message, failures, timedOut = true)
                    if (decision.action == EscalationAction.FAIL) throw lastFailure
                    if (decision.action == EscalationAction.ESCALATE) break
                } catch (e: CancellationException) {
                    // A caller cancelling the job is not a provider failure and must never trigger another call.
                    throw e
                } catch (e: Exception) {
                    failures++
                    lastFailure = e
                    val empty = e is EmptyLlmResponseException
                    val code = (e as? LlmException)?.httpCode ?: statusFromMessage(e.message)
                    val decision = policy.decision(code, e.message, failures, emptyResponse = empty)
                    if (decision.exhaustProvider) providerTracker.markExhausted(client.model)
                    if (decision.action == EscalationAction.FAIL) throw e
                    if (decision.action == EscalationAction.ESCALATE) break
                }
            }
        }
        throw lastFailure ?: LlmException("$role LLM call failed: all provider tiers are exhausted")
    }

    private fun statusFromMessage(message: String?): Int? {
        if (message == null) return null
        return STATUS_REGEX
            .find(message)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
    }

    companion object {
        const val DEFAULT_ROLE_TIMEOUT_MS = 120_000L
        private val STATUS_REGEX = Regex("(?:\\(|\\b)([1-5][0-9]{2})(?:\\)|\\b)")
    }
}
