package com.suarez.coder.vps

import com.suarez.coder.cost.FreePoolEndpoint
import com.suarez.coder.cost.FreeTierPoolRouter
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * P25a regression suite: a Free Tier planner that hits HTTP 429 (`model_concurrency_rate_limit_exceeded`) must fail over
 * to another pool endpoint or the worker binding, and the 429'd endpoint must go on cooldown in the free-tier router.
 */
class VpsFreeTierPlannerFailoverTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val requestedModels = CopyOnWriteArrayList<String>()

    // Non-secret placeholder, assembled at runtime so secret scanners do not match a literal key shape.
    private val testApiKey = "test-p25a-" + "placeholder-credential"

    private val gemma = "Gemma-4-31B-IT"
    private val qwen = "Qwen4-35B-A3B"

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-p25a-free-failover").toFile()
        requestedModels.clear()
        llm = MockWebServer()
        github = MockWebServer()
        github.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.method == "GET") {
                        MockResponse().setResponseCode(200).setBody("[]")
                    } else {
                        MockResponse()
                            .setResponseCode(201)
                            .setBody("""{"number":125,"html_url":"https://github.com/Suarez1907/Tessera/pull/125","draft":true}""")
                    }
            }
        github.start()
    }

    @After
    fun tearDown() {
        runCatching { llm.shutdown() }
        runCatching { github.shutdown() }
        tempRoot.deleteRecursively()
    }

    private fun endpointUrl(): String = llm.url("/v1").toString().trimEnd('/')

    private fun binding(
        role: String,
        model: String,
    ): VpsModelBinding =
        VpsModelBinding(
            role = role,
            provider = "test-$model",
            model = model,
            baseUrl = endpointUrl(),
            apiKey = testApiKey,
        )

    private fun poolEndpoint(
        id: String,
        provider: String,
        model: String,
    ): VpsFreePoolEndpoint =
        VpsFreePoolEndpoint(
            id = id,
            label = model,
            provider = provider,
            model = model,
            baseUrl = endpointUrl(),
            apiKey = testApiKey,
            // P2-5: Gemini and Qwen endpoints are used in free mode only after the user verifies the key is free-tier.
            verifiedFreeTier = true,
        )

    private fun chatJson(content: String): String =
        JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
            .put("usage", JSONObject().put("prompt_tokens", 200).put("completion_tokens", 50))
            .toString()

    private fun workerWriteDoneJson(): String =
        JSONObject()
            .put("summary", "implemented Hello.kt")
            .put("done", true)
            .put(
                "actions",
                JSONArray().put(
                    JSONObject()
                        .put("tool", "write_file")
                        .put("path", "Hello.kt")
                        .put("content", "package demo\nfun hello() = \"ok\"\n"),
                ),
            ).toString()

    private fun capacityLimited(): MockResponse =
        MockResponse()
            .setResponseCode(429)
            .setBody(
                """{"error":{"message":"Model '$gemma' is at capacity; please retry later or use another model",""" +
                    """"type":"rate_limit_error","code":"model_concurrency_rate_limit_exceeded"}}""",
            )

    private fun buildRunner(): VpsWheelJobRunner =
        VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 6,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            watchdogHardStopMs = 3_600_000L,
            retrySleeper = { /* no wall-clock sleep in unit tests */ },
            pacingSleeper = { },
            toolsFactory = { _, dir ->
                dir.mkdirs()
                defaultTools(dir)
            },
        )

    private fun defaultTools(dir: File): VpsLocalTools =
        VpsLocalTools(
            root = dir,
            commandRunner =
                VpsLocalTools.CommandRunner { args, _ ->
                    val out =
                        when {
                            args.contains("--porcelain") -> ""
                            args.getOrNull(1) == "diff" && args.contains("--name-only") -> "Hello.kt\u0000"
                            args.contains("--count") -> "0\n"
                            args.contains("rev-parse") -> "0123456789abcdef\n"
                            args.contains("diff") -> "diff --git a/Hello.kt b/Hello.kt\n+fun hello() = \"ok\"\n"
                            else -> ""
                        }
                    VpsLocalTools.CommandResult(0, out)
                },
            gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
            toolLookup = { false },
        )

    private fun freeSpec(
        pool: List<VpsFreePoolEndpoint>,
        branch: String,
    ): VpsJobSpec =
        VpsJobSpec(
            repo = "Suarez1907/Tessera",
            baseBranch = "main",
            newBranch = branch,
            prompt = "Create the hello source file and verify it",
            enableCriticReview = false,
            autoRebase = false,
            waitForCi = false,
            freeTierMode = true,
            freeTierPool = pool,
            githubToken = "test" + "P25aFreeTierToken123",
        )

    private fun eventsOfType(
        job: VpsJobRegistry.Job,
        type: String,
    ): List<JSONObject> = job.events.filter { it.type == type }.map { JSONObject(it.data) }

    @Test
    fun freeTierPlanner429FailsOverToPoolEndpointAndCoolsTheLimitedOne() =
        runBlocking {
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            gemma -> capacityLimited()
                            qwen ->
                                MockResponse().setResponseCode(200).setBody(
                                    chatJson(
                                        if (requestedModels.count { it == qwen } == 1) {
                                            "Plan: write Hello.kt cleanly."
                                        } else {
                                            workerWriteDoneJson()
                                        },
                                    ),
                                )
                            else -> MockResponse().setResponseCode(404).setBody("""{"error":"unknown model $model"}""")
                        }
                    }
                }
            llm.start()

            val registry = VpsJobRegistry()
            val job =
                registry.create(
                    freeSpec(
                        pool =
                            listOf(
                                poolEndpoint("nim-gemma", provider = "NVIDIA_NIM", model = gemma),
                                poolEndpoint("qwen", provider = "QWEN", model = qwen),
                            ),
                        branch = "feat/p25a-free-planner-429",
                    ),
                    "job-p25a-free-planner-429",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("job must complete, not abort on the planner 429: ${job.events.map { it.type }}", "completed", job.status)
            assertEquals("the planner must try the pool's first endpoint first: $requestedModels", gemma, requestedModels.first())
            assertTrue("the pool's other endpoint must serve the planner: $requestedModels", qwen in requestedModels)

            val routed = eventsOfType(job, "model_budget_routed").filter { it.optString("role") == "planner" }
            assertEquals("expected one planner 429 failover event: $routed", 1, routed.size)
            assertEquals("instant_failover_429", routed[0].getString("reason"))
            assertEquals(gemma, routed[0].getString("fromModel"))
            assertEquals(qwen, routed[0].getString("toModel"))
            assertTrue("failover event must report the cooldown on the 429'd model", routed[0].getLong("cooldownMs") > 0L)

            // The router cooldown on Gemma must move the Worker off Gemma too, not only the planner call.
            val rotations = eventsOfType(job, "free_tier_rotate")
            assertTrue(
                "worker must rotate off the cooled endpoint: ${rotations.map { it.optString("active") }}",
                rotations.any { it.optString("active") == "qwen" },
            )
            assertTrue("no LLM HTTP 429 may abort the job", job.events.none { it.type == "error" && it.data.contains("LLM HTTP 429") })
            assertTrue("API key must never leak in SSE", job.events.none { it.data.contains(testApiKey) })
        }

    @Test
    fun degradedCriticAfterCapacity429KeepsJobCompletedWithRateLimitedReason() =
        runBlocking {
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val body = JSONObject(request.body.readUtf8())
                        val model = body.optString("model")
                        requestedModels += model
                        // Every critic request (any model in its failover chain) hits the capacity limit.
                        val system = body.optJSONArray("messages")?.optJSONObject(0)?.optString("content").orEmpty()
                        if (system.contains(VpsAdversarialReviewer.SYSTEM_PROMPT.take(80))) return capacityLimited()
                        return when (model) {
                            "planner-model" -> MockResponse().setResponseCode(200).setBody(chatJson("Plan: write Hello.kt"))
                            "worker-model" -> MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                            else -> MockResponse().setResponseCode(404).setBody("""{"error":"unknown model $model"}""")
                        }
                    }
                }
            llm.start()

            val registry = VpsJobRegistry()
            val job =
                registry.create(
                    VpsJobSpec(
                        repo = "Suarez1907/Tessera",
                        baseBranch = "main",
                        newBranch = "feat/p25a-critic-degraded",
                        prompt = "Create the hello source file and verify it",
                        enableCriticReview = true,
                        autoRebase = false,
                        waitForCi = false,
                        bindings =
                            listOf(
                                binding("planner", "planner-model"),
                                binding("implementer", "worker-model"),
                                binding("critic", "critic-limited"),
                                binding("escalation", "critic-escalation"),
                            ),
                        githubToken = "test" + "P25aCriticToken123",
                    ),
                    "job-p25a-critic-degraded",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("a capacity-limited critic must not abort the job: ${job.events.map { it.type }}", "completed", job.status)
            val degraded = eventsOfType(job, "critic_review").filter { it.optString("status") == "UNAVAILABLE_DEGRADED" }
            assertEquals("expected one degraded critic event: $degraded", 1, degraded.size)
            assertEquals("rate_limited: ${degraded[0]}", "rate_limited", degraded[0].getString("reason"))
            assertEquals(false, degraded[0].getBoolean("allowAutoMerge"))
        }

    @Test
    fun freeTierPlannerChainHoldsOtherPoolEndpointsThenWorkerBinding() {
        val dir = Files.createTempDirectory("vps-p25a-chain").toFile()
        try {
            val router =
                FreeTierPoolRouter(
                    listOf(
                        FreePoolEndpoint("nim-gemma", "Gemma", "NVIDIA_NIM", gemma, "https://nim.example/v1", apiKey = testApiKey),
                        FreePoolEndpoint("qwen", "Qwen", "QWEN", qwen, "https://qwen.example/v1", apiKey = testApiKey, verifiedFreeTier = true),
                        FreePoolEndpoint("gemini", "Gemini", "GEMINI", "gemini-2.5-flash", "https://gem.example/v1", apiKey = testApiKey, verifiedFreeTier = true),
                    ),
                )
            val (inner, worker) =
                with(VpsWheelJobRunner) {
                    router.rotationOrder()[0].toFreeBinding("planner") to
                        VpsModelBinding(
                            role = "worker",
                            provider = "test-worker",
                            model = "worker-model",
                            baseUrl = "https://worker.example/v1",
                            apiKey = testApiKey,
                        )
                }
            val roles = VpsWheelJobRunner.ResolvedRoles(inner = inner, outer = worker, architect = inner)
            val chain = VpsWheelJobRunner(workspacesRoot = dir).freeTierFailoverCandidates(router, roles, inner)

            assertEquals(
                "other pool endpoints in router order, then the worker binding, never the primary: ${chain.map { it.model }}",
                listOf(qwen, "gemini-2.5-flash", "worker-model"),
                chain.map { it.model },
            )
        } finally {
            dir.deleteRecursively()
        }
    }


    /**
     * Free-tier rotation must send the same body shape as a normal turn. The rotated OpenRouter worker request has to
     * keep `usage.include`, which the old hand-built rotation body dropped.
     */
    @Test
    fun freeTierRotationToOpenRouterKeepsUsageAccountingInWorkerBody() =
        runBlocking {
            // OPENROUTER pool entries are accepted only for ":free" models.
            val orQwen = "$qwen:free"
            val rotatedWorkerBodies = CopyOnWriteArrayList<JSONObject>()
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val body = JSONObject(request.body.readUtf8())
                        val model = body.optString("model")
                        requestedModels += model
                        return when (model) {
                            gemma -> capacityLimited()
                            orQwen -> {
                                if (body.has("tools")) {
                                    rotatedWorkerBodies += body
                                    MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                                } else {
                                    MockResponse().setResponseCode(200).setBody(chatJson("Plan: write Hello.kt cleanly."))
                                }
                            }
                            else -> MockResponse().setResponseCode(404).setBody("""{"error":"unknown model $model"}""")
                        }
                    }
                }
            llm.start()

            val registry = VpsJobRegistry()
            val job =
                registry.create(
                    freeSpec(
                        pool =
                            listOf(
                                poolEndpoint("nim-gemma", provider = "NVIDIA_NIM", model = gemma),
                                poolEndpoint("or-qwen", provider = "OPENROUTER", model = orQwen),
                            ),
                        branch = "feat/p38-rotation-payload",
                    ),
                    "job-p38-rotation-payload",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("job must complete: ${job.events.map { it.type }}", "completed", job.status)
            assertTrue("worker must send at least one rotated request with tools", rotatedWorkerBodies.isNotEmpty())
            for (body in rotatedWorkerBodies) {
                assertTrue(
                    "rotated OpenRouter body must keep usage.include: $body",
                    body.optJSONObject("usage")?.optBoolean("include") == true,
                )
            }
        }
}
