package com.suarez.coder.vps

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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class VpsPricingTelemetryTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawQueue = ConcurrentLinkedQueue<String>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        Pricing.clearDynamicPrices()
        tempRoot = Files.createTempDirectory("vps-pricing-telemetry").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = rawQueue.poll() ?: responseJson("done", 100L, 20L, 0L)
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
                        .setBody("""{"number":42,"html_url":"https://github.com/Suarez1907/Tessera/pull/42","draft":true}""")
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
    fun parseUsageJsonReadsProviderReportedCostAndTotalCost() {
        val withCost =
            VpsWheelJobRunner.parseUsageJson(
                JSONObject()
                    .put("prompt_tokens", 12_000L)
                    .put("completion_tokens", 450L)
                    .put("prompt_tokens_details", JSONObject().put("cached_tokens", 4_000L))
                    .put("cost", 0.01725),
            )
        assertEquals(12_000L, withCost.input)
        assertEquals(450L, withCost.output)
        assertEquals(4_000L, withCost.cached)
        assertEquals(0.01725, withCost.actualUsd!!, 1e-12)

        val withTotalCost =
            VpsWheelJobRunner.parseUsageJson(
                JSONObject()
                    .put("input_tokens", 8_000L)
                    .put("output_tokens", 200L)
                    .put("total_cost", 0.0084),
            )
        assertEquals(0.0084, withTotalCost.actualUsd!!, 1e-12)
    }

    @Test
    fun jobTelemetryPrefersProviderReportedActualUsdOverTableEstimate() =
        runBlocking {
            rawQueue += responseJson("Plan: touch Sample.kt", 1_000_000L, 0L, 0L, cost = 0.0123)
            rawQueue += toolWrite("Sample.kt", "fun sample() = true\n", 1_000_000L, 0L, 0L, totalCost = 0.0234)
            rawQueue += responseJson("Done", 1_000_000L, 0L, 0L, cost = 0.0043)

            val runner = testRunner()
            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "fix/actual-usd-test",
                    prompt = "Edit Sample.kt",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            binding("planner", "openai/gpt-5.4-pro", provider = "openrouter"),
                            binding("implementer", "openai/gpt-5.4-pro", provider = "openrouter"),
                        ),
                    githubToken = "test-gh-token",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-actual-usd")
            runner.run(VpsJobContext(job, registry))

            val completion = JSONObject(job.events.last { it.terminal }.data)
            // Table estimate for 3M gpt-5.4-pro input tokens would be $45.00; actualUsd sum is 0.0400.
            assertEquals(0.04, completion.getDouble("estimatedUsd"), 1e-9)

            val firstReq = llm.takeRequest(1, TimeUnit.SECONDS)!!
            val firstReqBody = JSONObject(firstReq.body.readUtf8())
            assertTrue(firstReqBody.getJSONObject("usage").getBoolean("include"))
        }

    @Test
    fun jobTelemetryComputesNormalizedBedrockPriceAndKeepsZeroCostExemptions() =
        runBlocking {
            // 1) Normalized Bedrock ID (global.amazon.ergo-1.0-v1:0 -> 1.00 / 3.00 / 0.03)
            rawQueue += responseJson("Plan: edit Sample.kt", 1_000_000L, 0L, 500_000L)
            rawQueue += toolWrite("Sample.kt", "fun sample() = true\n", 0L, 1_000_000L, 0L)
            rawQueue += responseJson("Done", 0L, 0L, 0L)

            val runner = testRunner()
            val bedrockSpec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "fix/bedrock-pricing",
                    prompt = "Edit Sample.kt",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            binding("planner", "global.amazon.ergo-1.0-v1:0", provider = "aws_bedrock"),
                            binding("implementer", "global.amazon.ergo-1.0-v1:0", provider = "aws_bedrock"),
                        ),
                    githubToken = "test-gh-token",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(bedrockSpec, "job-bedrock-price")
            runner.run(VpsJobContext(job, registry))

            val completion = JSONObject(job.events.last { it.terminal }.data)
            // 500k fresh * 1.00 + 500k cached * 0.03 + 1M output * 3.00 = 0.50 + 0.015 + 3.00 = 3.515
            assertEquals(3.515, completion.getDouble("estimatedUsd"), 1e-6)

            // 2) Zero-cost exemptions remain $0
            assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://integrate.api.nvidia.com/v1"))
            assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://api.tokenlab.amd.com/v1"))
            assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://dashscope-intl.aliyuncs.com/compatible-mode/v1"))
            assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://openrouter.ai/api/v1", "qwen/qwen3-coder:free"))
            assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://api.example.com/v1", "qwen4-max"))
            assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://api.example.com/v1", "coarena/model"))
            assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://custom.example/v1", "meta/llama-3", "nvidia_nim"))
            assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://custom.example/v1", "DeepSeek-V4.1-Flash", "amd_tokenlab"))
            assertFalse(
                VpsWheelJobRunner.isZeroMarginalCostEndpoint(
                    "https://bedrock-mantle.us-east-1.api.aws/v1",
                    "amazon.ergo-1.0",
                    "aws_bedrock",
                ),
            )
        }

    private fun testRunner() =
        VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 8,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            // A turn of a million tokens fills the model's minute.
            pacingSleeper = { },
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
        provider: String,
    ) = VpsModelBinding(
        role = role,
        provider = provider,
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "test-api-key",
    )

    private fun responseJson(
        content: String,
        promptTokens: Long,
        completionTokens: Long,
        cachedTokens: Long,
        cost: Double? = null,
        totalCost: Double? = null,
    ): String {
        val usage =
            JSONObject()
                .put("prompt_tokens", promptTokens)
                .put("completion_tokens", completionTokens)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens))
        if (cost != null) usage.put("cost", cost)
        if (totalCost != null) usage.put("total_cost", totalCost)
        return JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content)),
                ),
            ).put("usage", usage)
            .toString()
    }

    private fun toolWrite(
        path: String,
        content: String,
        promptTokens: Long,
        completionTokens: Long,
        cachedTokens: Long,
        cost: Double? = null,
        totalCost: Double? = null,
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
        val usage =
            JSONObject()
                .put("prompt_tokens", promptTokens)
                .put("completion_tokens", completionTokens)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens))
        if (cost != null) usage.put("cost", cost)
        if (totalCost != null) usage.put("total_cost", totalCost)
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
            ).put("usage", usage)
            .toString()
    }
}
