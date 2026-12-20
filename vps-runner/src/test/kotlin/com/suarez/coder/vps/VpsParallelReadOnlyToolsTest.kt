package com.suarez.coder.vps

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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tek dikey dilim: tur içi saf salt-okunur araç blokları sınırlı paralel koşar;
 * mutating/shell/Gradle çağrıları sıralı kalır. Yanıt sırası özgün `tool_call_id`
 * sırasıyla birebir korunur ve dedup sayaçları paralel çağrılarda kayıp/çift saymaz.
 */
class VpsParallelReadOnlyToolsTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawLlmQueue = ConcurrentLinkedQueue<String>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-parallel-test").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val reply =
                        rawLlmQueue.poll()
                            ?: JSONObject()
                                .put(
                                    "choices",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "message",
                                            JSONObject().put("role", "assistant").put("content", "beklenmeyen çağrı"),
                                        ),
                                    ),
                                ).toString()
                    writtenPaths += FakeWorkerChanges.toolCallWritePaths(reply)
                    return MockResponse().setResponseCode(200).setBody(reply)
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
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    // ---------------------------------------------------------------- saf bölütleme testi

    @Test
    fun partition_blocks_are_contiguous_and_writes_stay_sequential() {
        assertEquals(emptyList<List<Int>>(), VpsWheelJobRunner.partitionToolCallBatches(emptyList()))

        // Ardışık salt-okunur blok tek paralel grupta; write/shell/gradle tekil kalır.
        val mixed =
            listOf(
                "read_file",
                "rg_search",
                "write_file",
                "list_files",
                "run_shell",
                "git_inspect",
                "read_file",
                "run_gradle",
                "patch_file",
            )
        assertEquals(
            listOf(listOf(0, 1), listOf(2), listOf(3), listOf(4), listOf(5, 6), listOf(7), listOf(8)),
            VpsWheelJobRunner.partitionToolCallBatches(mixed),
        )

        // İki yazma çağrısı asla aynı (paralel) bloğa girmez.
        assertEquals(
            listOf(listOf(0), listOf(1)),
            VpsWheelJobRunner.partitionToolCallBatches(listOf("write_file", "write_file")),
        )

        // Tamamı salt-okunur: tek blok, özgün sıra korunur.
        assertEquals(
            listOf(listOf(0, 1, 2, 3)),
            VpsWheelJobRunner.partitionToolCallBatches(listOf("read_file", "git_inspect", "list_files", "rg_search")),
        )

        // Boşluklu adlar normalize edilir.
        assertEquals(
            listOf(listOf(0, 1)),
            VpsWheelJobRunner.partitionToolCallBatches(listOf(" read_file ", "rg_search")),
        )
    }

    // ---------------------------------------------------------------- uçtan uca sıra + paralellik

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
            newBranch = "perf/parallel-read-only-$jobId",
            prompt = "Paralel salt-okunur araç dilimi",
            autoRebase = false,
            waitForCi = false,
            enableCriticReview = false,
            bindings = listOf(binding("planner", "gemini-4-carbon"), binding("implementer", "qwen4-max")),
            githubToken = "***REDACTED***23456",
        )

    private fun drainRequests(): List<RecordedRequest> {
        val requests = mutableListOf<RecordedRequest>()
        while (true) requests += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
        return requests
    }

    private fun toolRepliesInOrder(body: JSONObject): List<Pair<String, String>> {
        val msgs = body.getJSONArray("messages")
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until msgs.length()) {
            val m = msgs.getJSONObject(i)
            if (m.optString("role") == "tool") {
                out += m.getString("tool_call_id") to m.getString("content")
            }
        }
        return out
    }

    @Test
    fun mixed_turn_overlaps_reads_keeps_order_and_serializes_writes() =
        runBlocking {
            val workdir = File(tempRoot, "job-mixed").apply { mkdirs() }
            File(workdir, "A.kt").writeText("package a\nval markerA = 1\n")
            File(workdir, "B.kt").writeText("package b\nval markerB = 2\n")

            val active = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val probeEnds = AtomicInteger(0)
            val tools =
                VpsLocalTools(
                    root = workdir,
                    commandRunner =
                        VpsLocalTools.CommandRunner { args, _ ->
                            if (args.firstOrNull() == "git" && args.contains("log") && args.any { it.startsWith("probe") }) {
                                val now = active.incrementAndGet()
                                maxConcurrent.updateAndGet { maxOf(it, now) }
                                Thread.sleep(150)
                                active.decrementAndGet()
                                probeEnds.incrementAndGet()
                            }
                            FakeWorkerChanges.commandResult(args, writtenPaths)
                        },
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )

            rawLlmQueue += textResponse("Plan: dosyaları oku, C.kt yaz.")
            rawLlmQueue +=
                multiToolCallResponse(
                    Triple("call_1", "read_file", """{"path":"A.kt"}"""),
                    Triple("call_2", "read_file", """{"path":"missing.kt"}"""),
                    Triple("call_3", "git_inspect", """{"action":"log","target":"probe1"}"""),
                    Triple("call_4", "git_inspect", """{"action":"log","target":"probe2"}"""),
                    Triple("call_5", "git_inspect", """{"action":"log","target":"probe3"}"""),
                    Triple("call_6", "git_inspect", """{"action":"log","target":"probe4"}"""),
                    Triple("call_7", "write_file", """{"path":"C.kt","content":"package c\nfun hello() = 3\n"}"""),
                    Triple("call_8", "read_file", """{"path":"B.kt"}"""),
                )
            rawLlmQueue += textResponse("Tüm değişiklikler tamam.")

            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 6,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, _ -> tools },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec("mixed"), "job-mixed")
            // Takılma (await/join deadlock) olursa test sessizce yeşile dönmez, açıkça başarısız olur.
            withTimeout(120_000) { runner.run(VpsJobContext(job, registry)) }

            assertTrue(job.terminal)
            assertEquals("completed", job.status)
            assertEquals(4, probeEnds.get())
            assertTrue(
                "Salt-okunur blok gerçekten paralel koşmalıydı (maxConcurrent=${maxConcurrent.get()})",
                maxConcurrent.get() >= 2,
            )

            val requests = drainRequests()
            assertEquals(3, requests.size) // plan + tur1(tool_calls) + tur2(done)
            val turn2 = JSONObject(requests[2].body.readUtf8())

            // Yanıt sırası özgün tool_call_id sırasıyla birebir; içerikler doğru çağrıyla eşleşir.
            val replies = toolRepliesInOrder(turn2)
            assertEquals(
                listOf("call_1", "call_2", "call_3", "call_4", "call_5", "call_6", "call_7", "call_8"),
                replies.map { it.first },
            )
            assertTrue(replies[0].second.contains("markerA"))
            assertTrue(
                "Hatalı okuma paralel bloğu kilitlemeden hata metni döndürmeli",
                replies[1].second.startsWith("ARAÇ HATASI (read_file)"),
            )
            for (i in 2..5) assertTrue(replies[i].second.startsWith("exit=0"))
            assertTrue(replies[6].second.startsWith("write_file OK"))
            assertTrue(replies[7].second.contains("markerB"))

            // Append-only: assistant.tool_calls mesajı eksiksiz korunur, tool yanıtları ondan sonra eklenir.
            val msgs = turn2.getJSONArray("messages")
            val assistant = msgs.getJSONObject(2)
            assertEquals("assistant", assistant.getString("role"))
            val keptCalls = assistant.getJSONArray("tool_calls")
            assertEquals(8, keptCalls.length())
            assertEquals("call_1", keptCalls.getJSONObject(0).getString("id"))
            assertEquals("call_8", keptCalls.getJSONObject(7).getString("id"))
            assertEquals("tool", msgs.getJSONObject(3).getString("role"))

            // Yazma aracı paralelleşmedi: write_file tekil bloktaydı ve dosya gerçekten yazıldı.
            assertTrue(File(workdir, "C.kt").readText().contains("fun hello()"))
            assertEquals(
                listOf(listOf(0, 1, 2, 3, 4, 5), listOf(6), listOf(7)),
                VpsWheelJobRunner.partitionToolCallBatches(
                    listOf("read_file", "read_file", "git_inspect", "git_inspect", "git_inspect", "git_inspect", "write_file", "read_file"),
                ),
            )
        }

    // ---------------------------------------------------------------- paralel dedup muhasebesi

    @Test
    fun parallel_read_dedup_has_no_lost_or_double_counts() =
        runBlocking {
            val workdir = File(tempRoot, "job-dedup").apply { mkdirs() }
            val files = (0 until 8).map { i -> "F$i.kt".also { p -> File(workdir, p).writeText("package f$i\nval v = $i\n") } }

            val tools =
                VpsLocalTools(
                    root = workdir,
                    commandRunner = VpsLocalTools.CommandRunner { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )

            fun readBatch(prefix: String, extraCall: Triple<String, String, String>? = null): String =
                multiToolCallResponse(
                    // The extra write goes first so the 8 parallel reads stay the last 8 tool replies of the turn.
                    *(listOfNotNull(extraCall) + files.mapIndexed { i, p -> Triple("${prefix}_$i", "read_file", """{"path":"$p"}""") })
                        .toTypedArray(),
                )

            rawLlmQueue += textResponse("Plan: 8 dosyayı oku.")
            // The turn also writes a file, so the job has a real git change to finish on.
            rawLlmQueue += readBatch("t1", extraCall = Triple("t1_w", "write_file", """{"path":"Rapor.kt","content":"val r = 1\n"}"""))
            rawLlmQueue += readBatch("t2") // 2. okuma: hâlâ izinli (MAX_REPEAT_READ_SEARCH=2)
            rawLlmQueue += readBatch("t3") // 3. okuma: hepsi loop-breaker
            rawLlmQueue += textResponse("Okuma tamam.")

            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 8,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, _ -> tools },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec("dedup"), "job-dedup")
            withTimeout(120_000) { runner.run(VpsJobContext(job, registry)) }

            assertTrue(job.terminal)
            assertEquals("completed", job.status)

            val requests = drainRequests()
            assertEquals(5, requests.size) // plan + 4 işçi turu

            // Tur 2 ve Tur 3 gövdelerindeki SON tur yanıtları: 8 paralel çağrının tamamı gerçek içerik aldı
            // (çift sayım olsaydı Tur 2'de erken loop-breaker görünürdü). Tarihçe append-only: son 8 yanıt alınır.
            for (reqIndex in 2..3) {
                val replies = toolRepliesInOrder(JSONObject(requests[reqIndex].body.readUtf8())).takeLast(8)
                assertEquals(8, replies.size)
                for ((i, reply) in replies.withIndex()) {
                    assertTrue(
                        "Tur ${reqIndex - 1} okuma #$i gerçek içerik bekleniyordu: ${reply.second.take(120)}",
                        reply.second.contains("val v = $i"),
                    )
                }
            }

            // Tur 4 gövdesindeki son tur yanıtları: 8 çağrının tamamı loop-breaker (kayıp sayım olsaydı içerik dönerdi).
            val finalReplies = toolRepliesInOrder(JSONObject(requests[4].body.readUtf8())).takeLast(8)
            assertEquals(8, finalReplies.size)
            assertTrue(
                "8 paralel okumanın tamamı 3. turda loop-breaker olmalıydı",
                finalReplies.all { it.second.startsWith(ToolCallLoopGuard.READ_LOOP_BREAKER_PREFIX) },
            )
            assertEquals(
                (0 until 8).map { "t3_$it" },
                finalReplies.map { it.first },
            )
        }
}
