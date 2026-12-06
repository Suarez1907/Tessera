package com.suarez.coder.tools

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GitHubAtomicCommitTest {
    @Test
    fun emptyRepoMultiFileCommitCreatesOneTreeOneCommitAndOneBranchRef() = runBlocking {
        val previousApi = GitHub.API
        val server = MockWebServer()
        val seen = CopyOnWriteArrayList<RecordedRequest>()
        var treeEntries = 0
        var commitParents = -1
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                return when {
                    request.method == "GET" && request.path.orEmpty().contains("/git/ref/heads/feat%2Fatomic") ->
                        MockResponse().setResponseCode(404).setBody("{\"message\":\"Not Found\"}")
                    request.method == "GET" && request.path.orEmpty().endsWith("/git/ref/heads/main") ->
                        MockResponse().setResponseCode(404).setBody("{\"message\":\"Not Found\"}")
                    request.method == "POST" && request.path.orEmpty().endsWith("/git/trees") -> {
                        treeEntries = JSONObject(request.body.readUtf8()).getJSONArray("tree").length()
                        MockResponse().setResponseCode(201).setBody("{\"sha\":\"tree123\"}")
                    }
                    request.method == "POST" && request.path.orEmpty().endsWith("/git/commits") -> {
                        commitParents = JSONObject(request.body.readUtf8()).getJSONArray("parents").length()
                        MockResponse().setResponseCode(201).setBody("{\"sha\":\"commit1234567\"}")
                    }
                    request.method == "POST" && request.path.orEmpty().endsWith("/git/refs") ->
                        MockResponse().setResponseCode(201).setBody("{\"ref\":\"refs/heads/feat/atomic\"}")
                    else -> MockResponse().setResponseCode(500).setBody("unexpected ${request.method} ${request.path}")
                }
            }
        }
        server.start()
        try {
            GitHub.API = server.url("/").toString().trimEnd('/')
            val result = GitHub { "test-token" }.commitFiles(
                repo = "acme/app",
                branch = "feat/atomic",
                message = "multi-file",
                files = listOf(
                    GitHub.FileChange("a.txt", "one", delete = false),
                    GitHub.FileChange("nested/b.txt", "two", delete = false),
                ),
                baseBranch = "main",
            )

            assertTrue(result.contains("atomik commit"))
            assertEquals(2, treeEntries)
            assertEquals(0, commitParents)
            assertEquals(1, seen.count { it.method == "POST" && it.path.orEmpty().endsWith("/git/trees") })
            assertEquals(1, seen.count { it.method == "POST" && it.path.orEmpty().endsWith("/git/commits") })
            assertEquals(1, seen.count { it.method == "POST" && it.path.orEmpty().endsWith("/git/refs") })
            assertFalse(seen.any { it.path.orEmpty().contains("/contents/") })
        } finally {
            GitHub.API = previousApi
            server.shutdown()
        }
    }

    @Test
    fun dispatchedRunMustMatchTheCurrentHeadSha() = runBlocking {
        val previousApi = GitHub.API
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {"workflow_runs":[
                      {"id":1,"name":"old green run","status":"completed","conclusion":"success","created_at":"2026-12-06T15:00:00Z","head_sha":"old-sha"},
                      {"id":2,"name":"current run","status":"in_progress","created_at":"2026-12-06T15:01:00Z","head_sha":"current-sha"}
                    ]}
                    """.trimIndent(),
                )
        }
        server.start()
        try {
            GitHub.API = server.url("/").toString().trimEnd('/')

            val run = GitHub { "test-token" }.dispatchedRun(
                repo = "acme/app",
                workflowFile = "tessera-verify.yml",
                branch = "feat/current",
                sinceMs = 0L,
                headSha = "current-sha",
            )

            assertEquals(2L, run?.id)
            assertEquals("current run", run?.name)
        } finally {
            GitHub.API = previousApi
            server.shutdown()
        }
    }
}
