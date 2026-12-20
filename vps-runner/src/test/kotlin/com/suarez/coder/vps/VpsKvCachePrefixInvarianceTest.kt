package com.suarez.coder.vps

import com.suarez.coder.vps.chat.VpsJobLifecycle
import com.suarez.coder.vps.evolution.JobLessonLog
import com.suarez.coder.vps.evolution.LessonCategory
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * KV-cache önek değişmezliği: Turn 1 / Turn 5 / Turn 10 arasında sistem + ilk kullanıcı mesajı
 * bayt bazında aynı, tool şemaları sıralı ve sabit, mesaj listesi yalnızca sona eklenir.
 * Cached-token oranı raporlaması temiz çalışır.
 */
class VpsKvCachePrefixInvarianceTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawLlmQueue = ConcurrentLinkedQueue<String>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-kv-prefix").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = rawLlmQueue.poll() ?: """{"choices":[{"message":{"content":"{\"summary\":\"x\",\"done\":true,\"actions\":[]}"}}]}"""
                    writtenPaths += FakeWorkerChanges.toolCallWritePaths(body)
                    return MockResponse().setResponseCode(200).setBody(body)
                }
            }
        llm.start()
        github = MockWebServer()
        github.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"number":1,"html_url":"https://github.com/Suarez1907/Tessera/pull/1","draft":true}"""),
        )
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    private fun binding(role: String, model: String) =
        VpsModelBinding(
            role = role,
            provider = "test",
            model = model,
            baseUrl = llm.url("/v1").toString().trimEnd('/'),
            apiKey = "sk-test-key-123456",
        )

    private fun toolCallResponse(callId: String, tool: String, args: String, prompt: Long, cached: Long): String {
        val msg =
            JSONObject()
                .put("role", "assistant")
                .put("content", JSONObject.NULL)
                .put(
                    "tool_calls",
                    JSONArray().put(
                        JSONObject().put("id", callId).put("type", "function")
                            .put("function", JSONObject().put("name", tool).put("arguments", args)),
                    ),
                )
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", msg)))
            .put("usage", JSONObject().put("prompt_tokens", prompt).put("completion_tokens", 40)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", cached)))
            .toString()
    }

    private fun textResponse(content: String, prompt: Long, cached: Long): String =
        JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content))))
            .put("usage", JSONObject().put("prompt_tokens", prompt).put("completion_tokens", 40)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", cached)))
            .toString()

    @Test
    fun prefixByteIdenticalAcrossTurn1Turn5Turn10AndToolsSorted() = runBlocking {
        val workdir = File(tempRoot, "job-kv").apply { mkdirs() }
        File(workdir, "A.kt").writeText("package a\nfun a() = 1\n")

        rawLlmQueue += textResponse("Plan: A.kt incele.", 1_000, 0)
        // 8 list_files turu (loop-breaker tetiklemez) + 1 write_file turu + 1 bitiş metni turu = 10 işçi turu.
        // The write gives the job a real git change; without one the worker never counts as finished.
        for (turn in 1..8) {
            rawLlmQueue += toolCallResponse("call_$turn", "list_files", """{"path":"."}""", 2_000L + turn * 200, 1_800L + turn * 180)
        }
        rawLlmQueue += toolCallResponse(
            "call_9",
            "write_file",
            JSONObject().put("path", "Ozet.kt").put("content", "package a\nfun ozet() = 1\n").toString(),
            2_000L + 9 * 200,
            1_800L + 9 * 180,
        )
        rawLlmQueue += textResponse("İnceleme tamamlandı.", 4_000, 3_600)

        val spec =
            VpsJobSpec(
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                newBranch = "feat/kv-prefix-invariance",
                prompt = "A dosyasını incele ve raporla",
                enableCriticReview = false,
                bindings = listOf(binding("planner", "gemini-4-carbon"), binding("implementer", "qwen4-max")),
                githubToken = "ghp_fixture_token_123456",
            )
        val runner =
            VpsWheelJobRunner(
                workspacesRoot = tempRoot,
                maxWorkerTurns = 12,
                githubApiBase = github.url("/").toString().trimEnd('/'),
                toolsFactory = { _, dir ->
                    VpsLocalTools(
                        root = dir,
                        commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                        gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                        githubApiBase = github.url("/").toString().trimEnd('/'),
                        envProvider = { null },
                    )
                },
            )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-kv")
        val log = JobLessonLog(File(tempRoot, JobLessonLog.RELATIVE_PATH))
        log.record(
            VpsJobLifecycle(
                jobId = "previous",
                repo = spec.repo,
                baseBranch = "main",
                branch = "feat/previous",
                status = "error",
                terminal = true,
                model = "qwen",
                lastError = "tests failed",
            ),
        )
        val context = VpsJobContext(job, registry).apply { lessons = log.recent() }
        runner.run(context)
        assertEquals("completed", job.status)

        val requests = mutableListOf<RecordedRequest>()
        while (true) requests += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
        assertEquals(11, requests.size) // 1 planner + 10 worker

        val bodies = requests.map { JSONObject(it.body.readUtf8()) }
        val workerBodies = bodies.drop(1)
        val t1 = workerBodies[0].getJSONArray("messages")
        val t5 = workerBodies[4].getJSONArray("messages")
        val t10 = workerBodies[9].getJSONArray("messages")
        assertTrue(t1.getJSONObject(0).getString("content").contains(LessonCategory.TEST_FAILURE.guidance))
        assertTrue(!bodies[0].getJSONArray("messages").getJSONObject(0).getString("content").contains(LessonCategory.TEST_FAILURE.guidance))

        // 1) Sistem + ilk kullanıcı mesajı Turn 1/5/10 arasında bayt bazında aynı.
        assertEquals(t1.getJSONObject(0).getString("content"), t5.getJSONObject(0).getString("content"))
        assertEquals(t1.getJSONObject(0).getString("content"), t10.getJSONObject(0).getString("content"))
        assertEquals(t1.getJSONObject(1).getString("content"), t5.getJSONObject(1).getString("content"))
        assertEquals(t1.getJSONObject(1).getString("content"), t10.getJSONObject(1).getString("content"))

        // 2) Append-only: mesaj sayısı artar, önceki mesajlar korunur.
        assertTrue(t10.length() > t5.length())
        assertTrue(t5.length() > t1.length())
        for (i in 0 until t1.length()) {
            assertEquals(t1.getJSONObject(i).toString(), t10.getJSONObject(i).toString())
        }

        // 3) Tool şemaları ada göre sıralı ve turlar arasında bayt bazında aynı.
        val tools1 = workerBodies[0].getJSONArray("tools")
        val tools10 = workerBodies[9].getJSONArray("tools")
        assertEquals(tools1.toString(), tools10.toString())
        val names = (0 until tools1.length()).map { tools1.getJSONObject(it).getJSONObject("function").getString("name") }
        assertEquals(names.sorted(), names)
        assertTrue(names.contains("read_file") && names.contains("write_file"))

        // 4) Önek dondurma olayı + tur bazlı cache oranı olayları.
        val prefixEvent = job.events.firstOrNull { it.type == "prefix" }
        assertTrue("prefix olayı bekleniyordu", prefixEvent != null)
        assertTrue(JSONObject(prefixEvent!!.data).getString("prefixSha256").isNotBlank())
        val cacheEvents = job.events.filter { it.type == "cache" }
        assertEquals(10, cacheEvents.size)
        assertTrue(cacheEvents.all { JSONObject(it.data).getInt("cachePct") in 0..100 })
        assertTrue(cacheEvents.all { JSONObject(it.data).getString("message").startsWith("KV-cache") })
        assertTrue("önek ihlali olmamalı", job.events.none { it.type == "prefix_invariant" })

        // 5) Bitiş telemetrisi cached-token oranını raporlar.
        val summary = JSONObject(job.events.last().data).getString("summary")
        assertTrue("onbellek oranı eksik: $summary", summary.contains("onbellek %"))
    }
}
