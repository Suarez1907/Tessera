package com.suarez.coder.github

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ListOpenPullRequestsWithChecksTest {

    @Test
    fun parsesSuccessCheckRuns() {
        val pulls = prJson(
            number = 7,
            title = "Ship radar",
            branch = "feat/radar",
            draft = false,
            sha = "aaa111",
            url = "https://github.com/acme/app/pull/7",
        )
        val checks = mapOf(
            "aaa111" to CiCheckPayload(
                checkRunsJson = """
                    {"check_runs":[
                      {"name":"build","status":"completed","conclusion":"success"},
                      {"name":"lint","status":"completed","conclusion":"skipped"}
                    ]}
                """.trimIndent(),
            ),
        )
        val rows = GitHub.parseOpenPullRequestsWithChecks(pulls, checks)
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals(7, row.number)
        assertEquals("Ship radar", row.title)
        assertEquals("feat/radar", row.headBranch)
        assertEquals(false, row.draft)
        assertEquals("https://github.com/acme/app/pull/7", row.htmlUrl)
        assertEquals(PullRequestCiStatus.SUCCESS, row.ciStatus)
        assertTrue(row.failingChecks.isEmpty())
    }

    @Test
    fun parsesFailureCheckNames() {
        val pulls = prJson(
            number = 8,
            title = "Red CI",
            branch = "cursor/fix-ci",
            draft = true,
            sha = "bbb222",
            url = "https://github.com/acme/app/pull/8",
        )
        val checks = mapOf(
            "bbb222" to CiCheckPayload(
                checkRunsJson = """
                    {"check_runs":[
                      {"name":"build","status":"completed","conclusion":"failure"},
                      {"name":"lint","status":"completed","conclusion":"success"},
                      {"name":"unit","status":"completed","conclusion":"cancelled"}
                    ]}
                """.trimIndent(),
            ),
        )
        val row = GitHub.parseOpenPullRequestsWithChecks(pulls, checks).single()
        assertEquals(true, row.draft)
        assertEquals("cursor/fix-ci", row.headBranch)
        assertEquals(PullRequestCiStatus.FAILURE, row.ciStatus)
        assertEquals(listOf("build", "unit"), row.failingChecks)
    }

    @Test
    fun parsesPendingCheckRun() {
        val pulls = prJson(
            number = 9,
            title = "Waiting",
            branch = "feat/wait",
            draft = false,
            sha = "ccc333",
            url = "https://github.com/acme/app/pull/9",
        )
        val checks = mapOf(
            "ccc333" to CiCheckPayload(
                checkRunsJson = """
                    {"check_runs":[
                      {"name":"build","status":"in_progress","conclusion":null}
                    ]}
                """.trimIndent(),
            ),
        )
        val row = GitHub.parseOpenPullRequestsWithChecks(pulls, checks).single()
        assertEquals(PullRequestCiStatus.PENDING, row.ciStatus)
        assertTrue(row.failingChecks.isEmpty())
    }

    @Test
    fun parsesEmptyPullList() {
        val rows = GitHub.parseOpenPullRequestsWithChecks("[]")
        assertTrue(rows.isEmpty())
        assertTrue(GitHub.parseOpenPullRequestsWithChecks("").isEmpty())
        assertTrue(GitHub.parseOpenPullRequestsWithChecks("""{"message":"Not Found"}""").isEmpty())
    }

    @Test
    fun listOpenPullRequestsWithChecksFetchesChecksForOpenPulls() = runBlocking {
        val pulls = """[
          ${prObject(7, "Ship radar", "feat/radar", false, "aaa111", "https://github.com/acme/app/pull/7")},
          ${prObject(8, "Other", "feat/other", false, "ddd444", "https://github.com/acme/app/pull/8")}
        ]"""
        val seen = ArrayList<String>()
        val github = GitHub { path ->
            seen.add(path)
            when {
                path.contains("/pulls?") -> pulls
                path.contains("/commits/aaa111/check-runs") ->
                    """{"check_runs":[{"name":"build","status":"completed","conclusion":"success"}]}"""
                path.contains("/commits/aaa111/status") ->
                    """{"state":"success","statuses":[{"context":"ci/local","state":"success"}]}"""
                path.contains("/commits/ddd444/") ->
                    """{"check_runs":[{"name":"build","status":"queued","conclusion":null}]}"""
                else -> error("unexpected $path")
            }
        }
        val rows = github.listOpenPullRequestsWithChecks("acme/app", limit = 1)
        assertEquals(1, rows.size)
        assertEquals(7, rows.single().number)
        assertEquals(PullRequestCiStatus.SUCCESS, rows.single().ciStatus)
        assertTrue(seen.any { it.contains("/repos/acme/app/pulls?") })
        assertTrue(seen.any { it.contains("/commits/aaa111/check-runs") })
        assertTrue(seen.none { it.contains("ddd444") })
    }

    @Test
    fun listOpenPullRequestsWithChecksEmptySkipsCheckFetches() = runBlocking {
        var extra = 0
        val github = GitHub { path ->
            if (!path.contains("/pulls?")) extra++
            "[]"
        }
        val rows = github.listOpenPullRequestsWithChecks("acme/app")
        assertTrue(rows.isEmpty())
        assertEquals(0, extra)
    }

    private fun prJson(
        number: Int,
        title: String,
        branch: String,
        draft: Boolean,
        sha: String,
        url: String,
    ): String = "[${prObject(number, title, branch, draft, sha, url)}]"

    private fun prObject(
        number: Int,
        title: String,
        branch: String,
        draft: Boolean,
        sha: String,
        url: String,
    ): String = """
        {"number":$number,"title":"$title","draft":$draft,"html_url":"$url","state":"open",
         "head":{"ref":"$branch","sha":"$sha"}}
    """.trimIndent()
}
