package com.suarez.coder.vps

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsPriority7ReliabilityTest {
    @Test
    fun quotaExhaustionSkipsBackoffAndEscalates() {
        assertTrue(VpsWheelJobRunner.isQuotaExhaustedLlmError(429, "INSUFFICIENT_QUOTA"))
        assertFalse(VpsWheelJobRunner.isTransientLlmHttpCode(429, "insufficient_quota"))
        assertTrue(VpsWheelJobRunner.isTransientLlmHttpCode(429, "ordinary rate limit"))
    }

    @Test
    fun criticStageTimeoutDegradesInsteadOfHanging() = runBlocking {
        val result = VpsWheelJobRunner.withCriticStageTimeout<String>(20) {
            delay(5_000)
            "unreachable"
        }
        assertNull(result)
    }

    @Test
    fun duplicateGradleRunsOnlySkipForSameCleanHead() {
        assertTrue(VpsWheelJobRunner.shouldSkipDuplicateGradle("UP_TO_DATE", "abc1234", "abc1234", true))
        assertFalse(VpsWheelJobRunner.shouldSkipDuplicateGradle("CLEAN", "abc1234", "abc1234", true))
        assertFalse(VpsWheelJobRunner.shouldSkipDuplicateGradle("UP_TO_DATE", "abc1234", "def5678", true))
        assertFalse(VpsWheelJobRunner.shouldSkipDuplicateGradle("UP_TO_DATE", "abc1234", "abc1234", false))
        assertFalse(VpsWheelJobRunner.shouldSkipDuplicateGradle("UP_TO_DATE", "", "", true))
    }

    @Test
    fun zeroEditGuardNudgesOnceThenFailsCleanly() {
        assertEquals(VpsWheelJobRunner.Companion.ZeroEditAction.NUDGE, VpsWheelJobRunner.zeroEditGuardAction(false, false))
        assertEquals(VpsWheelJobRunner.Companion.ZeroEditAction.FAIL, VpsWheelJobRunner.zeroEditGuardAction(false, true))
        assertEquals(VpsWheelJobRunner.Companion.ZeroEditAction.NONE, VpsWheelJobRunner.zeroEditGuardAction(true, false))
    }

    @Test
    fun draftPullRequestIsMarkedReadyThroughGraphQl() = runBlocking {
        val github = MockWebServer()
        github.start()
        try {
            github.enqueue(MockResponse().setResponseCode(200).setBody("""{"draft":true,"node_id":"PR_node"}"""))
            github.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":{"markPullRequestReadyForReview":{"pullRequest":{"isDraft":false}}}}""",
                ),
            )
            val tools = VpsLocalTools(
                root = java.io.File("."),
                githubApiBase = github.url("/").toString().trimEnd('/'),
                envProvider = { null },
            )
            assertTrue(tools.markPullRequestReadyForReview("owner/repo", 12, "token"))
            assertEquals("/repos/owner/repo/pulls/12", github.takeRequest().path)
            val ready = github.takeRequest()
            assertEquals("/graphql", ready.path)
            val body = JSONObject(ready.body.readUtf8())
            assertTrue(body.getString("query").contains("markPullRequestReadyForReview"))
            assertEquals("PR_node", body.getJSONObject("variables").getString("pullRequestId"))
        } finally {
            github.shutdown()
        }
    }
}
