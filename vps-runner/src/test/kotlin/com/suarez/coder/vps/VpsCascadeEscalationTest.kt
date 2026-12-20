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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Cascade: the worker starts cheap and moves up to the escalation binding after repeated failed verification. */
class VpsCascadeEscalationTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val models = CopyOnWriteArrayList<String>()
    private val writtenPaths = CopyOnWriteArrayList<String>()
    private val gradleCalls = AtomicInteger(0)
    private val turn = AtomicInteger(0)

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-cascade").toFile()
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
                                    JSONObject().put("tool", "write_file").put("path", "Hello.kt")
                                        .put("content", "package demo\nfun hello() = \"$n\"\n"),
                                ),
                            ).toString()
                    writtenPaths += FakeWorkerChanges.writtenPaths(content)
                    val reply = JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
                    return MockResponse().setResponseCode(200).setBody(reply.toString())
                }
            }
        llm.start()
        github = MockWebServer()
        github.enqueue(MockResponse().setResponseCode(201).setBody("""{"number":9,"html_url":"https://github.com/o/r/pull/9","draft":true}"""))
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    private fun binding(role: String, model: String) =
        VpsModelBinding(role = role, provider = "test", model = model, baseUrl = llm.url("/v1").toString().trimEnd('/'), apiKey = "sk-test-key-123456")

    private fun run(bindings: List<VpsModelBinding>, failuresBeforeGreen: Int): VpsJobRegistry.Job = runBlocking {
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
        val spec = VpsJobSpec(
            repo = "o/r", baseBranch = "main", newBranch = "feat/cascade", prompt = "Hello.kt yaz",
            enableCriticReview = false, autoRebase = false, waitForCi = false, bindings = bindings,
            githubToken = "ghp_" + "CascadeFakeToken1234567890", cascadeAfterFailures = 2,
        )
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot, gradleTask = "testDebugUnitTest", maxWorkerTurns = 12,
            githubApiBase = github.url("/").toString().trimEnd('/'), toolsFactory = { _, dir -> tools(dir) },
        )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-cascade")
        runner.run(VpsJobContext(job, registry))
        job
    }

    @Test
    fun workerMovesUpATierAfterRepeatedFailuresAndTheStrongerModelFinishes() {
        val job = run(listOf(binding("planner", "planner-model"), binding("worker", "cheap-model"), binding("escalation", "strong-model")), 3)
        val escalations = job.events.filter { it.type == "cascade_escalate" }.map { JSONObject(it.data) }
        assertEquals(1, escalations.size)
        assertEquals("cheap-model", escalations[0].getString("from"))
        assertEquals("strong-model", escalations[0].getString("to"))
        val firstStrong = models.indexOf("strong-model")
        assertTrue("strong model used: $models", firstStrong > 0)
        assertTrue("cheap model ran first: $models", models.subList(0, firstStrong).contains("cheap-model"))
        assertTrue(job.events.none { it.data.contains("sk-test-key-123456") })
    }

    @Test
    fun withoutEscalationBindingsNothingChanges() {
        val job = run(listOf(binding("planner", "planner-model"), binding("worker", "cheap-model")), 3)
        assertTrue(job.events.none { it.type == "cascade_escalate" })
        assertTrue("strong model never used: $models", "strong-model" !in models)
    }
}
