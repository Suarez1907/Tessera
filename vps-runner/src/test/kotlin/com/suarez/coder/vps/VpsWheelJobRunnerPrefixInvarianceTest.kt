package com.suarez.coder.vps

import com.suarez.coder.prompt.PromptCacheMetrics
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * KV-cache Değişmez Önek sözleşmesi — uçtan uca:
 * Aynı işin Tur 1 / Tur 5 / Tur 10 serialize sistem öneki, ilk kullanıcı mesajı ve tool şemaları
 * bayt-bayt özdeş olmalı; dinamik kuyruk yalnızca sona eklenmeli; cached-token oranı temiz raporlanmalı.
 */
class VpsWheelJobRunnerPrefixInvarianceTest {

    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawLlmQueue = ConcurrentLinkedQueue<String>()
    private val gitLog = CopyOnWriteArrayList<List<String>>()
    private val gradleCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-prefix-invariance").toFile()
        llm = MockWebServer()
        llm.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = rawLlmQueue.poll()
                    ?: """{"choices":[{"message":{"role":"assistant","content":"{\"summary\":\"beklenmeyen\",\"done\":true,\"actions\":[]}"}}]}"""
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        llm.start()
        github = MockWebServer()
        github.enqueue(
            MockResponse().setResponseCode(201)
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

    private fun binding(role: String, model: String) = VpsModelBinding(
        role = role, provider = "test", model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'), apiKey = "sk-test-key-123456",
    )

    private fun fakeTools(dir: File): VpsLocalTools {
        val runner = VpsLocalTools.CommandRunner { args, _ ->
            gitLog += args
            VpsLocalTools.CommandResult(0, "")
        }
        val gradle = { _: String ->
            gradleCalls.getAndIncrement()
            VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 1s")
        }
        return VpsLocalTools(
            root = dir,
            commandRunner = runner,
            gradleRunner = gradle,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
        )
    }

    private fun toolCallResponse(callId: String, promptTokens: Long, cachedTokens: Long): String {
        val tc = JSONObject()
            .put("id", callId)
            .put("type", "function")
            .put("function", JSONObject().put("name", "read_file").put("arguments", """{"path":"A.kt"}"""))
        val msg = JSONObject()
            .put("role", "assistant")
            .put("content", JSONObject.NULL)
            .put("tool_calls", JSONArray().put(tc))
        val usage = JSONObject()
            .put("prompt_tokens", promptTokens)
            .put("completion_tokens", 50)
            .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens))
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", msg)))
            .put("usage", usage)
            .toString()
    }

    private fun textResponse(content: String, promptTokens: Long, cachedTokens: Long): String {
        val msg = JSONObject().put("role", "assistant").put("content", content)
        val usage = JSONObject()
            .put("prompt_tokens", promptTokens)
            .put("completion_tokens", 40)
            .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens))
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", msg)))
            .put("usage", usage)
            .toString()
    }

    private fun assertMessagesPrefix(earlier: JSONArray, later: JSONArray) {
        assertTrue("Dinamik kuyruk yalnızca büyümeli (append-only)", later.length() >= earlier.length())
        for (i in 0 until earlier.length()) {
            assertEquals(
                "Tur $i mesajı yerinde değiştirilmiş (KV-cache prefix bust)",
                earlier.getJSONObject(i).toString(),
                later.getJSONObject(i).toString(),
            )
        }
    }

    @Test
    fun workerSystemPrefixToolsAndFirstUserAreByteIdenticalAcrossTurns1_5_10() = runBlocking {
        val workdir = File(tempRoot, "job-prefix").apply { mkdirs() }
        File(workdir, "A.kt").writeText("package demo\nfun a() = 1\n")

        // 0) Planner
        rawLlmQueue += textResponse("Plan: A.kt dosyasını incele.", 1_000, 0)
        // 1..9) İşçi turları: read_file tool çağrısı (döngü devam eder, kuyruk sona büyür)
        for (turn in 1..9) {
            rawLlmQueue += toolCallResponse("call_read_$turn", 2_000L + turn * 100L, 1_800L + turn * 100L)
        }
        // 10) İşçi turu: düz metin bitiş → Kör Denetçi Gradle → completed
        rawLlmQueue += textResponse("A.kt incelendi; doğrulamaya hazır.", 3_000, 2_800)

        val spec = VpsJobSpec(
            repo = "Suarez1907/coder",
            baseBranch = "main",
            newBranch = "feat/prefix-invariance",
            prompt = "A.kt dosyasını incele ve doğrula",
            enableCriticReview = false,
            bindings = listOf(binding("planner", "gemini-4-carbon"), binding("implementer", "qwen4-max")),
            githubToken = "testtoken",
        )
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 12,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            toolsFactory = { _, dir -> fakeTools(dir) },
        )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-prefix")
        runner.run(VpsJobContext(job, registry))

        assertTrue(job.terminal)
        assertEquals("completed", job.status)

        val requests = mutableListOf<RecordedRequest>()
        while (true) requests += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
        assertEquals(11, requests.size) // 1 planner + 10 worker

        val workerBodies = requests.drop(1).map { JSONObject(it.body.readUtf8()) }
        val t1 = workerBodies[0]
        val t5 = workerBodies[4]
        val t10 = workerBodies[9]

        // 1) Sistem öneki (indeks 0) Tur 1/5/10'da bayt-bayt özdeş.
        val sys1 = t1.getJSONArray("messages").getJSONObject(0).getString("content")
        val sys5 = t5.getJSONArray("messages").getJSONObject(0).getString("content")
        val sys10 = t10.getJSONArray("messages").getJSONObject(0).getString("content")
        assertEquals("Sistem öneki Tur 1↔5 değişmiş", sys1, sys5)
        assertEquals("Sistem öneki Tur 1↔10 değişmiş", sys1, sys10)
        assertTrue(sys1.contains("allowAutoMerge=false"))
        assertTrue(sys1.contains("[PROTOKOL]"))

        // 2) İlk kullanıcı mesajı (indeks 1) turlar arasında özdeş.
        val user1 = t1.getJSONArray("messages").getJSONObject(1).getString("content")
        assertEquals(user1, t5.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertEquals(user1, t10.getJSONArray("messages").getJSONObject(1).getString("content"))

        // 3) Tool şemaları bayt-bayt özdeş ve ada göre sıralı.
        val tools1 = t1.getJSONArray("tools").toString()
        assertEquals(tools1, t5.getJSONArray("tools").toString())
        assertEquals(tools1, t10.getJSONArray("tools").toString())
        val names = (0 until t1.getJSONArray("tools").length()).map {
            t1.getJSONArray("tools").getJSONObject(it).getJSONObject("function").getString("name")
        }
        assertEquals("Tool şemaları alfabetik sıralı olmalı", names.sorted(), names)

        // 4) Append-only: önceki turun mesajları sonraki turun ön eki olarak yerinde korunur.
        assertMessagesPrefix(t1.getJSONArray("messages"), t5.getJSONArray("messages"))
        assertMessagesPrefix(t5.getJSONArray("messages"), t10.getJSONArray("messages"))
        assertTrue(t10.getJSONArray("messages").length() > t1.getJSONArray("messages").length())

        // 5) Cached-token oranı temiz raporlanır ve prefixSha256 parmak izi yayınlanır.
        val terminal = JSONObject(job.events.last().data)
        val input = terminal.getLong("inputTokens")
        val cached = terminal.getLong("cachedTokens")
        val expectedPct = PromptCacheMetrics.cachedTokenRatioPct(cached, input)
        val summary = terminal.getString("summary")
        assertTrue("Onbellek oranı eksik: $summary", summary.contains("onbellek %$expectedPct"))
        assertTrue(terminal.has("prefixSha256"))
        assertEquals(64, terminal.getString("prefixSha256").length)
        assertEquals(false, terminal.getBoolean("allowAutoMerge"))
    }

    @Test
    fun npuHintsBlockIsSortedDedupedAndRangeOrderedRegardlessOfClientOrder() {
        val topFiles = JSONArray()
            .put(
                JSONObject().put("path", "z/Z.kt").put("score", 0.9)
                    .put(
                        "matchedLineRanges",
                        JSONArray()
                            .put(JSONObject().put("start", 30).put("end", 40))
                            .put(JSONObject().put("start", 5).put("end", 9)),
                    ),
            )
            .put(
                JSONObject().put("path", "a/A.kt").put("score", 0.5)
                    .put("matchedLineRanges", JSONArray().put(JSONObject().put("start", 1).put("end", 2))),
            )
            .put(
                JSONObject().put("path", "a/A.kt").put("score", 0.7)
                    .put("matchedLineRanges", JSONArray().put(JSONObject().put("start", 3).put("end", 4))),
            )
        val hints = JSONObject().put("topFiles", topFiles).put("latencyMs", 42L)
        val block = VpsJobSpec.renderNpuHintsBlock(hints)

        // Dosyalar ada göre sıralı: a/A.kt, z/Z.kt'den önce.
        assertTrue(block.indexOf("a/A.kt") in 0 until block.indexOf("z/Z.kt"))
        // Tekilleştirme: a/A.kt bir kez; yüksek skor (0.7) kazanır.
        assertEquals(1, Regex("a/A\\.kt").findAll(block).count())
        assertTrue(block.contains("skor=0.700"))
        // Satır aralıkları başlangıca göre sıralı: 5-9, 30-40'tan önce.
        assertTrue(block.indexOf("5-9") < block.indexOf("30-40"))

        // İstemci sırası değişse bile blok bayt-bayt aynı (deterministik önek).
        val reordered = JSONObject()
            .put(
                "topFiles",
                JSONArray()
                    .put(topFiles.getJSONObject(1))
                    .put(topFiles.getJSONObject(2))
                    .put(topFiles.getJSONObject(0)),
            )
            .put("latencyMs", 42L)
        assertEquals(block, VpsJobSpec.renderNpuHintsBlock(reordered))
    }
}
