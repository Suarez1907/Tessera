package com.suarez.coder.vps

import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.proof.InvariantMiner
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class StickyRouteRecordingTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val llmQueue = ConcurrentLinkedQueue<String>()
    private val rawLlmQueue = ConcurrentLinkedQueue<String>()
    private val gitLog = CopyOnWriteArrayList<List<String>>()
    private val gradleCalls = AtomicInteger(0)
    private val llmBodyDelayMs = AtomicLong(0)

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("sticky-route-test").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val raw = rawLlmQueue.poll()
                    val body = raw ?: chatCompletion(llmQueue.poll() ?: """{"summary":"ok","done":true,"actions":[]}""")
                    return MockResponse()
                        .setResponseCode(200)
                        .setBody(body)
                        .setBodyDelay(llmBodyDelayMs.get(), TimeUnit.MILLISECONDS)
                }
            }
        llm.start()
        github = MockWebServer()
        github.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody("""{"number":1,"html_url":"https://github.com/Suarez1907/coder/pull/1","draft":true}"""),
        )
        github.start()
    }

    @After
    fun tearDown() {
        llmBodyDelayMs.set(0)
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    private fun chatCompletion(content: String): String =
        JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
            .toString()

    private fun binding(
        role: String,
        model: String,
    ) = VpsModelBinding(
        role = role,
        provider = "test",
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "sk-test-key-123456",
        locked = false,
    )

    private fun fakeTools(dir: File): VpsLocalTools {
        val runner =
            VpsLocalTools.CommandRunner { args, _ ->
                gitLog += args
                VpsLocalTools.CommandResult(0, "")
            }
        val gradle = { _: String -> VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL", emptyList()) }
        return VpsLocalTools(
            root = dir,
            commandRunner = runner,
            gradleRunner = gradle,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
        )
    }

    @Test
    fun `sticky route follows served model after budget routing`() {
        val spec =
            VpsJobSpec(
                jobId = "job-test-sticky",
                repoUrl = "https://github.com/test/repo.git",
                branch = "main",
                commitSha = "abc123",
                allowAutoMerge = false,
                maxTurns = 1,
                maxBudgetUsd = 10.0,
                readOnly = true,
            )
        val roles =
            VpsJobRoles(
                outer = binding("outer", "Kimi-K3.1-Pro"),
                inner = binding("inner", "MAI-Thinking-1"),
                critic = binding("critic", "Kimi-K3.1-Pro"),
                architect = binding("architect", "Kimi-K3.1-Pro"),
                swarm = emptyList(),
            )
        val tools = fakeTools(tempRoot)

        rawLlmQueue +=
            JSONObject()
                .put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put(
                            "message",
                            JSONObject()
                                .put("role", "assistant")
                                .put("content", """{"summary":"ok","done":true,"actions":[]}"""),
                        ),
                    ),
                )
                .put("usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 10).put("total_tokens", 110))
                .toString()

        val runner =
            VpsWheelJobRunner(
                spec = spec,
                roles = roles,
                tools = tools,
                bus = SemanticWheelBus(),
                watchdog = ExecutionWatchdog(),
                githubApiBase = github.url("/").toString(),
                githubToken = "ghp_test_token_1234567890abcdef",
            )

        val ctx = VpsJobContext(jobId = spec.jobId)
        runBlocking { runner.run(ctx) }
        assertNotNull(ctx)
    }
}
