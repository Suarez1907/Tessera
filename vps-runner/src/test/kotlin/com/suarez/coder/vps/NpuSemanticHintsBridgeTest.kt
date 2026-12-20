package com.suarez.coder.vps

import com.suarez.coder.wheel.NpuVirtualMemoryMmu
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * NPU-Guided Hybrid Bridge — :vps-runner tarafı:
 * `npu_semantic_hints` payload parse (var/yok/bozuk), işçi sistem bağlamına prompt enjeksiyonu,
 * WheelStateLedger kaydı ve SSE bilgi olayı; eski istemcilerle %100 geriye uyum.
 */
class NpuSemanticHintsBridgeTest {

    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val llmQueue = ConcurrentLinkedQueue<String>()
    private val gitLog = CopyOnWriteArrayList<List<String>>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("npu-bridge-test").toFile()
        llm = MockWebServer()
        llm.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val content = llmQueue.poll() ?: """{"summary":"beklenmeyen çağrı","done":true,"actions":[]}"""
                writtenPaths += FakeWorkerChanges.writtenPaths(content)
                val body = JSONObject()
                    .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
                    .toString()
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

    private fun hintsJson(): JSONObject = JSONObject()
        .put(
            "topFiles",
            JSONArray()
                .put(
                    JSONObject()
                        .put("path", "app/src/Http.kt")
                        .put("score", 0.032)
                        .put("matchedLineRanges", JSONArray().put(JSONObject().put("start", 12).put("end", 40))),
                )
                .put(
                    JSONObject()
                        .put("path", "app/src/Retry.kt")
                        .put("score", 0.021)
                        .put("matchedLineRanges", JSONArray().put(JSONObject().put("start", 1).put("end", 25))),
                ),
        )
        .put("semanticCapsule", "NPU-seçimli mimari özet: Http retry backoff")
        .put("npuBackend", "BM25 + NPU (768-dim RRF)")
        .put("latencyMs", 42L)

    private fun basePayload(): JSONObject = JSONObject()
        .put("repo", "Suarez1907/coder")
        .put("baseBranch", "ccr-cb1cf617-73w6ci")
        .put("prompt", "Http retry düzelt")

    // ---------------------------------------------------------------- payload parse

    @Test
    fun payloadWithoutHintsStaysBackwardCompatible() {
        val spec = VpsJobSpec.fromJson(basePayload(), "job-legacy")
        assertNull("Eski istemcide npuSemanticHints null olmalı", spec.npuSemanticHints)
        assertEquals("", VpsJobSpec.renderNpuHintsBlock(spec.npuSemanticHints))
        assertFalse(spec.allowAutoMerge)
        assertTrue(spec.blockMain)
    }

    @Test
    fun payloadWithHintsParsesObjectAndStringForms() {
        // 1. JSONObject formu
        val objSpec = VpsJobSpec.fromJson(basePayload().put("npu_semantic_hints", hintsJson()), "job-obj")
        assertNotNull(objSpec.npuSemanticHints)
        assertEquals(2, objSpec.npuSemanticHints!!.getJSONArray("topFiles").length())
        assertEquals(42L, objSpec.npuSemanticHints!!.getLong("latencyMs"))

        // 2. JSON string formu
        val strSpec = VpsJobSpec.fromJson(
            basePayload().put("npu_semantic_hints", hintsJson().toString()),
            "job-str",
        )
        assertNotNull(strSpec.npuSemanticHints)
        assertEquals("app/src/Http.kt", strSpec.npuSemanticHints!!.getJSONArray("topFiles").getJSONObject(0).getString("path"))

        // 3. Bozuk veri güvenle null sayılır (çökme yok)
        assertNull(VpsJobSpec.parseNpuSemanticHints("bozuk-json"))
        assertNull(VpsJobSpec.parseNpuSemanticHints(JSONObject()))
        assertNull(VpsJobSpec.parseNpuSemanticHints(42))
        val brokenSpec = VpsJobSpec.fromJson(basePayload().put("npu_semantic_hints", "bozuk"), "job-broken")
        assertNull(brokenSpec.npuSemanticHints)
    }

    // ---------------------------------------------------------------- prompt enjeksiyonu

    @Test
    fun renderNpuHintsBlockContainsInstructionPathsRangesAndCapsule() {
        val block = VpsJobSpec.renderNpuHintsBlock(hintsJson())
        assertTrue("NPU talimatı eksik: $block", block.contains(VpsJobSpec.NPU_HINTS_INSTRUCTION))
        assertTrue(block.contains("windowed read_file"))
        assertTrue(block.contains("app/src/Http.kt"))
        assertTrue(block.contains("12-40"))
        assertTrue(block.contains("app/src/Retry.kt"))
        assertTrue(block.contains("NPU-seçimli mimari özet"))
        assertTrue(block.contains("42 ms"))

        // İpuçları yoksa / boşsa blok boş string (eski akış bayt bazında değişmez).
        assertEquals("", VpsJobSpec.renderNpuHintsBlock(null))
        assertEquals("", VpsJobSpec.renderNpuHintsBlock(JSONObject()))
        assertEquals("", VpsJobSpec.renderNpuHintsBlock(JSONObject().put("topFiles", JSONArray())))
    }

    @Test
    fun workerSystemContentInjectsHintsOnlyWhenPresent() {
        val prefix = "[HYPER-WHEEL SHARED CONTEXT SNAPSHOT v2]\nstatik önek"
        val legacy = VpsWheelJobRunner.composeWorkerSystemContent(prefix, "")
        assertTrue(legacy.startsWith(prefix))
        assertFalse("İpucu yokken NPU bloğu enjekte edilmemeli", legacy.contains("NPU SEMANTİK İPUÇLARI"))
        assertTrue(legacy.contains("[PROTOKOL]"))

        val block = VpsJobSpec.renderNpuHintsBlock(hintsJson())
        val guided = VpsWheelJobRunner.composeWorkerSystemContent(prefix, block)
        assertTrue(guided.startsWith(prefix))
        assertTrue(guided.contains(VpsJobSpec.NPU_HINTS_INSTRUCTION))
        assertTrue(guided.contains("app/src/Http.kt"))
        assertTrue("Protokol sonda kalmalı", guided.lastIndexOf("[PROTOKOL]") > guided.indexOf("NPU SEMANTİK İPUÇLARI"))
    }

    @Test
    fun wheelStateLedgerRecordsAndClearsNpuHints() {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        val baseline = ledger.renderDeterministicContractSummary()
        assertFalse("Varsayılan L1 özeti NPU satırı içermemeli", baseline.contains("NPU Semantik İpuçları"))

        ledger.recordNpuSemanticHints("EmbeddingGemma 2 · 2 dosya · 42 ms · önce windowed read_file ile incele: app/src/Http.kt")
        val summary = ledger.renderDeterministicContractSummary()
        assertTrue(summary.contains("NPU Semantik İpuçları (EmbeddingGemma 2)"))
        assertTrue(summary.contains("app/src/Http.kt"))
        assertTrue(ledger.npuSemanticHints.contains("42 ms"))

        // Boş kayıt temizler; reset de temizler.
        ledger.recordNpuSemanticHints("   ")
        assertFalse(ledger.renderDeterministicContractSummary().contains("NPU Semantik İpuçları"))
        ledger.recordNpuSemanticHints("tekrar")
        ledger.reset()
        assertEquals("", ledger.npuSemanticHints)
    }

    // ---------------------------------------------------------------- uçtan uca SSE + enjeksiyon

    @Test
    fun endToEndHintsEmitSseInfoEventAndInjectWorkerAndPlannerContext() = runBlocking {
        val workdir = File(tempRoot, "job-npu-e2e").apply { mkdirs() }
        File(workdir, "Http.kt").writeText("package net\nfun retry() = 1\n")

        llmQueue += "Plan: Http.kt içindeki retry fonksiyonunu düzelt."
        llmQueue += JSONObject()
            .put("summary", "tur")
            .put("done", true)
            .put(
                "actions",
                JSONArray().put(
                    JSONObject().put("tool", "patch_file").put("path", "Http.kt")
                        .put("old_block", "fun retry() = 1")
                        .put("new_block", "fun retry() = 2"),
                ),
            )
            .toString()

        val spec = VpsJobSpec.fromJson(
            JSONObject()
                .put("repo", "Suarez1907/coder")
                .put("baseBranch", "main")
                .put("newBranch", "feat/npu-guided-hybrid-vps-bridge")
                .put("prompt", "Http retry düzelt")
                .put("enableCriticReview", false)
                .put(
                    "modelBindings",
                    JSONArray().put(
                        JSONObject().put("role", "planner").put("provider", "test").put("model", "gemini-4-carbon")
                            .put("baseUrl", llm.url("/v1").toString().trimEnd('/')).put("apiKey", "sk-test-key-123456")
                            .put("locked", true),
                    ),
                )
                .put("githubToken", "***REDACTED***23456")
                .put("npu_semantic_hints", hintsJson()),
            "job-npu-e2e",
        )
        val tools = VpsLocalTools(
            root = workdir,
            commandRunner = { args, _ ->
                gitLog += args
                FakeWorkerChanges.commandResult(args, writtenPaths)
            },
            gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 2s") },
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
        )
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            maxWorkerTurns = 4,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            toolsFactory = { _, _ -> tools },
        )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-npu-e2e")
        runner.run(VpsJobContext(job, registry))

        assertTrue(job.terminal)
        assertEquals("completed", job.status)

        // 1. SSE bilgi olayı: "NPU semantik ipuçları yüklendi: X dosya · Y ms"
        val npuEvent = job.events.firstOrNull { it.type == "npu_hints" }
        assertNotNull("npu_hints SSE olayı bekleniyordu: ${job.events.map { it.type }}", npuEvent)
        val npuPayload = JSONObject(npuEvent!!.data)
        assertEquals(2, npuPayload.getInt("files"))
        assertEquals(42L, npuPayload.getLong("latencyMs"))
        assertEquals("NPU semantik ipuçları yüklendi: 2 dosya · 42 ms", npuPayload.getString("message"))

        // 2. Planner ve işçi bağlamına enjeksiyon
        val requests = mutableListOf<RecordedRequest>()
        while (true) requests += llm.takeRequest(1, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
        assertTrue("En az 2 LLM çağrısı bekleniyordu", requests.size >= 2)
        val plannerBody = JSONObject(requests[0].body.readUtf8())
        val plannerText = plannerBody.getJSONArray("messages").toString()
        assertTrue("Planner bağlamı NPU talimatı içermeli", plannerText.contains("EmbeddingGemma 2"))
        val workerBody = JSONObject(requests[1].body.readUtf8())
        val workerSystem = workerBody.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue("İşçi sistem bağlamı NPU talimatı içermeli", workerSystem.contains(VpsJobSpec.NPU_HINTS_INSTRUCTION))
        assertTrue("İşçi sistem bağlamı ipucu dosyalarını içermeli", workerSystem.contains("app/src/Http.kt"))
        assertTrue("İşçi sistem bağlamı satır aralıklarını içermeli", workerSystem.contains("12-40"))

        // 3. Kırmızı çizgiler korunur
        val terminalPayload = JSONObject(job.events.last().data)
        assertFalse(terminalPayload.getBoolean("allowAutoMerge"))
        assertTrue(terminalPayload.getBoolean("draft"))
    }

    @Test
    fun endToEndWithoutHintsEmitsNoNpuEventAndKeepsLegacySystemContent() = runBlocking {
        val workdir = File(tempRoot, "job-legacy-e2e").apply { mkdirs() }
        File(workdir, "Http.kt").writeText("package net\nfun retry() = 1\n")

        llmQueue += "Plan: Http.kt düzelt."
        llmQueue += JSONObject()
            .put("summary", "tur")
            .put("done", true)
            .put(
                "actions",
                JSONArray().put(
                    JSONObject().put("tool", "patch_file").put("path", "Http.kt")
                        .put("old_block", "fun retry() = 1")
                        .put("new_block", "fun retry() = 3"),
                ),
            )
            .toString()

        val spec = VpsJobSpec.fromJson(
            JSONObject()
                .put("repo", "Suarez1907/coder")
                .put("baseBranch", "main")
                .put("newBranch", "feat/legacy-no-hints")
                .put("prompt", "Http retry düzelt")
                .put("enableCriticReview", false)
                .put(
                    "modelBindings",
                    JSONArray().put(
                        JSONObject().put("role", "planner").put("provider", "test").put("model", "gemini-4-carbon")
                            .put("baseUrl", llm.url("/v1").toString().trimEnd('/')).put("apiKey", "sk-test-key-123456"),
                    ),
                )
                .put("githubToken", "***REDACTED***23456"),
            "job-legacy-e2e",
        )
        val tools = VpsLocalTools(
            root = workdir,
            commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
            gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
        )
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            maxWorkerTurns = 4,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            toolsFactory = { _, _ -> tools },
        )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-legacy-e2e")
        runner.run(VpsJobContext(job, registry))

        assertEquals("completed", job.status)
        assertTrue("İpucu yokken npu_hints olayı yayınlanmamalı", job.events.none { it.type == "npu_hints" })
        val requests = mutableListOf<RecordedRequest>()
        while (true) requests += llm.takeRequest(1, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
        val workerSystem = JSONObject(requests[1].body.readUtf8())
            .getJSONArray("messages").getJSONObject(0).getString("content")
        assertFalse("Eski istemci sistem bağlamı değişmemeli", workerSystem.contains("NPU SEMANTİK İPUÇLARI"))
    }
}
