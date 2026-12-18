package com.suarez.coder.vps.timeout

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class RoleTimeoutGuardRateLimitTest {
    private val guard = RoleTimeoutGuard(plannerTimeoutMs = 180_000L, criticTimeoutMs = 150_000L)

    @Test
    fun plannerHttp429InvokesFallbackImmediatelyWithRateLimitReason() =
        runBlocking {
            var event: RoleTimeoutGuard.TimeoutEvent? = null
            val result =
                guard.execute(
                    role = "planner",
                    fallbackModel = "deepseek-v4.1-flash",
                    primary = { throw IOException("LLM HTTP 429 (planner): {\"error\":\"RateLimitReached\"}") },
                    fallback = { "fallback-plan" },
                    onTimeout = { event = it },
                )
            assertEquals("fallback-plan", result)
            val json = event!!.toJson()
            assertEquals("planner", json.getString("role"))
            assertEquals("deepseek-v4.1-flash", json.getString("fallbackModel"))
            assertTrue(json.getString("reason").contains("429"))
            assertTrue(json.getString("message").isNotBlank())
        }

    @Test
    fun criticHttp503AndQuotaExhaustionInvokeFallback() =
        runBlocking {
            val primaryErrors =
                listOf(
                    IOException("LLM HTTP 503 (critic): service unavailable"),
                    IOException("LLM HTTP 403 (critic): {\"error\":{\"code\":\"insufficient_quota\"}}"),
                    IOException("LLM HTTP 402 (critic): payment required, quota exceeded for this project"),
                    IOException("LLM HTTP 500 (critic): model is overloaded"),
                )
            for (error in primaryErrors) {
                var fallbackCalls = 0
                val result =
                    guard.execute(
                        role = "critic",
                        fallbackModel = "critic-backup",
                        primary = { throw error },
                        fallback = {
                            fallbackCalls++
                            "critic-backup-verdict"
                        },
                    )
                assertEquals("critic-backup-verdict", result)
                assertEquals("fallback must run exactly once for: ${error.message}", 1, fallbackCalls)
            }
        }

    @Test
    fun wrappedRateLimitCauseIsDetectedThroughCauseChain() {
        val wrapped = RuntimeException("planner call failed", IOException("LLM HTTP 429 (planner): slow down"))
        assertTrue(RoleTimeoutGuard.isRateLimitOrOverloadFailure(wrapped))
        assertTrue(RoleTimeoutGuard.isProviderFailoverFailure(wrapped))
    }

    @Test
    fun nonRateLimitHttpErrorsAreNotSwallowedByTheGuard() =
        runBlocking {
            // A 401 or a 400 validation error must keep aborting the call; a fallback would hide a config bug.
            val nonFailoverErrors =
                listOf(
                    IOException("LLM HTTP 401 (planner): invalid api key"),
                    IOException("LLM HTTP 400 (planner): invalid request body"),
                    IllegalStateException("Rol 'planner' için model/baseUrl eksik"),
                )
            for (error in nonFailoverErrors) {
                assertFalse(RoleTimeoutGuard.isProviderFailoverFailure(error))
                try {
                    guard.execute(
                        role = "planner",
                        fallbackModel = "backup",
                        primary = { throw error },
                        fallback = { "should-not-run" },
                    )
                    fail("expected ${error.message} to propagate")
                } catch (propagated: Throwable) {
                    // kotlinx.coroutines may rethrow a copy of the exception, so compare the message.
                    assertEquals(error.message, propagated.message)
                }
            }
        }

    @Test
    fun parentCancellationIsNeverClassifiedAsRateLimitFailover() =
        runBlocking {
            val cancellation = CancellationException("parent cancelled after HTTP 429")
            assertFalse(RoleTimeoutGuard.isRateLimitOrOverloadFailure(cancellation))
            try {
                guard.execute(
                    role = "planner",
                    fallbackModel = "backup",
                    primary = { throw cancellation },
                    fallback = { "should-not-run" },
                )
                fail("Expected CancellationException to propagate")
            } catch (_: CancellationException) {
                // expected
            }
        }

    @Test
    fun rateLimitTextClassifierMatchesProviderMessagesOnly() {
        assertTrue(RoleTimeoutGuard.isRateLimitOrQuotaText("{\"error\":{\"code\":\"RateLimitReached\"}}"))
        assertTrue(RoleTimeoutGuard.isRateLimitOrQuotaText("You exceeded your current quota"))
        assertTrue(RoleTimeoutGuard.isRateLimitOrQuotaText("Too Many Requests"))
        assertFalse(RoleTimeoutGuard.isRateLimitOrQuotaText("invalid api key"))
    }

    @Test
    fun stallFailuresStillUseTheStallReason() {
        val stall = RuntimeException("llm:planner 180 sn boyunca yeni token/bayt üretmedi")
        assertEquals("akış/soket zaman aşımına uğradı", RoleTimeoutGuard.failoverReasonFor(stall))
    }
}
