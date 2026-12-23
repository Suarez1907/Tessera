package com.suarez.coder.vps

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * When the worker's model answers 429 and the call fails over to another binding, the sticky-cache
 * record and the "cache" event must name the model that actually served the turn, not the one requested.
 */
class StickyRouteRecordingTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val models = CopyOnWriteArrayList<String>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-sticky-route").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val model = JSONObject(request.body.readUtf8()).optString("model")
                    models += model
                    if (model == REQUESTED) {
                        return MockResponse().setResponseCode(429).setHeader("Retry-After", "60")
                            .setBody("""{"error":{"message":"rate limited"}}""")
                    }
                    val content =
                        JSONObject()
                            .put("summary", "tamam")
                            .put("done", true)
                            .put(
                                "actions",
                                JSONArray().put(
                                    JSONObject().put("tool", "write_file").put("path", "Hello.kt")
                                        .put("content", "package demo\nfun hello() = \"hi\"\n"),
                                ),
                            ).toString()
                    writtenPaths += FakeWorkerChanges.writtenPaths(content)
                    val reply = JSONObject()
                        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
                        .put("usage", JSONObject().put("prompt_tokens", 1000).put("completion_tokens", 100))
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

    @Test
    fun cacheEventNamesTheModelThatServedTheTurnAfterFailover() = runBlocking {
        val tools = { dir: File ->
            VpsLocalTools(
                root = dir,
                commandRunner = VpsLocalTools.CommandRunner { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                gradleRunner = { _: String -> VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                githubApiBase = github.url("/").toString().trimEnd('/'),
                envProvider = { null },
            )
        }
        val spec = VpsJobSpec(
            repo = "o/r", baseBranch = "main", newBranch = "feat/sticky", prompt = "Hello.kt yaz",
            enableCriticReview = false, autoRebase = false, waitForCi = false,
            bindings = listOf(binding("planner", SERVED), binding("architect", SERVED), binding("worker", REQUESTED)),
            githubToken = "ghp_" + "StickyFakeToken1234567890",
        )
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot, gradleTask = "testDebugUnitTest", maxWorkerTurns = 6,
            githubApiBase = github.url("/").toString().trimEnd('/'), toolsFactory = { _, dir -> tools(dir) },
            retrySleeper = { }, // the Retry-After minute
        )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-sticky")
        runner.run(VpsJobContext(job, registry))

        assertTrue("worker model was asked first: $models", models.contains(REQUESTED))
        val routed = job.events.filter { it.type == "model_budget_routed" }
        assertTrue("expected a failover event", routed.isNotEmpty())
        val cacheRoutes = job.events.filter { it.type == "cache" }.map { JSONObject(it.data).optString("stickyRoute") }
        assertTrue("expected cache events", cacheRoutes.isNotEmpty())
        assertTrue("cache routes must name the served model: $cacheRoutes", cacheRoutes.all { it.endsWith("|$SERVED") })
    }

    private companion object {
        const val REQUESTED = "requested-model"
        const val SERVED = "served-model"
    }
}
