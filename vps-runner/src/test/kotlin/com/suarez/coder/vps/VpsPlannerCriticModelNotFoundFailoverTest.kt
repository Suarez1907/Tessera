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
 * A missing model (HTTP 404, `model_not_found`, or "Model not exist") must fail over to the next configured
 * model at once and put the missing model in a 15 minute cooldown. The job must not abort on that error.
 */
class VpsPlannerCriticModelNotFoundFailoverTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val requestedModels = CopyOnWriteArrayList<String>()

    // Non-secret placeholder, assembled at runtime so secret scanners do not match a literal key shape.
    private val testApiKey = "test-model-404-" + "placeholder-credential"

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-model-404-failover").toFile()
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
                            .setBody("""{"number":127,"html_url":"https://github.com/Suarez1907/Tessera/pull/127","draft":true}""")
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

    private fun modelNotFound(): MockResponse =
        MockResponse()
            .setResponseCode(404)
            .setBody("""{"error":{"code":"model_not_found","message":"The model does not exist or you do not have access to it."}}""")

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
            githubToken = "test" + "Model404Token123",
        )

    private fun eventsOfType(
        job: VpsJobRegistry.Job,
        type: String,
    ): List<JSONObject> = job.events.filter { it.type == type }.map { JSONObject(it.data) }

    @Test
    fun planner404ModelNotFoundFailsOverImmediatelyAndJobCompletes() =
        runBlocking {
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-missing" -> modelNotFound()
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
                                binding("planner", "planner-missing"),
                                binding("implementer", "worker-model"),
                                binding("architect", "architect-backup"),
                            ),
                        enableCriticReview = false,
                        branch = "fix/model-404-planner",
                    ),
                    "job-model-404-planner",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertEquals("missing model must be tried exactly once", 1, requestedModels.count { it == "planner-missing" })
            assertTrue("architect-backup must serve the plan: $requestedModels", "architect-backup" in requestedModels)

            val routed = eventsOfType(job, "model_budget_routed").filter { it.optString("reason") == "instant_failover_model_unavailable" }
            assertEquals("expected one model-unavailable failover event", 1, routed.size)
            assertEquals("planner", routed[0].getString("role"))
            assertEquals("planner-missing", routed[0].getString("fromModel"))
            assertEquals("architect-backup", routed[0].getString("toModel"))
            val cooldownMs = routed[0].getLong("cooldownMs")
            assertTrue("missing model must cool down for about 15 minutes, was $cooldownMs ms", cooldownMs in 899_000L..900_000L)

            assertTrue("job must not abort with an LLM 404 error", job.events.none { it.type == "error" && it.data.contains("LLM HTTP 404") })
            assertTrue("API key must never leak in SSE", job.events.none { it.data.contains(testApiKey) })
        }

    @Test
    fun planner400ModelNotExistBodyFailsOverImmediately() =
        runBlocking {
            // Some providers answer a missing model with 400 and "Model not exist"; the body, not the status, marks it.
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-missing" -> {
                                MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Model not exist"}}""")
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
                                binding("planner", "planner-missing"),
                                binding("implementer", "worker-model"),
                                binding("architect", "architect-backup"),
                            ),
                        enableCriticReview = false,
                        branch = "fix/model-not-exist-planner",
                    ),
                    "job-model-not-exist-planner",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            val routed = eventsOfType(job, "model_budget_routed").filter { it.optString("reason") == "instant_failover_model_unavailable" }
            assertEquals(1, routed.size)
            assertEquals("planner-missing", routed[0].getString("fromModel"))
            assertEquals("architect-backup", routed[0].getString("toModel"))
            assertTrue("job must not abort on a 400 model error", job.events.none { it.type == "error" })
        }

    @Test
    fun missingModelCooldownKeepsLaterPlannerCallsOffIt() =
        runBlocking {
            // The inner planner runs again after a worker 403. The 404 model is cooling down, so it must not be retried.
            val plannerMissingCalls = AtomicInteger(0)
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-missing" -> {
                                plannerMissingCalls.incrementAndGet()
                                modelNotFound()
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
                                binding("planner", "planner-missing"),
                                binding("implementer", "worker-broken"),
                                binding("architect", "architect-backup"),
                            ),
                        enableCriticReview = false,
                        branch = "fix/model-404-cooldown",
                    ),
                    "job-model-404-cooldown",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertTrue("architect-backup must serve the inner planner turn", "architect-backup" in requestedModels)
            assertEquals(
                "missing planner model must be tried once; later calls skip it during cooldown: $requestedModels",
                1,
                plannerMissingCalls.get(),
            )
        }

    @Test
    fun critic404ModelNotFoundFailsOverToEscalationAndPassesReview() =
        runBlocking {
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-model" -> MockResponse().setResponseCode(200).setBody(chatJson("Plan: write Hello.kt"))
                            "worker-model" -> MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                            "critic-missing" -> modelNotFound()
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
                                binding("critic", "critic-missing"),
                                binding("escalation", "critic-escalation"),
                            ),
                        enableCriticReview = true,
                        branch = "fix/model-404-critic",
                    ),
                    "job-model-404-critic",
                )
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertTrue("critic-missing should be tried first: $requestedModels", "critic-missing" in requestedModels)
            assertTrue("critic-escalation should serve the review: $requestedModels", "critic-escalation" in requestedModels)

            val routed = eventsOfType(job, "model_budget_routed").filter { it.optString("role") == "critic" }
            assertEquals("expected one critic model-unavailable failover event", 1, routed.size)
            assertEquals("instant_failover_model_unavailable", routed[0].getString("reason"))
            assertEquals("critic-missing", routed[0].getString("fromModel"))
            assertEquals("critic-escalation", routed[0].getString("toModel"))

            val criticEvents = eventsOfType(job, "critic_review")
            assertTrue("critic must PASS via failover: $criticEvents", criticEvents.any { it.optString("status") == "PASS" })
            assertFalse("no degraded critic after failover", criticEvents.any { it.optString("status") == "UNAVAILABLE_DEGRADED" })
        }
}
