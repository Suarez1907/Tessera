package com.suarez.coder.vps.bench

import com.suarez.coder.vps.VpsHttpServer
import com.suarez.coder.vps.VpsJobContext
import com.suarez.coder.vps.VpsJobEngine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class BenchmarkCompareHandlerTest {
    private lateinit var tempDir: File
    private lateinit var allowedDir: File
    private lateinit var outsideDir: File
    private lateinit var handler: BenchmarkCompareHandler
    private var server: VpsHttpServer? = null

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("bench-compare-test-").toFile()
        allowedDir = File(tempDir, "bench-claude").apply { mkdirs() }
        outsideDir = File(tempDir, "bench-claude-evil").apply { mkdirs() }
        handler = BenchmarkCompareHandler(allowedRoots = listOf(allowedDir))
    }

    @After
    fun tearDown() {
        server?.stop()
        server = null
        tempDir.deleteRecursively()
    }

    @Test
    fun `parseJsonlFlexible parses bench run py format and ignores blank or malformed lines`() {
        val raw =
            """
            {"agent": "tessera", "task": "core-31109f50f8", "difficulty": 3, "at": 1797522492, "passed_remote": null, "cost_usd": 1.25, "input_tokens": 1000000, "output_tokens": 40000, "cached_tokens": 800000, "turns": 120, "agent_exit": "error", "seconds": 600.5, "job_id": "job-1", "passed": false}

            not valid json
            {"task": "missing-passed", "seconds": 10}
            {"task": "bad-seconds", "passed": true, "seconds": "oops"}
            {"agent": "tessera", "task": "core-3412690193", "cost_usd": 0.30, "input_tokens": 500000, "cached_tokens": 250000, "turns": 40, "agent_exit": "completed", "seconds": 240.0, "passed": false}
            {"agent": "claude-code", "task": "core-452e7bc8dd", "cost_usd": 0.50, "input_tokens": 200000, "cached_tokens": 150000, "turns": 15, "agent_exit": 0, "seconds": 180.0, "passed": true}
            {"agent": "claude-code", "task": "core-crash", "passed": false, "agent_exit": 2, "cost_usd": null, "seconds": null, "turns": null}
            """.trimIndent()

        val parsed = BenchmarkCompareHandler.parseJsonlFlexible(raw)

        assertEquals(4, parsed.records.size)
        assertEquals(3, parsed.skippedLines)

        val first = parsed.records[0]
        assertEquals("core-31109f50f8", first.taskId)
        assertEquals("unknown", first.repo)
        assertFalse(first.passed)
        assertEquals(600.5, first.durationSec, EPSILON)
        assertEquals(1.25, first.costUsd, EPSILON)
        assertEquals(120, first.turns)
        assertEquals(80.0, first.cacheHitPct, EPSILON)
        assertEquals("error", first.failureCategory)
        assertEquals("tessera", first.modeTag)

        val second = parsed.records[1]
        assertEquals("core-3412690193", second.taskId)
        assertFalse(second.passed)
        assertEquals("verify_failed", second.failureCategory)
        assertEquals(50.0, second.cacheHitPct, EPSILON)

        val third = parsed.records[2]
        assertEquals("core-452e7bc8dd", third.taskId)
        assertTrue(third.passed)
        assertNull(third.failureCategory)
        assertEquals("claude-code", third.modeTag)
        assertEquals(75.0, third.cacheHitPct, EPSILON)

        val fourth = parsed.records[3]
        assertEquals("core-crash", fourth.taskId)
        assertFalse(fourth.passed)
        assertEquals("exit_2", fourth.failureCategory)
        assertEquals(0.0, fourth.durationSec, EPSILON)
        assertEquals(0.0, fourth.costUsd, EPSILON)
        assertEquals(0, fourth.turns)
    }

    @Test
    fun `parseJsonlFlexible parses both standard BenchmarkRunRecord and run py records in same file`() {
        val raw =
            """
            {"taskId":"std-1","repo":"acme/repo","passed":true,"durationSec":120.0,"costUsd":0.20,"turns":5,"cacheHitPct":90.0,"modeTag":"tessera"}
            {"agent":"tessera","task":"py-2","passed":false,"seconds":240.0,"cost_usd":0.40,"turns":15,"input_tokens":1000,"cached_tokens":600,"agent_exit":"timeout"}
            """.trimIndent()

        val parsed = BenchmarkCompareHandler.parseJsonlFlexible(raw)

        assertEquals(2, parsed.records.size)
        assertEquals(0, parsed.skippedLines)
        assertEquals("std-1", parsed.records[0].taskId)
        assertEquals("acme/repo", parsed.records[0].repo)
        assertEquals("py-2", parsed.records[1].taskId)
        assertEquals("timeout", parsed.records[1].failureCategory)
        assertEquals(60.0, parsed.records[1].cacheHitPct, EPSILON)
    }

    @Test
    fun `path validation rejects traversal prefix spoofing non jsonl symlinks and directories`() {
        val outsideSecret = File(outsideDir, "secret.jsonl").apply { writeText("""{"task":"x","passed":true}""") }
        val nonJsonl = File(allowedDir, "notes.txt").apply { writeText("hello") }
        val dirNamedJsonl = File(allowedDir, "subdir.jsonl").apply { mkdirs() }
        val escapingLink = Files.createSymbolicLink(File(allowedDir, "escape.jsonl").toPath(), outsideSecret.toPath()).toFile()
        val nonJsonlLink = Files.createSymbolicLink(File(allowedDir, "mask.jsonl").toPath(), nonJsonl.toPath()).toFile()

        // Traversal via ..
        val traversal = handler.handle(JSONObject().put("candidatePath", "${allowedDir.absolutePath}/../bench-claude-evil/secret.jsonl"))
        assertEquals(403, traversal.statusCode)
        assertFalse(traversal.body.getBoolean("ok"))

        // Prefix-spoofing sibling directory (/bench-claude-evil vs /bench-claude)
        val sibling = handler.handle(JSONObject().put("candidatePath", outsideSecret.absolutePath))
        assertEquals(403, sibling.statusCode)
        assertFalse(sibling.body.getBoolean("ok"))

        // Relative path rejected
        val relative = handler.handle(JSONObject().put("candidatePath", "baseline.jsonl"))
        assertEquals(400, relative.statusCode)
        assertFalse(relative.body.getBoolean("ok"))

        // Non-.jsonl extension rejected
        val wrongExt = handler.handle(JSONObject().put("candidatePath", nonJsonl.absolutePath))
        assertEquals(400, wrongExt.statusCode)
        assertFalse(wrongExt.body.getBoolean("ok"))

        // Symlink escaping allowed root rejected
        val symlinkEscape = handler.handle(JSONObject().put("candidatePath", escapingLink.absolutePath))
        assertEquals(403, symlinkEscape.statusCode)
        assertFalse(symlinkEscape.body.getBoolean("ok"))

        // Symlink inside allowed root pointing to non-.jsonl file rejected
        val symlinkWrongExt = handler.handle(JSONObject().put("candidatePath", nonJsonlLink.absolutePath))
        assertEquals(400, symlinkWrongExt.statusCode)
        assertFalse(symlinkWrongExt.body.getBoolean("ok"))

        // Directory named *.jsonl rejected
        val dirResp = handler.handle(JSONObject().put("candidatePath", dirNamedJsonl.absolutePath))
        assertEquals(400, dirResp.statusCode)
        assertFalse(dirResp.body.getBoolean("ok"))

        // Missing .jsonl file inside allowed root returns 404
        val missing = handler.handle(JSONObject().put("candidatePath", File(allowedDir, "missing.jsonl").absolutePath))
        assertEquals(404, missing.statusCode)
        assertFalse(missing.body.getBoolean("ok"))

        // Missing candidatePath returns 400
        val emptyReq = handler.handle(JSONObject())
        assertEquals(400, emptyReq.statusCode)
        assertFalse(emptyReq.body.getBoolean("ok"))
    }

    @Test
    fun `single run summary returns structured json and markdown`() {
        val candidateFile =
            File(allowedDir, "speed-v2.jsonl").apply {
                writeText(
                    """
                    {"agent":"tessera","task":"t-1","passed":true,"seconds":120.0,"cost_usd":0.20,"turns":10,"input_tokens":10000,"cached_tokens":8000,"agent_exit":"completed"}
                    {"agent":"tessera","task":"t-2","passed":false,"seconds":360.0,"cost_usd":0.60,"turns":30,"input_tokens":20000,"cached_tokens":10000,"agent_exit":"error"}
                    {"agent":"tessera","task":"t-3","passed":false,"seconds":240.0,"cost_usd":0.40,"turns":20,"input_tokens":15000,"cached_tokens":9000,"agent_exit":"completed"}
                    malformed-line
                    """.trimIndent(),
                )
            }

        val result = handler.handle(JSONObject().put("candidatePath", candidateFile.absolutePath))

        assertEquals(200, result.statusCode)
        assertTrue(result.body.getBoolean("ok"))
        assertEquals("summary", result.body.getString("mode"))
        assertEquals(3, result.body.getInt("candidateRecords"))
        assertEquals(1, result.body.getInt("candidateSkippedLines"))
        assertFalse(result.body.has("baseline"))
        assertFalse(result.body.has("delta"))

        val candidate = result.body.getJSONObject("candidate")
        assertEquals(3, candidate.getInt("total"))
        assertEquals(1, candidate.getInt("passed"))
        assertEquals(100.0 / 3.0, candidate.getDouble("passRatePct"), EPSILON)
        assertEquals(240.0, candidate.getDouble("medianDurationSec"), EPSILON)
        assertEquals(360.0, candidate.getDouble("p90DurationSec"), EPSILON)
        assertEquals(0.40, candidate.getDouble("avgCostUsd"), EPSILON)
        assertEquals(20.0, candidate.getDouble("avgTurns"), EPSILON)

        val failures = candidate.getJSONObject("failureBreakdown")
        assertEquals(1, failures.getInt("error"))
        assertEquals(1, failures.getInt("verify_failed"))

        val markdown = result.body.getString("markdown")
        assertTrue(markdown.contains("## Benchmark Summary: speed-v2.jsonl"))
        assertTrue(markdown.contains("| Tasks passed | 1/3 |"))
        assertTrue(markdown.contains("| Median duration | 240.00 s |"))
        assertTrue(markdown.contains("`error`: 1"))
        assertTrue(markdown.contains("`verify_failed`: 1"))
    }

    @Test
    fun `ab comparison computes delta and markdown via BenchmarkComparator`() {
        val baselineFile =
            File(allowedDir, "baseline.jsonl").apply {
                writeText(
                    """
                    {"agent":"claude-code","task":"core-1","passed":true,"seconds":400.0,"cost_usd":1.00,"turns":20,"agent_exit":0}
                    {"agent":"claude-code","task":"core-2","passed":false,"seconds":600.0,"cost_usd":1.40,"turns":30,"agent_exit":0}
                    """.trimIndent(),
                )
            }
        val candidateFile =
            File(allowedDir, "speed-v2.jsonl").apply {
                writeText(
                    """
                    {"agent":"tessera","task":"core-1","passed":true,"seconds":200.0,"cost_usd":0.50,"turns":10,"agent_exit":"completed"}
                    {"agent":"tessera","task":"core-2","passed":true,"seconds":300.0,"cost_usd":0.70,"turns":14,"agent_exit":"completed"}
                    """.trimIndent(),
                )
            }

        val result =
            handler.handle(
                JSONObject()
                    .put("baselinePath", baselineFile.absolutePath)
                    .put("candidatePath", candidateFile.absolutePath),
            )

        assertEquals(200, result.statusCode)
        assertTrue(result.body.getBoolean("ok"))
        assertEquals("compare", result.body.getString("mode"))
        assertEquals(2, result.body.getInt("baselineRecords"))
        assertEquals(2, result.body.getInt("candidateRecords"))

        val delta = result.body.getJSONObject("delta")
        assertEquals(50.0, delta.getDouble("passRateDeltaPct"), EPSILON)
        assertEquals(-250.0, delta.getDouble("medianDurationDeltaSec"), EPSILON)
        assertEquals(50.0, delta.getDouble("speedImprovementPct"), EPSILON)
        assertEquals(-0.60, delta.getDouble("avgCostDeltaUsd"), EPSILON)
        assertEquals(-13.0, delta.getDouble("avgTurnsDelta"), EPSILON)
        assertEquals(listOf("core-2"), (0 until delta.getJSONArray("newlyPassedTasks").length()).map { delta.getJSONArray("newlyPassedTasks").getString(it) })
        assertEquals(0, delta.getJSONArray("regressedTasks").length())

        val markdown = result.body.getString("markdown")
        assertTrue(markdown.contains("## Benchmark Comparison: Tessera vs. Claude Code"))
        assertTrue(markdown.contains("| Speed improvement | — | — | +50.00% |"))
        assertTrue(markdown.contains("Newly passed tasks: `core-2`"))
        assertTrue(markdown.contains("Regressed tasks: None"))
    }

    @Test
    fun `http endpoint enforces bearer auth and serves comparison`() {
        val candidateFile =
            File(allowedDir, "candidate.jsonl").apply {
                writeText("""{"agent":"tessera","task":"core-1","passed":true,"seconds":180.0,"cost_usd":0.25,"turns":8,"agent_exit":"completed"}""")
            }
        val idleEngine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) = Unit
            }
        val http =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = "bench-secret-token",
                engine = idleEngine,
                toolWorkspacesRoot = File(tempDir, "work"),
                benchmarkCompareHandler = handler,
            )
        http.start()
        server = http

        val client =
            OkHttpClient
                .Builder()
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
        val url = "http://127.0.0.1:${http.port}/v2/bench/compare"
        val payload = JSONObject().put("candidatePath", candidateFile.absolutePath).toString()

        // Missing auth -> 401
        val unauthReq =
            Request
                .Builder()
                .url(url)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
        client.newCall(unauthReq).execute().use { resp ->
            assertEquals(401, resp.code)
        }

        // Valid auth -> 200
        val authReq =
            Request
                .Builder()
                .url(url)
                .header("Authorization", "Bearer bench-secret-token")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
        client.newCall(authReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertEquals("summary", json.getString("mode"))
            assertEquals(1, json.getJSONObject("candidate").getInt("passed"))
        }

        // Path traversal over HTTP -> 403
        val traversalReq =
            Request
                .Builder()
                .url(url)
                .header("Authorization", "Bearer bench-secret-token")
                .post(
                    JSONObject()
                        .put("candidatePath", "/etc/passwd")
                        .toString()
                        .toRequestBody("application/json".toMediaType()),
                ).build()
        client.newCall(traversalReq).execute().use { resp ->
            assertEquals(403, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertFalse(json.getBoolean("ok"))
        }
    }

    private companion object {
        const val EPSILON = 0.000001
    }
}
