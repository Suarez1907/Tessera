package com.suarez.coder.github

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroVpsGitHubActionsTest {
    @Test
    fun updatePullRequestBranchUsesServerSideEndpoint() = runBlocking {
        val seen = mutableListOf<Triple<String, String, String?>>()
        val github = GitHub { "unused" }.apply {
            apiRequest = { method, path, body ->
                seen += Triple(method, path, body)
                GitHubApiResponse(202)
            }
        }

        github.updatePullRequestBranch("acme/app", 42)

        assertEquals(listOf("PUT", "/repos/acme/app/pulls/42/update-branch"), seen.single().let { listOf(it.first, it.second) })
        assertEquals(null, seen.single().third)
    }

    @Test
    fun workflowDispatchSendsBranchInputAndTreatsMissingWorkflowAsFallback() = runBlocking {
        val seen = mutableListOf<Triple<String, String, String?>>()
        val github = GitHub { "unused" }.apply {
            apiRequest = { method, path, body ->
                seen += Triple(method, path, body)
                if (path.contains("missing.yml")) GitHubApiResponse(404) else GitHubApiResponse(204)
            }
        }

        assertTrue(github.triggerWorkflowDispatch("acme/app", "tessera-verify.yml", "feat/fix-ci"))
        assertFalse(github.triggerWorkflowDispatch("acme/app", "missing.yml", "feat/fix-ci"))
        assertEquals("POST", seen.first().first)
        assertEquals("/repos/acme/app/actions/workflows/tessera-verify.yml/dispatches", seen.first().second)
        assertTrue(seen.first().third.orEmpty().contains("\"branch\":\"feat/fix-ci\""))
        assertTrue(seen.first().third.orEmpty().contains("\"ref\":\"feat/fix-ci\""))
    }

    @Test
    fun failureSummaryCombinesCheckAnnotationsAndFailedActionStepsRedactingSecrets() = runBlocking {
        val fakePat = "ghp_" + "abcdefghijklmnopqrstuvwxyz" + "0123456789"
        val github = GitHub { "unused" }.apply {
            apiRequest = { _, path, _ ->
                when {
                    path.contains("check-runs?per_page") -> GitHubApiResponse(200, """
                        {"check_runs":[{"id":9,"name":"verify","status":"completed","conclusion":"failure",
                         "output":{"summary":"AssertionError: bad result token=opaque-secret-value; access_token=$fakePat"}}]}
                    """.trimIndent())
                    path.endsWith("/annotations?per_page=100") -> GitHubApiResponse(200, """
                        [{"annotation_level":"failure","path":"app/src/Foo.kt","start_line":12,"message":"expected value"}]
                    """.trimIndent())
                    path.contains("/actions/runs?head_sha=") -> GitHubApiResponse(200, """
                        {"workflow_runs":[{"id":55,"name":"Android tests","status":"completed","conclusion":"failure"}]}
                    """.trimIndent())
                    path.endsWith("/actions/runs/55/jobs?per_page=50") -> GitHubApiResponse(200, """
                        {"jobs":[{"name":"unit tests","conclusion":"failure","steps":[
                          {"name":"Checkout","conclusion":"success"},
                          {"name":"Run Gradle tests","conclusion":"failure"}]}]}
                    """.trimIndent())
                    else -> GitHubApiResponse(404)
                }
            }
        }

        val summary = github.getFailingCheckLogsSummary("acme/app", "abc123")

        assertTrue(summary.contains("AssertionError"))
        assertTrue(summary.contains("app/src/Foo.kt:12"))
        assertTrue(summary.contains("Run Gradle tests"))
        assertFalse(summary.contains("opaque-secret-value"))
        assertFalse(summary.contains(fakePat))
        assertTrue(summary.contains("[REDACTED]"))
        assertTrue(summary.length <= GitHub.MAX_FAILURE_SUMMARY_CHARS)
    }

    @Test
    fun failureSummaryIsCappedAtSixThousandCharacters() = runBlocking {
        val longLine = "problem ".repeat(1_000)
        val github = GitHub { "unused" }.apply {
            apiRequest = { _, path, _ ->
                when {
                    path.contains("check-runs?per_page") -> GitHubApiResponse(200, """
                        {"check_runs":[{"id":1,"name":"long","status":"completed","conclusion":"failure",
                         "output":{"summary":${org.json.JSONObject.quote(longLine)}}}]}
                    """.trimIndent())
                    path.contains("/annotations?") -> GitHubApiResponse(404)
                    path.contains("/actions/runs?") -> GitHubApiResponse(200, "{\"workflow_runs\":[]}")
                    else -> GitHubApiResponse(404)
                }
            }
        }

        assertTrue(github.getFailingCheckLogsSummary("acme/app", "abc123").length <= 6_000)
    }
}
