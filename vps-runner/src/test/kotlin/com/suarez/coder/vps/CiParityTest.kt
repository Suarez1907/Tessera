package com.suarez.coder.vps

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CiParityTest {
    private fun ledger(): CiParityLedger = CiParityLedger(File(Files.createTempDirectory("parity").toFile(), "ci-parity.jsonl"))

    private fun waited(
        repo: String,
        pr: Int,
        ci: String,
        local: Boolean = true,
    ) = CiParityLedger.Entry(repo, pr, "sha$pr", CiParityLedger.MODE_WAITED, local, ci)

    @Test
    fun trustNeedsFiveAgreeingMeasurements_oneMissLosesIt() {
        val l = ledger()
        repeat(4) { l.record(waited("o/r", it, VpsGitHubCiWatcher.STATUS_GREEN)) }
        assertEquals(CiParityLedger.Mode.SHADOW, l.modeFor("o/r"))
        // Local verification that did not run (SKIPPED) is no evidence either way.
        l.record(waited("o/r", 10, VpsGitHubCiWatcher.STATUS_GREEN, local = false))
        assertEquals(CiParityLedger.Mode.SHADOW, l.modeFor("o/r"))
        l.record(waited("o/r", 5, VpsGitHubCiWatcher.STATUS_GREEN))
        assertEquals(CiParityLedger.Mode.TRUSTED, l.modeFor("o/r"))
        assertEquals(CiParityLedger.Mode.SHADOW, l.modeFor("other/repo"))

        l.record(CiParityLedger.Entry("o/r", 6, "s6", CiParityLedger.MODE_BACKGROUND, true, VpsGitHubCiWatcher.STATUS_FAILED))
        assertEquals(CiParityLedger.Mode.SHADOW, l.modeFor("o/r"))
        val summary = l.summary().getJSONArray("repos").getJSONObject(0)
        assertEquals(1, summary.getInt("missedByLocal"))
        assertEquals(6, summary.getInt("measured"))
    }

    @Test
    fun trustedRepoStillWaitsOnEveryTenthJob() {
        val l = ledger()
        repeat(5) { l.record(waited("o/r", it, VpsGitHubCiWatcher.STATUS_GREEN)) }
        repeat(CiParityLedger.AUDIT_EVERY - 2) {
            l.record(CiParityLedger.Entry("o/r", 100 + it, "s", CiParityLedger.MODE_BACKGROUND, true, VpsGitHubCiWatcher.STATUS_GREEN))
            assertEquals(CiParityLedger.Mode.TRUSTED, l.modeFor("o/r"))
        }
        l.record(CiParityLedger.Entry("o/r", 200, "s", CiParityLedger.MODE_BACKGROUND, true, VpsGitHubCiWatcher.STATUS_GREEN))
        assertEquals(CiParityLedger.Mode.SHADOW, l.modeFor("o/r"))
        l.record(waited("o/r", 201, VpsGitHubCiWatcher.STATUS_GREEN))
        assertEquals(CiParityLedger.Mode.TRUSTED, l.modeFor("o/r"))
    }

    @Test
    fun latestRunPerNameDecides() {
        val runs =
            listOf(
                VpsGitHubCiWatcher.CheckRun(1, "test", "completed", "skipped", ""),
                VpsGitHubCiWatcher.CheckRun(5, "test", "completed", "failure", ""),
                VpsGitHubCiWatcher.CheckRun(2, "gate", "completed", "success", ""),
            )
        val latest = CiFollowUp.latestPerName(runs).associateBy { it.name }
        assertEquals("failure", latest.getValue("test").conclusion)
        assertEquals(2, latest.size)
    }

    /** Fake GitHub: the PR is a draft for the first polls, then ready; runs from the draft period are skipped. */
    private class FakeGitHub(
        private val draftPolls: Int,
        private val heavyConclusion: String,
    ) : Dispatcher() {
        val prPolls = AtomicInteger(0)
        val readyAt = "2026-12-12T10:00:00Z"

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            val body =
                when {
                    path.matches(Regex("/repos/o/r/pulls/\\d+")) -> {
                        val n = prPolls.incrementAndGet()
                        JSONObject()
                            .put("state", "open")
                            .put("merged", false)
                            .put("draft", n <= draftPolls)
                            .put("head", JSONObject().put("sha", "abc"))
                            .toString()
                    }
                    path.startsWith("/repos/o/r/issues/") ->
                        JSONArray().put(JSONObject().put("event", "ready_for_review").put("created_at", readyAt)).toString()
                    path.startsWith("/repos/o/r/commits/abc/check-runs") ->
                        JSONObject()
                            .put(
                                "check_runs",
                                JSONArray()
                                    .put(run(1, "test-app", "skipped", "2026-12-12T09:00:00Z"))
                                    .put(run(2, "gate", "success", "2026-12-12T09:00:00Z"))
                                    .put(run(3, "test-app", heavyConclusion, "2026-12-12T10:00:20Z"))
                                    .put(run(4, "gate", "success", "2026-12-12T10:00:20Z")),
                            ).toString()
                    else -> return MockResponse().setResponseCode(404)
                }
            return MockResponse().setResponseCode(200).setBody(body)
        }

        private fun run(
            id: Long,
            name: String,
            conclusion: String,
            started: String,
        ) = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("status", "completed")
            .put("conclusion", conclusion)
            .put("started_at", started)
            .put("output", JSONObject().put("summary", "$name $conclusion"))
    }

    @Test
    fun followWaitsForReady_ignoresDraftPeriodRuns_greenIsRecorded() {
        val server = MockWebServer()
        val fake = FakeGitHub(draftPolls = 2, heavyConclusion = "success")
        server.dispatcher = fake
        server.start()
        try {
            val l = ledger()
            val f = CiFollowUp(l, githubApiBase = server.url("/").toString().trimEnd('/'), sleeper = {})
            val outcome = runBlocking { f.await("o/r", 7, "abc", "t") }
            assertEquals(VpsGitHubCiWatcher.STATUS_GREEN, outcome.ci)
            assertTrue(fake.prPolls.get() >= 3)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun redAfterReadyIsRecordedAsMiss_andStartsAtMostTwoRepairJobs() {
        val server = MockWebServer()
        server.dispatcher = FakeGitHub(draftPolls = 0, heavyConclusion = "failure")
        server.start()
        try {
            val l = ledger()
            val submitted = CopyOnWriteArrayList<VpsJobSpec>()
            val f =
                CiFollowUp(
                    l,
                    githubApiBase = server.url("/").toString().trimEnd('/'),
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                    sleeper = {},
                )
            val done = CountDownLatch(3)
            f.submitRepair = { spec ->
                submitted += spec
                "job-x"
            }
            val spec =
                VpsJobSpec(
                    repo = "o/r",
                    baseBranch = "main",
                    newBranch = "feat/vps-x",
                    prompt = "Başlığı düzelt",
                    bindings = listOf(VpsModelBinding("worker", apiKey = "k")),
                    githubToken = "t",
                )
            repeat(3) {
                f.follow(spec, 7, "abc", "t")
                // Let each follow-up finish before the next one so the repair count is visible to it.
                val deadline = System.currentTimeMillis() + 10_000
                while (l.entries("o/r").size < (it + 1) + minOf(it + 1, 2) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                }
                done.countDown()
            }
            done.await(1, TimeUnit.SECONDS)
            assertEquals(2, submitted.size)
            val repair = submitted.first()
            assertEquals("feat/vps-x", repair.newBranch)
            assertTrue(repair.prompt.contains("PR #7"))
            assertTrue(repair.prompt.contains("test-app"))
            assertTrue(repair.maxCiRepairCycles <= CiFollowUp.MAX_BACKGROUND_REPAIRS)
            assertEquals("k", repair.bindings.single().apiKey)
            // The job's own spec can be wiped without touching the follow-up's copy.
            assertEquals(CiParityLedger.Mode.SHADOW, l.modeFor("o/r"))
            assertEquals(3, l.entries("o/r").count { it.missedByLocal && it.mode == CiParityLedger.MODE_BACKGROUND })
        } finally {
            server.shutdown()
        }
    }
}
