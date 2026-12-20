package com.suarez.coder.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/** A successful HTTP response with no assistant text and no tool calls is not a usable role result. */
class EmptyLlmResponseException(
    message: String = "LLM returned an empty response",
) : LlmException(message)

/**
 * Executes a role call with a hard wall-clock bound for every attempt and bounded provider escalation.
 * Permanently exhausted providers are remembered by this executor; inject a shared tracker to scope them to a job.
 * Exhaustion is keyed by [LlmClient.exhaustionKey] (provider endpoint plus model), so one provider's failure never
 * blocks the same model ID served by another provider.
 */
open class RoleLlmCallExecutor(
    private val role: String,
    private val timeoutMs: Long = DEFAULT_ROLE_TIMEOUT_MS,
    private val maxAttemptsPerProvider: Int = 2,
    private val policy: ProviderEscalationPolicy = ProviderEscalationPolicy(cascadeAfterFailures = maxAttemptsPerProvider),
    providerTracker: ProviderEscalationTracker? = null,
    private val retryBaseBackoffMs: Long = DEFAULT_RETRY_BASE_BACKOFF_MS,
    private val retryMaxBackoffMs: Long = DEFAULT_RETRY_MAX_BACKOFF_MS,
) {
    /** Inject one tracker into all role executors to share exhaustion for the whole job. */
    private val providerTracker = providerTracker ?: ProviderEscalationTracker(policy)

    init {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxAttemptsPerProvider > 0) { "maxAttemptsPerProvider must be positive" }
        require(retryBaseBackoffMs >= 0) { "retryBaseBackoffMs must not be negative" }
        require(retryMaxBackoffMs >= retryBaseBackoffMs) { "retryMaxBackoffMs must be at least retryBaseBackoffMs" }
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
            val key = client.exhaustionKey
            if (providerTracker.isExhausted(key)) continue
            var failures = 0
            while (failures < maxAttemptsPerProvider && !providerTracker.isExhausted(key)) {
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
                    if (decision.exhaustProvider) providerTracker.markExhausted(key)
                    if (decision.action == EscalationAction.FAIL) throw e
                    if (decision.action == EscalationAction.ESCALATE) break
                }
                // Back off before the same provider is retried. delay() throws CancellationException when the
                // caller cancels, which propagates out of this function without another call.
                if (failures < maxAttemptsPerProvider && !providerTracker.isExhausted(key)) {
                    delay(RetryPolicy.exponentialMs(failures, retryBaseBackoffMs, retryMaxBackoffMs))
                }
            }
        }
        throw lastFailure ?: LlmException("$role LLM call failed: all provider tiers are exhausted")
    }

    private fun statusFromMessage(message: String?): Int? {
        if (message == null) return null
        return EXPLICIT_STATUS_REGEX
            .find(message)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
    }

    companion object {
        const val DEFAULT_ROLE_TIMEOUT_MS = 120_000L
        const val DEFAULT_RETRY_BASE_BACKOFF_MS = 500L
        const val DEFAULT_RETRY_MAX_BACKOFF_MS = 8_000L

        /**
         * Only an explicit HTTP or status marker yields a status code: "HTTP 404", "HTTP/1.1 429",
         * "status: 503", "status code 500", "HTTP error (502)". Bare numbers such as "404ms" or "400 tokens" do not match.
         */
        private val EXPLICIT_STATUS_REGEX =
            Regex("""(?i)\b(?:HTTP(?:/\d(?:\.\d)?)?|status(?:\s+code)?)\s*(?:error\s*)?[:=]?\s*\(?([1-5]\d{2})\b""")
    }
}
