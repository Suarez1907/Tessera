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

/** Complexity-aware routing end to end: which model serves each worker turn, and what the job emits. */
class VpsComplexityRoutingTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val models = CopyOnWriteArrayList<String>()
    private val writtenPaths = CopyOnWriteArrayList<String>()
    private val gradleCalls = AtomicInteger(0)
    private val turn = AtomicInteger(0)

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-complexity").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = JSONObject(request.body.readUtf8())
                    models += body.optString("model")
                    val n = turn.incrementAndGet()
                    val content =
                        JSONObject()
                            .put("summary", "tur $n")
                            .put("done", true)
                            .put(
                                "actions",
                                JSONArray().put(
                                    JSONObject()
                                        .put("tool", "write_file")
                                        .put("path", "Hello.kt")
                                        .put("content", "package demo\nfun hello() = \"$n\"\n"),
                                ),
                            ).toString()
                    writtenPaths += FakeWorkerChanges.writtenPaths(content)
                    val reply =
                        JSONObject().put(
                            "choices",
                            JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))),
                        )
                    return MockResponse().setResponseCode(200).setBody(reply.toString())
                }
            }
        llm.start()
        github = MockWebServer()
        github.enqueue(
            MockResponse().setResponseCode(201).setBody("""{"number":9,"html_url":"https://github.com/o/r/pull/9","draft":true}"""),
        )
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    private fun binding(
        role: String,
        model: String,
        locked: Boolean = false,
    ) = VpsModelBinding(
        role = role,
        provider = "test",
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "sk-test-key-123456",
        locked = locked,
    )

    private fun run(
        prompt: String,
        bindings: List<VpsModelBinding>,
        failuresBeforeGreen: Int = 0,
        routing: Boolean = true,
        tier: com.suarez.coder.vps.routing.TaskComplexity? = null,
    ): VpsJobRegistry.Job =
        runBlocking {
            val fail = VpsLocalTools.GradleResult(1, "e: Hello.kt:2: unresolved reference: world\nFAILURE: Build failed")
            val tools = { dir: File ->
                VpsLocalTools(
                    root = dir,
                    commandRunner = VpsLocalTools.CommandRunner { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                    gradleRunner = { _: String ->
                        if (gradleCalls.getAndIncrement() < failuresBeforeGreen) fail else VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )
            }
            val spec =
                VpsJobSpec(
                    repo = "o/r",
                    baseBranch = "main",
                    newBranch = "feat/complexity",
                    prompt = prompt,
                    enableCriticReview = false,
                    autoRebase = false,
                    waitForCi = false,
                    bindings = bindings,
                    githubToken = "ghp_" + "ComplexityFakeToken1234567890",
                    cascadeAfterFailures = 2,
                    complexityRouting = routing,
                    complexityTier = tier,
                )
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 12,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir -> tools(dir) },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-complexity")
            runner.run(VpsJobContext(job, registry))
            job
        }

    private fun routeEvents(job: VpsJobRegistry.Job): List<JSONObject> =
        job.events.filter { it.type == "complexity_route" }.map { JSONObject(it.data) }

    private fun standardBindings() =
        listOf(
            binding("planner", "planner-model"),
            binding("worker", "worker-model"),
            binding("economy", "economy-model"),
            binding("escalation", "strong-model"),
        )

    @Test
    fun trivialStepRunsOnTheEconomyModelWhenOptedIn() {
        val job = run("Rename the Hello greeting constant", standardBindings())
        val route = routeEvents(job)
        assertTrue("route event emitted: ${job.events.map { it.type }}", route.isNotEmpty())
        assertTrue(route.first().getBoolean("routed"))
        assertEquals("TRIVIAL_MECHANICAL", route.first().getString("tier"))
        assertEquals("economy-model", route.first().getString("selectedModel"))
        assertTrue("economy model served the worker step: $models", "economy-model" in models)
        assertFalse("worker model never served a trivial step: $models", "worker-model" in models)
        assertTrue(job.events.none { it.data.contains("sk-test-key-123456") })
    }

    @Test
    fun routingStaysOffByDefault() {
        val job = run("Rename the Hello greeting constant", standardBindings(), routing = false)
        assertTrue(routeEvents(job).isEmpty())
        assertTrue("worker model used: $models", "worker-model" in models)
        assertFalse("economy never used: $models", "economy-model" in models)
    }

    @Test
    fun lockedWorkerIsRespectedEvenWhenOptedIn() {
        val bindings =
            listOf(
                binding("planner", "planner-model"),
                binding("worker", "worker-model", locked = true),
                binding("economy", "economy-model"),
            )
        val job = run("Rename the Hello greeting constant", bindings)
        val route = routeEvents(job)
        assertTrue(route.isNotEmpty())
        assertFalse(route.first().getBoolean("routed"))
        assertEquals("pinned_worker", route.first().getString("skipReason"))
        assertFalse("economy never used: $models", "economy-model" in models)
        assertTrue("worker model used: $models", "worker-model" in models)
    }

    @Test
    fun standardFeatureStepKeepsTheWorkerModel() {
        val job = run("Add a settings screen that lists saved profiles", standardBindings())
        val route = routeEvents(job)
        assertTrue(route.isNotEmpty())
        assertEquals("STANDARD_FEATURE", route.first().getString("tier"))
        assertEquals("not_trivial", route.first().getString("skipReason"))
        assertFalse("economy never used: $models", "economy-model" in models)
    }

    @Test
    fun missingEconomyBindingKeepsTheWorker() {
        val bindings = listOf(binding("planner", "planner-model"), binding("worker", "worker-model"))
        val job = run("Rename the Hello greeting constant", bindings)
        assertEquals("no_economy_binding", routeEvents(job).first().getString("skipReason"))
        assertTrue("worker model used: $models", "worker-model" in models)
    }

    @Test
    fun clientForcedTierIsReportedInTelemetry() {
        val job =
            run(
                "Add a settings screen that lists saved profiles",
                standardBindings(),
                tier = com.suarez.coder.vps.routing.TaskComplexity.TRIVIAL_MECHANICAL,
            )
        val first = routeEvents(job).first()
        assertTrue(first.getBoolean("routed"))
        assertTrue(first.getJSONArray("reasons").getString(0).startsWith("override=TRIVIAL_MECHANICAL"))
        assertEquals("economy-model", first.getString("selectedModel"))
    }

    @Test
    fun cascadeEscalationNeverRoutesBackDownToEconomy() {
        // Failing verification: step 1 is trivial and routes to economy. After the first failure the step is no longer
        // trivial, and after the second the cascade moves the worker up to the escalation tier. Economy stays unused after that.
        val job = run("Rename the Hello greeting constant", standardBindings(), failuresBeforeGreen = 3)
        val escalations = job.events.filter { it.type == "cascade_escalate" }
        assertEquals("cascade escalated once: ${escalations.size}", 1, escalations.size)
        val firstStrong = models.indexOf("strong-model")
        assertTrue("strong model used: $models", firstStrong > 0)
        assertFalse("economy never runs after escalation: $models", "economy-model" in models.subList(firstStrong, models.size))
        val afterCascade = routeEvents(job).filter { it.getBoolean("escalated") }
        assertTrue(afterCascade.isNotEmpty())
        assertTrue(afterCascade.none { it.getBoolean("routed") })
    }
}
