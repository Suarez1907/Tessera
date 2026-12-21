package com.suarez.coder.vps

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

class VpsGitHubCiWatcherTest {
    @Test
    fun aggregate_pending_sonra_yesil_ve_kirmizi_kontrol_cikarir() {
        val pending = VpsGitHubCiWatcher.CheckRun(1, "build", "in_progress", "", "")
        assertEquals(VpsGitHubCiWatcher.Verdict.PENDING, VpsGitHubCiWatcher.aggregate(listOf(pending)))
        assertEquals(VpsGitHubCiWatcher.Verdict.PENDING, VpsGitHubCiWatcher.aggregate(emptyList()))
        val green =
            listOf(
                VpsGitHubCiWatcher.CheckRun(1, "build", "completed", "success", "ok"),
                VpsGitHubCiWatcher.CheckRun(2, "lint", "completed", "skipped", ""),
                VpsGitHubCiWatcher.CheckRun(3, "neutral-job", "completed", "neutral", ""),
            )
        assertEquals(VpsGitHubCiWatcher.Verdict.GREEN, VpsGitHubCiWatcher.aggregate(green))
        val red =
            VpsGitHubCiWatcher.CheckRun(
                id = 9,
                name = "build",
                status = "completed",
                conclusion = "failure",
                summary = "e: unresolved",
            )
        val timed = VpsGitHubCiWatcher.CheckRun(10, "unit", "completed", "timed_out", "hung")
        assertEquals(VpsGitHubCiWatcher.Verdict.RED, VpsGitHubCiWatcher.aggregate(listOf(red, timed)))
        assertEquals(listOf("build", "unit"), VpsGitHubCiWatcher.failingRuns(listOf(red, timed)).map { it.name })
        val parsed =
            VpsGitHubCiWatcher.parseCheckRuns(
                """{"check_runs":[{"id":9,"name":"build","status":"completed","conclusion":"failure","output":{"summary":"e: unresolved"}}]}""",
            )
        assertEquals("build", parsed.single().name)
        assertEquals("e: unresolved", parsed.single().summary)
    }

    @Test
    fun successful_delivery_summary_includes_pr_green_changed_files_and_npu_savings() {
        val summary =
            VpsGitHubCiWatcher.renderDeliverySummary(
                prUrl = "https://github.com/Suarez1907/Tessera/pull/114",
                branch = "feat/summary",
                headSha = "abc1234",
                ciStatus = VpsGitHubCiWatcher.STATUS_GREEN,
                localTest = "BUILD SUCCESSFUL",
                diffStat = "app/Foo.kt | 2 +-",
                securityGate = "Gitleaks: pass",
                npuSavings = "NPU tasarrufu: EmbeddingGemma 2 · 2 dosya ön-tarandı · 12 ms",
                telemetry = "",
                failingChecks = emptyList(),
                stopNote = "",
            )

        assertTrue(summary.contains("PR: https://github.com/Suarez1907/Tessera/pull/114"))
        assertTrue(summary.contains("GitHub CI: GREEN"))
        assertTrue(summary.contains("app/Foo.kt | 2 +-"))
        assertTrue(summary.contains("NPU tasarrufu: EmbeddingGemma 2"))
    }

    @Test
    fun poll_pending_den_success_e_gecer_ve_mesaj_akar() =
        runBlocking {
            val server = MockWebServer()
            val bodies =
                ArrayDeque(
                    listOf(
                        """{"check_runs":[{"id":1,"name":"build","status":"in_progress","conclusion":null}]}""",
                        """{"check_runs":[{"id":1,"name":"build","status":"completed","conclusion":"success","output":{"summary":"ok"}}]}""",
                    ),
                )
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse().setResponseCode(200).setBody(bodies.removeFirst())
                }
            server.start()
            try {
                var now = 0L
                val messages = ArrayList<String>()
                val watcher = watcher(server, nowProvider = { now }, advance = { now += it })
                val result = watcher.watch("Suarez1907/Tessera", "abc1234", "***REDACTED***alue123") { messages += it }
                assertEquals(VpsGitHubCiWatcher.STATUS_GREEN, result.status)
                assertEquals(2, result.polls)
                assertTrue(messages.all { it == VpsGitHubCiWatcher.STATUS_MESSAGE })
                assertTrue(messages.isNotEmpty())
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun failure_kontrol_adini_annotation_ve_maskeli_logu_cikarir() =
        runBlocking {
            val server = MockWebServer()
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.path.orEmpty()
                        return when {
                            path.contains("annotations") -> {
                                MockResponse().setResponseCode(200).setBody(
                                    """[{"path":"Hello.kt","message":"unresolved reference","annotation_level":"failure"}]""",
                                )
                            }

                            else -> {
                                MockResponse().setResponseCode(200).setBody(
                                    """{"check_runs":[{"id":42,"name":"build","status":"completed","conclusion":"failure","details_url":"https://github.com/Suarez1907/Tessera/actions/runs/77/job/1","output":{"title":"build","summary":"e: Hello.kt:3 unresolved"}}]}""",
                                )
                            }
                        }
                    }
                }
            server.start()
            try {
                var now = 0L
                val secret = "ghp_" + "1234567890abcdef1234"
                val watcher =
                    VpsGitHubCiWatcher(
                        githubApiBase = server.url("/").toString().trimEnd('/'),
                        envProvider = { key -> if (key == "GITHUB_TOKEN") secret else null },
                        commandRunner = { args, _ ->
                            when {
                                args.firstOrNull() == "gh" && args.getOrNull(1) == "--version" -> {
                                    VpsLocalTools.CommandResult(0, "gh version 2.62.0")
                                }

                                args.contains("--log-failed") -> {
                                    VpsLocalTools.CommandResult(0, "y".repeat(9_000) + "\nsecret=$secret")
                                }

                                else -> {
                                    VpsLocalTools.CommandResult(1, "")
                                }
                            }
                        },
                        sleeper = { now += it },
                        clock = { now },
                    )
                val result = watcher.watch("Suarez1907/Tessera", "deadbeef", secret) {}
                assertEquals(VpsGitHubCiWatcher.STATUS_FAILED, result.status)
                assertEquals(listOf("build"), result.failingChecks)
                assertTrue(result.detail.contains("Failing checks: build"))
                assertTrue(result.detail.contains("Hello.kt: unresolved reference"))
                assertTrue(result.detail.contains("e: Hello.kt:3 unresolved"))
                assertTrue(result.detail.contains("***REDACTED***"))
                assertFalse(result.detail.contains(secret))
                assertTrue(result.detail.length <= 8_000 + 2_000)
                val capped = VpsGitHubCiWatcher.capLog("z".repeat(20_000))
                assertTrue(capped.length <= VpsGitHubCiWatcher.LOG_CAP)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun zaman_asimi_donguyu_keser() =
        runBlocking {
            val server = MockWebServer()
            var hits = 0
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        hits++
                        return MockResponse().setResponseCode(200).setBody(
                            """{"check_runs":[{"id":1,"name":"build","status":"queued","conclusion":null}]}""",
                        )
                    }
                }
            server.start()
            try {
                var now = 0L
                val watcher = watcher(server, nowProvider = { now }, advance = { now += it })
                val result = watcher.watch("Suarez1907/Tessera", "abc1234", "token") {}
                assertEquals(VpsGitHubCiWatcher.STATUS_TIMEOUT, result.status)
                val maxPolls = (VpsGitHubCiWatcher.MAX_WAIT_MS / VpsGitHubCiWatcher.INTERVAL_MS).toInt() + 5
                assertTrue("poller sonsuz döngüye girdi: $hits", hits in 1..maxPolls)
                assertTrue(result.detail.contains("zaman aşımı"))
                assertTrue(now >= VpsGitHubCiWatcher.MAX_WAIT_MS)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun read_only_is_auto_rebase_ve_ci_kapatir() {
        val locked =
            VpsJobSpec.fromJson(
                JSONObject()
                    .put("repo", "Suarez1907/Tessera")
                    .put("baseBranch", "ccr-cb1cf617-73w6ci")
                    .put("readOnly", true)
                    .put("autoRebase", true)
                    .put("waitForCi", true)
                    .put("maxCiRepairCycles", 99)
                    .put("allowAutoMerge", true),
                "job-ro",
            )
        assertFalse(locked.effectiveAutoRebase())
        assertFalse(locked.effectiveWaitForCi())
        assertEquals(VpsJobSpec.MAX_CI_REPAIR_CYCLES, locked.maxCiRepairCycles)
        // Opt-in alan artık parse edilir; readOnly=true iken effectiveAllowAutoMerge() false kalır.
        assertTrue(locked.allowAutoMerge)
        assertFalse(locked.effectiveAllowAutoMerge())
        val legacy =
            VpsJobSpec.fromJson(
                JSONObject().put("repo", "o/r").put("baseBranch", "dev").put("newBranch", "feat/legacy"),
                "job-legacy",
            )
        assertTrue(legacy.autoRebase)
        assertTrue(legacy.waitForCi)
        assertEquals(VpsJobSpec.DEFAULT_CI_REPAIR_CYCLES, legacy.maxCiRepairCycles)
        assertFalse(legacy.allowAutoMerge)
    }

    private fun watcher(
        server: MockWebServer,
        nowProvider: () -> Long,
        advance: (Long) -> Unit,
    ) = VpsGitHubCiWatcher(
        githubApiBase = server.url("/").toString().trimEnd('/'),
        envProvider = { null },
        sleeper = { advance(it) },
        clock = nowProvider,
    )

    @Test
    fun supersededWorkflowRunWithCancelledJobsIsNotAVerdict() {
        fun run(id: Long, name: String, status: String, conclusion: String, wf: Long) =
            VpsGitHubCiWatcher.CheckRun(id, name, status, conclusion, "", "https://github.com/o/r/actions/runs/$wf/job/$id")
        // First workflow run was cancelled; its summary job failed only because its needs were cancelled.
        val old = listOf(run(1, "test-jvm", "completed", "cancelled", 100), run(2, "build", "completed", "failure", 100))
        assertEquals(VpsGitHubCiWatcher.Verdict.PENDING, VpsGitHubCiWatcher.aggregate(old))
        assertTrue(VpsGitHubCiWatcher.failingRuns(old).isEmpty())
        // The new workflow run decides.
        val withNew = old + listOf(run(3, "test-jvm", "completed", "success", 200), run(4, "build", "completed", "success", 200))
        assertEquals(VpsGitHubCiWatcher.Verdict.GREEN, VpsGitHubCiWatcher.aggregate(withNew))
        val newRed = old + listOf(run(3, "test-jvm", "completed", "failure", 200), run(4, "build", "completed", "failure", 200))
        assertEquals(VpsGitHubCiWatcher.Verdict.RED, VpsGitHubCiWatcher.aggregate(newRed))
        assertEquals(listOf(3L, 4L), VpsGitHubCiWatcher.failingRuns(newRed).map { it.id }.sorted())
    }

    @Test
    fun onlyTheNewestRunOfEachCheckCounts() {
        val runs =
            listOf(
                VpsGitHubCiWatcher.CheckRun(5, "lint", "completed", "failure", ""),
                VpsGitHubCiWatcher.CheckRun(9, "lint", "completed", "success", ""),
            )
        assertEquals(VpsGitHubCiWatcher.Verdict.GREEN, VpsGitHubCiWatcher.aggregate(runs))
    }
}
