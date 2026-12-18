package com.suarez.coder.vps.timeout

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RoleTimeoutGuardModelNotFoundTest {
    private val guard = RoleTimeoutGuard(plannerTimeoutMs = 60_000L, criticTimeoutMs = 60_000L)

    @Test
    fun http404AndModelNotFoundBodiesAreModelUnavailableResponses() {
        assertTrue(RoleTimeoutGuard.isModelUnavailableResponse(404, "{}"))
        assertTrue(RoleTimeoutGuard.isModelUnavailableResponse(400, """{"error":{"code":"model_not_found"}}"""))
        assertTrue(RoleTimeoutGuard.isModelUnavailableResponse(400, """{"error":{"message":"Model not exist"}}"""))
        assertTrue(RoleTimeoutGuard.isModelUnavailableResponse(422, "model does not exist"))
    }

    @Test
    fun otherClientErrorsAreNotModelUnavailable() {
        assertFalse(RoleTimeoutGuard.isModelUnavailableResponse(401, "invalid api key"))
        assertFalse(RoleTimeoutGuard.isModelUnavailableResponse(400, "invalid request body"))
        // A model_not_found-like body on a 5xx is an outage, not a missing model. The 5xx path handles it.
        assertFalse(RoleTimeoutGuard.isModelUnavailableResponse(500, "model_not_found"))
    }

    @Test
    fun missingModelFailuresAreProviderFailoverFailures() {
        assertTrue(RoleTimeoutGuard.isProviderFailoverFailure(IOException("LLM HTTP 404 (planner): not found")))
        assertTrue(RoleTimeoutGuard.isProviderFailoverFailure(IOException("LLM HTTP 400 (critic): model_not_found")))
        assertTrue(RoleTimeoutGuard.isProviderFailoverFailure(IOException("LLM HTTP 400 (critic): Model not exist")))
    }

    @Test
    fun planner404FallsBackInsteadOfAborting() =
        runBlocking {
            var fallbackRuns = 0
            val result =
                guard.execute(
                    role = "planner",
                    fallbackModel = "architect-backup",
                    primary = { throw IOException("LLM HTTP 404 (planner): model_not_found") },
                    fallback = {
                        fallbackRuns++
                        "plan from backup"
                    },
                )

            assertEquals("plan from backup", result)
            assertEquals(1, fallbackRuns)
        }

    @Test
    fun failoverReasonNamesTheMissingModel() {
        val reason = RoleTimeoutGuard.failoverReasonFor(IOException("LLM HTTP 404 (planner): not found"))
        assertTrue(reason, reason.contains("model_not_found"))
    }
}
