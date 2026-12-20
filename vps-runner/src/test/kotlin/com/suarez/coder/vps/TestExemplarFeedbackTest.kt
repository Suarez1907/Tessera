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
import java.util.concurrent.atomic.AtomicInteger

/** A compile error in a new test makes the verifier feedback carry an existing test of the repo as an example. */
class TestExemplarFeedbackTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val bodies = CopyOnWriteArrayList<String>()
    private val gradleCalls = AtomicInteger(0)
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-exemplar").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    bodies += request.body.readUtf8()
                    val actions = JSONArray()
                        .put(
                            JSONObject().put("tool", "write_file").put("path", "m/src/test/kotlin/d/ExistingWidgetTest.kt")
                                .put("content", "package d\nimport org.junit.Test\nclass ExistingWidgetTest {\n    @Test\n    fun a() { Widget(size = 1) }\n}\n"),
                        ).put(
                            JSONObject().put("tool", "write_file").put("path", "m/src/test/kotlin/d/NewWidgetTest.kt")
                                .put("content", "package d\nimport org.junit.Test\nclass NewWidgetTest {\n    @Test\n    fun b() { Widget(colour = 2) }\n}\n"),
                        )
                    val content = JSONObject().put("summary", "ok").put("done", true).put("actions", actions).toString()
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

    @Test
    fun verifierFeedbackIncludesTheExistingTestAsAnExample() = runBlocking {
        val compileError =
            "> Task :m:compileTestKotlin FAILED\n" +
                "e: file:///opt/workspaces/worktrees/job-y/m/src/test/kotlin/d/NewWidgetTest.kt:5:23 No parameter with name 'colour' found.\n" +
                "FAILURE: Build failed with an exception."
        val tools = { dir: File ->
            VpsLocalTools(
                root = dir,
                commandRunner = VpsLocalTools.CommandRunner { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                gradleRunner = { _: String ->
                    if (gradleCalls.getAndIncrement() == 0) VpsLocalTools.GradleResult(1, compileError) else VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL")
                },
                githubApiBase = github.url("/").toString().trimEnd('/'),
                envProvider = { null },
            )
        }
        val spec = VpsJobSpec(
            repo = "o/r", baseBranch = "main", newBranch = "feat/exemplar", prompt = "Widget testi yaz",
            enableCriticReview = false, autoRebase = false, waitForCi = false,
            bindings = listOf(binding("planner", "p"), binding("worker", "w")),
            githubToken = "ghp_" + "ExemplarFakeToken1234567890",
        )
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot, gradleTask = "testDebugUnitTest", maxWorkerTurns = 6,
            githubApiBase = github.url("/").toString().trimEnd('/'), toolsFactory = { _, dir -> tools(dir) },
        )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-exemplar")
        runner.run(VpsJobContext(job, registry))

        val withHint = bodies.filter { it.contains("ÖRNEK TEST") }
        assertTrue("no request carried the example; gradle calls=${gradleCalls.get()}", withHint.isNotEmpty())
        assertTrue(withHint.first().contains("ExistingWidgetTest.kt"))
    }
}
