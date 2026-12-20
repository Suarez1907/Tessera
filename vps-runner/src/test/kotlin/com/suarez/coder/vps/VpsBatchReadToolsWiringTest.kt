package com.suarez.coder.vps

import com.suarez.coder.vps.verify.ExplorationBudgetGuard
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * End-to-end wiring of `batch_read_files` / `batch_grep` through [VpsWheelJobRunner] with a mocked LLM.
 * Covers tool advertisement, per-file error isolation, in-batch merge, and cross-batch dedup and
 * budget accounting via [ExplorationBudgetGuard].
 */
class VpsBatchReadToolsWiringTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawLlmQueue = ConcurrentLinkedQueue<String>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-batch-read-test").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body =
                        rawLlmQueue.poll()
                            ?: textResponse("beklenmeyen çağrı")
                    writtenPaths += FakeWorkerChanges.toolCallWritePaths(body)
                    return MockResponse().setResponseCode(200).setBody(body)
                }
            }
        llm.start()
        github = MockWebServer()
        // The job now finishes with a real change, so it opens a draft PR.
        github.enqueue(MockResponse().setResponseCode(201).setBody("""{"number":9,"html_url":"https://github.com/o/r/pull/9","draft":true}"""))
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    private fun textResponse(content: String): String =
        JSONObject()
            .put(
                "choices",
                JSONArray().put(JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content))),
            ).toString()

    private fun multiToolCallResponse(vararg calls: Triple<String, String, String>): String {
        val arr = JSONArray()
        for ((id, name, argsJson) in calls) {
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("type", "function")
                    .put("function", JSONObject().put("name", name).put("arguments", argsJson)),
            )
        }
        val msg =
            JSONObject()
                .put("role", "assistant")
                .put("content", JSONObject.NULL)
                .put("tool_calls", arr)
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", msg)))
            .toString()
    }

    private fun binding(
        role: String,
        model: String,
    ) = VpsModelBinding(
        role = role,
        provider = "test",
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "sk-test-key-123456",
    )

    private fun spec(jobId: String) =
        VpsJobSpec(
            repo = "Suarez1907/coder",
            baseBranch = "main",
            newBranch = "perf/batch-read-$jobId",
            prompt = "Toplu salt-okunur araç dilimi",
            autoRebase = false,
            waitForCi = false,
            enableCriticReview = false,
            bindings = listOf(binding("planner", "gemini-4-carbon"), binding("implementer", "qwen4-max")),
            githubToken = "***REDACTED***23456",
        )

    private fun localTools(workdir: File) =
        VpsLocalTools(
            root = workdir,
            commandRunner = VpsLocalTools.CommandRunner { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
            gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
        )

    /** A write_file call in the same turn as the reads, so each job really changes a file. */
    private fun writeCall(id: String, path: String): Triple<String, String, String> {
        return Triple(id, "write_file", JSONObject().put("path", path).put("content", "package w\nval w = 1\n").toString())
    }

    private fun runner(
        tools: VpsLocalTools,
        maxTurns: Int,
        warnThreshold: Int = ExplorationBudgetGuard.DEFAULT_WARN_THRESHOLD,
        duplicateReadBlock: Boolean = false,
    ) = VpsWheelJobRunner(
        workspacesRoot = tempRoot,
        gradleTask = "testDebugUnitTest",
        maxWorkerTurns = maxTurns,
        githubApiBase = github.url("/").toString().trimEnd('/'),
        toolsFactory = { _, _ -> tools },
        explorationBudgetWarnThreshold = warnThreshold,
        explorationDuplicateReadBlock = duplicateReadBlock,
    )

    private fun drainRequests(): List<RecordedRequest> {
        val requests = mutableListOf<RecordedRequest>()
        while (true) requests += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
        return requests
    }

    private fun toolRepliesById(body: JSONObject): Map<String, String> {
        val msgs = body.getJSONArray("messages")
        val out = linkedMapOf<String, String>()
        for (i in 0 until msgs.length()) {
            val m = msgs.getJSONObject(i)
            if (m.optString("role") == "tool") out[m.getString("tool_call_id")] = m.getString("content")
        }
        return out
    }

    @Test
    fun batch_turn_is_advertised_and_returns_per_file_results() =
        runBlocking {
            val workdir = File(tempRoot, "job-a").apply { mkdirs() }
            File(workdir, "A.kt").writeText("package a\nval markerA = 1\n")
            File(workdir, "B.kt").writeText("package b\nval markerB = 2\n")

            rawLlmQueue += textResponse("Plan: üç dosyayı tek turda oku.")
            rawLlmQueue +=
                multiToolCallResponse(
                    Triple(
                        "call_1",
                        "batch_read_files",
                        """{"files":["A.kt",{"path":"missing.kt"},{"path":"B.kt","start_line":1,"end_line":1}]}""",
                    ),
                    Triple("call_2", "batch_grep", """{"queries":["markerA","nothere"]}"""),
                    writeCall("call_3", "Rapor.kt"),
                )
            rawLlmQueue += textResponse("Bağlam toplandı.")

            val registry = VpsJobRegistry()
            val job = registry.create(spec("batch-a"), "job-batch-a")
            withTimeout(120_000) { runner(localTools(workdir), maxTurns = 4).run(VpsJobContext(job, registry)) }

            assertTrue(job.terminal)
            assertEquals("completed", job.status)

            val requests = drainRequests()
            assertEquals(3, requests.size) // plan + tur1(tool_calls) + tur2(done)

            val advertised = JSONObject(requests[1].body.readUtf8()).getJSONArray("tools")
            val names = (0 until advertised.length()).map { advertised.getJSONObject(it).getJSONObject("function").getString("name") }
            assertTrue("batch araçları şemada olmalı: $names", names.containsAll(listOf("batch_read_files", "batch_grep")))

            val replies = toolRepliesById(JSONObject(requests[2].body.readUtf8()))
            val readReply = replies.getValue("call_1")
            assertTrue(readReply, readReply.startsWith("batch_read_files: 3 hedef, 2 tamam, 1 hata"))
            assertTrue(readReply, readReply.contains("val markerA"))
            assertTrue(readReply, readReply.contains("ARAÇ HATASI (read_file): Dosya bulunamadı: missing.kt"))
            assertTrue(readReply, readReply.contains("=== B.kt:1-1 ==="))
            assertTrue(readReply, readReply.contains("val markerB").not())

            val grepReply = replies.getValue("call_2")
            assertTrue(grepReply, grepReply.contains("A.kt:2: val markerA = 1"))
            assertTrue(grepReply, grepReply.contains("Eşleşme bulunamadı: nothere"))
        }

    @Test
    fun in_batch_duplicates_merge_and_cross_batch_repeats_hit_budget_dedup() =
        runBlocking {
            val workdir = File(tempRoot, "job-b").apply { mkdirs() }
            File(workdir, "A.kt").writeText("package a\nval a = 1\n")
            File(workdir, "B.kt").writeText("package b\nval b = 2\n")

            rawLlmQueue += textResponse("Plan.")
            rawLlmQueue += multiToolCallResponse(Triple("t1", "batch_read_files", """{"files":["A.kt","A.kt","B.kt"]}"""), writeCall("t3", "Rapor.kt"))
            rawLlmQueue += multiToolCallResponse(Triple("t2", "batch_read_files", """{"files":["B.kt","A.kt"]}"""))
            rawLlmQueue += textResponse("Bitti.")

            val registry = VpsJobRegistry()
            val job = registry.create(spec("batch-b"), "job-batch-b")
            withTimeout(120_000) { runner(localTools(workdir), maxTurns = 4, duplicateReadBlock = true).run(VpsJobContext(job, registry)) }
            assertEquals("completed", job.status)

            val requests = drainRequests()
            assertEquals(4, requests.size)
            val replies = toolRepliesById(JSONObject(requests[3].body.readUtf8()))

            val first = replies.getValue("t1")
            assertEquals(1, Regex("=== A\\.kt:1-120 ===").findAll(first).count())
            assertTrue(first, first.contains("tekrar okunmadı"))
            assertTrue(first, first.startsWith("batch_read_files: 2 hedef, 2 tamam, 0 hata"))

            // İkinci toplu çağrı aynı iki dosya aralığını yeniden ister: budget guard her dosyayı ayrı engeller.
            val second = replies.getValue("t2")
            assertEquals(second, 2, Regex("ENGELLENDİ: Bu dosya aralığını").findAll(second).count())
        }

    @Test
    fun batch_fanout_counts_each_file_toward_exploration_warning() =
        runBlocking {
            val workdir = File(tempRoot, "job-c").apply { mkdirs() }
            listOf("A", "B", "C", "D").forEach { File(workdir, "$it.kt").writeText("package p$it\nval v$it = 1\n") }

            rawLlmQueue += textResponse("Plan.")
            rawLlmQueue += multiToolCallResponse(Triple("t1", "batch_read_files", """{"files":["A.kt","B.kt","C.kt","D.kt"]}"""), writeCall("t2", "Rapor.kt"))
            rawLlmQueue += textResponse("Bitti.")

            val registry = VpsJobRegistry()
            val job = registry.create(spec("batch-c"), "job-batch-c")
            withTimeout(120_000) { runner(localTools(workdir), maxTurns = 3, warnThreshold = 3).run(VpsJobContext(job, registry)) }
            assertEquals("completed", job.status)

            val requests = drainRequests()
            val reply = toolRepliesById(JSONObject(requests[2].body.readUtf8())).getValue("t1")
            // Dört dosya dört keşif adımı sayılır; eşik 3. adımda bir kez uyarı üretir.
            assertEquals(reply, 1, Regex("Art arda 3 keşif adımı").findAll(reply).count())
            assertTrue(reply, reply.startsWith("batch_read_files: 4 hedef, 4 tamam, 0 hata"))
            assertTrue("dosyalar paralel okunsa da hepsi cevapta", listOf("vA", "vB", "vC", "vD").all { reply.contains("val $it = 1") })
        }
}
