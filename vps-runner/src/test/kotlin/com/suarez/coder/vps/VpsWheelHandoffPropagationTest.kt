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
import org.junit.Assert.assertFalse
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
 * Yapılandırılmış cross-model devir paketinin uçtan uca yayılımı:
 * Planner -> Worker -> Architect (FailureChord) -> Critic -> Worker repair.
 * Her downstream modelin prompt'unda [com.suarez.coder.handoff.ModelHandoffPacket] özeti bulunur;
 * bilinen kararlar / başarısız düzenlemeler tekrar keşfedilmez, sırlar maskelenir, 6.000 cap korunur.
 */
class VpsWheelHandoffPropagationTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val llmQueue = ConcurrentLinkedQueue<String>()
    private val gitLog = CopyOnWriteArrayList<List<String>>()
    private val writtenPaths = CopyOnWriteArrayList<String>()
    private val gradleCalls = AtomicInteger(0)

    private val fakePromptToken = "ghp_" + "PropagationFakeToken1234567890"
    private val fakeJobToken = "ghp_" + "JobFakeToken1234567890"

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-handoff-prop").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val content = llmQueue.poll() ?: """{"summary":"beklenmeyen","done":true,"actions":[]}"""
                    writtenPaths += FakeWorkerChanges.writtenPaths(content)
                    val body = chatCompletion(content)
                    return MockResponse().setResponseCode(200).setBody(body)
                }
            }
        llm.start()
        github = MockWebServer()
        github.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody("""{"number":9,"html_url":"https://github.com/Suarez1907/Tessera/pull/9","draft":true}"""),
        )
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    private fun chatCompletion(content: String): String =
        JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
            .toString()

    private fun workerJson(
        vararg actions: JSONObject,
        done: Boolean,
    ): String =
        JSONObject()
            .put("summary", "tur")
            .put("done", done)
            .put("actions", JSONArray().apply { actions.forEach { put(it) } })
            .toString()

    private fun binding(
        role: String,
        model: String,
        locked: Boolean = false,
    ) = VpsModelBinding(
        role = role,
        provider = "test",
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "sk-test-key-123456",
        locked = locked,
    )

    private fun fakeTools(
        dir: File,
        gradleResults: List<VpsLocalTools.GradleResult>,
    ): VpsLocalTools {
        val runner =
            VpsLocalTools.CommandRunner { args, _ ->
                gitLog += args
                // `git diff` returns a real change so the pre-Critic guard does not short-circuit an empty diff.
                if (args.getOrNull(1) == "diff" && !args.contains("--name-only")) {
                    VpsLocalTools.CommandResult(0, "diff --git a/A.kt b/A.kt\n--- a/A.kt\n+++ b/A.kt\n@@ -1 +1 @@\n-a\n+b\n")
                } else {
                    FakeWorkerChanges.commandResult(args, writtenPaths)
                }
            }
        val gradle = { _: String ->
            val idx = gradleCalls.getAndIncrement()
            gradleResults.getOrElse(idx) { gradleResults.last() }
        }
        return VpsLocalTools(
            root = dir,
            commandRunner = runner,
            gradleRunner = gradle,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
        )
    }

    private fun userMessages(body: JSONObject): List<String> {
        val msgs = body.getJSONArray("messages")
        return (0 until msgs.length())
            .map { msgs.getJSONObject(it) }
            .filter { it.optString("role") == "user" }
            .map { it.optString("content") }
    }

    @Test
    fun handoffPacket_propagates_planner_worker_architect_critic_and_repair() =
        runBlocking {
            val workdir = File(tempRoot, "job-handoff").apply { mkdirs() }
            val gradleResults =
                listOf(
                    VpsLocalTools.GradleResult(1, "e: Hello.kt:5: unresolved reference: world\nFAILURE: Build failed"),
                    VpsLocalTools.GradleResult(1, "e: Hello.kt:5: unresolved reference: world\nFAILURE: Build failed"),
                    VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 3s"),
                    VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 1s"),
                )
            // 0 planner · 1 worker t1 (write) · 2 worker t2 (done) · 3 architect (FailureChord)
            // 4 worker t3 (patch) · 5 critic#1 (FIX_REQUIRED) · 6 worker t4 (repair) · 7 critic#2 (PASS)
            llmQueue += "Plan: Hello.kt oluştur, Gradle doğrula."
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "write_file")
                        .put("path", "Hello.kt")
                        .put("content", "package demo\nfun hello() = \"hi\"\n"),
                    done = true,
                )
            llmQueue += workerJson(done = true)
            llmQueue += "Cerrahi plan: world() fonksiyonunu tanımla; fun hello imzasını koru."
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "patch_file")
                        .put("path", "Hello.kt")
                        .put("old_block", "fun hello() = \"hi\"")
                        .put("new_block", "fun world() = \"world\"\nfun hello() = \"hi \" + world()"),
                    done = true,
                )
            llmQueue +=
                """{"verdict":"FIX_REQUIRED","findings":[{"severity":"HIGH","file":"Hello.kt","issue":"world() tanımsız","fix":"world() fonksiyonunu ekle"}]}"""
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "patch_file")
                        .put("path", "Hello.kt")
                        .put("old_block", "fun world() = \"world\"")
                        .put("new_block", "fun world() = \"world\" // critic fix"),
                    done = true,
                )
            llmQueue += """{"verdict":"PASS","findings":[]}"""

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/structured-cross-model-handoff",
                    prompt = "Hello.kt dosyasına fun hello ekle ve doğrula ($fakePromptToken)",
                    enableCriticReview = true,
                    autoRebase = false,
                    waitForCi = false,
                    maxCriticReviewCycles = 2,
                    bindings =
                        listOf(
                            binding("planner", "gemini-4-carbon", locked = true),
                            binding("implementer", "worker-model"),
                            binding("architect", "gemini-4-pro", locked = true),
                            binding("critic", "critic-model"),
                        ),
                    githubToken = fakeJobToken,
                    apiKey = "sk-fallback-123456",
                    baseUrl = llm.url("/v1").toString().trimEnd('/'),
                    model = "fallback-model",
                )
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 8,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir -> fakeTools(dir, gradleResults) },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-handoff")
            runner.run(VpsJobContext(job, registry))

            assertTrue(job.terminal)
            assertEquals("completed", job.status)
            val terminal = JSONObject(job.events.last().data)
            assertFalse(terminal.getBoolean("allowAutoMerge"))
            assertTrue(terminal.getBoolean("draft"))
            assertEquals(4, gradleCalls.get())

            // ---- 4 devir noktası SSE olaylarında görünür ----
            val handoffs = job.events.filter { it.type == "handoff" }.map { JSONObject(it.data) }
            val pairs = handoffs.map { it.getString("from") to it.getString("to") }
            assertTrue("PLANNER->WORKER bekleniyordu: $pairs", pairs.contains("PLANNER" to "WORKER"))
            assertTrue("WORKER->ARCHITECT bekleniyordu: $pairs", pairs.contains("WORKER" to "ARCHITECT"))
            assertTrue("WORKER->CRITIC bekleniyordu: $pairs", pairs.contains("WORKER" to "CRITIC"))
            assertTrue("CRITIC->WORKER bekleniyordu: $pairs", pairs.contains("CRITIC" to "WORKER"))
            // Paket JSON'ları 6.000 cap içinde ve sırlar maskeli.
            for (h in handoffs) {
                val packetJson = h.getString("packet")
                assertTrue("Paket 6000'i aşmamalı: ${packetJson.length}", packetJson.length <= 6_000)
                assertFalse("Prompt token'ı pakete sızdı", packetJson.contains(fakePromptToken))
                assertFalse("GitHub token'ı pakete sızdı", packetJson.contains(fakeJobToken))
                assertEquals(6, JSONObject(packetJson).length())
            }
            assertTrue("Maskeli paket bekleniyordu", handoffs.any { it.getString("packet").contains("[REDACTED]") })

            // ---- Downstream prompt'larında paket özeti ----
            val requests = mutableListOf<RecordedRequest>()
            while (true) requests += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
            assertEquals(8, requests.size)
            val bodies = requests.map { JSONObject(it.body.readUtf8()) }

            // Planner -> Worker: ilk işçi kullanıcı mesajında hedef + kilitli kısıtlar.
            val workerT1 = userMessages(bodies[1]).first()
            assertTrue(workerT1.contains("[MODEL HANDOFF]"))
            assertTrue(workerT1.contains("allowAutoMerge=false"))
            assertTrue("Plan kararı taşınmalı", workerT1.contains("Planı uygula"))

            // Worker -> Architect (FailureChord): açık Gradle hatası + dokunulan dosya.
            val architectUser = userMessages(bodies[3]).first()
            assertTrue(architectUser.contains("[MODEL HANDOFF]"))
            assertTrue("Birebir hata satırı taşınmalı", architectUser.contains("unresolved reference: world"))
            assertTrue(architectUser.contains("Hello.kt"))
            assertTrue(architectUser.contains("OPEN FAILURES"))

            // Worker -> Critic: yeşil Gradle gerçeği + dokunulan dosya.
            val criticUser = userMessages(bodies[5]).first()
            assertTrue(criticUser.contains("[MODEL HANDOFF]"))
            assertTrue(criticUser.contains("Hello.kt"))
            assertTrue("Doğrulama gerçeği taşınmalı", criticUser.contains("Gradle geçti"))

            // Critic -> Worker repair: bulgu + onarım talimatı.
            val repairUser = userMessages(bodies[6]).last()
            assertTrue(repairUser.contains("[MODEL HANDOFF]"))
            assertTrue("Critic bulgusu taşınmalı", repairUser.contains("world() tanımsız"))
            assertTrue(repairUser.contains("Bağımsız Adversarial Critic"))

            // Rendered bloklar da prompt token'ını maskeler (paket özeti kısmı).
            assertTrue(workerT1.contains("[REDACTED]"))
            assertFalse(workerT1.substringAfter("[MODEL HANDOFF]").contains(fakePromptToken))
        }
}
