package com.suarez.coder.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RoleLlmCallExecutorTest {
    @Test
    fun exhaustionOnOneProviderDoesNotBlockSameModelIdOnAnotherProvider() =
        runBlocking {
            val openai = ScriptedClient(exhaustionKey = "openai|https://api.openai.com/v1/gpt-4o", model = "gpt-4o", error = LlmException("model not exist", httpCode = 404))
            val openrouter = ScriptedClient(exhaustionKey = "openrouter|https://openrouter.ai/api/v1/gpt-4o", model = "gpt-4o", text = "from openrouter")
            val executor = PlannerExecutor(maxAttemptsPerProvider = 2, retryBaseBackoffMs = 0)

            val first = executor.complete(listOf(openai, openrouter), "system", emptyList())
            assertEquals("from openrouter", first.message.text)
            assertEquals(1, openai.calls)

            // The same model ID on the second provider must still be selectable on later calls.
            val second = executor.complete(listOf(openrouter), "system", emptyList())
            assertEquals("from openrouter", second.message.text)
            assertEquals(2, openrouter.calls)
        }

    @Test
    fun exhaustedProviderKeyIsSkippedOnLaterCalls() =
        runBlocking {
            val missing = ScriptedClient(exhaustionKey = "p1|https://a/m", model = "m", error = LlmException("model not exist", httpCode = 404))
            val executor = PlannerExecutor(maxAttemptsPerProvider = 2, retryBaseBackoffMs = 0)
            val fallback = ScriptedClient(exhaustionKey = "p2|https://b/m", model = "m", text = "ok")

            executor.complete(listOf(missing, fallback), "system", emptyList())
            executor.complete(listOf(missing, fallback), "system", emptyList())

            assertEquals(1, missing.calls)
            assertEquals(2, fallback.calls)
        }

    @Test
    fun numbersWithoutHttpMarkerAreNotParsedAsStatusCodes() =
        runBlocking {
            // "404ms" and "400 tokens" are not HTTP statuses. With a 400 status the call would fail immediately,
            // and with a 404 status the provider would be exhausted after one attempt. Neither should happen.
            for (message in listOf("request took 404ms before reset", "context limit 400 tokens exceeded")) {
                val flaky = ScriptedClient(exhaustionKey = "a|$message", model = "m", error = LlmException(message))
                val fallback = ScriptedClient(exhaustionKey = "b|$message", model = "m", text = "ok")
                val executor = PlannerExecutor(maxAttemptsPerProvider = 2, retryBaseBackoffMs = 0)

                val result = executor.complete(listOf(flaky, fallback), "system", emptyList())

                assertEquals(message, "ok", result.message.text)
                assertEquals(message, 2, flaky.calls)
            }
        }

    @Test
    fun explicitHttpMarkerInMessageStillDrivesEscalation() =
        runBlocking {
            for (message in listOf("HTTP/1.1 404 Not Found", "HTTP 404: model not exist", "status code: 404")) {
                val missing = ScriptedClient(exhaustionKey = "a|$message", model = "m", error = LlmException(message))
                val fallback = ScriptedClient(exhaustionKey = "b|$message", model = "m", text = "ok")
                val executor = PlannerExecutor(maxAttemptsPerProvider = 3, retryBaseBackoffMs = 0)

                executor.complete(listOf(missing, fallback), "system", emptyList())

                assertEquals(message, 1, missing.calls)
            }
        }

    @Test
    fun retryWaitsWithBackoffBetweenAttempts() =
        runBlocking {
            val flaky = ScriptedClient(exhaustionKey = "a|m", model = "m", error = LlmException("boom", httpCode = 503), text = "ok", failTimes = 2)
            val executor = PlannerExecutor(maxAttemptsPerProvider = 3, retryBaseBackoffMs = 60, retryMaxBackoffMs = 1_000)
            val start = System.nanoTime()

            val result = executor.complete(listOf(flaky), "system", emptyList())

            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            // Two waits happen before the third attempt succeeds: 60ms then 120ms.
            assertTrue("elapsed=$elapsedMs", elapsedMs >= 150)
            assertEquals(3, flaky.calls)
            assertEquals("ok", result.message.text)
        }

    @Test
    fun cancellationDuringBackoffStopsRetriesWithoutAnotherCall() =
        runBlocking {
            val flaky = ScriptedClient(exhaustionKey = "a|m", model = "m", error = LlmException("boom", httpCode = 503))
            val executor = PlannerExecutor(maxAttemptsPerProvider = 5, retryBaseBackoffMs = 10_000, retryMaxBackoffMs = 10_000)

            try {
                withTimeout(200) {
                    executor.complete(listOf(flaky), "system", emptyList())
                }
                fail("expected cancellation during backoff")
            } catch (e: CancellationException) {
                // Expected: the outer timeout cancels the backoff delay.
            }
            assertEquals(1, flaky.calls)
        }

    @Test
    fun backoffIsNotAppliedAfterProviderIsEscalated() =
        runBlocking {
            val limited = ScriptedClient(exhaustionKey = "a|m", model = "m", error = LlmException("rate limited", httpCode = 429))
            val fallback = ScriptedClient(exhaustionKey = "b|m", model = "m", text = "ok")
            val executor = PlannerExecutor(maxAttemptsPerProvider = 1, retryBaseBackoffMs = 10_000, retryMaxBackoffMs = 10_000)

            val start = System.nanoTime()
            val result = executor.complete(listOf(limited, fallback), "system", emptyList())

            assertEquals("ok", result.message.text)
            assertFalse((System.nanoTime() - start) / 1_000_000 >= 5_000)
        }

    @Test
    fun retryAfterCooldownSkipsTheProviderInLaterCallsOnTheSharedTracker() =
        runBlocking {
            var now = 0L
            val tracker = ProviderEscalationTracker(clockMs = { now })
            val limited = ScriptedClient(exhaustionKey = "a|m", model = "m", error = LlmException("rate limited", httpCode = 429, retryAfter = "60"))
            val fallback = ScriptedClient(exhaustionKey = "b|m", model = "m", text = "ok")
            val executor = PlannerExecutor(maxAttemptsPerProvider = 1, retryBaseBackoffMs = 0, providerTracker = tracker)

            assertEquals("ok", executor.complete(listOf(limited, fallback), "system", emptyList()).message.text)
            assertEquals(1, limited.calls)

            // Within the Retry-After window the rate-limited provider is not called again.
            assertEquals("ok", executor.complete(listOf(limited, fallback), "system", emptyList()).message.text)
            assertEquals(1, limited.calls)
            assertEquals(2, fallback.calls)

            // After the window it is tried again.
            now += 61_000L
            executor.complete(listOf(limited, fallback), "system", emptyList())
            assertEquals(2, limited.calls)
        }

    @Test
    fun cooldownIsScopedToTheProviderAndNotToOtherModels() =
        runBlocking {
            val tracker = ProviderEscalationTracker(clockMs = { 0L })
            tracker.markCooldown("a|m", 60_000L)
            assertEquals(60_000L, tracker.cooldownRemainingMs("a|m"))
            assertEquals(0L, tracker.cooldownRemainingMs("b|m"))

            val cooling = ScriptedClient(exhaustionKey = "a|m", model = "m", text = "cooling")
            val ready = ScriptedClient(exhaustionKey = "b|m", model = "m", text = "ready")
            val executor = PlannerExecutor(maxAttemptsPerProvider = 1, retryBaseBackoffMs = 0, providerTracker = tracker)

            assertEquals("ready", executor.complete(listOf(cooling, ready), "system", emptyList()).message.text)
            assertEquals(0, cooling.calls)
        }

    @Test
    fun whenEveryProviderIsCoolingDownTheCallWaitsForTheShortestCooldown() =
        runBlocking {
            val tracker = ProviderEscalationTracker(clockMs = { 0L })
            tracker.markCooldown("a|m", 150L)
            tracker.markCooldown("b|m", 10_000L)
            val first = ScriptedClient(exhaustionKey = "a|m", model = "m", text = "a")
            val second = ScriptedClient(exhaustionKey = "b|m", model = "m", text = "b")
            val executor = PlannerExecutor(maxAttemptsPerProvider = 1, retryBaseBackoffMs = 0, providerTracker = tracker)
            val start = System.nanoTime()

            val result = executor.complete(listOf(first, second), "system", emptyList())

            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue("elapsed=$elapsedMs", elapsedMs >= 120)
            assertEquals("a", result.message.text)
            assertEquals(0, second.calls)
        }

    @Test
    fun cooldownOnlyComesFromRateLimitsWithRetryAfter() =
        runBlocking {
            var now = 0L
            val tracker = ProviderEscalationTracker(clockMs = { now })
            val unavailable = ScriptedClient(exhaustionKey = "a|m", model = "m", error = LlmException("boom", httpCode = 503, retryAfter = "60"))
            val fallback = ScriptedClient(exhaustionKey = "b|m", model = "m", text = "ok")
            val executor = PlannerExecutor(maxAttemptsPerProvider = 1, retryBaseBackoffMs = 0, providerTracker = tracker)

            executor.complete(listOf(unavailable, fallback), "system", emptyList())

            assertEquals(0L, tracker.cooldownRemainingMs("a|m"))
            executor.complete(listOf(unavailable, fallback), "system", emptyList())
            assertEquals(2, unavailable.calls)
        }

    private class ScriptedClient(
        override val exhaustionKey: String,
        override val model: String,
        private val error: Exception? = null,
        private val text: String = "",
        /** Number of calls that fail before the client succeeds. Negative means always fail. */
        private val failTimes: Int = -1,
    ) : LlmClient {
        var calls = 0

        override suspend fun complete(
            system: String,
            history: List<ChatMessage>,
            tools: List<ToolSpec>,
            options: CallOptions,
        ): LlmResponse {
            calls++
            if (error != null && (failTimes < 0 || calls <= failTimes)) throw error
            return LlmResponse(ChatMessage.Assistant(text), Usage())
        }

        override suspend fun listModels(): List<String> = listOf(model)
    }
}
