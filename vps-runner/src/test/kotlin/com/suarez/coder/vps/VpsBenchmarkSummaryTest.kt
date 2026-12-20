package com.suarez.coder.vps

import com.suarez.coder.benchmark.BenchmarkExecutionMode
import com.suarez.coder.benchmark.BenchmarkOutcome
import com.suarez.coder.benchmark.SessionBenchmarkRecord
import com.suarez.coder.cost.Pricing
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * `benchmark_summary` SSE yayımı: gerçek iş telemetrisinden kayıt kurulumu, terminal öncelik sırası,
 * HARD_STOP kapsamı ve iş başındaki değişmez KV-cache önekinin korunması.
 */
class VpsBenchmarkSummaryTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawQueue = ConcurrentLinkedQueue<String>()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        Pricing.clearDynamicPrices()
        tempRoot = Files.createTempDirectory("vps-benchmark-summary").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    val body = rawQueue.poll() ?: responseJson("Done", 0L, 0L, 0L)
                    writtenPaths += FakeWorkerChanges.toolCallWritePaths(body)
                    return MockResponse().setResponseCode(200).setBody(body)
                }
            }
        llm.start()
        github = MockWebServer()
        github.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setResponseCode(201)
                        .setBody("""{"number":7,"html_url":"https://github.com/Suarez1907/Tessera/pull/7","draft":true}""")
            }
        github.start()
    }

    @After
    fun tearDown() {
        Pricing.clearDynamicPrices()
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    @Test
    fun benchmarkSummaryIsEmittedBeforeTerminalWithRealJobTelemetry() =
        runBlocking {
            rawQueue += responseJson("Plan: edit Sample.kt", 1_000L, 50L, 400L)
            rawQueue += toolWrite("Sample.kt", "fun sample() = true\n", 2_000L, 100L, 1_500L)
            rawQueue += responseJson("Done", 3_000L, 150L, 2_700L)

            val registry = VpsJobRegistry()
            val job = registry.create(spec(), "job-benchmark-ok")
            testRunner().run(VpsJobContext(job, registry))

            val benchmarkIdx = job.events.indexOfFirst { it.type == "benchmark_summary" }
            val terminalIdx = job.events.indexOfFirst { it.terminal }
            assertTrue("benchmark_summary olayı yok", benchmarkIdx >= 0)
            assertTrue("benchmark_summary terminalden önce olmalı", benchmarkIdx < terminalIdx)

            val payload = JSONObject(job.events[benchmarkIdx].data)
            val record = SessionBenchmarkRecord.fromJson(payload)
            assertEquals("job-benchmark-ok", record.jobId)
            assertEquals("Suarez1907/Tessera", record.repo)
            assertEquals("feat/benchmark-ledger", record.branch)
            // Sabit saat → deterministik ISO damga ve sıfır süre.
            assertEquals("2023-11-14T22:13:20Z", record.timestampIso)
            assertEquals(0L, record.elapsedMs)
            assertEquals("openai/gpt-5.4-pro", record.primaryModel)
            assertEquals(BenchmarkOutcome.PR_OPENED, record.outcome)
            assertEquals("https://github.com/Suarez1907/Tessera/pull/7", record.prUrl)

            // Token sayaçları gerçek usage toplamıdır: 1000+2000+3000 / 50+100+150 / 400+1500+2700.
            assertEquals(6_000L, record.inputTokens)
            assertEquals(300L, record.outputTokens)
            assertEquals(4_600L, record.cachedInputTokens)
            assertEquals(4_600.0 / 6_000.0 * 100.0, record.kvCacheHitPct, 1e-9)

            // gpt-5.4-pro: 15 / 60 / 3.75 (USD per 1M).
            // actual  = 1400*15 + 4600*3.75 + 300*60 = 0.021 + 0.01725 + 0.018 = 0.05625
            // baseline= 6000*15 + 300*60            = 0.09 + 0.018           = 0.108
            assertEquals(0.05625, record.actualCostUsd, 1e-9)
            assertEquals(0.108, record.uncachedBaselineUsd, 1e-9)
            assertEquals((0.108 - 0.05625) / 0.108 * 100.0, record.costSavingsPct, 1e-9)

            // Bir write_file araç adımı; Kör Denetçi 2. işçi turunda yeşile döndü.
            assertEquals(1, record.totalSteps)
            assertEquals(2, record.firstGreenTestTurn)
            assertTrue(record.dagEnabled)
            assertFalse(record.npuEnabled)

            // Tamamlama olayındaki telemetriyle tutarlılık.
            val completion = JSONObject(job.events[terminalIdx].data)
            assertEquals(completion.getLong("inputTokens"), record.inputTokens)
            assertEquals(completion.getLong("outputTokens"), record.outputTokens)
            assertEquals(completion.getLong("cachedTokens"), record.cachedInputTokens)
            assertEquals(completion.getDouble("estimatedUsd"), record.actualCostUsd, 1e-12)
            assertEquals(false, completion.getBoolean("allowAutoMerge"))
        }

    @Test
    fun hardStopAlsoEmitsBenchmarkSummaryWithoutPr() =
        runBlocking {
            rawQueue += responseJson("Plan: edit Sample.kt", 1_000L, 20L, 0L)

            val registry = VpsJobRegistry()
            val job = registry.create(spec(), "job-benchmark-stop")
            // Sabit saat + 0 ms eşik: ilk watchdog değerlendirmesi durgunluk hard-stop'u üretir.
            val runner = testRunner(watchdogHardStopMs = 0L)
            runCatching { runner.run(VpsJobContext(job, registry)) }

            val terminal = job.events.last { it.terminal }
            assertEquals("hard_stop", terminal.type)
            val benchmark = job.events.lastOrNull { it.type == "benchmark_summary" }
            assertNotNull("HARD_STOP'ta benchmark_summary yayılmalı", benchmark)
            val record = SessionBenchmarkRecord.fromJson(JSONObject(benchmark!!.data))
            assertEquals(BenchmarkOutcome.HARD_STOP, record.outcome)
            assertNull(record.prUrl)
            assertEquals("job-benchmark-stop", record.jobId)
            assertTrue(job.events.indexOf(benchmark) < job.events.indexOf(terminal))
        }

    @Test
    fun benchmarkEmissionNeverMutatesTheImmutableKvCachePrefix() =
        runBlocking {
            val prefixBefore = VpsWheelJobRunner.effectiveStaticPrefix()
            rawQueue += responseJson("Plan: edit Sample.kt", 10L, 5L, 0L)
            rawQueue += toolWrite("Sample.kt", "fun sample() = true\n", 10L, 5L, 0L)
            rawQueue += responseJson("Done", 10L, 5L, 0L)

            val registry = VpsJobRegistry()
            val job = registry.create(spec(), "job-benchmark-prefix")
            testRunner().run(VpsJobContext(job, registry))

            assertEquals("KV-cache öneki değişmemeli", prefixBefore, VpsWheelJobRunner.effectiveStaticPrefix())
            assertTrue(job.events.any { it.type == "benchmark_summary" })
            // Benchmark telemetrisi hiçbir LLM isteğinin sistem içeriğine sızmaz.
            for (req in requests) {
                val body = JSONObject(req.body.readUtf8())
                val messages = body.optJSONArray("messages") ?: continue
                for (i in 0 until messages.length()) {
                    val msg = messages.getJSONObject(i)
                    if (msg.optString("role") != "system") continue
                    val content = msg.optString("content")
                    assertTrue("Sistem öneki korunmalı", content.contains(prefixBefore))
                    assertFalse("benchmark_summary prompt'a sızmamalı", content.contains("benchmark_summary"))
                    assertFalse("rtkBytesSaved prompt'a sızmamalı", content.contains("rtkBytesSaved"))
                }
            }
        }

    @Test
    fun executionModeAndOutcomeHelpersArePureAndTotal() {
        assertEquals(
            BenchmarkExecutionMode.FULL_STACK_DAG_NPU,
            VpsWheelJobRunner.benchmarkExecutionMode(npuEnabled = true, dagEnabled = true, architectEnabled = false),
        )
        assertEquals(
            BenchmarkExecutionMode.FULL_STACK_DAG_NPU,
            VpsWheelJobRunner.benchmarkExecutionMode(npuEnabled = false, dagEnabled = true, architectEnabled = true),
        )
        assertEquals(
            BenchmarkExecutionMode.SINGLE_MODEL,
            VpsWheelJobRunner.benchmarkExecutionMode(npuEnabled = false, dagEnabled = true, architectEnabled = false),
        )
        assertEquals(
            BenchmarkExecutionMode.SINGLE_MODEL,
            VpsWheelJobRunner.benchmarkExecutionMode(npuEnabled = true, dagEnabled = false, architectEnabled = true),
        )

        assertEquals(BenchmarkOutcome.PR_OPENED, VpsWheelJobRunner.benchmarkOutcome("error", "https://x/pr/1"))
        assertEquals(BenchmarkOutcome.HARD_STOP, VpsWheelJobRunner.benchmarkOutcome("hard_stop", null))
        assertEquals(BenchmarkOutcome.HARD_STOP, VpsWheelJobRunner.benchmarkOutcome("completed", ""))
        assertEquals(BenchmarkOutcome.HARD_STOP, VpsWheelJobRunner.benchmarkOutcome("cancelled", null))
        assertEquals(BenchmarkOutcome.FAILED, VpsWheelJobRunner.benchmarkOutcome("error", null))
    }

    // ------------------------------------------------------------------ harness

    private fun spec() =
        VpsJobSpec(
            repo = "Suarez1907/Tessera",
            baseBranch = "main",
            newBranch = "feat/benchmark-ledger",
            prompt = "Edit the sample source file",
            enableCriticReview = false,
            bindings =
                listOf(
                    binding("planner", "openai/gpt-5.4-pro"),
                    binding("implementer", "openai/gpt-5.4-pro"),
                ),
            githubToken = "test-gh-token",
        )

    private fun testRunner(watchdogHardStopMs: Long = com.suarez.coder.agent.ExecutionWatchdog.VPS_STAGNATION_HARD_STOP_MS) =
        VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 8,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            watchdogHardStopMs = watchdogHardStopMs,
            watchdogClock = { FIXED_CLOCK_MS },
            toolsFactory = { _, dir ->
                dir.mkdirs()
                VpsLocalTools(
                    root = dir,
                    commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { false },
                )
            },
        )

    private fun binding(
        role: String,
        model: String,
    ) = VpsModelBinding(
        role = role,
        provider = "openrouter",
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "test-api-key",
    )

    private fun usage(
        prompt: Long,
        completion: Long,
        cached: Long,
    ) = JSONObject()
        .put("prompt_tokens", prompt)
        .put("completion_tokens", completion)
        .put("prompt_tokens_details", JSONObject().put("cached_tokens", cached))

    private fun responseJson(
        content: String,
        prompt: Long,
        completion: Long,
        cached: Long,
    ): String =
        JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content)),
                ),
            ).put("usage", usage(prompt, completion, cached))
            .toString()

    private fun toolWrite(
        path: String,
        content: String,
        prompt: Long,
        completion: Long,
        cached: Long,
    ): String {
        val tc =
            JSONObject()
                .put("id", "call_write")
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", "write_file")
                        .put("arguments", JSONObject().put("path", path).put("content", content).toString()),
                )
        return JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject()
                            .put("role", "assistant")
                            .put("content", JSONObject.NULL)
                            .put("tool_calls", JSONArray().put(tc)),
                    ),
                ),
            ).put("usage", usage(prompt, completion, cached))
            .toString()
    }

    private companion object {
        const val FIXED_CLOCK_MS = 1_700_000_000_000L
    }
}
