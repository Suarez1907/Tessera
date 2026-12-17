package com.suarez.coder.vps.timeout

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
