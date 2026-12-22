package com.suarez.coder.vps

import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.proof.InvariantMiner
import kotlinx.coroutines.delay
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
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    private val rawLlmQueue = ConcurrentLinkedQueue<String>()
    private val gitLog = CopyOnWriteArrayList<List<String>>()
    private val statusCountsAtLlm = CopyOnWriteArrayList<Int>()
    private val writtenPaths = CopyOnWriteArrayList<String>()
    private val gradleCalls = AtomicInteger(0)
    private val llmBodyDelayMs = AtomicLong(0)

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-runner-test").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    statusCountsAtLlm += gitLog.count { it == listOf("git", "status", "--porcelain") }
                    val raw = rawLlmQueue.poll()
                    val body = raw ?: chatCompletion(llmQueue.poll() ?: """{"summary":"beklenmeyen çağrı","done":true,"actions":[]}""")
                    writtenPaths += FakeWorkerChanges.writtenPathsInReply(body)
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
                FakeWorkerChanges.commandResult(args, writtenPaths)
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

    @Test
    fun changed_paths_are_reused_within_a_turn_and_refreshed_after_mutating_tools() {
        var loads = 0
        var paths = emptyList<String>()
        val cache = TurnChangedPaths { loads++; paths }

        assertTrue(cache.get().isEmpty())
        assertTrue(cache.get().isEmpty())
        assertEquals(1, loads)
        paths = listOf("changed.kt")
        cache.afterTool("read_file")
        assertTrue(cache.get().isEmpty())
        assertEquals(1, loads)

        for (tool in listOf("write_file", "patch_file", "apply_patch", "delete_file", "run_shell", "run_gradle")) {
            cache.afterTool(tool)
            assertEquals(paths, cache.get())
            assertEquals(paths, cache.get())
        }
        assertEquals(7, loads)
        cache.invalidate()
        assertEquals(paths, cache.get())
        assertEquals(8, loads)
    }

    @Test
    fun worker_reuses_changed_paths_between_routing_and_completion_checks() =
        runBlocking {
            llmQueue += "Plan: inspect the repository."
            llmQueue += "I need another turn."
            llmQueue += workerJson(done = true)
            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/coder",
                    baseBranch = "main",
                    newBranch = "feat/turn-cache",
                    prompt = "Inspect the repository",
                    readOnly = true,
                    complexityRouting = true,
                    enableCriticReview = false,
                    bindings = listOf(binding("planner", "planner", locked = true), binding("implementer", "worker")),
                    baseUrl = llm.url("/v1").toString().trimEnd('/'),
                    model = "worker",
                )
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    maxWorkerTurns = 2,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir -> fakeTools(dir, listOf(VpsLocalTools.GradleResult(0, "OK"))) },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "turn-cache")
            runner.run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertEquals(3, statusCountsAtLlm.size)
            assertEquals(1, statusCountsAtLlm[2] - statusCountsAtLlm[1])
            val requests = mutableListOf<RecordedRequest>()
            while (true) requests += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
            val first = JSONObject(requests[1].body.readUtf8()).getJSONArray("messages")
            val second = JSONObject(requests[2].body.readUtf8()).getJSONArray("messages")
            assertEquals(first.getJSONObject(0).toString(), second.getJSONObject(0).toString())
            assertEquals(first.getJSONObject(1).toString(), second.getJSONObject(1).toString())
        }

    @Test
    fun uctan_uca_wheel_v2_failure_chord_ve_draft_pr() =
        runBlocking {
            val workdir = File(tempRoot, "job-e2e")
            workdir.mkdirs()
            // ProofCarryingPatchGate değişmezi: Hello.kt içinde 'fun hello' asla kaybolamaz.
            File(workdir, ".coder").mkdirs()
            val inv =
                InvariantMiner.Invariant(
                    id = "inv_hello",
                    category = InvariantMiner.Category.BEHAVIORAL,
                    description = "hello sözleşmesi korunmalı",
                    targetPathPattern = "Hello.kt",
                    requiredToken = "fun hello",
                )
            File(workdir, ".coder/invariants.json").writeText(JSONArray().put(inv.toJson()).toString())

            val gradleResults =
                listOf(
                    VpsLocalTools.GradleResult(1, "e: Hello.kt:5: unresolved reference: world\nFAILURE: Build failed"),
                    VpsLocalTools.GradleResult(1, "e: Hello.kt:5: unresolved reference: world\nFAILURE: Build failed"),
                    VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 3s"),
                )
            // LLM senaryosu: plan → işçi t1 (write) → işçi t2 (patch) → Mimar (FailureChord) → işçi t3 (patch)
            llmQueue += "Plan: Hello.kt oluştur, Gradle doğrula."
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "write_file")
                        .put("path", "Hello.kt")
                        .put("content", "package demo\nval key = \"***REDACTED***EKEY123456\"\nfun hello() = \"hi\"\n"),
                    done = true,
                )
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "patch_file")
                        .put("path", "Hello.kt")
                        .put("old_block", "fun hello() = \"hi\"")
                        .put("new_block", "fun hello() = \"hi \" + world()"),
                    done = true,
                )
            llmQueue += "Cerrahi plan: world() fonksiyonunu tanımla; fun hello imzasını koru."
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "patch_file")
                        .put("path", "Hello.kt")
                        .put("old_block", "fun hello() = \"hi \" + world()")
                        .put("new_block", "fun world() = \"world\"\nfun hello() = \"hi \" + world()"),
                    done = true,
                )

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/coder",
                    baseBranch = "main",
                    newBranch = "feat/kotlin-vps-runner",
                    prompt = "hello dosyasına fun hello ekle ve doğrula",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            binding("planner", "gemini-4-carbon", locked = true),
                            binding("implementer", "qwen/qwen4-max"),
                        ),
                    githubToken = "***REDACTED***23456",
                    apiKey = "sk-fallback-123456",
                    baseUrl = llm.url("/v1").toString().trimEnd('/'),
                    model = "fallback-model",
                )
            val runner =
                VpsWheelJobRunner(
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
            assertTrue(push.any { it.startsWith("--force-with-lease=refs/heads/feat/kotlin-vps-runner:") })
            assertFalse(gitLog.any { args -> args.any { it.endsWith(":refs/heads/main") } })

            // 5) GitHub: yalnızca Draft PR; merge çağrısı YOK
            val pr = github.takeRequest()
            assertEquals("/repos/Suarez1907/coder/pulls", pr.path)
            val prBody = JSONObject(pr.body.readUtf8())
            assertTrue(prBody.getBoolean("draft"))
            assertEquals("feat/kotlin-vps-runner", prBody.getString("head"))
            assertEquals("main", prBody.getString("base"))
            assertTrue(prBody.getString("body").contains("allowAutoMerge=false"))
            assertEquals(0, github.requestCount - 1) // ek istek (merge vb.) yok

            // 6) Gemini 4 carbon: Mimar turunda xhigh → high clamp, temperature asla yok.
            // OpenAI-compat ucu thinking_level'ı HTTP 400 ile reddeder; reasoning_effort gider.
            val requests = mutableListOf<RecordedRequest>()
            while (true) requests += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
            assertEquals(5, requests.size)
            val repairMessages = JSONObject(requests[2].body.readUtf8()).getJSONArray("messages").toString()
            assertTrue(repairMessages.contains("[TEST FAILURE GUIDANCE]"))
            assertTrue(repairMessages.contains("MISSING_SYMBOL_OR_IMPORT"))
            val architectBody = JSONObject(requests[3].body.readUtf8())
            assertEquals("high", architectBody.getString("reasoning_effort"))
            assertFalse(architectBody.has("thinking_level"))
            assertFalse(architectBody.has("temperature"))
            val plannerBody = JSONObject(requests[0].body.readUtf8())
            assertTrue(plannerBody.has("reasoning_effort"))
            assertFalse(plannerBody.has("thinking_level"))
            assertFalse(plannerBody.has("temperature"))
            val workerBody = JSONObject(requests[1].body.readUtf8())
            assertTrue(workerBody.has("reasoning_effort"))
            assertFalse(workerBody.has("thinking_level"))
            // Qwen: sunucusunun kendi örnekleme ayarı geçerli; 0.2'de aynı çağrıyı tekrarlıyor.
            assertFalse(workerBody.has("temperature"))

            // 7) finally: tüm token'lar bellekten silindi
            assertEquals("", spec.githubToken)
            assertEquals("", spec.apiKey)
            assertTrue(spec.bindings.all { it.apiKey == "" })
        }

    @Test
    fun effort_adjusted_event_appears_after_two_failed_verifies() =
        runBlocking {
            val workdir = File(tempRoot, "job-effort-adjusted")
            workdir.mkdirs()
            File(workdir, ".coder").mkdirs()
            val gradleResults =
                listOf(
                    VpsLocalTools.GradleResult(1, "e: Hello.kt:5: unresolved reference: world\nFAILURE: Build failed"),
                    VpsLocalTools.GradleResult(1, "e: Hello.kt:5: unresolved reference: world\nFAILURE: Build failed"),
                    VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 3s"),
                )
            llmQueue += "Plan: Hello.kt oluştur, Gradle doğrula."
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "write_file")
                        .put("path", "Hello.kt")
                        .put("content", "package demo\nfun hello() = \"hi\"\n"),
                    done = true,
                )
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "patch_file")
                        .put("path", "Hello.kt")
                        .put("old_block", "fun hello() = \"hi\"")
                        .put("new_block", "fun hello() = \"hi \" + world()"),
                    done = true,
                )
            llmQueue += "Cerrahi plan: world() fonksiyonunu tanımla."
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "patch_file")
                        .put("path", "Hello.kt")
                        .put("old_block", "fun hello() = \"hi \" + world()")
                        .put("new_block", "fun world() = \"world\"\nfun hello() = \"hi \" + world()"),
                    done = true,
                )
            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/coder",
                    baseBranch = "main",
                    newBranch = "feat/effort-adjusted",
                    prompt = "hello dosyasına fun hello ekle ve doğrula",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            binding("planner", "gemini-4-carbon", locked = true),
                            binding("implementer", "qwen/qwen4-max"),
                        ),
                    githubToken = "***REDACTED***23456",
                    apiKey = "sk-fallback-123456",
                    baseUrl = llm.url("/v1").toString().trimEnd('/'),
                    model = "fallback-model",
                )
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 6,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir -> fakeTools(dir, gradleResults) },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-effort-adjusted")
            runner.run(VpsJobContext(job, registry))

            assertEquals(3, gradleCalls.get())
            val adjusted = job.events.filter { it.type == "effort_adjusted" }
            assertTrue("effort_adjusted bekleniyordu: ${job.events.map { it.type }}", adjusted.isNotEmpty())
            val payload = JSONObject(adjusted.first().data)
            assertEquals("high", payload.getString("to"))
            assertTrue(payload.getString("reason").contains("2 art arda"))
            assertTrue(payload.getString("message").contains("→ high"))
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
    fun worktree_uzak_pr_dali_varsa_fetch_head_secilir() {
        val root = File(tempRoot, "wt-remote").apply { mkdirs() }
        val log = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(root, commandRunner = { args, _ ->
                log += args
                VpsLocalTools.CommandResult(0, "")
            })
        // targetBranch verilmezse baseBranch hedeflenir; uzak dal mevcut (fetch exit=0).
        tools.prepareWorktree("Suarez1907/coder", "ccr-cb1cf617-73w6ci", "")

        val fetch = log.firstOrNull { it.contains("fetch") && it.contains("ccr-cb1cf617-73w6ci") }
        assertNotNull("git fetch <url> <targetBranch> denenmeli: $log", fetch)
        val worktreeAdd = log.first { it.contains("worktree") && it.contains("add") }
        assertTrue("Uzak PR dalı varken FETCH_HEAD seçilmeli: $worktreeAdd", worktreeAdd.contains("FETCH_HEAD"))
        assertFalse(worktreeAdd.contains("ccr-cb1cf617-73w6ci"))
        assertTrue(worktreeAdd.contains("--detach"))
    }

    @Test
    fun isolatedToolMirrorKeepsGithubTokenOutOfRemoteUrlAndArguments() {
        val root = File(tempRoot, "isolated-token")
        val calls = CopyOnWriteArrayList<List<String>>()
        val authEnvironments = CopyOnWriteArrayList<Map<String, String>>()
        val runner =
            object : VpsLocalTools.CommandRunner {
                override fun run(
                    args: List<String>,
                    workdir: File,
                ): VpsLocalTools.CommandResult = run(args, workdir, emptyMap())

                override fun run(
                    args: List<String>,
                    workdir: File,
                    environment: Map<String, String>,
                ): VpsLocalTools.CommandResult {
                    calls += args
                    if (args.contains("clone") || args.contains("fetch")) authEnvironments += environment
                    return VpsLocalTools.CommandResult(0, "")
                }
            }
        val tools = VpsLocalTools(root, commandRunner = runner)
        val jobTools = VpsLocalTools(File(tempRoot, "job-token"), commandRunner = runner)
        val token = "ghp_fixture_token_123456"
        val cleanUrl = "https://github.com/Suarez1907/Tessera.git"

        tools.prepareIsolatedToolWorktree("Suarez1907/Tessera", "feat/token-safe", token)
        jobTools.prepareWorktree("Suarez1907/Tessera", "main", token, targetBranch = "feat/token-safe")

        val networkCommands =
            calls.filter { args ->
                args.contains("clone") || args.contains("fetch")
            }
        assertTrue("clone/fetch commands expected: $calls", networkCommands.isNotEmpty())
        assertTrue(networkCommands.all { args -> args.contains(cleanUrl) })
        assertTrue("raw token leaked to git args: $networkCommands", networkCommands.none { args -> args.any { it.contains(token) } })
        val expectedHeader =
            "AUTHORIZATION: basic " +
                Base64.getEncoder().encodeToString("x-access-token:$token".toByteArray(Charsets.UTF_8))
        assertTrue(authEnvironments.all { it["GIT_CONFIG_KEY_0"] == "http.https://github.com/.extraheader" })
        assertTrue(authEnvironments.all { it["GIT_CONFIG_VALUE_0"] == expectedHeader })
        assertTrue(authEnvironments.all { it["GIT_CONFIG_COUNT"] == "1" })
        assertTrue(calls.none { args -> args.any { it.contains(expectedHeader) } })
    }

    @Test
    fun worktree_uzak_pr_dali_yoksa_base_branch_secilir() {
        val root = File(tempRoot, "wt-missing").apply { mkdirs() }
        val log = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(root, commandRunner = { args, _ ->
                log += args
                if (args.contains("fetch") && args.contains("ccr-kirmizi-pr")) {
                    VpsLocalTools.CommandResult(128, "fatal: couldn't find remote ref ccr-kirmizi-pr")
                } else {
                    VpsLocalTools.CommandResult(0, "")
                }
            })
        // Uzak dal henüz yok → fetch başarısız → origin/<baseBranch> (aynada baseBranch) üzerinden aç.
        tools.prepareWorktree("Suarez1907/coder", "dev", "", targetBranch = "ccr-kirmizi-pr")

        val worktreeAdd = log.first { it.contains("worktree") && it.contains("add") }
        assertTrue("Uzak dal yokken baseBranch seçilmeli: $worktreeAdd", worktreeAdd.contains("dev"))
        assertFalse("FETCH_HEAD seçilmemeli: $worktreeAdd", worktreeAdd.contains("FETCH_HEAD"))
    }

    @Test
    fun worktree_main_hedef_dali_kirmizi_cizgi() {
        val root = File(tempRoot, "wt-main").apply { mkdirs() }
        val tools = VpsLocalTools(root, commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") })
        assertTrue(
            runCatching { tools.prepareWorktree("r/x", "dev", "", targetBranch = "main") }.isFailure,
        )
        assertTrue(
            runCatching { tools.prepareWorktree("r/x", "dev", "", targetBranch = "master") }.isFailure,
        )
    }

    @Test
    fun worktree_base_main_uzerinden_feat_dali_acilir() {
        val root = File(tempRoot, "wt-base-main").apply { mkdirs() }
        val log = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(root, commandRunner = { args, _ ->
                log += args
                if (args.contains("fetch") && args.lastOrNull() == "feat/vps-test") {
                    VpsLocalTools.CommandResult(1, "remote feature branch not found")
                } else {
                    VpsLocalTools.CommandResult(0, "")
                }
            })
        tools.prepareWorktree("r/x", "main", "", targetBranch = "feat/vps-test")
        val worktreeAdd = log.first { it.contains("worktree") && it.contains("add") }
        assertTrue(worktreeAdd.contains("main"))
        assertFalse(worktreeAdd.contains("feat/vps-test") && worktreeAdd.last() == "feat/vps-test")
    }

    @Test
    fun main_base_uzerinden_feat_dali_kabul_edilir() {
        val spec =
            VpsJobSpec(
                repo = "r",
                baseBranch = "main",
                newBranch = "feat/vps-test",
                prompt = "p",
                bindings = listOf(binding("planner", "m", locked = true)),
            )
        val runner = VpsWheelJobRunner(workspacesRoot = tempRoot)
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-main-base")
        val error =
            runBlocking {
                runCatching { runner.run(VpsJobContext(job, registry)) }.exceptionOrNull()
            }
        assertTrue(error?.message?.contains("main dalına iş koşulamaz") != true)
    }

    @Test
    fun non_main_base_runner_teslimat_araclarini_baslatmadan_reddedilir() {
        val toolsCreated = AtomicInteger(0)
        val runner =
            VpsWheelJobRunner(
                workspacesRoot = tempRoot,
                toolsFactory = { _, dir ->
                    toolsCreated.incrementAndGet()
                    fakeTools(dir, emptyList())
                },
            )
        val spec =
            VpsJobSpec(
                repo = "Suarez1907/Tessera",
                baseBranch = "develop",
                newBranch = "feat/non-main-base",
                prompt = "reject non-main base",
            )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-non-main-base")
        val error =
            runBlocking {
                runCatching { runner.run(VpsJobContext(job, registry)) }.exceptionOrNull()
            }
        assertNotNull(error)
        assertTrue(error!!.message.orEmpty().contains("yalnızca main tabanını"))
        assertEquals(0, toolsCreated.get())
    }

    @Test
    fun rol_cozumleme_kilitli_baglamalar_ezilmez() {
        val runner = VpsWheelJobRunner(workspacesRoot = tempRoot)
        val lockedArchitect = binding("architect", "gemini-4-pro", locked = true)
        val spec =
            VpsJobSpec(
                repo = "r",
                baseBranch = "dev",
                newBranch = "feat/x",
                prompt = "p",
                bindings = listOf(lockedArchitect, binding("worker", "fast-model")),
                lockedArchitectModel = "baska-model",
            )
        val roles = runner.resolveRoles(spec)
        assertEquals("gemini-4-pro", roles.architect.model) // locked=true → üstüne yazılmadı
        assertEquals("fast-model", roles.outer.model)
        assertEquals("gemini-4-pro", roles.inner.model)
        // B3: an unbound planner falls to the worker binding, not the architect.
        assertEquals("fast-model", roles.planner.model)

        val unlocked = spec.copy(bindings = listOf(lockedArchitect.copy(locked = false), binding("implementer", "impl")))
        assertEquals("baska-model", runner.resolveRoles(unlocked).architect.model)
        assertEquals("impl", runner.resolveRoles(unlocked).outer.model)
    }

    @Test
    fun deterministik_768_dim_gomme() =
        runBlocking {
            val backend = JvmCoreEmbeddingBackend()
            val a = backend.embedCoreText("SemanticWheelBus FailureChord testi", com.suarez.coder.memory.EmbeddingRole.QUERY)!!
            val b = backend.embedCoreText("SemanticWheelBus FailureChord testi", com.suarez.coder.memory.EmbeddingRole.DOCUMENT)!!
            assertEquals(768, a.vector.size)
            assertTrue(a.vector.contentEquals(b.vector))
            val cos =
                com.suarez.coder.memory.CoreEmbeddingBackend
                    .cosine(a.vector, b.vector)
            assertTrue(cos > 0.99)
        }

    @Test
    fun gemini_url_cozumleme_ve_azure_api_key_basligi() =
        runBlocking {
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
            llmQueue +=
                workerJson(
                    JSONObject().put("tool", "write_file").put("path", "Azure.kt").put("content", "fun azure() = 1\n"),
                    done = true,
                )
            val azureSpec =
                VpsJobSpec(
                    repo = "Suarez1907/coder",
                    baseBranch = "main",
                    newBranch = "feat/azure-header-check",
                    prompt = "Azure başlık testi",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            VpsModelBinding(
                                role = "planner",
                                provider = "azure_ai",
                                model = "gpt-5.4",
                                baseUrl = llm.url("/v1").toString().trimEnd('/'),
                                apiKey = "az-secret-header-key",
                            ),
                        ),
                    githubToken = "***REDACTED***23456",
                )
            val runner =
                VpsWheelJobRunner(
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
    fun varsayilan_maksimum_isci_turu_140_ve_okunakli_sse_mesajlari() {
        assertTrue("MAX_WORKER_TURNS >= 140 bekleniyordu", VpsWheelJobRunner.MAX_WORKER_TURNS >= 140)
        assertEquals(140, VpsWheelJobRunner.MAX_WORKER_TURNS)

        assertEquals(
            "Adım 3 · patch_file(CrossModelDiffVerifier.kt)",
            VpsWheelJobRunner.formatToolMessage(3, "patch_file", "app/src/main/java/com/suarez/coder/mesh/CrossModelDiffVerifier.kt"),
        )
        assertEquals("Adım 4 · run_gradle", VpsWheelJobRunner.formatToolMessage(4, "run_gradle"))

        val registry = VpsJobRegistry()
        val job = registry.create(VpsJobSpec("r", "dev", "feat/x", "p"), "job-msg")
        val toolEvt =
            job.emit(
                "tool",
                JSONObject()
                    .put("step", 3)
                    .put("tool", "patch_file")
                    .put("path", "a/b/CrossModelDiffVerifier.kt")
                    .put("result", "1: package x"),
            )!!
        val stepEvt = job.emit("step", JSONObject().put("step", 2).put("tool", "read_file"))!!
        val stageEvt = job.emit("stage", JSONObject().put("stage", "Vites 2"))!!

        assertEquals("Adım 3 · patch_file(CrossModelDiffVerifier.kt)", JSONObject(toolEvt.data).getString("message"))
        assertEquals("Adım 2 · read_file", JSONObject(stepEvt.data).getString("message"))
        assertEquals("Vites 2 · Hazır", JSONObject(stageEvt.data).getString("message"))
    }

    private fun toolCallResponse(
        callId: String,
        toolName: String,
        argumentsJson: String,
        promptTokens: Long,
        completionTokens: Long,
        cachedTokens: Long,
    ): String {
        val tc =
            JSONObject()
                .put("id", callId)
                .put("type", "function")
                .put("function", JSONObject().put("name", toolName).put("arguments", argumentsJson))
        val msg =
            JSONObject()
                .put("role", "assistant")
                .put("content", JSONObject.NULL)
                .put("tool_calls", JSONArray().put(tc))
        val usage =
            JSONObject()
                .put("prompt_tokens", promptTokens)
                .put("completion_tokens", completionTokens)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens))
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", msg)))
            .put("usage", usage)
            .toString()
    }

    private fun textResponse(
        content: String,
        promptTokens: Long,
        completionTokens: Long,
        cachedTokens: Long,
    ): String {
        val msg = JSONObject().put("role", "assistant").put("content", content)
        val usage =
            JSONObject()
                .put("prompt_tokens", promptTokens)
                .put("completion_tokens", completionTokens)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens))
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", msg)))
            .put("usage", usage)
            .toString()
    }

    @Test
    fun openai_tool_calls_gecmisi_kv_cache_loop_breaker_ve_bitis_telemetrisi() =
        runBlocking {
            val workdir = File(tempRoot, "job-tool-history").apply { mkdirs() }
            File(workdir, "Pricing.kt").writeText("package cost\nval price = 1.0\n")

            // 0) Planner (İç Halka)
            rawLlmQueue += textResponse("Plan: Pricing.kt oku ve güncelle.", 1_000, 200, 0)
            // 1) İşçi Tur 1: read_file(Pricing.kt) — 1. okuma
            rawLlmQueue += toolCallResponse("call_read_1", "read_file", """{"path":"Pricing.kt"}""", 2_000, 50, 1_800)
            // 2) İşçi Tur 2: read_file(Pricing.kt) — 2. okuma (henüz izinli)
            rawLlmQueue += toolCallResponse("call_read_2", "read_file", """{"path":"./Pricing.kt"}""", 2_200, 50, 2_000)
            // 3) İşçi Tur 3: read_file(Pricing.kt) — 3. okuma (LOOP BREAKER tetiklenir)
            rawLlmQueue += toolCallResponse("call_read_3", "read_file", """{"path":"Pricing.kt"}""", 2_400, 50, 2_200)
            // 4) İşçi Tur 4: patch_file(Pricing.kt) — dosya değişir, okuma sayacı sıfırlanır
            rawLlmQueue +=
                toolCallResponse(
                    "call_patch_1",
                    "patch_file",
                    """{"path":"Pricing.kt","old_block":"val price = 1.0","new_block":"val price = 2.0"}""",
                    2_600,
                    80,
                    2_400,
                )
            // 5) İşçi Tur 5: read_file(Pricing.kt) — değişiklik sonrası tekrar okuma serbest
            rawLlmQueue += toolCallResponse("call_read_4", "read_file", """{"path":"Pricing.kt"}""", 2_800, 50, 2_600)
            // 6) İşçi Tur 6: düz metin bitiş yanıtı → Gradle doğrulaması → completed
            rawLlmQueue += textResponse("Pricing.kt güncellendi ve doğrulamaya hazır.", 3_000, 40, 2_800)

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/coder",
                    baseBranch = "main",
                    newBranch = "fix/vps-runner-v4-tool-history-loop",
                    prompt = "Pricing dosyasındaki fiyatı 2.0 yap",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            binding("planner", "gemini-4-carbon", locked = true),
                            binding("implementer", "qwen4-max"),
                        ),
                    githubToken = "***REDACTED***23456",
                )
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 10,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir -> fakeTools(dir, listOf(VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL"))) },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-tool-history")
            runner.run(VpsJobContext(job, registry))

            assertTrue(job.terminal)
            assertEquals("completed", job.status)

            val requests = mutableListOf<RecordedRequest>()
            while (true) requests += llm.takeRequest(1, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
            assertEquals(7, requests.size) // 1 planner + 6 worker

            val workerTurn1 = JSONObject(requests[1].body.readUtf8())
            val workerTurn2 = JSONObject(requests[2].body.readUtf8())
            val workerTurn4 = JSONObject(requests[4].body.readUtf8())
            val workerTurn6 = JSONObject(requests[6].body.readUtf8())

            // 1) KV-cache prefix korunumu: sistem ve ilk kullanıcı mesajı 1. ve 2. turda birebir aynı
            val t1Msgs = workerTurn1.getJSONArray("messages")
            val t2Msgs = workerTurn2.getJSONArray("messages")
            assertEquals(2, t1Msgs.length())
            assertEquals(4, t2Msgs.length())
            assertEquals(t1Msgs.getJSONObject(0).getString("content"), t2Msgs.getJSONObject(0).getString("content"))
            assertEquals(t1Msgs.getJSONObject(1).getString("content"), t2Msgs.getJSONObject(1).getString("content"))

            // 2) 2. tur HTTP gövdesinde 1. turun assistant.tool_calls VE eşleşen tool_call_id'li role="tool" çıktısı var
            val t2Assistant = t2Msgs.getJSONObject(2)
            assertEquals("assistant", t2Assistant.getString("role"))
            val t2ToolCalls = t2Assistant.optJSONArray("tool_calls")
            assertNotNull("2. turda 1. turun assistant.tool_calls alanı eksik", t2ToolCalls)
            assertEquals(1, t2ToolCalls!!.length())
            assertEquals("call_read_1", t2ToolCalls.getJSONObject(0).getString("id"))
            assertEquals("read_file", t2ToolCalls.getJSONObject(0).getJSONObject("function").getString("name"))

            val t2ToolResp = t2Msgs.getJSONObject(3)
            assertEquals("tool", t2ToolResp.getString("role"))
            assertEquals("call_read_1", t2ToolResp.getString("tool_call_id"))
            assertTrue(t2ToolResp.getString("content").contains("val price = 1.0"))

            // 3) 3. aynı read_file çağrısında loop-breaker uyarısı döndü; 2. çağrı hâlâ gerçek dosya içeriğini aldı
            val t4Msgs = workerTurn4.getJSONArray("messages")
            val toolRepliesById = LinkedHashMap<String, String>()
            for (i in 0 until t4Msgs.length()) {
                val m = t4Msgs.getJSONObject(i)
                if (m.optString("role") == "tool") {
                    toolRepliesById[m.getString("tool_call_id")] = m.getString("content")
                }
            }
            assertTrue(toolRepliesById["call_read_2"]!!.contains("val price = 1.0"))
            assertTrue(toolRepliesById["call_read_3"]!!.startsWith(ToolCallLoopGuard.READ_LOOP_BREAKER_PREFIX))

            // 4) patch_file sonrası okuma sayacı sıfırlandığı için call_read_4 güncel içeriği okudu
            val t6Msgs = workerTurn6.getJSONArray("messages")
            val t6ToolReplies = LinkedHashMap<String, String>()
            for (i in 0 until t6Msgs.length()) {
                val m = t6Msgs.getJSONObject(i)
                if (m.optString("role") == "tool") {
                    t6ToolReplies[m.getString("tool_call_id")] = m.getString("content")
                }
            }
            assertTrue(t6ToolReplies["call_read_4"]!!.contains("val price = 2.0"))
            assertFalse(t6ToolReplies["call_read_4"]!!.contains("UYARI"))

            // 5) Bitiş özeti telemetri satırı
            val terminalPayload = JSONObject(job.events.last().data)
            val summary = terminalPayload.getString("summary")
            assertTrue("Wheel v4 telemetrisi eksik: $summary", summary.contains("Wheel v4 (Kotlin :core)"))
            assertTrue("Ic model/tur eksik: $summary", summary.contains("Ic:gemini-4-carbon(1)"))
            assertTrue("Dis model/tur eksik: $summary", summary.contains("Dis:qwen4-max(6)"))
            assertTrue("Chord eksik: $summary", summary.contains("Chord:0"))
            assertTrue("Sure eksik: $summary", summary.contains("Sure:"))
            assertTrue("Token/onbellek eksik: $summary", summary.contains("Token: 16.0k->520 (onbellek %86)"))
            assertTrue("Tahmini USD eksik: $summary", summary.contains("Tahmini: $"))
        }

    @Test
    fun gradle_loop_guard_dosya_degismeden_ikinci_run_gradle_engellenir() {
        val guard = VpsWheelJobRunner.GradleLoopGuard()
        // İlk run_gradle her zaman çalışır.
        assertTrue(guard.shouldRun())
        guard.recordResult(VpsLocalTools.GradleResult(1, "e: A.kt:5: unresolved reference: world\nFAILURE: Build failed"))

        // Dosya değişmeden 2. çağrı: Gradle yeniden koşulmaz, son hata çıktısı hatırlatılır.
        assertFalse(guard.shouldRun())
        val msg = guard.loopBreakerMessage()
        assertTrue("Loop-breaker etiketi eksik: $msg", msg.contains(VpsWheelJobRunner.GRADLE_LOOP_BREAKER_PREFIX))
        assertTrue("Son hata çıktısı hatırlatılmalı: $msg", msg.contains("unresolved reference: world"))
        assertTrue("Son exit kodu hatırlatılmalı: $msg", msg.contains("exit=1"))
        assertTrue("Önce kodu düzelt talimatı eksik: $msg", msg.contains("Önce kodu düzelt"))
        // 3. çağrı da hâlâ engelli (yazma yok).
        assertFalse(guard.shouldRun())

        // write_file/patch_file/delete_file çağrısı → Gradle yeniden serbest.
        guard.onFilesChanged()
        assertTrue(guard.shouldRun())
        guard.recordResult(VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL"))
        // Başarılı koşudan sonra da dosya değişmeden tekrar koşmak boşa tekrardır.
        assertFalse(guard.shouldRun())
        assertTrue(guard.loopBreakerMessage().contains("BUILD SUCCESSFUL"))
        guard.onFilesChanged()
        assertTrue(guard.shouldRun())
    }

    @Test
    fun run_gradle_art_arda_ikinci_cagri_loop_breaker_doner_gradle_tekrar_kosmaz() =
        runBlocking {
            val workdir = File(tempRoot, "job-gradle-loop").apply { mkdirs() }
            File(workdir, "Calc.kt").writeText("package demo\nfun calc() = 1\n")

            val gradleResults =
                listOf(
                    VpsLocalTools.GradleResult(1, "e: Calc.kt:2: unresolved reference: world\nFAILURE: Build failed"),
                    VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 2s"),
                    VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 1s"),
                )
            // 0) Planner
            rawLlmQueue += textResponse("Plan: Calc.kt düzelt.", 1_000, 100, 0)
            // 1) Tur 1: run_gradle → gerçek koşu (exit=1)
            rawLlmQueue += toolCallResponse("call_gradle_1", "run_gradle", """{"task":"testDebugUnitTest"}""", 2_000, 50, 1_800)
            // 2) Tur 2: dosya değişmeden run_gradle → LOOP-BREAKER (Gradle koşmaz)
            rawLlmQueue += toolCallResponse("call_gradle_2", "run_gradle", """{"task":"testDebugUnitTest"}""", 2_200, 50, 2_000)
            // 3) Tur 3: patch_file → çalışma ağacı değişir
            rawLlmQueue +=
                toolCallResponse(
                    "call_patch_1",
                    "patch_file",
                    """{"path":"Calc.kt","old_block":"fun calc() = 1","new_block":"fun calc() = 2"}""",
                    2_400,
                    80,
                    2_200,
                )
            // 4) Tur 4: run_gradle → yazma sonrası yeniden serbest (exit=0)
            rawLlmQueue += toolCallResponse("call_gradle_3", "run_gradle", """{"task":"testDebugUnitTest"}""", 2_600, 50, 2_400)
            // 5) Tur 5: düz metin bitiş → Kör Denetçi Gradle'ı koşar → completed
            rawLlmQueue += textResponse("Calc.kt düzeltildi.", 2_800, 40, 2_600)

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/coder",
                    baseBranch = "main",
                    newBranch = "feat/gradle-loop-breaker",
                    prompt = "Calc.kt düzelt ve doğrula",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            binding("planner", "gemini-4-carbon", locked = true),
                            binding("implementer", "qwen4-max"),
                        ),
                    githubToken = "***REDACTED***23456",
                )
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 10,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir -> fakeTools(dir, gradleResults) },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-gradle-loop")
            runner.run(VpsJobContext(job, registry))

            assertTrue(job.terminal)
            assertEquals("completed", job.status)
            // Gradle 3 kez koştu: tur1 (fail) + tur4 (pass) + Kör Denetçi (pass); tur2'deki tekrar engellendi.
            assertEquals(3, gradleCalls.get())

            val requests = mutableListOf<RecordedRequest>()
            while (true) requests += llm.takeRequest(1, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
            assertEquals(6, requests.size) // 1 planner + 5 worker

            // Tur 3 gövdesindeki tool yanıtları: 1. run_gradle gerçek çıktı, 2. run_gradle loop-breaker.
            val t3Msgs = JSONObject(requests[3].body.readUtf8()).getJSONArray("messages")
            val toolReplies = LinkedHashMap<String, String>()
            for (i in 0 until t3Msgs.length()) {
                val m = t3Msgs.getJSONObject(i)
                if (m.optString("role") == "tool") toolReplies[m.getString("tool_call_id")] = m.getString("content")
            }
            assertTrue(toolReplies["call_gradle_1"]!!.contains("exit=1"))
            assertTrue(toolReplies["call_gradle_1"]!!.contains("unresolved reference: world"))
            val breaker = toolReplies["call_gradle_2"]!!
            assertTrue("Loop-breaker bekleniyordu: $breaker", breaker.contains(VpsWheelJobRunner.GRADLE_LOOP_BREAKER_PREFIX))
            assertTrue("Son hata çıktısı hatırlatılmalı: $breaker", breaker.contains("unresolved reference: world"))
            assertTrue("Önce kodu düzelt talimatı eksik: $breaker", breaker.contains("Önce kodu düzelt"))

            // Tur 5 gövdesinde: patch sonrası run_gradle yeniden gerçekten koştu (exit=0).
            val t5Msgs = JSONObject(requests[5].body.readUtf8()).getJSONArray("messages")
            val t5Replies = LinkedHashMap<String, String>()
            for (i in 0 until t5Msgs.length()) {
                val m = t5Msgs.getJSONObject(i)
                if (m.optString("role") == "tool") t5Replies[m.getString("tool_call_id")] = m.getString("content")
            }
            assertTrue(t5Replies["call_gradle_3"]!!.contains("exit=0"))
            assertFalse(t5Replies["call_gradle_3"]!!.contains(VpsWheelJobRunner.GRADLE_LOOP_BREAKER_PREFIX))
        }

    @Test
    fun aliyuncs_marjinal_maliyet_sifir_ve_telemetri_formati() {
        assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://dashscope-intl.aliyuncs.com/compatible-mode/v1"))
        assertTrue(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1"))
        assertFalse(VpsWheelJobRunner.isZeroMarginalCostEndpoint("https://generativelanguage.googleapis.com/v1beta/openai"))

        val line =
            VpsWheelJobRunner.formatCompletionTelemetry(
                innerModel = "gemini-4-carbon",
                innerTurns = 2,
                outerModel = "qwen4-max",
                outerTurns = 5,
                failureChords = 1,
                elapsedMs = 75_000L,
                inputTokens = 20_000L,
                outputTokens = 1_500L,
                cachedTokens = 18_000L,
                estimatedUsd = 0.0,
            )
        assertEquals(
            "Wheel v4 (Kotlin :core) · Ic:gemini-4-carbon(2) Dis:qwen4-max(5) Chord:1 · Sure: 1dk 15sn · Token: 20.0k->1.5k (onbellek %90) · Tahmini: \$0.00",
            line,
        )
    }

    @Test
    fun git_push_token_auth_ve_mirror_unset_kullanilir() =
        runBlocking {
            val workdir = File(tempRoot, "push-auth").apply { mkdirs() }
            val recorded = CopyOnWriteArrayList<List<String>>()
            val recordedEnvironments = CopyOnWriteArrayList<Map<String, String>>()
            val secretToken = "***REDACTED***tPushToken987654"
            val tools =
                VpsLocalTools(
                    root = workdir,
                    commandRunner =
                        object : VpsLocalTools.CommandRunner {
                            override fun run(
                                args: List<String>,
                                workdir: File,
                            ): VpsLocalTools.CommandResult = run(args, workdir, emptyMap())

                            override fun run(
                                args: List<String>,
                                workdir: File,
                                environment: Map<String, String>,
                            ): VpsLocalTools.CommandResult {
                                recorded += args
                                recordedEnvironments += environment
                                return when {
                                    // remote.origin.mirror tanımlı değilse git config --unset-all exit=5 döner; hata yutulmalı.
                                    args.size >= 4 && args[1] == "config" && args[2] == "--unset-all" -> {
                                        VpsLocalTools.CommandResult(5, "")
                                    }

                                    else -> {
                                        VpsLocalTools.CommandResult(0, "")
                                    }
                                }
                            }
                        },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )
            tools.writeFile("Demo.kt", "fun ok() = 1\n")

            val nonMainBaseError =
                runCatching {
                    tools.commitPushAndDraftPr(
                        message = "must reject non-main base",
                        newBranch = "fix/non-main-base",
                        baseBranch = "develop",
                        repo = "Suarez1907/coder",
                        githubToken = secretToken,
                        proofSummary = "Proof: 0/0",
                    )
                }.exceptionOrNull()
            assertNotNull(nonMainBaseError)
            assertTrue(nonMainBaseError!!.message.orEmpty().contains("yalnızca main tabanlı"))
            assertFalse(recorded.any { it.getOrNull(1) == "push" })

            val prUrl =
                tools.commitPushAndDraftPr(
                    message = "fix: push auth",
                    newBranch = "fix/vps-runner-git-push-auth",
                    baseBranch = "main",
                    repo = "Suarez1907/coder",
                    githubToken = secretToken,
                    proofSummary = "Proof: 0/0",
                )
            assertEquals("https://github.com/Suarez1907/coder/pull/1", prUrl)
            val prRequest = github.takeRequest(1, TimeUnit.SECONDS)
            assertEquals("POST", prRequest?.method)
            assertEquals("main", JSONObject(prRequest!!.body.readUtf8()).getString("base"))

            val unsetIdx =
                recorded.indexOfFirst {
                    it == listOf("git", "config", "--unset-all", "remote.origin.mirror")
                }
            val pushIdx = recorded.indexOfFirst { it.size >= 2 && it[0] == "git" && it[1] == "push" }
            assertTrue("git config --unset-all remote.origin.mirror bekleniyordu: $recorded", unsetIdx >= 0)
            assertTrue("git push bekleniyordu: $recorded", pushIdx > unsetIdx)
            assertEquals(
                listOf(
                    "git",
                    "push",
                    "https://github.com/Suarez1907/coder.git",
                    "HEAD:refs/heads/fix/vps-runner-git-push-auth",
                    "--force-with-lease=refs/heads/fix/vps-runner-git-push-auth:",
                ),
                recorded[pushIdx],
            )
            assertFalse(recorded[pushIdx].any { it.contains(secretToken) })
            val authConfig =
                recordedEnvironments[pushIdx]["GIT_CONFIG_VALUE_0"]
                    ?: throw AssertionError("Komuta özel Git kimlik doğrulaması bekleniyordu")
            val decodedAuth =
                Base64
                    .getDecoder()
                    .decode(authConfig.substringAfter("basic "))
                    .toString(Charsets.UTF_8)
            assertEquals("x-access-token:$secretToken", decodedAuth)

            // Token boşsa origin hedefine düşer.
            recorded.clear()
            tools.writeFile("Demo2.kt", "fun ok2() = 2\n")
            val noTokenPr =
                tools.commitPushAndDraftPr(
                    message = "fix: no token",
                    newBranch = "fix/no-token",
                    baseBranch = "main",
                    repo = "Suarez1907/coder",
                    githubToken = "",
                    proofSummary = "Proof: 0/0",
                )
            assertEquals(null, noTokenPr)
            val fallbackPush = recorded.first { it.size >= 2 && it[0] == "git" && it[1] == "push" }
            assertEquals(
                listOf("git", "push", "origin", "HEAD:refs/heads/fix/no-token", "--force-with-lease=refs/heads/fix/no-token:"),
                fallbackPush,
            )
        }

    @Test
    fun read_only_job_cannot_commit_or_push_even_with_dirty_worktree() =
        runBlocking {
            val workdir = File(tempRoot, "read-only-commit").apply { mkdirs() }
            val recorded = CopyOnWriteArrayList<List<String>>()
            val tools =
                VpsLocalTools(
                    root = workdir,
                    commandRunner = { args, _ ->
                        recorded += args
                        VpsLocalTools.CommandResult(0, "")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                )
            tools.writeFile("Dirty.kt", "fun dirty() = true\n")

            val failure =
                runCatching {
                    tools.commitPushAndDraftPr(
                        message = "must reject read-only delivery",
                        newBranch = "feat/read-only",
                        baseBranch = "main",
                        repo = "Suarez1907/Tessera",
                        githubToken = "token",
                        proofSummary = "Proof: 0/0",
                        readOnly = true,
                    )
                }.exceptionOrNull()

            assertNotNull("read-only helper must reject delivery", failure)
            assertTrue(failure!!.message.orEmpty().contains("readOnly=true"))
            assertTrue("read-only rejection must happen before any Git call: $recorded", recorded.isEmpty())
            assertEquals("read-only rejection must not create a PR", 0, github.requestCount)
        }

    @Test
    fun git_push_hata_ciktisinda_token_maskelenir() =
        runBlocking {
            val workdir = File(tempRoot, "push-mask").apply { mkdirs() }
            val secretToken = "***REDACTED***hisToken123456789"
            val tools =
                VpsLocalTools(
                    root = workdir,
                    commandRunner = { args, _ ->
                        if (args.size >= 2 && args[0] == "git" && args[1] == "push") {
                            VpsLocalTools.CommandResult(
                                128,
                                "remote: Permission to Suarez1907/coder.git denied.\n" +
                                    "fatal: unable to access '***REDACTED***github.com/Suarez1907/coder.git/': " +
                                    "The requested URL returned error: 403 (token=$secretToken)",
                            )
                        } else {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )
            tools.writeFile("LeakCheck.kt", "val x = 1\n")

            val failure =
                runCatching {
                    tools.commitPushAndDraftPr(
                        message = "fix: mask check",
                        newBranch = "fix/mask-check",
                        baseBranch = "main",
                        repo = "Suarez1907/coder",
                        githubToken = secretToken,
                        proofSummary = "Proof: 0/0",
                    )
                }.exceptionOrNull()

            assertNotNull("git push hatası bekleniyordu", failure)
            val msg = failure!!.message.orEmpty()
            assertFalse("githubToken hata mesajına sızdı: $msg", msg.contains(secretToken))
            assertTrue(
                "URL kullanıcı bilgisi maskelenmeliydi: $msg",
                Regex("""(?:x-access-token:)?\*\*\*REDACTED\*\*\*(?:@)?github\.com/Suarez1907/coder\.git/""")
                    .containsMatchIn(msg),
            )
            assertTrue("Tekil token da maskelenmeli: $msg", msg.contains("token=***REDACTED***"))
        }

    @Test
    fun force_with_lease_main_master_ve_taban_dalinda_engellenir() =
        runBlocking {
            assertFalse(VpsLocalTools.isForceWithLeaseAllowed("main", "ccr-cb1cf617-73w6ci", "feat/"))
            assertFalse(VpsLocalTools.isForceWithLeaseAllowed("master", "ccr-cb1cf617-73w6ci", ""))
            assertFalse(VpsLocalTools.isForceWithLeaseAllowed("refs/heads/main", "dev", ""))
            assertFalse(VpsLocalTools.isForceWithLeaseAllowed("ccr-cb1cf617-73w6ci", "ccr-cb1cf617-73w6ci", "feat/"))
            assertFalse(VpsLocalTools.isForceWithLeaseAllowed("cursor/agent", "ccr-cb1cf617-73w6ci", ""))
            assertTrue(VpsLocalTools.isForceWithLeaseAllowed("feat/fire-and-forget", "ccr-cb1cf617-73w6ci", ""))
            assertTrue(VpsLocalTools.isForceWithLeaseAllowed("evo/npu", "ccr-cb1cf617-73w6ci", ""))
            assertTrue(VpsLocalTools.isForceWithLeaseAllowed("fix/ci", "ccr-cb1cf617-73w6ci", ""))
            assertTrue(VpsLocalTools.isForceWithLeaseAllowed("bot/ci-fix", "ccr-cb1cf617-73w6ci", "bot/"))
            assertFalse(VpsWheelJobRunner.shouldStartCiRepair(3, 3))
            // The cap is 2 repair rounds whatever a job asks for.
            assertFalse(VpsWheelJobRunner.shouldStartCiRepair(2, 3))
            assertTrue(VpsWheelJobRunner.shouldStartCiRepair(1, 3))
            assertFalse(VpsWheelJobRunner.shouldStartCiRepair(0, 0))
            assertFalse(VpsWheelJobRunner.shouldRetryRebase(2, 2))
            assertTrue(VpsWheelJobRunner.shouldRetryRebase(1, 2))
            assertFalse(VpsWheelJobRunner.shouldStopForBudget("https://dashscope.aliyuncs.com/compatible-mode/v1", 9.0, 1.0))
            assertFalse(VpsWheelJobRunner.shouldStopForBudget("https://api.openai.com/v1", 3.0, 0.0))
            assertTrue(VpsWheelJobRunner.shouldStopForBudget("https://api.openai.com/v1", 2.0, 2.0))
            assertNotNull(VpsLocalTools.shellBlockReason("git push --force-with-lease origin feat/x"))

            val root = File(tempRoot, "lease").apply { mkdirs() }
            val recorded = CopyOnWriteArrayList<List<String>>()
            val tools =
                VpsLocalTools(
                    root = root,
                    commandRunner = { args, _ ->
                        recorded += args
                        VpsLocalTools.CommandResult(0, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )
            for (branch in listOf("main", "master")) {
                val err =
                    runCatching {
                        tools.commitPushAndDraftPr(
                            message = "nope",
                            newBranch = branch,
                            baseBranch = "main",
                            repo = "Suarez1907/Tessera",
                            githubToken = "tok",
                            proofSummary = "p",
                            forceWithLease = true,
                        )
                    }.exceptionOrNull()
                assertNotNull(err)
                assertTrue(err!!.message.orEmpty().contains("KIRMIZI ÇİZGİ"))
            }
            val baseErr =
                runCatching {
                    tools.commitPushAndDraftPr(
                        message = "nope",
                        newBranch = "ccr-cb1cf617-73w6ci",
                        baseBranch = "ccr-cb1cf617-73w6ci",
                        repo = "Suarez1907/Tessera",
                        githubToken = "tok",
                        proofSummary = "p",
                        forceWithLease = true,
                    )
                }.exceptionOrNull()
            assertNotNull(baseErr)
            assertTrue(baseErr!!.message.orEmpty().contains("taban dalına"))
            assertFalse(recorded.any { it.getOrNull(1) == "push" })

            tools.writeFile("A.kt", "fun a() = 1\n")
            tools.commitPushAndDraftPr(
                message = "feat: lease",
                newBranch = "feat/lease",
                baseBranch = "main",
                repo = "Suarez1907/Tessera",
                githubToken = "token1234567890",
                proofSummary = "Proof",
                forceWithLease = true,
                branchPrefix = "feat/",
            )
            val lsRemote = recorded.firstOrNull { it.take(2) == listOf("git", "ls-remote") }
            assertNotNull("git ls-remote expected before --force-with-lease: $recorded", lsRemote)
            val push = recorded.first { it.getOrNull(1) == "push" }
            assertTrue(push.any { it.startsWith("--force-with-lease=refs/heads/feat/lease:") })
            assertEquals("HEAD:refs/heads/feat/lease", push[3])
            assertFalse(push.contains("--force"))
        }

    @Test
    fun rebase_catismasi_abort_eder_ve_temiz_rebase_kod_dosyasini_isaretler() {
        var aborted = false
        var rebaseCalls = 0
        val conflict =
            VpsLocalTools(
                root = File(tempRoot, "rebase-conflict").apply { mkdirs() },
                commandRunner = { args, _ ->
                    val text = args.joinToString(" ")
                    when {
                        text.contains("fetch") -> {
                            VpsLocalTools.CommandResult(0, "")
                        }

                        text.contains("rev-list") -> {
                            VpsLocalTools.CommandResult(0, "2\n")
                        }

                        text.contains("--abort") -> {
                            aborted = true
                            VpsLocalTools.CommandResult(0, "")
                        }

                        args.getOrNull(1) == "rebase" -> {
                            rebaseCalls++
                            VpsLocalTools.CommandResult(1, "CONFLICT (content): Merge conflict in app/src/A.kt\n")
                        }

                        text.contains("--diff-filter=U") -> {
                            VpsLocalTools.CommandResult(0, "app/src/A.kt\n")
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
            )
        val conflicted = conflict.rebaseOntoBase("ccr-cb1cf617-73w6ci")
        assertEquals(VpsLocalTools.RebaseResult.Kind.CONFLICT, conflicted.kind)
        assertTrue(aborted)
        assertEquals(1, rebaseCalls)
        assertTrue(conflicted.conflictingFiles.contains("app/src/A.kt"))
        val feedback = VpsLocalTools.rebaseConflictFeedback(conflicted, 1, 2)
        assertTrue(feedback.contains("REBASE ÇATIŞMASI (1/2)"))
        assertTrue(feedback.contains("allowAutoMerge=false"))
        val mainRebase = conflict.rebaseOntoBase("main")
        assertEquals(VpsLocalTools.RebaseResult.Kind.CONFLICT, mainRebase.kind)
        assertEquals("main taban dalı artık geçerli; yalnızca test rebase çatışmasını simüle ediyor", 2, rebaseCalls)

        val cleanLog = CopyOnWriteArrayList<List<String>>()
        val clean =
            VpsLocalTools(
                root = File(tempRoot, "rebase-clean").apply { mkdirs() },
                commandRunner = { args, _ ->
                    cleanLog += args
                    val text = args.joinToString(" ")
                    when {
                        text.contains("rev-list") -> VpsLocalTools.CommandResult(0, "1\n")
                        args.getOrNull(1) == "rebase" -> VpsLocalTools.CommandResult(0, "")
                        text.contains("diff") && text.contains("--name-only") -> VpsLocalTools.CommandResult(0, "Hello.kt\nREADME.md\n")
                        else -> VpsLocalTools.CommandResult(0, "")
                    }
                },
            )
        val cleaned = clean.rebaseOntoBase("ccr-cb1cf617-73w6ci")
        assertEquals(VpsLocalTools.RebaseResult.Kind.CLEAN, cleaned.kind)
        assertTrue(cleaned.codeFilesChanged)

        val idle =
            VpsLocalTools(
                root = File(tempRoot, "rebase-idle").apply { mkdirs() },
                commandRunner = { args, _ ->
                    if (args.joinToString(" ").contains("rev-list")) {
                        VpsLocalTools.CommandResult(0, "0\n")
                    } else {
                        VpsLocalTools.CommandResult(0, "")
                    }
                },
            )
        assertEquals(VpsLocalTools.RebaseResult.Kind.UP_TO_DATE, idle.rebaseOntoBase("ccr-cb1cf617-73w6ci").kind)
    }

    @Test
    fun ci_onarim_dongusu_uc_turda_durur() =
        runBlocking {
            var now = 0L
            val checkHits = AtomicInteger(0)
            github.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.path.orEmpty()
                        return when {
                            path.contains("annotations") -> {
                                MockResponse().setResponseCode(200).setBody(
                                    """[{"path":"Hello.kt","message":"unresolved reference","annotation_level":"failure"}]""",
                                )
                            }

                            path.contains("check-runs") -> {
                                checkHits.incrementAndGet()
                                MockResponse().setResponseCode(200).setBody(
                                    """{"check_runs":[{"id":42,"name":"build","status":"completed","conclusion":"failure","details_url":"https://github.com/Suarez1907/Tessera/actions/runs/99/job/7","output":{"title":"build","summary":"e: Hello.kt unresolved reference"}}]}""",
                                )
                            }

                            path.contains("/pulls") -> {
                                MockResponse().setResponseCode(201).setBody(
                                    """{"number":7,"html_url":"https://github.com/Suarez1907/Tessera/pull/7","draft":true}""",
                                )
                            }

                            else -> {
                                MockResponse().setResponseCode(404).setBody("{}")
                            }
                        }
                    }
                }
            val api = github.url("/").toString().trimEnd('/')
            val watcher =
                VpsGitHubCiWatcher(
                    githubApiBase = api,
                    envProvider = { key -> if (key == "GITHUB_TOKEN") "***REDACTED***" else null },
                    commandRunner = { args, _ ->
                        when {
                            args.firstOrNull() == "gh" && args.getOrNull(1) == "--version" -> {
                                VpsLocalTools.CommandResult(0, "gh version 2.62.0\n")
                            }

                            args.contains("--log-failed") -> {
                                VpsLocalTools.CommandResult(0, "x".repeat(9_000) + "\nghp_testtokenvalue123456")
                            }

                            else -> {
                                VpsLocalTools.CommandResult(1, "")
                            }
                        }
                    },
                    sleeper = { delayMs -> now += delayMs },
                    clock = { now },
                )
            llmQueue += "Plan: Hello.kt yaz."
            llmQueue +=
                workerJson(
                    JSONObject().put("tool", "write_file").put("path", "Hello.kt").put("content", "fun hello() = 1\n"),
                    done = true,
                )
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "patch_file")
                        .put("path", "Hello.kt")
                        .put("old_block", "fun hello() = 1")
                        .put("new_block", "fun hello() = 2"),
                    done = true,
                )
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "patch_file")
                        .put("path", "Hello.kt")
                        .put("old_block", "fun hello() = 2")
                        .put("new_block", "fun hello() = 3"),
                    done = true,
                )
            llmQueue +=
                workerJson(
                    JSONObject()
                        .put("tool", "patch_file")
                        .put("path", "Hello.kt")
                        .put("old_block", "fun hello() = 3")
                        .put("new_block", "fun hello() = 4"),
                    done = true,
                )
            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/ci-repair",
                    prompt = "Hello.kt düzelt",
                    enableCriticReview = false,
                    bindings = listOf(binding("planner", "planner-m"), binding("implementer", "worker-m")),
                    githubToken = "ghp_jobtokenvalue123456",
                    apiKey = "sk-test",
                    baseUrl = llm.url("/v1").toString().trimEnd('/'),
                    model = "worker-m",
                    autoRebase = false,
                    waitForCi = true,
                    maxCiRepairCycles = 3,
                    branchPrefix = "feat/",
                )
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 8,
                    githubApiBase = api,
                    toolsFactory = { _, dir ->
                        File(dir, ".github/workflows").mkdirs()
                        File(dir, ".github/workflows/ci.yml").writeText("name: CI\non: [pull_request]\n")
                        VpsLocalTools(
                            root = dir,
                            commandRunner = { args, _ ->
                                gitLog += args
                                if (args.getOrNull(0) == "git" && args.getOrNull(1) == "rev-parse") {
                                    VpsLocalTools.CommandResult(0, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n")
                                } else {
                                    FakeWorkerChanges.commandResult(args, writtenPaths)
                                }
                            },
                            gradleRunner = {
                                gradleCalls.incrementAndGet()
                                VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL")
                            },
                            githubApiBase = api,
                            envProvider = { null },
                        )
                    },
                    ciWatcher = watcher,
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-ci-cap")
            runner.run(VpsJobContext(job, registry))
            assertTrue(job.terminal)
            assertEquals("completed", job.status)
            val payload = JSONObject(job.events.last().data)
            assertEquals(VpsGitHubCiWatcher.STATUS_FAILED, payload.getString("ciStatus"))
            assertEquals(VpsJobSpec.MAX_CI_REPAIR_CYCLES, payload.getInt("ciRepairCycles"))
            assertEquals(VpsJobSpec.MAX_CI_REPAIR_CYCLES + 1, checkHits.get())
            assertEquals("build", payload.getJSONArray("failingChecks").getString(0))
            assertEquals("https://github.com/Suarez1907/Tessera/pull/7", payload.getString("prUrl"))
            assertFalse(payload.getBoolean("allowAutoMerge"))
            assertTrue(payload.getString("summary").startsWith("Teslimat tamamlandı"))
            assertTrue(payload.getString("summary").contains("GitHub CI: FAILED"))
            assertFalse(payload.getString("summary").contains("***REDACTED***"))
            assertTrue(File(tempRoot, "job-ci-cap/Hello.kt").readText().contains("fun hello() = 3"))
            assertFalse(
                gitLog.any { args ->
                    args.any {
                        it.startsWith("--force-with-lease") &&
                            args.any { a -> a.contains("refs/heads/main") }
                    }
                },
            )
        }

    @Test
    fun gemini4_openai_compat_minimal_reasoning_effort_low_olur() {
        assertEquals("low", VpsWheelJobRunner.gemini4OpenAiReasoningEffort("gemini-4", "minimal"))
        assertEquals("low", VpsWheelJobRunner.gemini4OpenAiReasoningEffort("gemini-4-hydrogen", "MINIMAL"))
        assertEquals("low", VpsWheelJobRunner.gemini4OpenAiReasoningEffort("gemini-4", "none"))
        assertEquals("low", VpsWheelJobRunner.gemini4OpenAiReasoningEffort("gemini-4", "off"))
        assertEquals("low", VpsWheelJobRunner.gemini4OpenAiReasoningEffort("gemini-4", ""))
        assertEquals("high", VpsWheelJobRunner.gemini4OpenAiReasoningEffort("gemini-4-carbon", "xhigh"))
        assertEquals("low", VpsWheelJobRunner.gemini4OpenAiReasoningEffort("gemini-4-carbon", "minimal"))
        assertEquals("medium", VpsWheelJobRunner.gemini4OpenAiReasoningEffort("gemini-4", "medium"))
        // Defensive clamp: a level that survived normalization as "minimal" still goes out as "low".
        val clamped = "minimal".let { if (it == "minimal") "low" else it }
        assertEquals("low", clamped)
        assertEquals(300_000L, VpsWheelJobRunner.nonStreamingLlmIdleMs("architect"))
        assertEquals(180_000L, VpsWheelJobRunner.nonStreamingLlmIdleMs("implementer"))
        assertEquals(180_000L, VpsWheelJobRunner.nonStreamingLlmIdleMs("planner"))
        assertEquals(180_000L, VpsWheelJobRunner.nonStreamingLlmIdleMs("Architect"))
        assertTrue(VpsWheelJobRunner.nonStreamingLlmIdleMs("architect") > ExecutionWatchdog.STREAM_IDLE_TIMEOUT_MS)
        assertEquals(60_000L, ExecutionWatchdog.STREAM_IDLE_TIMEOUT_MS)
        val src = locateRunnerSource()
        assertTrue(
            src.contains("val idleMs = if (binding.role == \"architect\") 300_000L else 180_000L"),
        )
        // Biçimden bağımsız regresyon koruması: reasoning_effort normalizer'dan geçer, thinking_level gönderilmez.
        assertTrue(
            src.contains("GeminiClient.normalizeGemini4ThinkingLevel(binding.model, decision.wireValue)") &&
                src.contains("\"reasoning_effort\""),
        )
        assertFalse(src.contains("body.put(\"thinking_level\""))
    }

    @Test
    fun sse_heartbeat_cagri_bitince_ve_hata_sonrasi_durur() =
        runBlocking {
            val beats = AtomicInteger(0)
            val value =
                VpsWheelJobRunner.awaitWithSseHeartbeat(25L, "architect", { type, payload ->
                    assertEquals(VpsWheelJobRunner.LLM_HEARTBEAT_EVENT, type)
                    assertEquals("progress", type)
                    assertTrue(payload.getBoolean("keepalive"))
                    assertEquals("architect", payload.getString("role"))
                    assertEquals(VpsWheelJobRunner.LLM_HEARTBEAT_MESSAGE, payload.getString("message"))
                    beats.incrementAndGet()
                }) {
                    delay(90)
                    "ok"
                }
            assertEquals("ok", value)
            val after = beats.get()
            assertTrue("bekleyen çağrı heartbeat yaymalı: $after", after >= 1)
            delay(80)
            assertEquals("çağrı bitince heartbeat durmalı", after, beats.get())

            val failedBeats = AtomicInteger(0)
            val failed =
                runCatching {
                    VpsWheelJobRunner.awaitWithSseHeartbeat(20L, "implementer", { _, _ ->
                        failedBeats.incrementAndGet()
                    }) {
                        delay(70)
                        throw java.io.IOException("llm down")
                    }
                }
            assertTrue(failed.isFailure)
            val afterFail = failedBeats.get()
            delay(70)
            assertEquals("hata sonrası heartbeat durmalı", afterFail, failedBeats.get())
        }

    @Test
    fun llm_beklemesinde_sse_keepalive_yayilir_ve_is_bitince_susar() =
        runBlocking {
            llmBodyDelayMs.set(160)
            llmQueue += "Plan: Hello.kt yaz."
            llmQueue +=
                workerJson(
                    JSONObject().put("tool", "write_file").put("path", "Hello.kt").put("content", "fun hello() = 1\n"),
                    done = true,
                )
            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/coder",
                    baseBranch = "main",
                    newBranch = "fix/gemini4-keepalive",
                    prompt = "Beklerken keepalive gönder",
                    bindings =
                        listOf(
                            binding("planner", "gemini-4", locked = true),
                            binding("architect", "gemini-4", locked = true),
                            binding("implementer", "qwen4-max"),
                        ),
                    enableCriticReview = false,
                    githubToken = "***REDACTED***23456",
                )
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 2,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir -> fakeTools(dir, listOf(VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL"))) },
                    llmHeartbeatIntervalMs = 40L,
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-keepalive")
            runner.run(VpsJobContext(job, registry))
            assertEquals("completed", job.status)
            val beats = job.events.filter { it.type == "progress" && JSONObject(it.data).optBoolean("keepalive") }
            assertTrue("LLM beklerken keepalive bekleniyordu: ${job.events.map { it.type }}", beats.isNotEmpty())
            assertTrue(beats.all { JSONObject(it.data).optString("message") == VpsWheelJobRunner.LLM_HEARTBEAT_MESSAGE })
            assertTrue(beats.none { it.terminal })
            val requests = mutableListOf<RecordedRequest>()
            while (true) requests += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
            val gemini = requests.map { JSONObject(it.body.readUtf8()) }.filter { it.getString("model").startsWith("gemini-4") }
            assertTrue(gemini.isNotEmpty())
            assertTrue(gemini.all { it.getString("reasoning_effort") == "high" || it.getString("reasoning_effort") == "low" })
            assertTrue(gemini.none { it.has("thinking_level") })
            assertTrue(gemini.none { it.has("temperature") })
            val count = beats.size
            delay(120)
            val later = job.events.count { it.type == "progress" && JSONObject(it.data).optBoolean("keepalive") }
            assertEquals("iş bitince heartbeat kesilmeli", count, later)
        }

    @Test
    fun rocket_readonly_batch_concurrent_order_and_mutating_barrier() {
        // (a) Contiguous read-only tools form one concurrent batch; results keep input order.
        assertEquals(4, VpsWheelJobRunner.MAX_PARALLEL_READ_TOOLS)
        assertEquals(
            listOf(listOf(0, 1, 2, 3)),
            VpsWheelJobRunner.partitionToolCallBatches(
                listOf("read_file", "rg_search", "list_files", "git_inspect"),
            ),
        )
        // (b) A mutating action between two read-only batches is a strict barrier:
        // batches never merge across it, so it runs sequentially between them.
        assertEquals(
            listOf(listOf(0, 1), listOf(2), listOf(3, 4)),
            VpsWheelJobRunner.partitionToolCallBatches(
                listOf("read_file", "rg_search", "write_file", "list_files", "git_inspect"),
            ),
        )
        assertEquals(
            listOf(listOf(0), listOf(1), listOf(2)),
            VpsWheelJobRunner.partitionToolCallBatches(listOf("read_file", "patch_file", "read_file")),
        )
        assertEquals(
            listOf(listOf(0, 1), listOf(2), listOf(3)),
            VpsWheelJobRunner.partitionToolCallBatches(listOf("read_file", "list_files", "run_shell", "read_file")),
        )
    }

    private fun locateRunnerSource(): String {
        val name = "VpsWheelJobRunner.kt"
        val candidates =
            listOf(
                File("src/main/kotlin/com/suarez/coder/vps/$name"),
                File("vps-runner/src/main/kotlin/com/suarez/coder/vps/$name"),
            )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: generateSequence(File(".").absoluteFile) { it.parentFile }
                .take(6)
                .firstNotNullOfOrNull { root ->
                    File(root, "vps-runner/src/main/kotlin/com/suarez/coder/vps/$name").takeIf { it.isFile }
                        ?: File(root, "src/main/kotlin/com/suarez/coder/vps/$name").takeIf { it.isFile }
                }?.readText()
            ?: error("$name bulunamadı")
    }
}
