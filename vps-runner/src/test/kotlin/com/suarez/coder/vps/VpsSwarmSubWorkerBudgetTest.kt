package com.suarez.coder.vps

import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.prompt.InMemorySecretMasker
import com.suarez.coder.swarm.SwarmSubtask
import com.suarez.coder.wheel.WheelGearAndThinkingController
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * P34a: swarm sub-workers must respect the job's budget cap. In the Dec 19 gate run job-70635da7f738 spent $1.27
 * against a $0.50 cap, all of it in three parallel swarm sub-workers that never checked the pre-call guard.
 */
class VpsSwarmSubWorkerBudgetTest {
    private lateinit var llm: MockWebServer
    private lateinit var tempRoot: File
    private val requests = CopyOnWriteArrayList<String>()
    private val testApiKey = "test-swarm-" + "budget-placeholder"

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-swarm-budget").toFile()
        requests.clear()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += JSONObject(request.body.readUtf8()).optString("model")
                    val body =
                        JSONObject()
                            .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", "bitti"))))
                            .put("usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 20))
                    return MockResponse().setResponseCode(200).setBody(body.toString())
                }
            }
        llm.start()
    }

    @After
    fun tearDown() {
        runCatching { llm.shutdown() }
        tempRoot.deleteRecursively()
    }

    private fun worker() =
        VpsModelBinding(
            role = "worker",
            provider = "azure",
            model = "deepseek.v3.2",
            baseUrl = llm.url("/v1").toString().trimEnd('/'),
            apiKey = testApiKey,
        )

    private fun spec(budget: Double) =
        VpsJobSpec(
            repo = "Suarez1907/Tessera",
            baseBranch = "main",
            newBranch = "feat/swarm-budget",
            prompt = "A.kt yaz",
            enableCriticReview = false,
            bindings = listOf(worker()),
            githubToken = "test" + "SwarmBudgetToken123",
            maxBudgetUsd = budget,
        )

    private fun run(
        flag: String?,
        spentUsd: Double,
        budget: Double = 0.50,
    ): Pair<VpsParallelSwarmRunner.SubWorkerOutcome, List<String>> =
        runBlocking {
            val dir = File(tempRoot, "sub-${System.nanoTime()}").apply { mkdirs() }
            val events = CopyOnWriteArrayList<String>()
            val subCtx =
                VpsParallelSwarmRunner.SubWorkerContext(
                    jobId = "job-swarm-budget",
                    spec = spec(budget),
                    subtask =
                        SwarmSubtask(
                            id = "a",
                            title = "A işi",
                            ownedPaths = listOf("core/A.kt"),
                            moduleScope = "core",
                            instructions = "A.kt yaz",
                            verifyCommand = "",
                        ),
                    sharedInterfaceContract = "",
                    subBranch = "feat/swarm-budget-part-1",
                    worktreeDir = dir,
                    tools = VpsLocalTools(dir, envProvider = { null }),
                    emit = { type, _ -> events += type },
                )
            val telemetry = VpsWheelJobRunner.JobTelemetry().apply { estimatedUsd = spentUsd }
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    retrySleeper = { },
                    envProvider = { key -> if (key == "TESSERA_PRE_CALL_BUDGET_GUARD") flag else null },
                )
            val w = worker()
            val outcome =
                runner.runSwarmSubWorkerLoop(
                    subCtx = subCtx,
                    roles = VpsWheelJobRunner.ResolvedRoles(inner = w, outer = w, architect = w),
                    watchdog = ExecutionWatchdog(clock = { System.currentTimeMillis() }),
                    gearCtl = WheelGearAndThinkingController(),
                    telemetry = telemetry,
                    jobStaticPrefix = "",
                    secretMasker = InMemorySecretMasker(),
                )
            outcome to events.toList()
        }

    @Test
    fun subWorkerStopsBeforeCallingTheModelWhenTheJobBudgetIsSpent() {
        val (outcome, events) = run(flag = "on", spentUsd = 0.50)
        assertFalse(outcome.success)
        assertTrue(outcome.error, outcome.error.contains("Bütçe koruması"))
        assertEquals("no LLM call may be sent past the cap", emptyList<String>(), requests.toList())
        assertTrue(events.contains("swarm_budget_stop"))
    }

    @Test
    fun subWorkerRunsWhileBudgetIsLeft() {
        val (outcome, _) = run(flag = "on", spentUsd = 0.01)
        assertTrue(outcome.error, outcome.success)
        assertEquals(listOf("deepseek.v3.2"), requests.toList())
    }

    @Test
    fun flagOffKeepsTheOldBehavior() {
        val (outcome, _) = run(flag = null, spentUsd = 0.50)
        assertTrue(outcome.error, outcome.success)
        assertEquals(1, requests.size)
    }

    @Test
    fun uncappedJobIsNeverBlocked() {
        val runner = VpsWheelJobRunner(workspacesRoot = tempRoot, envProvider = { "on" })
        val telemetry = VpsWheelJobRunner.JobTelemetry().apply { estimatedUsd = 99.0 }
        assertNull(runner.swarmSubWorkerBudgetBlock(spec(0.0), worker(), telemetry, emptyList()))
    }
}
