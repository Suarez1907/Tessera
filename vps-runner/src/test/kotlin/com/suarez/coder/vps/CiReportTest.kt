package com.suarez.coder.vps

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class CiReportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val runs = JSONArray()
    private val logs = HashMap<Long, MockResponse>()

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    return when {
                        path.endsWith("/check-runs") -> MockResponse().setBody(JSONObject().put("check_runs", runs).toString())
                        path.endsWith("/logs") -> logs[path.split('/').dropLast(1).last().toLong()] ?: MockResponse().setResponseCode(410)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private fun run(
        id: Long,
        name: String,
        conclusion: String?,
        summary: String = "",
    ) {
        runs.put(
            JSONObject()
                .put("id", id)
                .put("name", name)
                .put("status", if (conclusion == null) "in_progress" else "completed")
                .put("conclusion", conclusion ?: JSONObject.NULL)
                .put("details_url", "https://ci.example/$id")
                .put("output", JSONObject().put("summary", summary)),
        )
    }

    private fun report(patienceMs: Long = 5_000) =
        runBlocking { CiReport(server.url("/").toString().trimEnd('/'), OkHttpClient(), withoutSecrets = { it.replace("s3cret", "***") }).of("o/r", COMMIT, "token", patienceMs) }

    private fun log(vararg lines: String) = MockResponse().setBody(lines.joinToString("\r\n") { "2026-12-23T02:11:30.1234567Z $it" })

    private fun step(
        script: String,
        vararg output: String,
    ) = arrayOf("##[group]Run ${script.lines().first()}") + script.lines().map { "\u001B[36;1m$it\u001B[0m" } +
        arrayOf("shell: /usr/bin/bash -e {0}", "env:", "  A: b", "##[endgroup]") + output

    @Test
    fun saysHowTheChecksStandInOneLine() {
        run(1, "lint", "success")
        run(2, "docs", "skipped")
        run(3, "test", null)

        val report = report()!!

        assertFalse(report.failed)
        assertEquals("GitHub CI on commit 0123456789ab: still running: test; 2 passed.", report.putInto(tmp.root))
        assertTrue("nothing to write", tmp.root.list()!!.isEmpty())
    }

    @Test
    fun saysNothingWithoutChecksAnswerOrToken() {
        assertNull("no checks", report())
        run(1, "lint", "success")
        assertNull(runBlocking { CiReport(server.url("/").toString().trimEnd('/'), OkHttpClient()) { it }.of("o/r", COMMIT, "", 5_000) })
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val start = System.nanoTime()
        assertNull("GitHub does not answer", report(patienceMs = 300))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 5_000)
    }

    @Test
    fun showsTheErrorsOfTheStepThatFailedAndKeepsItsOutput() {
        run(7, "Test / app (17)", "failure")
        logs[7] =
            log(
                *step("./gradlew assemble", "e: old.kt:1:1 this step went well in the end"),
                *step(
                    "set -e\n./gradlew test",
                    "> Task :core:compileKotlin",
                    "> Task :app:test",
                    "FooTest > bar FAILED",
                    "    java.lang.AssertionError at FooTest.kt:3",
                    "see file:///home/runner/work/repo/repo/app/build/reports/index.html, s3cret",
                    "##[error]Process completed with exit code 1.",
                ),
                *step("upload", "nothing of this matters"),
                "Post job cleanup.",
            )

        val report = report()!!
        val words = report.putInto(tmp.root)

        assertTrue(report.failed)
        assertEquals(
            """
            GitHub CI on commit 0123456789ab: failed: Test / app (17).
            Test / app (17) failed in: set -e
            > Task :app:test
            FooTest > bar FAILED
                java.lang.AssertionError at FooTest.kt:3
            see app/build/reports/index.html, ***
            All that this step printed is in .tessera/tmp/ci-test-app-17.log.
            """.trimIndent(),
            words,
        )
        assertEquals(
            """
            $ set -e
            ./gradlew test
            > Task :app:test
            FooTest > bar FAILED
                java.lang.AssertionError at FooTest.kt:3
            see app/build/reports/index.html, ***
            """.trimIndent(),
            File(tmp.root, ".tessera/tmp/ci-test-app-17.log").readText(),
        )
    }

    @Test
    fun aStepThatPrintedNothingIsShownWithItsScript() {
        run(7, "scan", "failure")
        logs[7] = log(*step("set +e\ngitleaks git .\nexit $?", "##[error]Process completed with exit code 1."))

        val words = report()!!.putInto(tmp.root)

        assertTrue(words, words.endsWith("scan failed in a step that printed nothing:\nset +e\ngitleaks git .\nexit $?"))
    }

    @Test
    fun aCheckWithoutALogIsNamedWithWhatItSays() {
        run(9, "preview", "failure", summary = "The s3cret build has no page.")
        run(8, "quality", "failure")

        val words = report()!!.putInto(tmp.root)

        // The older check first: later ones often fail because of it.
        assertEquals("GitHub CI on commit 0123456789ab: failed: quality, preview.\nquality: https://ci.example/8\npreview: The *** build has no page.", words)
    }

    @Test
    fun aLogThatDoesNotComeHoldsNothingUp() {
        run(7, "slow", "failure")
        logs[7] = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)

        assertTrue(report(patienceMs = 300)!!.putInto(tmp.root).endsWith("slow: https://ci.example/7"))
    }

    private companion object {
        const val COMMIT = "0123456789abcdef0123456789abcdef01234567"
    }
}
