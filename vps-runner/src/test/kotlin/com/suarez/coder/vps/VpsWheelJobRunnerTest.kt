package com.suarez.coder.vps

import com.suarez.coder.proof.InvariantMiner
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * MockWebServer sahte LLM yanıtlarıyla uçtan uca `:core` entegrasyonu:
 * VpsLocalTools (write_file / patch_file / delete_file / path traversal) +
 * SemanticWheelBus (FailureChord, backpressure) + WheelGearAndThinkingController (carbon clamp) +
 * SecretScanner maskeleme + ProofCarryingPatchGate + Draft PR (allowAutoMerge=false).
 */
class VpsWheelJobRunnerTest {

    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val llmQueue = ConcurrentLinkedQueue<String>()
    private val gitLog = CopyOnWriteArrayList<List<String>>()
    private val gradleCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-runner-test").toFile()
        llm = MockWebServer()
        llm.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val content = llmQueue.poll() ?: """{"summary":"beklenmeyen çağrı","done":true,"actions":[]}"""
                return MockResponse().setResponseCode(200).setBody(chatCompletion(content))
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

    private fun chatCompletion(content: String): String = JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
        .toString()

    private fun workerJson(vararg actions: JSONObject, done: Boolean): String = JSONObject()
        .put("summary", "tur")
        .put("done", done)
        .put("actions", JSONArray().apply { actions.forEach { put(it) } })
        .toString()

    private fun binding(role: String, model: String, locked: Boolean = false) = VpsModelBinding(
        role = role, provider = "test", model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'), apiKey = "sk-test-key-123456", locked = locked,
    )

    private fun fakeTools(dir: File, gradleResults: List<VpsLocalTools.GradleResult>): VpsLocalTools {
        val runner = VpsLocalTools.CommandRunner { args, _ ->
            gitLog += args
            VpsLocalTools.CommandResult(0, "")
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
        )
    }

    @Test
    fun uctan_uca_wheel_v2_failure_chord_ve_draft_pr() = runBlocking {
        val workdir = File(tempRoot, "job-e2e")
        workdir.mkdirs()
        // ProofCarryingPatchGate değişmezi: Hello.kt içinde 'fun hello' asla kaybolamaz.
        File(workdir, ".coder").mkdirs()
        val inv = InvariantMiner.Invariant(
            id = "inv_hello", category = InvariantMiner.Category.BEHAVIORAL,
            description = "hello sözleşmesi korunmalı", targetPathPattern = "Hello.kt", requiredToken = "fun hello",
        )
        File(workdir, ".coder/invariants.json").writeText(JSONArray().put(inv.toJson()).toString())

        val gradleResults = listOf(
            VpsLocalTools.GradleResult(1, "e: Hello.kt:5: unresolved reference: world\nFAILURE: Build failed"),
            VpsLocalTools.GradleResult(1, "e: Hello.kt:5: unresolved reference: world\nFAILURE: Build failed"),
            VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 3s"),
        )
        // LLM senaryosu: plan → işçi t1 (write) → işçi t2 (patch) → Mimar (FailureChord) → işçi t3 (patch)
        llmQueue += "Plan: Hello.kt oluştur, Gradle doğrula."
        llmQueue += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Hello.kt")
                .put("content", "package demo\nval key = \"AIzaSyDUMMYFAKEKEY123456\"\nfun hello() = \"hi\"\n"),
            done = true,
        )
        llmQueue += workerJson(
            JSONObject().put("tool", "patch_file").put("path", "Hello.kt")
                .put("old_block", "fun hello() = \"hi\"")
                .put("new_block", "fun hello() = \"hi \" + world()"),
            done = true,
        )
        llmQueue += "Cerrahi plan: world() fonksiyonunu tanımla; fun hello imzasını koru."
        llmQueue += workerJson(
            JSONObject().put("tool", "patch_file").put("path", "Hello.kt")
                .put("old_block", "fun hello() = \"hi \" + world()")
                .put("new_block", "fun world() = \"world\"\nfun hello() = \"hi \" + world()"),
            done = true,
        )

        val spec = VpsJobSpec(
            repo = "Suarez1907/coder",
            baseBranch = "ccr-cb1cf617-73w6ci",
            newBranch = "feat/kotlin-vps-runner",
            prompt = "Hello.kt dosyasına fun hello ekle ve doğrula",
            bindings = listOf(
                binding("planner", "gemini-4-carbon", locked = true),
                binding("implementer", "qwen/qwen4-max"),
            ),
            githubToken = "ghp_testtoken123456",
            apiKey = "sk-fallback-123456",
            baseUrl = llm.url("/v1").toString().trimEnd('/'),
            model = "fallback-model",
        )
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 6,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            toolsFactory = { _, dir -> fakeTools(dir, gradleResults) },
        )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-e2e")
        runner.run(VpsJobContext(job, registry))

        // 1) Terminal: completed
        assertTrue(job.terminal)
        assertEquals("completed", job.status)
        val events = job.events
        val terminal = events.last()
        assertEquals("completed", terminal.type)
        val payload = JSONObject(terminal.data)
        assertEquals("feat/kotlin-vps-runner", payload.getString("branch"))
        assertTrue(payload.getBoolean("draft"))
        assertFalse(payload.getBoolean("allowAutoMerge"))
        assertEquals("https://github.com/Suarez1907/coder/pull/1", payload.getString("prUrl"))
        assertTrue("Proof 1/1 bekleniyordu: ${payload.getString("proof")}", payload.getString("proof").contains("1/1"))
        assertEquals(1, payload.getInt("failureChords"))

        // 2) :core Wheel olayları: ardışık 2 Gradle hatası → backpressure + FailureChord (İç Halka devri)
        val types = events.map { it.type }
        assertTrue("backpressure bekleniyordu: $types", "backpressure" in types)
        assertTrue("failure_chord bekleniyordu: $types", "failure_chord" in types)
        assertTrue("gradle" in types && "plan" in types && "gear" in types)
        assertEquals(3, gradleCalls.get())

        // 2b) SSE olaylarında insan-okunur "message" alanı (ham JSON dökümü yok)
        val toolEvent = JSONObject(events.first { it.type == "tool" }.data)
        assertEquals("Adım 1 · write_file(Hello.kt)", toolEvent.getString("message"))
        assertEquals(1, toolEvent.getInt("step"))
        val gearEvent = JSONObject(events.first { it.type == "gear" }.data)
        assertTrue("Vites mesajı bekleniyordu: $gearEvent", gearEvent.getString("message").contains("· Hazır"))
        val nonTerminalEvents = events.filterNot { it.terminal }
        assertTrue(
            "Tüm ara olaylarda okunaklı message bekleniyordu",
            nonTerminalEvents.all { evt ->
                val msg = JSONObject(evt.data).optString("message")
                msg.isNotBlank() && !msg.trimStart().startsWith("{")
            },
        )

        // 3) SecretScanner: sahte anahtar maskelendi, gerçek desen dosyada kalmadı
        val hello = File(workdir, "Hello.kt").readText()
        assertTrue(hello.contains("***REDACTED***"))
        assertFalse(hello.contains("AIza"))
        assertTrue(hello.contains("fun world()"))
        assertTrue(hello.contains("fun hello"))

        // 4) Git: worktree + commit + force push (main asla)
        assertTrue(gitLog.any { it.contains("worktree") })
        assertTrue(gitLog.any { it.contains("commit") })
        val push = gitLog.firstOrNull { it.contains("push") }
        assertNotNull(push)
        assertTrue(push!!.contains("HEAD:refs/heads/feat/kotlin-vps-runner"))
        assertTrue(push.contains("--force"))
        assertFalse(gitLog.any { args -> args.any { it.endsWith(":refs/heads/main") } })

        // 5) GitHub: yalnızca Draft PR; merge çağrısı YOK
        val pr = github.takeRequest()
        assertEquals("/repos/Suarez1907/coder/pulls", pr.path)
        val prBody = JSONObject(pr.body.readUtf8())
        assertTrue(prBody.getBoolean("draft"))
        assertEquals("feat/kotlin-vps-runner", prBody.getString("head"))
        assertEquals("ccr-cb1cf617-73w6ci", prBody.getString("base"))
        assertTrue(prBody.getString("body").contains("allowAutoMerge=false"))
        assertEquals(0, github.requestCount - 1) // ek istek (merge vb.) yok

        // 6) Gemini 4 carbon: Mimar turunda xhigh → high clamp, temperature asla yok
        val requests = mutableListOf<RecordedRequest>()
        while (true) requests += llm.takeRequest(1, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
        assertEquals(5, requests.size)
        val architectBody = JSONObject(requests[3].body.readUtf8())
        assertEquals("high", architectBody.getString("thinking_level"))
        assertFalse(architectBody.has("temperature"))
        val workerBody = JSONObject(requests[1].body.readUtf8())
        assertTrue(workerBody.has("reasoning_effort"))
        assertTrue(workerBody.has("temperature"))

        // 7) finally: tüm token'lar bellekten silindi
        assertEquals("", spec.githubToken)
        assertEquals("", spec.apiKey)
        assertTrue(spec.bindings.all { it.apiKey == "" })
    }

    @Test
    fun yerel_araclar_ve_path_traversal_korumasi() {
        val root = File(tempRoot, "tools").apply { mkdirs() }
        val tools = VpsLocalTools(root, commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") })

        tools.writeFile("src/A.kt", "package a\nfun old() = 1\n")
        assertTrue(tools.readFile("src/A.kt").contains("fun old()"))
        assertTrue(tools.rgSearch("fun old").contains("src/A.kt:2:"))

        tools.patchFile("src/A.kt", "fun old() = 1", "fun new() = 2")
        assertTrue(File(root, "src/A.kt").readText().contains("fun new()"))

        // Benzersiz olmayan / bulunamayan old_block reddedilir.
        runCatching { tools.patchFile("src/A.kt", "yok", "x") }.also { assertTrue(it.isFailure) }
        tools.writeFile("src/B.kt", "dup\ndup\n")
        runCatching { tools.patchFile("src/B.kt", "dup", "x") }.also { assertTrue(it.isFailure) }

        // Path traversal ve mutlak yol engeli
        assertTrue(runCatching { tools.writeFile("../evil.txt", "x") }.isFailure)
        assertTrue(runCatching { tools.writeFile("a/../../evil.txt", "x") }.isFailure)
        assertTrue(runCatching { tools.readFile("/etc/passwd") }.isFailure)
        assertFalse(File(tempRoot, "evil.txt").exists())

        tools.writeFile("src/silinecek.txt", "geçici")
        tools.deleteFile("src/silinecek.txt")
        assertFalse(File(root, "src/silinecek.txt").exists())
        assertTrue(tools.staged.paths().contains("src/silinecek.txt"))
        assertEquals(null, tools.staged.edit("src/silinecek.txt")!!.after)
    }

    @Test
    fun rol_cozumleme_kilitli_baglamalar_ezilmez() {
        val runner = VpsWheelJobRunner(workspacesRoot = tempRoot)
        val lockedArchitect = binding("architect", "gemini-4-pro", locked = true)
        val spec = VpsJobSpec(
            repo = "r", baseBranch = "dev", newBranch = "feat/x", prompt = "p",
            bindings = listOf(lockedArchitect, binding("worker", "fast-model")),
            lockedArchitectModel = "baska-model",
        )
        val roles = runner.resolveRoles(spec)
        assertEquals("gemini-4-pro", roles.architect.model) // locked=true → üstüne yazılmadı
        assertEquals("fast-model", roles.outer.model)
        assertEquals("gemini-4-pro", roles.inner.model)

        val unlocked = spec.copy(bindings = listOf(lockedArchitect.copy(locked = false), binding("implementer", "impl")))
        assertEquals("baska-model", runner.resolveRoles(unlocked).architect.model)
        assertEquals("impl", runner.resolveRoles(unlocked).outer.model)
    }

    @Test
    fun deterministik_768_dim_gomme() = runBlocking {
        val backend = JvmCoreEmbeddingBackend()
        val a = backend.embedCoreText("SemanticWheelBus FailureChord testi", com.suarez.coder.memory.EmbeddingRole.QUERY)!!
        val b = backend.embedCoreText("SemanticWheelBus FailureChord testi", com.suarez.coder.memory.EmbeddingRole.DOCUMENT)!!
        assertEquals(768, a.vector.size)
        assertTrue(a.vector.contentEquals(b.vector))
        val cos = com.suarez.coder.memory.CoreEmbeddingBackend.cosine(a.vector, b.vector)
        assertTrue(cos > 0.99)
    }

    @Test
    fun gemini_url_cozumleme_ve_azure_api_key_basligi() = runBlocking {
        assertEquals(
            VpsWheelJobRunner.GEMINI_OPENAI_CHAT_URL,
            VpsWheelJobRunner.resolveChatCompletionsUrl("https://generativelanguage.googleapis.com"),
        )
        assertEquals(
            VpsWheelJobRunner.GEMINI_OPENAI_CHAT_URL,
            VpsWheelJobRunner.resolveChatCompletionsUrl("https://generativelanguage.googleapis.com/v1beta/"),
        )
        assertEquals(
            VpsWheelJobRunner.GEMINI_OPENAI_CHAT_URL,
            VpsWheelJobRunner.resolveChatCompletionsUrl("https://generativelanguage.googleapis.com/v1beta/openai"),
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            VpsWheelJobRunner.resolveChatCompletionsUrl("https://api.deepseek.com/v1/"),
        )
        assertEquals(
            "https://myres.services.ai.azure.com/openai/v1/chat/completions",
            VpsWheelJobRunner.resolveChatCompletionsUrl("https://myres.services.ai.azure.com/openai/v1/chat/completions"),
        )

        assertTrue(VpsWheelJobRunner.isAzureEndpoint("https://myres.services.ai.azure.com/openai/v1"))
        assertTrue(VpsWheelJobRunner.isAzureEndpoint("https://127.0.0.1:8080/v1", provider = "azure_ai"))
        assertFalse(VpsWheelJobRunner.isAzureEndpoint("https://generativelanguage.googleapis.com/v1beta/openai", provider = "gemini"))

        // Gerçek MockWebServer üzerinde Azure sağlayıcısı için api-key + Authorization başlığı gönderilir.
        llmQueue += "Plan: tek turda bitir."
        llmQueue += workerJson(done = true)
        val azureSpec = VpsJobSpec(
            repo = "Suarez1907/coder",
            baseBranch = "ccr-cb1cf617-73w6ci",
            newBranch = "feat/azure-header-check",
            prompt = "Azure başlık testi",
            bindings = listOf(
                VpsModelBinding(
                    role = "planner",
                    provider = "azure_ai",
                    model = "gpt-5.4",
                    baseUrl = llm.url("/v1").toString().trimEnd('/'),
                    apiKey = "az-secret-header-key",
                ),
            ),
            githubToken = "ghp_testtoken123456",
        )
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            toolsFactory = { _, dir -> fakeTools(dir, listOf(VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL"))) },
        )
        val registry = VpsJobRegistry()
        val job = registry.create(azureSpec, "job-azure")
        runner.run(VpsJobContext(job, registry))
        val firstReq = llm.takeRequest()
        assertEquals("az-secret-header-key", firstReq.getHeader("api-key"))
        assertEquals("Bearer az-secret-header-key", firstReq.getHeader("Authorization"))
    }

    @Test
    fun varsayilan_maksimum_isci_turu_en_az_65_ve_okunakli_sse_mesajlari() {
        assertTrue("MAX_WORKER_TURNS >= 65 bekleniyordu", VpsWheelJobRunner.MAX_WORKER_TURNS >= 65)
        assertEquals(65, VpsWheelJobRunner.MAX_WORKER_TURNS)

        assertEquals(
            "Adım 3 · patch_file(CrossModelDiffVerifier.kt)",
            VpsWheelJobRunner.formatToolMessage(3, "patch_file", "app/src/main/java/com/suarez/coder/mesh/CrossModelDiffVerifier.kt"),
        )
        assertEquals("Adım 4 · run_gradle", VpsWheelJobRunner.formatToolMessage(4, "run_gradle"))

        val registry = VpsJobRegistry()
        val job = registry.create(VpsJobSpec("r", "dev", "feat/x", "p"), "job-msg")
        val toolEvt = job.emit("tool", JSONObject().put("step", 3).put("tool", "patch_file").put("path", "a/b/CrossModelDiffVerifier.kt").put("result", "1: package x"))!!
        val stepEvt = job.emit("step", JSONObject().put("step", 2).put("tool", "read_file"))!!
        val stageEvt = job.emit("stage", JSONObject().put("stage", "Vites 2"))!!

        assertEquals("Adım 3 · patch_file(CrossModelDiffVerifier.kt)", JSONObject(toolEvt.data).getString("message"))
        assertEquals("Adım 2 · read_file", JSONObject(stepEvt.data).getString("message"))
        assertEquals("Vites 2 · Hazır", JSONObject(stageEvt.data).getString("message"))
    }
}
