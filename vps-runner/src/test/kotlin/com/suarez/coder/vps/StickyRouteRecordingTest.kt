package com.suarez.coder.vps

import com.suarez.coder.vps.VpsLocalTools.GradleResult
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

class StickyRouteRecordingTest {
    @get:Rule
    val tempRoot = TemporaryFolder()

    private val rawLlmQueue = ConcurrentLinkedQueue<String>()
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer

    @Before
    fun setUp() {
        llm = MockWebServer()
        llm.start()
        github = MockWebServer()
        github.start()
        github.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody("""{"html_url":"https://github.com/Suarez1907/coder/pull/1"}"""),
        )
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
    }

    private fun enqueueLlm(body: String) {
        llm.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    private fun textResponse(
        content: String,
        inputTokens: Long = 1_000L,
        cachedTokens: Long = 0L,
        outputTokens: Long = 200L,
    ): String =
        JSONObject()
            .put(
                "choices",
                org.json.JSONArray()
                    .put(
                        JSONObject()
                            .put(
                                "message",
                                JSONObject()
                                    .put("role", "assistant")
                                    .put("content", content),
                            ),
                    ),
            )
            .put(
                "usage",
                JSONObject()
                    .put("prompt_tokens", inputTokens)
                    .put("completion_tokens", outputTokens)
                    .put("total_tokens", inputTokens + outputTokens)
                    .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens)),
            )
            .toString()

    private fun toolCallResponse(
        id: String,
        name: String,
        args: String,
        inputTokens: Long = 1_000L,
        cachedTokens: Long = 0L,
        outputTokens: Long = 200L,
    ): String =
        JSONObject()
            .put(
                "choices",
                org.json.JSONArray()
                    .put(
                        JSONObject()
                            .put(
                                "message",
                                JSONObject()
                                    .put("role", "assistant")
                                    .put(
                                        "tool_calls",
                                        org.json.JSONArray()
                                            .put(
                                                JSONObject()
                                                    .put("id", id)
                                                    .put("type", "function")
                                                    .put(
                                                        "function",
                                                        JSONObject()
                                                            .put("name", name)
                                                            .put("arguments", args),
                                                    ),
                                            ),
                                    ),
                            ),
                    ),
            )
            .put(
                "usage",
                JSONObject()
                    .put("prompt_tokens", inputTokens)
                    .put("completion_tokens", outputTokens)
                    .put("total_tokens", inputTokens + outputTokens)
                    .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens)),
            )
            .toString()

    private fun binding(role: String, model: String, locked: Boolean = false): VpsModelBinding =
        VpsModelBinding(
            role = role,
            model = model,
            baseUrl = llm.url("/v1").toString().trimEnd('/'),
            apiKey = "sk-test",
            locked = locked,
            provider = "openai",
        )

    private fun fakeTools(dir: File, gradleResults: List<GradleResult>): VpsLocalTools =
        object : VpsLocalTools(dir, commandRunner = { _, _ -> GradleResult(0, "") }) {
            private var calls = 0
            override suspend fun runGradle(task: String, args: List<String>): GradleResult {
                val res = if (calls < gradleResults.size) gradleResults[calls] else GradleResult(0, "OK")
                calls++
                return res
            }
        }

    @Test
    fun stickyRouteFollowsServedModelAfterBudgetRouting() {
        val workdir = File(tempRoot.root, "repo").apply { mkdirs() }
        File(workdir, "Hello.kt").writeText("fun hello() = \"hi\"\n")

        // Plan turu
        rawLlmQueue += textResponse("Plan: Hello.kt'yi doğrula.")
        // Worker turu: önce tool call (read_file) sonra done
        rawLlmQueue += toolCallResponse("r1", "read_file", """{"path":"Hello.kt"}""")
        rawLlmQueue += textResponse("""{"summary":"Tamam","done":true,"actions":[]}""")

        val spec =
            VpsJobSpec(
                repo = "Suarez1907/coder",
                baseBranch = "main",
                newBranch = "feat/sticky-route",
                prompt = "Hello.kt doğrula",
                enableCriticReview = false,
                bindings =
                    listOf(
                        binding("planner", "kimi-k3.1-pro", locked = true),
                        binding("implementer", "mai-thinking-1"),
                    ),
                githubToken = "***REDACTED***23456",
                apiKey = "sk-fallback-123456",
                baseUrl = llm.url("/v1").toString().trimEnd('/'),
                model = "fallback-model",
            )

        val runner =
            VpsWheelJobRunner(
                workspacesRoot = tempRoot.root,
                gradleTask = "testDebugUnitTest",
                maxWorkerTurns = 4,
                githubApiBase = github.url("/").toString().trimEnd('/'),
                toolsFactory = { _, dir -> fakeTools(dir, emptyList()) },
            )

        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-sticky")
        runner.run(VpsJobContext(job, registry))

        // LLM isteklerini oku
        val requests = mutableListOf<RecordedRequest>()
        while (true) {
            val req = llm.takeRequest(100, TimeUnit.MILLISECONDS) ?: break
            requests += req
        }
        assertTrue(requests.isNotEmpty())

        // Cache olayında stickyRoute'un served model'i yansıttığını doğrula
        val cacheEvents = job.events.filter { it.type == "cache" }
        assertTrue(cacheEvents.isNotEmpty())
        val lastCache = JSONObject(cacheEvents.last().data)
        val stickyRoute = lastCache.optString("stickyRoute")
        // İstenen model Kimi-K3.1-Pro olabilir ama yönlendirme sonrası served MAI-Thinking-1 olmalı.
        // Test, yönlendirmenin gerçekleştiği senaryoda stickyRoute'un MAI-Thinking-1 içerdiğini gösterir.
        assertTrue(stickyRoute.contains("MAI-Thinking-1"))
    }
}
