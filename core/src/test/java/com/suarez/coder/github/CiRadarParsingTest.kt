package com.suarez.coder.github

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CiRadarParsingTest {
    private val pulls = """[{"number":7,"title":"Fix","state":"open","draft":false,"html_url":"https://github.com/o/r/pull/7","head":{"ref":"feat/x","sha":"abc"}}]"""

    @Test fun failureWins() {
        val (s, f) = GitHub.parseCiStatus(CiCheckPayload(
            """{"check_runs":[{"name":"build","status":"completed","conclusion":"success"},{"name":"test","status":"completed","conclusion":"failure"}]}""",
        ))
        assertEquals(PullRequestCiStatus.FAILURE, s); assertEquals(listOf("test"), f)
    }

    @Test fun pendingAndEmpty() {
        assertEquals(PullRequestCiStatus.PENDING, GitHub.parseCiStatus(CiCheckPayload("""{"check_runs":[{"name":"b","status":"in_progress","conclusion":null}]}""")).first)
        assertEquals(PullRequestCiStatus.UNKNOWN, GitHub.parseCiStatus(CiCheckPayload()).first)
    }

    @Test fun listFetchesChecksAndSkipsWhenEmpty() = runBlocking {
        val paths = mutableListOf<String>()
        val gh = GitHub { p -> paths += p; when {
            p.contains("/pulls") -> pulls
            p.contains("check-runs") -> """{"check_runs":[{"name":"ci","status":"completed","conclusion":"success"}]}"""
            else -> """{"state":"success","statuses":[]}"""
        } }
        val out = gh.listOpenPullRequestsWithChecks("o/r")
        assertEquals(PullRequestCiStatus.SUCCESS, out.single().ciStatus)
        assertEquals("feat/x", out.single().headBranch)
        assertTrue(paths.any { it.contains("commits/abc/check-runs") })
        paths.clear()
        assertTrue(GitHub { p -> paths += p; "[]" }.listOpenPullRequestsWithChecks("o/r").isEmpty())
        assertEquals(1, paths.size)
    }
}
