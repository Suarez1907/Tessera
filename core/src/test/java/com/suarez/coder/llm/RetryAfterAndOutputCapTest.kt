package com.suarez.coder.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class RetryAfterAndOutputCapTest {
    private val executor =
        RoleLlmCallExecutor(
            role = "planner",
            maxAttemptsPerProvider = 2,
            retryBaseBackoffMs = 500,
            retryMaxBackoffMs = 8_000,
        )

    @Test
    fun rateLimitWithRetryAfterWaitsForTheServerValue() {
        assertEquals(7_000L, executor.retryDelayMs(LlmException("rate limited", httpCode = 429, retryAfter = "7"), failures = 1))
        assertEquals(1_500L, executor.retryDelayMs(LlmException("rate limited", httpCode = 429, retryAfter = "1.5"), failures = 1))
    }

    @Test
    fun retryAfterAboveTheCapIsCappedAtNinetySeconds() {
        assertEquals(
            RoleLlmCallExecutor.RATE_LIMIT_RETRY_AFTER_CAP_MS,
            executor.retryDelayMs(LlmException("rate limited", httpCode = 429, retryAfter = "600"), failures = 1),
        )
        assertEquals(90_000L, RoleLlmCallExecutor.RATE_LIMIT_RETRY_AFTER_CAP_MS)
    }

    @Test
    fun rateLimitWithoutRetryAfterUsesTheExponentialSchedule() {
        assertEquals(500L, executor.retryDelayMs(LlmException("rate limited", httpCode = 429), failures = 1))
        assertEquals(1_000L, executor.retryDelayMs(LlmException("rate limited", httpCode = 429), failures = 2))
    }

    @Test
    fun retryAfterOnlyChangesTheDelayOfRateLimitResponses() {
        assertEquals(500L, executor.retryDelayMs(LlmException("boom", httpCode = 503, retryAfter = "7"), failures = 1))
        assertEquals(500L, executor.retryDelayMs(RuntimeException("socket reset"), failures = 1))
    }

    @Test
    fun outputCapParamFollowsTheOpenAiModelFamily() {
        // OpenAI reasoning families reject max_tokens and take max_completion_tokens.
        for (model in listOf("o1", "o3-mini", "o4-mini", "gpt-5", "gpt-5.4", "gpt-5-mini", "openai/gpt-5.4", "azure_ai/o3", "openai.o1")) {
            assertEquals(model, "max_completion_tokens", ModelPresetRegistry.maxOutputParamName(model))
        }
        // Everything else keeps max_tokens, including look-alike names.
        for (model in listOf("gpt-4o", "gpt-4.1-mini", "gpt-oss-120b", "openai.gpt-oss-120b-1:0", "deepseek-v4.1-flash", "claude-sonnet-4-6", "o1x-custom")) {
            assertEquals(model, "max_tokens", ModelPresetRegistry.maxOutputParamName(model))
        }
    }
}
