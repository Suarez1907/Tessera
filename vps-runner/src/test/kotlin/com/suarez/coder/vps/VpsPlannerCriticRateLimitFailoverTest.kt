package com.suarez.coder.vps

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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * P13a regression suite: HTTP 429, 5xx, and quota failures on Planner and Critic must fail over to the next
 * healthy model in the configured chain instead of aborting the job. Before this change only the Worker
 * (and stall/timeout failures) had that behavior.
 */
class VpsPlannerCriticRateLimitFailoverTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val requestedModels = CopyOnWriteArrayList<String>()

    // Non-secret placeholder, assembled at runtime so secret scanners do not match a literal key shape.
    private val testApiKey = "test-p13a-" + "placeholder-credential"

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-p13a-429-failover").toFile()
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
                            .setBody("""{"number":126,"html_url":"https://github.com/Suarez1907/Tessera/pull/126","draft":true}""")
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

    private fun binding(
        role: String,
        model: String,
    ): VpsModelBinding =
        VpsModelBinding(
            role = role,
            provider = "test-$model",
            model = model,
            baseUrl = llm.url("/v1").toString().trimEnd('/'),
            apiKey = testApiKey,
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

    private fun criticPassJson(): String =
        JSONObject()
            .put("verdict", "PASS")
            .put("summary", "Clean diff; no blocking findings.")
            .put("findings", JSONArray())
            .toString()

    private fun rateLimited(): MockResponse =
        MockResponse()
            .setResponseCode(429)
            .setHeader("Retry-After", "1")
            .setBody("""{"error":{"code":"RateLimitReached","message":"Rate limit is exceeded. Try again in 1 seconds."}}""")

    private fun buildRunner(): VpsWheelJobRunner =
        VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 6,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            watchdogHardStopMs = 3_600_000L,
            retrySleeper = { /* no wall-clock sleep in unit tests */ },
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

    private fun spec(
        bindings: List<VpsModelBinding>,
        enableCriticReview: Boolean,
        branch: String,
    ): VpsJobSpec =
        VpsJobSpec(
            repo = "Suarez1907/Tessera",
            baseBranch = "main",
            newBranch = branch,
            prompt = "Create the hello source file and verify it",
            enableCriticReview = enableCriticReview,
            autoRebase = false,
            waitForCi = false,
            bindings = bindings,
            githubToken = "test" + "P13aRateLimitToken123",
        )

    private fun eventsOfType(
        job: VpsJobRegistry.Job,
        type: String,
    ): List<JSONObject> = job.events.filter { it.type == type }.map { JSONObject(it.data) }

    @Test
    fun planner429FailsOverToArchitectFallbackAndJobCompletes() =
        runBlocking {
            // No escalation tier: before P13a the Planner 429 had no failover candidate and aborted the job.
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-limited" -> rateLimited()
                            "architect-backup" -> MockResponse().setResponseCode(200).setBody(chatJson("Plan: write Hello.kt cleanly."))
                            else -> MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                        }
                    }
                }
            llm.start()

            val registry = VpsJobRegistry()
            val job =
                registry.create(
                    spec(
                        bindings =
                            listOf(
                                binding("planner", "planner-limited"),
                                binding("implementer", "worker-model"),
                                binding("architect", "architect-backup"),
                            ),
                        enableCriticReview = false,
                        branch = "feat/p13a-planner-429",
                    ),
                    "job-p13a-planner-429",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertEquals("planner-limited", requestedModels.first())
            assertTrue("architect-backup must serve the plan after the 429: $requestedModels", "architect-backup" in requestedModels)

            val routed = eventsOfType(job, "model_budget_routed").filter { it.optString("reason") == "instant_failover_429" }
            assertEquals("expected one 429 failover event: ${job.events.map { it.type }}", 1, routed.size)
            assertEquals("planner", routed[0].getString("role"))
            assertEquals("planner-limited", routed[0].getString("fromModel"))
            assertEquals("architect-backup", routed[0].getString("toModel"))
            assertTrue("failover event must report the cooldown on the 429 model", routed[0].getLong("cooldownMs") > 0L)
            assertTrue(routed[0].getString("message").isNotBlank())

            assertTrue("job must not abort with an LLM error", job.events.none { it.type == "error" && it.data.contains("LLM HTTP 429") })
            assertTrue("API key must never leak in SSE", job.events.none { it.data.contains(testApiKey) })
        }

    @Test
    fun planner429CooldownKeepsLaterPlannerCallsOffTheLimitedModel() =
        runBlocking {
            // Planner runs once, then the mid-job inner planner runs after a worker 403. The limited model is in
            // cooldown from the first 429, so the second call must go straight to the architect fallback.
            val plannerLimitedCalls = AtomicInteger(0)
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-limited" -> {
                                plannerLimitedCalls.incrementAndGet()
                                rateLimited()
                            }

                            "architect-backup" -> {
                                MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                            }

                            "worker-broken" -> {
                                MockResponse().setResponseCode(403).setBody("""{"error":"forbidden"}""")
                            }

                            else -> {
                                MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                            }
                        }
                    }
                }
            llm.start()

            val registry = VpsJobRegistry()
            val job =
                registry.create(
                    spec(
                        bindings =
                            listOf(
                                binding("planner", "planner-limited"),
                                binding("implementer", "worker-broken"),
                                binding("architect", "architect-backup"),
                            ),
                        enableCriticReview = false,
                        branch = "feat/p13a-planner-cooldown",
                    ),
                    "job-p13a-planner-cooldown",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertTrue("architect-backup must serve the inner planner turn", "architect-backup" in requestedModels)
            // B5: the first call makes two planner requests (the 429, then one retry after Retry-After 1). Later calls skip it.
            assertEquals(
                "limited planner must be tried twice in the first call, then skipped during cooldown: $requestedModels",
                2,
                plannerLimitedCalls.get(),
            )
        }

    @Test
    fun planner403QuotaExhaustionFailsOverToArchitectFallback() =
        runBlocking {
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-quota" -> {
                                MockResponse()
                                    .setResponseCode(403)
                                    .setBody("""{"error":{"code":"insufficient_quota","message":"You exceeded your current quota"}}""")
                            }

                            "architect-backup" -> {
                                MockResponse().setResponseCode(200).setBody(chatJson("Plan: write Hello.kt."))
                            }

                            else -> {
                                MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                            }
                        }
                    }
                }
            llm.start()

            val registry = VpsJobRegistry()
            val job =
                registry.create(
                    spec(
                        bindings =
                            listOf(
                                binding("planner", "planner-quota"),
                                binding("implementer", "worker-model"),
                                binding("architect", "architect-backup"),
                            ),
                        enableCriticReview = false,
                        branch = "feat/p13a-planner-quota",
                    ),
                    "job-p13a-planner-quota",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            val routed = eventsOfType(job, "model_budget_routed")
            assertEquals(1, routed.size)
            assertEquals("planner-quota", routed[0].getString("fromModel"))
            assertEquals("architect-backup", routed[0].getString("toModel"))
        }

    @Test
    fun critic429FailsOverToEscalationModelAndPassesReviewWithoutDegrading() =
        runBlocking {
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-model" -> MockResponse().setResponseCode(200).setBody(chatJson("Plan: write Hello.kt"))
                            "worker-model" -> MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                            "critic-limited" -> rateLimited()
                            "critic-escalation" -> MockResponse().setResponseCode(200).setBody(chatJson(criticPassJson()))
                            else -> MockResponse().setResponseCode(200).setBody(chatJson(criticPassJson()))
                        }
                    }
                }
            llm.start()

            val registry = VpsJobRegistry()
            val job =
                registry.create(
                    spec(
                        bindings =
                            listOf(
                                binding("planner", "planner-model"),
                                binding("implementer", "worker-model"),
                                binding("critic", "critic-limited"),
                                binding("escalation", "critic-escalation"),
                            ),
                        enableCriticReview = true,
                        branch = "feat/p13a-critic-429",
                    ),
                    "job-p13a-critic-429",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertTrue("critic-limited should be tried first: $requestedModels", requestedModels.contains("critic-limited"))
            assertTrue("critic-escalation should serve the review: $requestedModels", "critic-escalation" in requestedModels)

            val routed = eventsOfType(job, "model_budget_routed").filter { it.optString("role") == "critic" }
            assertEquals("expected one critic 429 failover event", 1, routed.size)
            assertEquals("instant_failover_429", routed[0].getString("reason"))
            assertEquals("critic-limited", routed[0].getString("fromModel"))
            assertEquals("critic-escalation", routed[0].getString("toModel"))

            val criticEvents = eventsOfType(job, "critic_review")
            assertTrue("critic must PASS via failover: $criticEvents", criticEvents.any { it.optString("status") == "PASS" })
            assertFalse("no degraded critic after failover", criticEvents.any { it.optString("status") == "UNAVAILABLE_DEGRADED" })
            assertFalse(
                "the in-call failover must answer before the critic retry path",
                criticEvents.any { it.optString("status") == "RETRYING" },
            )
        }
}
