package com.suarez.coder.llm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderEscalationPolicyTest {
    private val policy = ProviderEscalationPolicy(cascadeAfterFailures = 1)

    @Test
    fun modelNotFoundImmediatelyEscalatesAndExhaustsProvider() {
        val decision = policy.decision(404, "model does not exist", consecutiveFailures = 1)

        assertEquals(EscalationAction.ESCALATE, decision.action)
        assertTrue(decision.exhaustProvider)
        assertFalse(decision.retryCurrentProvider)
    }

    @Test
    fun modelNotFoundBodyWithClientErrorStatusEscalatesImmediately() {
        for (message in listOf("""{"error":{"code":"model_not_found"}}""", "Model not exist")) {
            val decision = policy.decision(400, message, consecutiveFailures = 1)
            assertEquals(message, EscalationAction.ESCALATE, decision.action)
            assertTrue(message, decision.exhaustProvider)
        }
    }

    @Test
    fun modelNotFoundTextOnServerErrorIsNotTreatedAsMissingModel() {
        val decision = policy.decision(500, "model_not_found", consecutiveFailures = 1)
        assertFalse(decision.exhaustProvider)
    }

    @Test
    fun permanentQuotaImmediatelyEscalatesAndExhaustsProvider() {
        for (message in listOf("insufficient_quota", "monthly quota exhausted", "You exceeded your current quota")) {
            val decision = policy.decision(403, message, consecutiveFailures = 1)
            assertEquals(message, EscalationAction.ESCALATE, decision.action)
            assertTrue(message, decision.exhaustProvider)
        }
    }

    @Test
    fun rateLimitEscalatesAfterConfiguredFailureCount() {
        val first = policy.decision(429, "rate limited", consecutiveFailures = 1)
        assertEquals(EscalationAction.ESCALATE, first.action)
        assertFalse(first.exhaustProvider)

        val retryingPolicy = ProviderEscalationPolicy(cascadeAfterFailures = 2)
        assertEquals(EscalationAction.RETRY, retryingPolicy.decision(429, "rate limited", 1).action)
        assertEquals(EscalationAction.ESCALATE, retryingPolicy.decision(429, "rate limited", 2).action)
    }

    @Test
    fun exhaustedProviderIsNotSelectedAgainDuringJob() {
        val tracker = ProviderEscalationTracker(policy)
        tracker.recordFailure("openai/gpt-4", 404, "model not exist", consecutiveFailures = 1)

        assertTrue(tracker.isExhausted("openai/gpt-4"))
        assertFalse(tracker.isExhausted("anthropic/claude"))
    }

    @Test
    fun emptyResponseIsRetriableAndCanEscalate() {
        val retryingPolicy = ProviderEscalationPolicy(cascadeAfterFailures = 2)
        assertEquals(
            EscalationAction.RETRY,
            retryingPolicy.decision(null, "", consecutiveFailures = 1, emptyResponse = true).action,
        )
        assertEquals(
            EscalationAction.ESCALATE,
            retryingPolicy.decision(null, "", consecutiveFailures = 2, emptyResponse = true).action,
        )
    }

    @Test
    fun executorImmediatelyLeavesMissingModelAndDoesNotRetryIt() =
        runBlocking {
            val missing = FailingClient("missing", LlmException("model not exist", httpCode = 404))
            val fallback = FailingClient("fallback", responseText = "ok")
            val executor = PlannerExecutor(maxAttemptsPerProvider = 3)

            val result = executor.complete(listOf(missing, fallback), "system", emptyList())

            assertEquals("ok", result.message.text)
            assertEquals(1, missing.calls)
            assertEquals(1, fallback.calls)

            val secondAttempt = runCatching { executor.complete(listOf(missing), "system", emptyList()) }
            assertTrue(secondAttempt.isFailure)
            assertEquals("exhausted provider must not be called again in this job", 1, missing.calls)
        }

    @Test
    fun executorLeavesRateLimitedProviderAtCascadeThreshold() =
        runBlocking {
            val limited = FailingClient("limited", LlmException("rate limited", httpCode = 429))
            val fallback = FailingClient("fallback", responseText = "ok")
            val executor =
                CriticExecutor(
                    maxAttemptsPerProvider = 5,
                    policy = ProviderEscalationPolicy(cascadeAfterFailures = 1),
                )

            val result = executor.complete(listOf(limited, fallback), "system", emptyList())

            assertEquals("ok", result.message.text)
            assertEquals(1, limited.calls)
        }

    private class FailingClient(
        override val model: String,
        private val failure: Exception? = null,
        private val responseText: String = "",
    ) : LlmClient {
        var calls = 0

        override suspend fun complete(
            system: String,
            history: List<ChatMessage>,
            tools: List<ToolSpec>,
            options: CallOptions,
        ): LlmResponse {
            calls++
            failure?.let { throw it }
            return LlmResponse(ChatMessage.Assistant(responseText), Usage())
        }

        override suspend fun listModels(): List<String> = listOf(model)
    }
}
