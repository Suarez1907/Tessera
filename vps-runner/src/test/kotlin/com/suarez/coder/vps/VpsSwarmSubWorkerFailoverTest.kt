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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Swarm sub-worker LLM calls use the same 429 failover chain as the main worker. Before this, a 429 on a branch
 * model had no backup candidates, so the subtask failed at once and the job fell into swarm_fallback.
 */
class VpsSwarmSubWorkerFailoverTest {
    private lateinit var llm: MockWebServer
    private lateinit var tempRoot: File
    private val requestedModels = CopyOnWriteArrayList<String>()

    // Non-secret placeholder assembled at runtime so secret scanners do not match a literal key shape.
    private val testApiKey = "test-swarm-" + "placeholder-credential"

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-swarm-429").toFile()
        requestedModels.clear()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val model = JSONObject(request.body.readUtf8()).optString("model")
                    requestedModels += model
                    return if (model == "primary-worker") {
                        MockResponse()
                            .setResponseCode(429)
                            .setHeader("Retry-After", "1")
                            .setBody("""{"error":{"code":"RateLimitReached","message":"Rate limit is exceeded."}}""")
                    } else {
                        MockResponse().setResponseCode(200).setBody(chatJson("A.kt yazıldı"))
                    }
                }
            }
        llm.start()
    }

    @After
    fun tearDown() {
        runCatching { llm.shutdown() }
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
            .put("usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 20))
            .toString()

    @Test
    fun subWorker429FailsOverToBackupModelInsteadOfKillingTheSubtask() =
        runBlocking {
            val dir = File(tempRoot, "sub-a").apply { mkdirs() }
            val events = CopyOnWriteArrayList<Pair<String, JSONObject>>()
            val primary = binding("worker", "primary-worker")
            val backup = binding("planner", "backup-planner")
            val roles = VpsWheelJobRunner.ResolvedRoles(inner = backup, outer = primary, architect = backup)
            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/swarm-429",
                    prompt = "A.kt yaz",
                    enableCriticReview = false,
                    bindings = listOf(primary, backup),
                    githubToken = "test" + "SwarmRateLimitToken123",
                )
            val subCtx =
                VpsParallelSwarmRunner.SubWorkerContext(
                    jobId = "job-swarm-429",
                    spec = spec,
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
                    subBranch = "feat/swarm-429-part-1",
                    worktreeDir = dir,
                    tools = VpsLocalTools(dir, envProvider = { null }),
                    emit = { type, payload -> events += type to payload },
                )
            val outcome =
                VpsWheelJobRunner(workspacesRoot = tempRoot, retrySleeper = { /* no wall-clock sleep */ }).runSwarmSubWorkerLoop(
                    subCtx = subCtx,
                    roles = roles,
                    watchdog = ExecutionWatchdog(clock = { System.currentTimeMillis() }),
                    gearCtl = WheelGearAndThinkingController(),
                    telemetry = VpsWheelJobRunner.JobTelemetry(),
                    jobStaticPrefix = "",
                    secretMasker = InMemorySecretMasker(),
                )

            assertTrue("alt görev 429'da düştü: ${outcome.error}", outcome.success)
            assertEquals("backup-planner", outcome.assignedModel)
            // B5: Retry-After 1 is waited out once, so the primary is asked a second time before the backup takes the turn.
            assertEquals(listOf("primary-worker", "primary-worker", "backup-planner"), requestedModels.toList())
            val routed = events.filter { it.first == "model_budget_routed" }.map { it.second }
            assertTrue("429 yedek modele yönlendirilmedi: $events", routed.any { it.optString("toModel") == "backup-planner" })
            assertTrue(routed.any { it.optString("reason") == "instant_failover_429" })
        }

    @Test
    fun swarmSubWorkerFailoverChainExcludesPrimaryAndKeepsMainWorkerOrder() {
        val primary = VpsModelBinding(role = "worker", provider = "p", model = "primary-worker", baseUrl = "https://a.example/v1", apiKey = "k")
        val inner = VpsModelBinding(role = "planner", provider = "p", model = "planner-model", baseUrl = "https://a.example/v1", apiKey = "k")
        val architect = VpsModelBinding(role = "architect", provider = "p", model = "architect-model", baseUrl = "https://a.example/v1", apiKey = "k")
        val roles = VpsWheelJobRunner.ResolvedRoles(inner = inner, outer = primary, architect = architect)
        val spec = VpsJobSpec(repo = "r", baseBranch = "main", newBranch = "b", prompt = "p", bindings = listOf(primary, inner, architect), githubToken = "t")

        val chain = VpsWheelJobRunner().swarmSubWorkerFailoverCandidates(primary, roles, spec, freeRouter = null)

        assertEquals(listOf("planner-model", "architect-model"), chain.map { it.model })
    }
}
