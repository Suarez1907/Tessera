package com.suarez.coder.github

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenPrRadarOwnTest {
    private fun pr(n: Int, sha: String, ref: String, draft: Boolean = false, state: String = "open") =
        """{"number":$n,"title":"T$n","state":"$state","draft":$draft,"html_url":"https://github.com/acme/app/pull/$n","head":{"ref":"$ref","sha":"$sha"}}"""

    @Test fun parses() {
        val pulls = "[${pr(7, "aaa111", "feat/radar")},${pr(8, "bbb222", "cursor/fix-ci", true)},${pr(9, "ccc333", "p")}]"
        val rows = GitHub.parseOpenPullRequestsWithChecks(
            pulls,
            mapOf(
                "aaa111" to CiCheckPayload("""{"total_count":1,"check_runs":[{"name":"build","status":"completed","conclusion":"success"}]}"""),
                "bbb222" to CiCheckPayload("""{"check_runs":[{"name":"unit","status":"completed","conclusion":"failure"},{"name":"build","status":"completed","conclusion":"failure"},{"name":"lint","status":"completed","conclusion":"success"}]}"""),
                "ccc333" to CiCheckPayload("""{"check_runs":[{"name":"build","status":"in_progress","conclusion":null}]}"""),
            ),
        )
        assertEquals(PullRequestCiStatus.SUCCESS, rows[0].ciStatus)
        assertEquals(true, rows[1].draft)
        assertEquals(PullRequestCiStatus.FAILURE, rows[1].ciStatus)
        assertEquals(listOf("build", "unit"), rows[1].failingChecks)
        assertEquals(PullRequestCiStatus.PENDING, rows[2].ciStatus)
        assertTrue(GitHub.parseOpenPullRequestsWithChecks("").isEmpty())
        assertTrue(GitHub.parseOpenPullRequestsWithChecks("""{"message":"Not Found"}""").isEmpty())
        assertTrue(GitHub.parseOpenPullRequestsWithChecks("[]").isEmpty())
    }

    @Test fun fetches() = runBlocking {
        val seen = ArrayList<String>()
        val gh = GitHub { path ->
            seen += path
            when {
                path.contains("/pulls?") -> "[${pr(7, "aaa111", "feat/radar")},${pr(4, "ddd444", "old", state = "closed")}]"
                path.contains("check-runs") -> """{"check_runs":[{"name":"build","status":"completed","conclusion":"success"}]}"""
                else -> error("unexpected $path")
            }
        }
        val rows = gh.listOpenPullRequestsWithChecks("acme/app")
        assertEquals(7, rows.single().number)
        assertEquals(PullRequestCiStatus.SUCCESS, rows.single().ciStatus)
        assertTrue(seen.any { it.contains("/repos/acme/app/pulls?") })
        assertTrue(seen.any { it.contains("/commits/aaa111/check-runs") })
        assertTrue(seen.none { it.contains("ddd444") })

        val seen2 = ArrayList<String>()
        val empty = GitHub { p -> seen2 += p; "[]" }.listOpenPullRequestsWithChecks("acme/app")
        assertTrue(empty.isEmpty())
        assertEquals(0, seen2.count { !it.contains("/pulls?") })
    }
}
