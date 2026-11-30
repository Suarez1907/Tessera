package com.suarez.coder

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotRunnerPool
import com.suarez.coder.cache.MerkleAstCache
import com.suarez.coder.data.SessionStore
import com.suarez.coder.data.Settings
import com.suarez.coder.evolution.EvolutionBenchmarkGate
import com.suarez.coder.evolution.SessionTrace
import com.suarez.coder.execution.ExecutionBackend
import com.suarez.coder.execution.ExecResult
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.execution.SandboxHttp
import com.suarez.coder.execution.SandboxResponse
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.mcp.McpClient
import com.suarez.coder.mcp.McpHttpResult
import com.suarez.coder.mcp.McpServerConfig
import com.suarez.coder.mcp.McpTransport
import com.suarez.coder.qa.CrashLoopRecorder
import com.suarez.coder.reflex.ReflexCompiler
import com.suarez.coder.security.ArchitecturalImmunity
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdvancedUpgradesRegressionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val savedApi = GitHub.API
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                MockResponse().setResponseCode(404).setBody("{}")
        }
        server.start()
        GitHub.API = server.url("/").toString().trimEnd('/')
        GitHub.ReadCache.clear()
    }

    @After
    fun tearDown() {
        GitHub.API = savedApi
        server.shutdown()
    }

    private fun freshSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return Settings(ctx).apply {
            githubToken = "gh-tok"
            geminiKey = ""
            openrouterKey = ""
            deepseekKey = ""
            anthropicKey = ""
            qwenKey = ""
            smartRouting = false
            pipelining = false
            turn0Pack = false
            quickCheck = false
            selfReview = false
            checkpoints = false
            supplyChainCheck = false
            differentialVerifyEnabled = false
            architecturalImmunityEnabled = false
            executionBackend = "github"
            sandboxUrl = ""
        }
    }

    @Test
    fun merkleAstCachePersistsAcrossDiskSaveAndLoad() {
        val file = File(tmp.root, "merkle_ast_cache.json")
        val c1 = MerkleAstCache()
        val before = "fun greet(name: String): String { return name }"
        val after = "fun greet(name: String): String { return name.trim() }"
        c1.recordVerified(before, after)
        c1.recordVerified(before, after)
        c1.save(file)

        val c2 = MerkleAstCache()
        c2.load(file)
        assertEquals(1, c2.size())
        val adapted = c2.tryAdapt("Foo.kt", "fun format(title: String): String { return title }")
        assertTrue(adapted.hit && adapted.applied)
        assertEquals("fun format(title: String): String { return title.trim() }", adapted.adaptedCode)
    }

    @Test
    fun zeroCostReflexPreflightCommitsWithoutAnyModelKey() = runBlocking {
        val filesDir = tmp.newFolder("agent-reflex")
        val settings = freshSettings().apply { contextRepo = "me/app" }
        val reflex = ReflexCompiler.ReflexProgram(
            id = "rx-version",
            name = "Version Patch",
            intentMatchers = listOf("update version to (?<ver>[0-9.]+)"),
            requiredParams = listOf("ver"),
            operations = listOf(
                ReflexCompiler.ReflexOp(
                    kind = ReflexCompiler.OpKind.INSERT_AFTER_ANCHOR,
                    targetPath = "app/config.txt",
                    anchorOrPattern = "version=1.0",
                    payloadTemplate = "release={{ver}}",
                ),
            ),
            status = ReflexCompiler.Status.ACTIVE,
        )
        ReflexCompiler.saveCatalog(File(filesDir, "evolution/reflexes.json"), listOf(reflex))

        // Mock GitHub readForEdit (raw) + commitFiles (GET ref -> GET commit -> POST tree -> POST commit -> PATCH ref)
        val commitPaths = Collections.synchronizedList(ArrayList<String>())
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    request.method == "GET" && p.contains("/contents/app/config.txt") ->
                        MockResponse().setResponseCode(200).setBody("version=1.0\n")
                    request.method == "GET" && p.endsWith("/repos/me/app") ->
                        MockResponse().setResponseCode(200).setBody("""{"default_branch":"main"}""")
                    request.method == "GET" && p.contains("/git/ref/heads/") ->
                        MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"sha-head"}}""")
                    request.method == "GET" && p.contains("/git/commits/") ->
                        MockResponse().setResponseCode(200).setBody("""{"tree":{"sha":"sha-tree"}}""")
                    request.method == "POST" && p.contains("/git/blobs") ->
                        MockResponse().setResponseCode(201).setBody("""{"sha":"sha-blob"}""")
                    request.method == "POST" && p.contains("/git/trees") ->
                        MockResponse().setResponseCode(201).setBody("""{"sha":"sha-tree2"}""")
                    request.method == "POST" && p.contains("/git/commits") ->
                        MockResponse().setResponseCode(201).setBody("""{"sha":"sha-new-commit"}""")
                    request.method == "PATCH" && p.contains("/git/refs/heads/") -> {
                        commitPaths += p
                        MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"sha-new-commit"}}""")
                    }
                    else -> MockResponse().setResponseCode(404).setBody("{}")
                }
            }
        }

        settings.contextRepo = "me/app"
        settings.contextRef = "feat/x"
        val agent = Agent(settings, filesDir)
        val history = mutableListOf<ChatMessage>(ChatMessage.User("update version to 2.5"))
        val ui = object : AgentUi {
            override fun update() = Unit
            override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = true
        }
        agent.run(history, ui)

        assertTrue(commitPaths.isNotEmpty())
        assertTrue(history.filterIsInstance<ChatMessage.Assistant>().any { it.text.contains("$0.0000") && it.text.contains("Version Patch") })
    }

    @Test
    fun vpsWorktreeAndLspDiagnosticsEndpointsWorkCleanly() = runBlocking {
        val seen = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        val http = SandboxHttp { method, url, _, body, _ ->
            seen += method to url
            when {
                url.endsWith("/health") -> SandboxResponse(200, """{"ok":true}""", 2)
                url.endsWith("/v1/worktree") -> SandboxResponse(200, """{"ok":true,"worktree_id":"wt1"}""", 5)
                url.contains("/v1/worktree/") && method == "DELETE" -> SandboxResponse(200, """{"ok":true}""", 3)
                url.endsWith("/v1/lsp/check") -> SandboxResponse(
                    200,
                    """{"ok":false,"tool":"gradle-compile","elapsed_ms":42,"diagnostics":[{"path":"A.kt","line":12,"message":"Unresolved reference: foo","severity":"error"}]}""",
                    42,
                )
                else -> SandboxResponse(404, "{}")
            }
        }
        val fallback = object : ExecutionBackend {
            override val id = "github"
            override suspend fun runBuildAndTest(repo: String, branch: String, command: String) = ExecResult("github", true, "gh")
            override suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String) = ExecResult("github", true, "gh")
            override suspend fun captureVisualSnapshots(repo: String, branch: String) = ExecResult("github", true, "gh")
        }
        val hot = HotSandboxBackend("https://sandbox.example", "tok", http, fallback, wakeUrl = "")
        val wt = hot.createWorktree("me/app", "main", "wt1")
        assertNotNull(wt)
        assertTrue(wt!!.ok)

        val diag = hot.checkDiagnostics("me/app", "main", mapOf("A.kt" to "fun x() = foo()"), worktreeId = "wt1")
        assertNotNull(diag)
        assertFalse(diag!!.ok)
        assertEquals("gradle-compile", diag.tool)
        assertEquals(1, diag.diagnostics.size)
        assertEquals(12, diag.diagnostics.first().line)

        assertTrue(hot.removeWorktree("wt1"))
        assertTrue(seen.any { it.first == "DELETE" && it.second.endsWith("/v1/worktree/wt1") })
    }

    @Test
    fun botRunnerPoolProvisionsAndCleansIsolatedWorktree() = runBlocking {
        val dir = tmp.newFolder("bot-wt")
        val qStore = BotQueueStore(File(dir, "q.json"))
        val pStore = BotProfileStore(File(dir, "p.json"))
        val sStore = SessionStore(File(dir, "sessions"))
        pStore.save(BotProfile(id = "b1", name = "Bot1", roleInstruction = "Fix bug", defaultRepo = "me/app", maxSupervisorTurns = 1))
        val events = Collections.synchronizedList(ArrayList<String>())
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val pool = BotRunnerPool(
            scope = scope,
            queueStore = qStore,
            profileStore = pStore,
            sessionStore = sStore,
            worktreeProvisioner = { repo, branch, wtId -> events += "create:$repo@$branch:$wtId" },
            worktreeCleaner = { wtId -> events += "delete:$wtId" },
            worker = { _, _, chat -> chat.append(ChatMessage.Assistant("tamamlandı")) },
        )
        val m = BotMission(
            missionId = "mission-123456",
            botId = "b1",
            repo = "me/app",
            branchName = "bot/wt-1",
            userIdea = "Fix bug",
            linkedChatId = "chat-1",
            status = BotMissionStatus.QUEUED,
        )
        qStore.enqueue(m)
        pool.drain()
        repeat(40) {
            if (events.size >= 2) return@repeat
            delay(50)
        }
        assertTrue(events.any { it.startsWith("create:me/app@bot/wt-1:bot-") })
        assertTrue(events.any { it.startsWith("delete:bot-") })
    }

    @Test
    fun crashLoopRecorderTracksFingerprintAndLoopLimit() {
        val dir = tmp.newFolder("crash-qa")
        CrashLoopRecorder.screen = { "sohbet" }
        CrashLoopRecorder.repo = { "me/app" }
        CrashLoopRecorder.version = { "1.0.99" }
        val ex = IllegalStateException("Crash boom").apply {
            stackTrace = arrayOf(StackTraceElement("com.suarez.coder.ui.ChatScreenKt", "ChatScreen", "ChatScreen.kt", 142))
        }
        CrashLoopRecorder.write(dir, Thread.currentThread(), ex)
        val rec = CrashLoopRecorder.pending(dir)!!
        val fp = CrashLoopRecorder.fingerprint(rec)
        assertTrue(fp.contains("IllegalStateException"))
        assertTrue(fp.contains("ChatScreen.kt:142"))
        assertTrue(CrashLoopRecorder.shouldAutoRepair(dir, rec))
        CrashLoopRecorder.recordRepairAttempt(dir, fp)
        assertTrue(CrashLoopRecorder.shouldAutoRepair(dir, rec))
        CrashLoopRecorder.recordRepairAttempt(dir, fp)
        assertFalse(CrashLoopRecorder.shouldAutoRepair(dir, rec))
    }

    @Test
    fun evolutionBenchmarkGateRejectsFalsePositiveImmunityRule() {
        val goodTrace = SessionTrace(
            id = "t1", sessionId = "s1", repo = "me/app", at = 100L, request = "ok",
            modelsUsed = listOf("m"), turnCount = 1, cacheHitPercent = 50, totalCostUsd = 0.01,
            diffErrorCount = 0, diffErrorSamples = emptyList(), ciFailureCount = 0, ciSignatures = emptyList(),
            escalations = emptyList(), routing = null, upgradedToArchitect = false, stopped = false,
            failureWindows = listOf("runCatching { loadConfig() }"),
        )
        val badRule = ArchitecturalImmunity.ImmunityRule(
            id = "r1",
            triggerPattern = "loadConfig",
            forbiddenAntiPattern = "runCatching",
            suggestedFix = "avoid",
            confidence = 0.9,
        )
        val reject = EvolutionBenchmarkGate.evaluateImmunityRule(badRule, listOf(goodTrace))
        assertFalse(reject.approved)
        assertEquals(1, reject.falsePositives)

        val failTrace = goodTrace.copy(id = "t2", ciFailureCount = 1, ciSignatures = listOf("GlobalScope.launch"))
        val goodRule = ArchitecturalImmunity.ImmunityRule(
            id = "r2",
            triggerPattern = "GlobalScope",
            forbiddenAntiPattern = "GlobalScope\\.launch",
            suggestedFix = "viewModelScope",
            confidence = 0.85,
        )
        val accept = EvolutionBenchmarkGate.evaluateImmunityRule(goodRule, listOf(goodTrace, failTrace))
        assertTrue(accept.approved)
        assertEquals(1, accept.caughtFailures)
    }

    @Test
    fun mcpSessionIdPropagatesAndLazyToolSchemasExpandOnDemand() = runBlocking {
        val methodsSeen = ArrayList<Pair<String, String?>>()
        val transport = McpTransport { _, body, headers, _ ->
            val m = JSONObject(body).optString("method")
            methodsSeen += m to headers["Mcp-Session-Id"]
            when (m) {
                "initialize" -> McpHttpResult(200, """{"jsonrpc":"2.0","id":1,"result":{"capabilities":{}}}""", sessionId = "sess-42")
                "notifications/initialized" -> McpHttpResult(202, "")
                "tools/list" -> McpHttpResult(200, """{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"search_issues","description":"Search issues"}]}}""")
                else -> McpHttpResult(200, """{"jsonrpc":"2.0","id":3,"result":{"content":[{"text":"ok"}]}}""")
            }
        }
        val client = McpClient(transport)
        val srv = McpServerConfig("gh", "https://mcp.example/rpc", enabled = true)
        val tools = client.discoverTools(srv)
        assertEquals(1, tools.size)
        assertEquals("tools/list", methodsSeen[2].first)
        assertEquals("sess-42", methodsSeen[2].second)

        val settings = freshSettings().apply { lazyToolSchemas = true }
        val registry = com.suarez.coder.tools.ToolRegistry(settings)
        val initialNames = registry.activeSpecs(writer = true).map { it.name }
        assertTrue("discover_tools" in initialNames)
        assertFalse("build_apk" in initialNames)
        assertTrue(registry.compactDeferredCatalog(writer = true).contains("ops("))

        val out = registry.execute(ToolCall("id1", "discover_tools", JSONObject().put("query", "ops")))
        assertTrue(out.contains("ops"))
        val expandedNames = registry.activeSpecs(writer = true).map { it.name }
        assertTrue("build_apk" in expandedNames)
    }

    @Test
    fun stdioMcpServerBridgesThroughVpsSandboxAndPersistsInRegistry() = runBlocking {
        val srv = McpServerConfig(
            name = "fs",
            endpointUrl = "stdio://npx",
            enabled = true,
            readOnly = true,
            stdioCommand = "npx",
            stdioArgs = listOf("-y", "@modelcontextprotocol/server-filesystem", "/opt/workspaces"),
        )
        val roundtrip = com.suarez.coder.mcp.McpRegistry.serversFromJson(
            com.suarez.coder.mcp.McpRegistry.serversToJson(listOf(srv)),
        ).single()
        assertEquals("npx", roundtrip.stdioCommand)
        assertEquals(listOf("-y", "@modelcontextprotocol/server-filesystem", "/opt/workspaces"), roundtrip.stdioArgs)

        val settings = freshSettings().apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
            sandboxWakeUrl = ""
            mcpServers = com.suarez.coder.mcp.McpRegistry.serversToJson(listOf(srv))
            mcpTools = com.suarez.coder.mcp.McpRegistry.toolsToJson(
                listOf(com.suarez.coder.mcp.McpToolInfo("fs", "read_file", "Read local file", write = false)),
            )
        }
        val payloads = ArrayList<String>()
        val registry = com.suarez.coder.tools.ToolRegistry(settings).apply {
            sandboxHttpFactory = {
                SandboxHttp { _, url, _, body, _ ->
                    if (url.endsWith("/health")) SandboxResponse(200, """{"ok":true}""", 2)
                    else {
                        payloads += body.orEmpty()
                        SandboxResponse(200, """{"jsonrpc":"2.0","id":3,"result":{"content":[{"text":"stdio-ok"}]}}""", 7)
                    }
                }
            }
        }
        val out = registry.execute(ToolCall("c1", "mcp_fs_read_file", JSONObject().put("arguments_json", """{"path":"a.txt"}""")))
        assertTrue(out.contains("<untrusted_data source=\"mcp:mcp_fs_read_file\" trust=\"external\">"))
        assertTrue(out.contains("stdio-ok"))
        val sent = JSONObject(payloads.single())
        assertEquals("npx", sent.optString("command"))
        assertEquals("@modelcontextprotocol/server-filesystem", sent.getJSONArray("args").getString(1))
    }

    @Test
    fun browserActionOpensClicksAndChecksApprovalThroughVps() = runBlocking {
        val settings = freshSettings().apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
            lazyToolSchemas = true
        }
        val actionsSeen = ArrayList<String>()
        val registry = com.suarez.coder.tools.ToolRegistry(settings).apply {
            sandboxHttpFactory = {
                SandboxHttp { _, url, _, body, _ ->
                    if (url.endsWith("/health")) SandboxResponse(200, """{"ok":true}""", 2)
                    else {
                        val req = JSONObject(body.orEmpty())
                        actionsSeen += req.optString("action")
                        SandboxResponse(200, """{"ok":true,"mode":"playwright","title":"Home","url":"https://example.com"}""", 18)
                    }
                }
            }
        }
        assertFalse("browser_action" in registry.activeSpecs(writer = true).map { it.name })
        registry.execute(ToolCall("d1", "discover_tools", JSONObject().put("query", "browser")))
        assertTrue("browser_action" in registry.activeSpecs(writer = true).map { it.name })

        val openCall = ToolCall("b1", "browser_action", JSONObject().put("action", "open").put("url", "https://example.com"))
        val clickCall = ToolCall("b2", "browser_action", JSONObject().put("action", "click").put("selector", "#go"))
        assertFalse(registry.needsApproval(openCall))
        assertTrue(registry.needsApproval(clickCall))

        val out = registry.execute(openCall)
        registry.execute(clickCall)
        assertTrue(out.contains("VPS Tarayıcı"))
        assertEquals(listOf("open", "click"), actionsSeen)
    }

    @Test
    fun vpsFirstSsdFilesAndTreeBypassGithubRestWhenHealthy() = runBlocking {
        val settings = freshSettings().apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
            defaultRepo = "me/app"
        }
        val registry = com.suarez.coder.tools.ToolRegistry(settings).apply {
            sandboxHttpFactory = {
                SandboxHttp { _, url, _, body, _ ->
                    if (url.endsWith("/health")) return@SandboxHttp SandboxResponse(200, """{"ok":true}""", 2)
                    val req = JSONObject(body.orEmpty())
                    when (req.optString("action")) {
                        "tree" -> SandboxResponse(200, """{"ok":true,"entries":[{"path":"src/Main.kt","size":120},{"path":"README.md","size":40}]}""", 4)
                        "read" -> SandboxResponse(200, """{"ok":true,"files":{"src/Main.kt":"line1\nline2\nline3"}}""", 5)
                        "refs" -> SandboxResponse(200, """{"ok":true,"output":"src/Main.kt:1  line1"}""", 6)
                        else -> SandboxResponse(404, "{}")
                    }
                }
            }
        }
        // MockWebServer returns 404 for everything, proving GitHub API is never needed when VPS SSD answers cleanly
        val treeOut = registry.execute(ToolCall("t1", "github_get_tree", JSONObject().put("repo", "me/app")))
        assertTrue(treeOut.contains("VPS SSD"))
        assertTrue(treeOut.contains("src/Main.kt"))

        val readOut = registry.execute(ToolCall("r1", "github_read_file", JSONObject().put("repo", "me/app").put("path", "src/Main.kt").put("start_line", 2).put("end_line", 3)))
        assertTrue(readOut.contains("2: line2"))
        assertTrue(readOut.contains("VPS SSD"))

        val batchOut = registry.execute(ToolCall("r2", "github_read_files", JSONObject().put("repo", "me/app").put("paths", org.json.JSONArray(listOf("src/Main.kt")))))
        assertTrue(batchOut.contains("line1"))

        val refOut = registry.execute(ToolCall("f1", "find_references", JSONObject().put("repo", "me/app").put("symbol", "line1")))
        assertTrue(refOut.contains("VPS SSD"))
        assertTrue(refOut.contains("src/Main.kt:1"))
    }

    @Test
    fun lspQueryAndVpsVisualQaRouteThroughHotSandbox() = runBlocking {
        val settings = freshSettings().apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
            defaultRepo = "me/app"
            lazyToolSchemas = true
        }
        val pathsSeen = mutableListOf<String>()
        val registry = com.suarez.coder.tools.ToolRegistry(settings).apply {
            sandboxHttpFactory = {
                SandboxHttp { _, url, _, _, _ ->
                    pathsSeen += url.substringAfter("sandbox.example")
                    when {
                        url.endsWith("/health") -> SandboxResponse(200, """{"ok":true}""", 2)
                        url.endsWith("/v1/lsp/query") -> SandboxResponse(
                            200,
                            """{"ok":true,"action":"definition","language":"kotlin","output":"app/Main.kt:12:5 fun greet()"}""",
                            18,
                        )
                        url.endsWith("/v1/qa/visual") -> SandboxResponse(
                            200,
                            """{"ok":true,"elapsed_ms":420,"log":"1 screenshot verified","screenshots":[{"name":"home.png","bytes":2048,"artifact":"/v1/artifacts/qa/home.png"}]}""",
                            420,
                        )
                        else -> SandboxResponse(404, "{}")
                    }
                }
            }
        }
        registry.execute(ToolCall("d1", "discover_tools", JSONObject().put("query", "lsp")))
        assertTrue("lsp_query" in registry.activeSpecs(writer = true).map { it.name })
        val lspOut = registry.execute(
            ToolCall(
                "l1",
                "lsp_query",
                JSONObject().put("repo", "me/app").put("path", "app/Main.kt").put("line", 4).put("character", 2).put("action", "definition"),
            ),
        )
        assertTrue(lspOut.contains("VPS LSP"))
        assertTrue(lspOut.contains("app/Main.kt:12:5"))

        val qaOut = registry.execute(ToolCall("q1", "vps_visual_qa", JSONObject().put("repo", "me/app").put("test_filter", "HomeScreenTest")))
        assertTrue(qaOut.contains("VPS Visual QA"))
        assertTrue(qaOut.contains("home.png"))
        assertTrue(pathsSeen.any { it.endsWith("/v1/lsp/query") })
        assertTrue(pathsSeen.any { it.endsWith("/v1/qa/visual") })
    }

    @Test
    fun batchWorkflowScriptValidatesBeforeAtomicCommitAndBlocksBrokenSyntax() = runBlocking {
        val settings = freshSettings().apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
            githubToken = "ghp_test"
            defaultRepo = "me/app"
            defaultBranch = "main"
        }
        val badScriptRegistry = com.suarez.coder.tools.ToolRegistry(settings).apply {
            sandboxHttpFactory = {
                SandboxHttp { _, url, _, _, _ ->
                    when {
                        url.endsWith("/health") -> SandboxResponse(200, """{"ok":true}""", 2)
                        url.endsWith("/v1/files") -> SandboxResponse(200, """{"ok":true,"files":{"src/A.kt":"fun a() = 1"}}""", 3)
                        url.endsWith("/v1/workflow") -> SandboxResponse(
                            200,
                            """{"ok":true,"elapsed_ms":35,"stdout":"edited 1 file","modified_files":{"src/A.kt":"fun a() { broken"}}""",
                            35,
                        )
                        else -> SandboxResponse(404, "{}")
                    }
                }
            }
        }
        var caughtBlocked = false
        try {
            badScriptRegistry.execute(
                ToolCall(
                    "w1",
                    "run_batch_script",
                    JSONObject().put("repo", "me/app").put("branch", "main").put("message", "refactor").put("script", "pass"),
                ),
            )
        } catch (e: ToolException) {
            caughtBlocked = e.message.orEmpty().contains("yerel kontrolden geçemedi")
        }
        assertTrue("Balanced-brace validator must block broken batch edit before GitHub commit", caughtBlocked)
    }

    @Test
    fun worktreeTournamentSelectsPassingMinimalConsensusPatchAndCleansWorktrees() = runBlocking {
        val cleaned = mutableListOf<String>()
        val outcome = com.suarez.coder.agent.WorktreeTournament.evaluateAndSelect(
            candidates = listOf(
                com.suarez.coder.agent.WorktreeTournament.PatchCandidate(
                    "broken-brace",
                    mapOf("src/App.kt" to "package p\nfun f() {\n"),
                ),
                com.suarez.coder.agent.WorktreeTournament.PatchCandidate(
                    "verbose-pass",
                    mapOf("src/App.kt" to "package p\nfun f() = 1\nfun extra1() = 2\nfun extra2() = 3\n"),
                ),
                com.suarez.coder.agent.WorktreeTournament.PatchCandidate(
                    "minimal-pass-a",
                    mapOf("src/App.kt" to "package p\nfun f() = 1\n"),
                ),
                com.suarez.coder.agent.WorktreeTournament.PatchCandidate(
                    "minimal-pass-b",
                    mapOf("src/App.kt" to "package p\nfun f()=1\n"),
                ),
            ),
            beforeFiles = mapOf("src/App.kt" to "package p\nfun f() = 0\n"),
            vpsVerifier = { suffix, _ ->
                cleaned += suffix
                true
            },
        )
        assertTrue(outcome.winner.passes)
        assertEquals(2, outcome.winner.votes)
        assertTrue(outcome.winner.label.startsWith("minimal-pass"))
        assertEquals(3, cleaned.size) // broken-brace failed local validation so VPS check was skipped
        assertFalse(outcome.ranked.last().passes)
    }

    @Test
    fun midRunSteeringQueueInjectsLiveInstructionAndWebhookEventsParseCleanly() = runBlocking {
        val settings = freshSettings().apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
        }
        val agent = Agent(settings, tmp.newFolder("agent-steer"))
        agent.steer("Mevcut testi bozma")
        agent.steer("Sadece Compose katmanını güncelle")
        val drained = agent.drainSteers()
        assertEquals(listOf("Mevcut testi bozma", "Sadece Compose katmanını güncelle"), drained)
        assertTrue(agent.drainSteers().isEmpty())

        val backend = HotSandboxBackend(
            baseUrl = "https://sandbox.example",
            token = "tok",
            http = SandboxHttp { _, url, _, _, _ ->
                when {
                    url.endsWith("/health") -> SandboxResponse(200, """{"ok":true}""", 2)
                    url.contains("/v1/events") -> SandboxResponse(
                        200,
                        """{"ok":true,"events":[{"summary":"CI failed on me/app (main): Build #42"}]}""",
                        5,
                    )
                    else -> SandboxResponse(404, "{}")
                }
            },
            fallback = com.suarez.coder.execution.GitHubActionsBackend(),
        )
        val events = backend.fetchWebhookEvents(10)
        assertEquals(listOf("CI failed on me/app (main): Build #42"), events)
    }

    @Test
    fun goldenEvalHarnessComputesCostToGreenAndDetectsRegressions() {
        fun trace(
            id: String,
            req: String,
            cost: Double,
            turns: Int,
            firstTurn: Boolean = true,
            ciFail: Int = 0,
            diffErr: Int = 0,
        ) = SessionTrace(
            id = id,
            sessionId = "s-$id",
            repo = "me/app",
            at = 1_700_000_000_000L,
            request = req,
            modelsUsed = listOf("gemini-2.5-flash"),
            turnCount = turns,
            cacheHitPercent = 80,
            totalCostUsd = cost,
            diffErrorCount = diffErr,
            diffErrorSamples = emptyList(),
            ciFailureCount = ciFail,
            ciSignatures = emptyList(),
            escalations = emptyList(),
            routing = null,
            upgradedToArchitect = false,
            stopped = false,
            firstTurnEditSuccess = firstTurn,
        )

        val baseline = listOf(
            trace("b1", "Fix login crash", cost = 0.04, turns = 4, firstTurn = false, ciFail = 1),
            trace("b2", "Add dark mode toggle", cost = 0.02, turns = 2, firstTurn = true, ciFail = 0),
        )
        val improvedCandidate = listOf(
            trace("c1", "Fix login crash", cost = 0.01, turns = 1, firstTurn = true, ciFail = 0),
            trace("c2", "Add dark mode toggle", cost = 0.01, turns = 1, firstTurn = true, ciFail = 0),
        )
        val cases = com.suarez.coder.evolution.GoldenEvalHarness.fromTraces(baseline)
        assertEquals(2, cases.size)

        val cmp = com.suarez.coder.evolution.GoldenEvalHarness.compareSuites(
            "baz", baseline, "aday", improvedCandidate,
        )
        assertEquals(0.5, cmp.baseline.passRate, 1e-6)
        assertEquals(1.0, cmp.candidate.passRate, 1e-6)
        assertEquals(0.01, cmp.candidate.avgCostToGreenUsd, 1e-6)
        assertEquals(0, cmp.regressionCount)
        assertTrue(cmp.improved)
        assertTrue(cmp.formatScorecard().contains("GELİŞME VAR"))
    }

    @Test
    fun contextProviderAutoDiscoversRepoRuleFilesInPriorityOrder() = runBlocking {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.endsWith("/contents/AGENTS.md") -> MockResponse().setResponseCode(200).setBody("Use Hilt DI strictly")
                    p.endsWith("/contents/CLAUDE.md") -> MockResponse().setResponseCode(200).setBody("Run gradle test before PR")
                    else -> MockResponse().setResponseCode(404).setBody("{}")
                }
            }
        }
        val settings = freshSettings().apply { defaultRepo = "me/app" }
        val gh = GitHub { settings.githubToken }
        val ctx = com.suarez.coder.context.ContextProvider(settings, gh)
        val rules = ctx.loadRepoInstructions()
        assertNotNull(rules)
        assertTrue(rules!!.contains("### AGENTS.md\nUse Hilt DI strictly"))
        assertTrue(rules.contains("### CLAUDE.md\nRun gradle test before PR"))
    }

    @Test
    fun parallelSubagentsDispatchAndSseProgressStreamsLive() = runBlocking {
        val seenProgress = Collections.synchronizedList(mutableListOf<String>())
        var poll = 0
        val settings = freshSettings().apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
        }
        val backend = HotSandboxBackend(
            baseUrl = "https://sandbox.example",
            token = "tok",
            http = SandboxHttp { _, url, _, _, _ ->
                when {
                    url.endsWith("/health") -> SandboxResponse(200, """{"ok":true}""", 2)
                    url.endsWith("/v1/jobs") -> SandboxResponse(200, """{"id":"j1","status":"running"}""", 3)
                    url.endsWith("/v1/jobs/j1/stream") -> {
                        poll++
                        if (poll == 1) SandboxResponse(200, "data: {\"status\":\"running\",\"log\":\"Step 1: compiling :app\"}\n\n", 4)
                        else SandboxResponse(200, "data: {\"status\":\"ok\",\"code\":0,\"log\":\"Step 1: compiling :app\\nBUILD SUCCESSFUL\"}\n\n", 4)
                    }
                    else -> SandboxResponse(404, "{}")
                }
            },
            fallback = com.suarez.coder.execution.GitHubActionsBackend(),
            onProgress = { seenProgress += it },
        )
        val res = backend.runJob("lint", "{}")
        assertNotNull(res)
        assertTrue(res!!.ok)
        assertEquals(listOf("Step 1: compiling :app", "BUILD SUCCESSFUL"), seenProgress)

        val telemetryBackend = HotSandboxBackend(
            baseUrl = "https://sandbox.example",
            token = "tok",
            http = SandboxHttp { _, url, _, _, _ ->
                if (url.endsWith("/health")) {
                    SandboxResponse(
                        200,
                        """{"ok":true,"active_jobs":2,"idle_seconds":45,"lsp_active":["me/app@kotlin"],"webhook_events":3,"features":["lsp","workflow","visual_qa"]}""",
                        14,
                    )
                } else SandboxResponse(404, "{}")
            },
            fallback = com.suarez.coder.execution.GitHubActionsBackend(),
        )
        val telem = telemetryBackend.telemetry()
        assertTrue(telem.ok)
        assertEquals(2, telem.activeJobs)
        assertEquals(45, telem.idleSeconds)
        assertEquals(listOf("me/app@kotlin"), telem.lspActive)
        assertEquals(3, telem.webhookEvents)
        assertEquals(listOf("lsp", "workflow", "visual_qa"), telem.features)

        val registry = com.suarez.coder.tools.ToolRegistry(settings).apply {
            subagentRunner = { tasks ->
                tasks.joinToString("\n") { "${it.role}:${it.goal}:${it.paths.joinToString(",")}" }
            }
        }
        val arr = org.json.JSONArray()
            .put(JSONObject().put("role", "UI").put("goal", "Check Compose").put("paths", org.json.JSONArray(listOf("ChatScreen.kt"))))
            .put(JSONObject().put("role", "Backend").put("goal", "Check API").put("paths", org.json.JSONArray(listOf("Agent.kt"))))
        val out = registry.execute(ToolCall("sa1", "parallel_subagents", JSONObject().put("tasks", arr)), readOnly = true, allowOps = true)
        assertTrue(out.contains("UI:Check Compose:ChatScreen.kt"))
        assertTrue(out.contains("Backend:Check API:Agent.kt"))
    }

    @Test
    fun parallelSwarmRejectsOverlappingPathsAndAutofixEndpointsParse() = runBlocking {
        val settings = freshSettings().apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
            defaultRepo = "me/app"
            defaultBranch = "main"
        }
        val agent = Agent(settings, tmp.newFolder("agent-swarm"))
        val swarmCall = ToolCall(
            "sw1",
            "parallel_swarm",
            JSONObject()
                .put("repo", "me/app")
                .put("branch", "main")
                .put(
                    "tasks",
                    org.json.JSONArray()
                        .put(JSONObject().put("role", "UI").put("goal", "Edit A").put("paths", org.json.JSONArray(listOf("src/Shared.kt"))))
                        .put(JSONObject().put("role", "API").put("goal", "Also edit Shared").put("paths", org.json.JSONArray(listOf("src/Shared.kt")))),
                ),
        )
        assertTrue(agent.tools.needsApproval(swarmCall))

        var overlapCaught = false
        try {
            agent.tools.execute(swarmCall, readOnly = false, allowOps = true)
        } catch (e: ToolException) {
            overlapCaught = e.message.orEmpty().contains("çakışan dosya yolu")
        }
        assertTrue("parallel_swarm must reject overlapping paths across workers", overlapCaught)

        val autoBackend = HotSandboxBackend(
            baseUrl = "https://sandbox.example",
            token = "tok",
            http = SandboxHttp { method, url, _, _, _ ->
                when {
                    url.endsWith("/health") -> SandboxResponse(200, """{"ok":true}""", 2)
                    method == "POST" && url.endsWith("/v1/autonomous/fix") ->
                        SandboxResponse(200, """{"ok":true,"id":"fx01","status":"running"}""", 4)
                    method == "GET" && url.endsWith("/v1/autonomous/status") ->
                        SandboxResponse(200, """{"ok":true,"jobs":[{"id":"fx01","repo":"me/app","status":"fixed_pr","summary":"Auto-Fix PR açıldı","pr_url":"https://github.com/me/app/pull/9"}]}""", 4)
                    else -> SandboxResponse(404, "{}")
                }
            },
            fallback = com.suarez.coder.execution.GitHubActionsBackend(),
        )
        assertEquals("fx01", autoBackend.triggerAutonomousFix("me/app", "main", "CI failure"))
        val statuses = autoBackend.fetchAutofixStatuses()
        assertEquals(1, statuses.size)
        assertEquals("fixed_pr", statuses[0].status)
        assertEquals("https://github.com/me/app/pull/9", statuses[0].prUrl)
    }
}
