package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/** B6: the runner streams OpenAI-compatible answers, and a 400 that names `stream` is retried once without it. */
class VpsStreamingLlmRunnerTest {
    /** The worker ends its turn with a structured `done` reply, as in the other runner tests. */
    // A4: the fake worker really writes a file, so the job has a diff to verify.
    private val DONE_JSON =
        """{"summary":"tamam","done":true,"actions":[{"tool":"write_file","path":"Hello.kt","content":"fun hello() = 1\\n"}]}"""

    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val llmBodies = CopyOnWriteArrayList<JSONObject>()
    private val overrides = ConcurrentLinkedQueue<MockResponse>()
    private val gitLog = CopyOnWriteArrayList<List<String>>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-stream-test").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = JSONObject(request.body.readUtf8())
                    llmBodies += body
                    overrides.poll()?.let { return it }
                    return if (body.optBoolean("stream")) {
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseAnswer(DONE_JSON.take(20), DONE_JSON.drop(20)))
                    } else {
                        MockResponse().setResponseCode(200).setBody(
                            JSONObject()
                                .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("role", "assistant").put("content", DONE_JSON))))
                                .put("usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 10))
                                .toString(),
                        )
                    }
                }
            }
        llm.start()
        github = MockWebServer()
        github.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(201)
                        .setBody("""{"number":1,"html_url":"https://github.com/Suarez1907/coder/pull/1","draft":true}""")
            }
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    private fun sseAnswer(vararg pieces: String): String {
        val sb = StringBuilder()
        for (p in pieces) {
            sb.append("data: ").append(JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0).put("delta", JSONObject().put("content", p))))).append("\n\n")
        }
        sb.append("data: ").append(JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0).put("delta", JSONObject()).put("finish_reason", "stop")))).append("\n\n")
        sb.append("data: ").append(JSONObject().put("choices", JSONArray()).put("usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 10))).append("\n\n")
        sb.append("data: [DONE]\n\n")
        return sb.toString()
    }

    private fun binding(role: String, locked: Boolean = false) =
        VpsModelBinding(
            role = role,
            provider = "test",
            model = "stream-model",
            baseUrl = llm.url("/v1").toString().trimEnd('/'),
            apiKey = "sk-test-key-123456",
            locked = locked,
        )

    private fun runner(): VpsWheelJobRunner =
        VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 4,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            toolsFactory = { _, dir ->
                VpsLocalTools(
                    root = dir,
                    commandRunner = VpsLocalTools.CommandRunner { args, _ ->
                        gitLog += args
                        // Report the written file, as a real checkout would.
                        FakeWorkerChanges.commandResult(args, listOf("Hello.kt").filter { File(dir, it).exists() })
                    },
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )
            },
        )

    private fun runJob(runner: VpsWheelJobRunner, jobId: String): VpsJobRegistry.Job {
        val spec =
            VpsJobSpec(
                repo = "Suarez1907/coder",
                baseBranch = "main",
                newBranch = "feat/$jobId",
                prompt = "Küçük bir değişiklik yap",
                enableCriticReview = false,
                bindings = listOf(binding("planner", locked = true), binding("implementer")),
                githubToken = "ghp_stream_test_token_1234",
            )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, jobId)
        kotlinx.coroutines.runBlocking { runner.run(VpsJobContext(job, registry)) }
        return job
    }

    @Test
    fun streamed_answers_complete_and_every_call_asks_for_usage_in_the_final_chunk() {
        val job = runJob(runner(), "job-stream-ok")

        assertEquals("completed", job.status)
        assertTrue("the job made LLM calls", llmBodies.isNotEmpty())
        for (body in llmBodies) {
            assertTrue("stream must be requested", body.optBoolean("stream"))
            assertTrue(body.getJSONObject("stream_options").optBoolean("include_usage"))
        }
    }

    @Test
    fun a_400_naming_stream_is_retried_once_without_it_and_the_rejection_is_cached() {
        val runner = runner()
        overrides += MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json")
            .setBody("""{"error":{"message":"Unrecognized request argument supplied: stream"}}""")

        val first = runJob(runner, "job-stream-400")
        assertEquals("completed", first.status)
        val rejected = llmBodies.indexOfFirst { it.optBoolean("stream") }
        assertTrue("first call was streamed", rejected == 0)
        assertTrue("the retry dropped stream", !llmBodies[1].has("stream"))
        assertFalse(llmBodies[1].has("stream_options"))

        // Same runner, same endpoint and model: the cached rejection is applied before the first call.
        llmBodies.clear()
        val second = runJob(runner, "job-stream-cached")
        assertEquals("completed", second.status)
        assertFalse("cached rejection: no stream on the first call of the next job", llmBodies.first().has("stream"))
    }
}
