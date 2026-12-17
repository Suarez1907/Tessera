package com.suarez.coder.vps.timeout

import com.suarez.coder.agent.StreamIdleTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class RoleTimeoutGuardTest {
    @Test
    fun successfulPrimaryDoesNotInvokeFallback() =
        runBlocking {
            val guard = RoleTimeoutGuard(plannerTimeoutMs = 1_000, criticTimeoutMs = 1_000)
            var fallbackCalled = false
            val result =
                guard.execute(
                    role = "planner",
                    fallbackModel = "fallback",
                    primary = { "plan" },
                    fallback = {
                        fallbackCalled = true
                        "fallback"
                    },
                )
            assertEquals("plan", result)
            assertFalse(fallbackCalled)
        }

    @Test
    fun timeoutEmitsCompleteEventAndImmediatelyUsesFallback() =
        runBlocking {
            val guard = RoleTimeoutGuard(plannerTimeoutMs = 20, criticTimeoutMs = 20)
            var event: RoleTimeoutGuard.TimeoutEvent? = null
            val result =
                guard.execute(
                    role = "planner",
                    fallbackModel = "strong-model",
                    primary = {
                        delay(2_000)
                        "late"
                    },
                    fallback = { "fallback-plan" },
                    onTimeout = { event = it },
                )
            assertEquals("fallback-plan", result)
            val json = event!!.toJson()
            assertEquals("planner", json.getString("role"))
            assertEquals(20L, json.getLong("timeoutMs"))
            assertEquals("strong-model", json.getString("fallbackModel"))
            assertTrue(json.getString("message").isNotBlank())
        }

    @Test
    fun blankResponseAlsoFallsBack() =
        runBlocking {
            val guard = RoleTimeoutGuard()
            var reason = ""
            val result =
                guard.execute(
                    role = "critic",
                    fallbackModel = "next-critic",
                    primary = { "   " },
                    fallback = { "critic-fallback" },
                    onTimeout = { reason = it.reason },
                )
            assertEquals("critic-fallback", result)
            assertTrue(reason.contains("boş"))
        }

    @Test
    fun streamIdleStallExceptionImmediatelyInvokesFallbackWithNonBlankEvent() =
        runBlocking {
            val guard = RoleTimeoutGuard(plannerTimeoutMs = 180_000L, criticTimeoutMs = 150_000L)
            var event: RoleTimeoutGuard.TimeoutEvent? = null
            val result =
                guard.execute(
                    role = "planner",
                    fallbackModel = "escalation-model",
                    primary = {
                        throw StreamIdleTimeoutException(
                            operationName = "llm:planner",
                            idleMs = 180_000L,
                            message =
                                "llm:planner 180 sn boyunca yeni token/bayt üretmedi " +
                                    "(takıldı / timeout; temiz soket denemesi de başarısız).",
                        )
                    },
                    fallback = { "backup-plan" },
                    onTimeout = { event = it },
                )
            assertEquals("backup-plan", result)
            val json = event!!.toJson()
            assertEquals("planner", json.getString("role"))
            assertEquals("escalation-model", json.getString("fallbackModel"))
            assertTrue("SSE message must be non-blank", json.getString("message").isNotBlank())
        }

    @Test
    fun socketTimeoutExceptionOnCriticImmediatelyInvokesFallback() =
        runBlocking {
            val guard = RoleTimeoutGuard(plannerTimeoutMs = 180_000L, criticTimeoutMs = 150_000L)
            var event: RoleTimeoutGuard.TimeoutEvent? = null
            val result =
                guard.execute(
                    role = "critic",
                    fallbackModel = "critic-backup",
                    primary = { throw IOException("wrapped", SocketTimeoutException("Read timed out")) },
                    fallback = { "critic-backup-verdict" },
                    onTimeout = { event = it },
                )
            assertEquals("critic-backup-verdict", result)
            assertEquals("critic", event!!.role)
            assertEquals("critic-backup", event!!.fallbackModel)
            assertTrue(event!!.toJson().getString("message").isNotBlank())
        }

    @Test
    fun parentCancellationAndNonStallErrorsAreNotSwallowed() =
        runBlocking {
            val guard = RoleTimeoutGuard()
            assertFalse(RoleTimeoutGuard.isStallOrTimeoutFailure(CancellationException("job cancelled")))
            assertFalse(RoleTimeoutGuard.isStallOrTimeoutFailure(IllegalStateException("HTTP 401 unauthorized")))
            assertTrue(
                RoleTimeoutGuard.isStallOrTimeoutFailure(
                    RuntimeException("llm:planner 180 sn boyunca yeni token/bayt üretmedi"),
                ),
            )
            try {
                guard.execute(
                    role = "planner",
                    fallbackModel = "backup",
                    primary = { throw CancellationException("parent cancelled") },
                    fallback = { "should-not-run" },
                )
                fail("Expected CancellationException to propagate")
            } catch (_: CancellationException) {
                // expected
            }
        }
}
