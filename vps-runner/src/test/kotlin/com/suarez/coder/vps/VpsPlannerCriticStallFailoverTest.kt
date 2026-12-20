package com.suarez.coder.vps

import com.suarez.coder.vps.routing.ModelRateBudgetScheduler
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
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
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Priority 12e regression suite:
 * Verifies that a simulated 180s idle-stream stall (`"boyunca yeni token/bayt üretmedi"`) or socket
 * timeout on Planner (initial or mid-job inner fallback) or Critic triggers provider failover to the
 * next configured escalation/backup model (or worker model as last resort) with a non-blank SSE
 * message instead of aborting the job.
 */
class VpsPlannerCriticStallFailoverTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val requestedModels = CopyOnWriteArrayList<String>()
    private val fakeWatchdogClock = AtomicLong(1_000_000L)

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-p12e-stall-failover").toFile()
        requestedModels.clear()
        fakeWatchdogClock.set(1_000_000L)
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

    private fun binding(
        role: String,
        model: String,
        provider: String = "test-$model",
    ): VpsModelBinding =
        VpsModelBinding(
            role = role,
            provider = provider,
            model = model,
            baseUrl = llm.url("/v1").toString().trimEnd('/'),
            apiKey = "sk-stall-secret-key-123456",
        )

    private fun chatJson(content: String): String =
        JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
            .put("usage", JSONObject().put("prompt_tokens", 200).put("completion_tokens", 50))
            .toString()

    private fun workerWriteDoneJson(path: String = "Hello.kt"): String =
        JSONObject()
            .put("summary", "implemented $path")
            .put("done", true)
            .put(
                "actions",
                JSONArray().put(
                    JSONObject()
                        .put("tool", "write_file")
                        .put("path", path)
                        .put("content", "package demo\nfun hello() = \"ok\"\n"),
                ),
            ).toString()

    private fun criticPassJson(): String =
        JSONObject()
            .put("verdict", "PASS")
            .put("summary", "Clean diff; no blocking findings.")
            .put("findings", JSONArray())
            .toString()

    private fun stalled180sResponse(): MockResponse {
        // Advance the ExecutionWatchdog clock by 185s while keeping the socket silent so
        // ExecutionWatchdog.runWithIdleBreaker fires the exact 180s StreamIdleTimeoutException.
        fakeWatchdogClock.addAndGet(185_000L)
        return MockResponse()
            .setResponseCode(200)
            .setBody(chatJson("too-late"))
            .setBodyDelay(1_500L, TimeUnit.MILLISECONDS)
    }

    private fun buildRunner(
        httpClient: OkHttpClient = com.suarez.coder.llm.Http.client,
        tools: (File) -> VpsLocalTools = { dir -> defaultTools(dir) },
    ): VpsWheelJobRunner =
        VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 6,
            httpClient = httpClient,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            watchdogHardStopMs = 3_600_000L,
            watchdogClock = { fakeWatchdogClock.get() },
            retrySleeper = { /* no wall-clock sleep in unit tests */ },
            toolsFactory = { _, dir ->
                dir.mkdirs()
                tools(dir)
            },
        )

    private fun defaultTools(
        dir: File,
        changedPath: String = "Hello.kt",
    ): VpsLocalTools =
        VpsLocalTools(
            root = dir,
            commandRunner =
                VpsLocalTools.CommandRunner { args, _ ->
                    // Report the change only once the fake worker has really written the file.
                    val written = File(dir, changedPath).exists()
                    val out =
                        when {
                            args.contains("--porcelain") -> ""
                            args.getOrNull(1) == "diff" && args.contains("--name-only") -> if (written) "$changedPath\u0000" else ""
                            args.contains("--count") -> "0\n"
                            args.contains("rev-parse") -> "0123456789abcdef\n"
                            args.contains("diff") -> "diff --git a/$changedPath b/$changedPath\n+fun hello() = \"ok\"\n"
                            else -> ""
                        }
                    VpsLocalTools.CommandResult(0, out)
                },
            gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
            toolLookup = { false },
        )

    @Test
    fun planner180sIdleStallFailsOverToEscalationModelAndCompletesJob() =
        runBlocking {
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-stalled" -> stalled180sResponse()
                            "escalation-backup" -> MockResponse().setResponseCode(200).setBody(chatJson("Plan: write Hello.kt cleanly."))
                            else -> MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                        }
                    }
                }
            llm.start()

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/p12e-planner-failover",
                    prompt = "Create the hello source file and verify it",
                    enableCriticReview = false,
                    autoRebase = false,
                    waitForCi = false,
                    bindings =
                        listOf(
                            binding("planner", "planner-stalled"),
                            binding("implementer", "worker-model"),
                            binding("escalation", "escalation-backup"),
                        ),
                    githubToken = "test" + "P12ePlannerFailoverToken123",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-p12e-planner-escalation")
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertTrue("primary planner should be tried first: $requestedModels", requestedModels.firstOrNull() == "planner-stalled")
            assertTrue("escalation backup should serve planner after 180s stall: $requestedModels", "escalation-backup" in requestedModels)

            val failovers = job.events.filter { it.type == "llm_stall_failover" }.map { JSONObject(it.data) }
            assertTrue("expected llm_stall_failover SSE event, events=${job.events.map { it.type }}", failovers.isNotEmpty())
            val evt = failovers.first()
            assertEquals("planner", evt.getString("role"))
            assertEquals("planner-stalled", evt.getString("fromModel"))
            assertEquals("escalation-backup", evt.getString("toModel"))
            assertEquals("stall_failover_idle_timeout", evt.getString("reason"))
            assertTrue("SSE message must be non-blank", evt.getString("message").isNotBlank())

            val terminal = JSONObject(job.events.last { it.terminal }.data)
            assertTrue(terminal.getBoolean("draft"))
            assertFalse(terminal.getBoolean("allowAutoMerge"))
            assertTrue("API key must never leak in SSE", job.events.none { it.data.contains("sk-stall-secret-key-123456") })
        }

    @Test
    fun planner180sIdleStallWithoutEscalationFallsBackToWorkerModelAsLastResort() =
        runBlocking {
            val workerCalls = AtomicInteger(0)
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-stalled" -> {
                                stalled180sResponse()
                            }

                            else -> {
                                val callNo = workerCalls.incrementAndGet()
                                val body =
                                    if (callNo == 1) {
                                        chatJson("Plan via worker fallback: write Hello.kt")
                                    } else {
                                        chatJson(workerWriteDoneJson())
                                    }
                                MockResponse().setResponseCode(200).setBody(body)
                            }
                        }
                    }
                }
            llm.start()

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/p12e-planner-worker-fallback",
                    prompt = "Create the hello source file and verify it",
                    enableCriticReview = false,
                    autoRebase = false,
                    waitForCi = false,
                    bindings =
                        listOf(
                            binding("planner", "planner-stalled"),
                            binding("implementer", "worker-model"),
                        ),
                    githubToken = "test" + "P12ePlannerWorkerToken123",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-p12e-planner-worker")
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertEquals("planner-stalled", requestedModels.firstOrNull())
            assertTrue("worker model should serve plan as last resort: $requestedModels", workerCalls.get() >= 2)
            val failovers = job.events.filter { it.type == "llm_stall_failover" }.map { JSONObject(it.data) }
            assertEquals(1, failovers.size)
            assertEquals("planner", failovers[0].getString("role"))
            assertEquals("planner-stalled", failovers[0].getString("fromModel"))
            assertEquals("worker-model", failovers[0].getString("toModel"))
            assertTrue(failovers[0].getString("message").isNotBlank())
        }

    @Test
    fun midJobInnerPlanner180sStallFailsOverToEscalationInsteadOfAbortingJob() =
        runBlocking {
            // Reproduces live job-8ba42edeaa4b: worker fails -> callOuterWithInnerFallback invokes
            // roles.inner (`llm:planner`), which stalls for 180s. Must fail over to escalation model
            // and finish the job instead of throwing StreamIdleTimeoutException.
            val plannerCalls = AtomicInteger(0)
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-mid-stall" -> {
                                if (plannerCalls.incrementAndGet() == 1) {
                                    MockResponse().setResponseCode(200).setBody(chatJson("Plan: implement Hello.kt"))
                                } else {
                                    stalled180sResponse()
                                }
                            }

                            "worker-broken" -> {
                                // Non-retryable 403 forces callOuterWithInnerFallback into the inner planner fallback.
                                MockResponse().setResponseCode(403).setBody("""{"error":"forbidden"}""")
                            }

                            "escalation-backup" -> {
                                MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                            }

                            else -> {
                                MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                            }
                        }
                    }
                }
            llm.start()

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/p12e-midjob-inner-stall",
                    prompt = "Implement Hello.kt and pass Gradle",
                    enableCriticReview = false,
                    autoRebase = false,
                    waitForCi = false,
                    bindings =
                        listOf(
                            binding("planner", "planner-mid-stall"),
                            binding("implementer", "worker-broken"),
                            binding("escalation", "escalation-backup"),
                        ),
                    githubToken = "test" + "P12eMidJobInnerToken123",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-p12e-midjob-planner-stall")
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertTrue(
                "escalation-backup must complete the stalled inner planner turn: $requestedModels",
                "escalation-backup" in requestedModels,
            )
            val failovers = job.events.filter { it.type == "llm_stall_failover" }.map { JSONObject(it.data) }
            assertTrue("expected llm_stall_failover event for stalled llm:planner", failovers.isNotEmpty())
            val evt = failovers.first()
            assertEquals("planner", evt.getString("role"))
            assertEquals("planner-mid-stall", evt.getString("fromModel"))
            assertEquals("escalation-backup", evt.getString("toModel"))
            assertTrue(evt.getString("message").isNotBlank())
        }

    @Test
    fun critic180sIdleStallFailsOverToEscalationModelAndPassesReview() =
        runBlocking {
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "planner-model" -> MockResponse().setResponseCode(200).setBody(chatJson("Plan: write Hello.kt"))
                            "worker-model" -> MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                            "critic-stalled" -> stalled180sResponse()
                            "critic-escalation" -> MockResponse().setResponseCode(200).setBody(chatJson(criticPassJson()))
                            else -> MockResponse().setResponseCode(200).setBody(chatJson(criticPassJson()))
                        }
                    }
                }
            llm.start()

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/p12e-critic-failover",
                    prompt = "Create the hello source file and verify it",
                    enableCriticReview = true,
                    autoRebase = false,
                    waitForCi = false,
                    bindings =
                        listOf(
                            binding("planner", "planner-model"),
                            binding("implementer", "worker-model"),
                            binding("critic", "critic-stalled"),
                            binding("escalation", "critic-escalation"),
                        ),
                    githubToken = "test" + "P12eCriticFailoverToken123",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-p12e-critic-escalation")
            buildRunner().run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertTrue("critic-stalled should be called first: $requestedModels", "critic-stalled" in requestedModels)
            assertTrue("critic-escalation should serve review after 180s stall: $requestedModels", "critic-escalation" in requestedModels)

            val failovers = job.events.filter { it.type == "llm_stall_failover" }.map { JSONObject(it.data) }
            assertEquals(1, failovers.size)
            assertEquals("critic", failovers[0].getString("role"))
            assertEquals("critic-stalled", failovers[0].getString("fromModel"))
            assertEquals("critic-escalation", failovers[0].getString("toModel"))
            assertTrue(failovers[0].getString("message").isNotBlank())

            val criticEvents = job.events.filter { it.type == "critic_review" }.map { JSONObject(it.data) }
            assertTrue(
                "critic review should PASS via failover instead of degrading: $criticEvents",
                criticEvents.any {
                    it.optString("status") ==
                        "PASS"
                },
            )
            assertFalse(criticEvents.any { it.optString("status") == "UNAVAILABLE_DEGRADED" })
            val terminal = JSONObject(job.events.last { it.terminal }.data)
            assertTrue(terminal.getBoolean("draft"))
            assertFalse(terminal.getBoolean("allowAutoMerge"))
        }

    @Test
    fun plannerSocketTimeoutExceptionTriggersImmediateFailoverToBackupModel() =
        runBlocking {
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val model = JSONObject(request.body.readUtf8()).optString("model")
                        requestedModels += model
                        return when (model) {
                            "escalation-backup" -> MockResponse().setResponseCode(200).setBody(chatJson("Plan: write Hello.kt"))
                            else -> MockResponse().setResponseCode(200).setBody(chatJson(workerWriteDoneJson()))
                        }
                    }
                }
            llm.start()

            val socketTimeoutClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val buf = okio.Buffer()
                        req.body?.writeTo(buf)
                        val bodyText = buf.readUtf8()
                        if (bodyText.contains("\"planner-socket-timeout\"")) {
                            requestedModels += "planner-socket-timeout"
                            throw SocketTimeoutException("Read timed out")
                        }
                        chain.proceed(req)
                    }.build()

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/p12e-socket-timeout-failover",
                    prompt = "Create the hello source file and verify it",
                    enableCriticReview = false,
                    autoRebase = false,
                    waitForCi = false,
                    bindings =
                        listOf(
                            binding("planner", "planner-socket-timeout"),
                            binding("implementer", "worker-model"),
                            binding("escalation", "escalation-backup"),
                        ),
                    githubToken = "test" + "P12eSocketTimeoutToken123",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-p12e-socket-timeout")
            buildRunner(httpClient = socketTimeoutClient).run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertEquals("planner-socket-timeout", requestedModels.firstOrNull())
            assertTrue(
                "escalation-backup should serve after SocketTimeoutException: $requestedModels",
                "escalation-backup" in requestedModels,
            )
            val failovers = job.events.filter { it.type == "llm_stall_failover" }.map { JSONObject(it.data) }
            assertEquals(1, failovers.size)
            assertEquals("planner", failovers[0].getString("role"))
            assertEquals("planner-socket-timeout", failovers[0].getString("fromModel"))
            assertEquals("escalation-backup", failovers[0].getString("toModel"))
            assertTrue(failovers[0].getString("message").isNotBlank())
        }

    @Test
    fun criticFailoverCandidatesOrderIndependentBackupsBeforeWorkerLastResort() {
        llm.start()
        val planner = binding("planner", "planner-m")
        val worker = binding("implementer", "worker-m")
        val critic = binding("critic", "critic-m")
        val architect = binding("architect", "architect-m")
        val escalation = binding("escalation", "escalation-m")

        val spec =
            VpsJobSpec(
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                newBranch = "feat/p12e-order",
                prompt = "test",
                bindings = listOf(planner, worker, critic, architect, escalation),
                githubToken = "test",
            )
        val runner = buildRunner()
        val roles = runner.resolveRoles(spec)

        val criticOrder = runner.criticFailoverCandidates(spec, roles, critic).map { it.model }
        assertEquals(listOf("escalation-m", "architect-m", "planner-m", "worker-m"), criticOrder)

        val plannerOrder = runner.plannerFailoverCandidates(spec, roles, planner).map { it.model }
        assertEquals(listOf("escalation-m", "architect-m", "worker-m"), plannerOrder)
    }

    @Test
    fun rateBudgetSchedulerRecordTimeoutFailureRoutesImmediatelyToBackup() {
        var now = 10_000L
        val scheduler = ModelRateBudgetScheduler(clockMs = { now })
        val primary =
            VpsModelBinding(role = "planner", provider = "openai", model = "gpt-stalled", baseUrl = "https://a.test/v1", apiKey = "k")
        val backup =
            VpsModelBinding(
                role = "escalation",
                provider = "anthropic",
                model = "claude-backup",
                baseUrl = "https://b.test/v1",
                apiKey = "k",
            )

        scheduler.recordTimeoutFailure(primary.provider, primary.model, cooldownSec = 30L)
        val routed = scheduler.selectCandidate(primary, listOf(backup), estimatedTokens = 500)
        assertTrue(routed.routed)
        assertEquals(backup, routed.binding)
        assertEquals("cooldown", routed.reason)

        now += 31_000L
        val recovered = scheduler.selectCandidate(primary, listOf(backup), estimatedTokens = 500)
        assertFalse(recovered.routed)
        assertEquals(primary, recovered.binding)
    }
}
