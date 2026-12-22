package com.suarez.coder.orchestrator

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.e2e.FakeWorld
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CiRepairAndDraftPrTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun extractActionableCiErrorKeepsTheFailureAndDropsPostJobCleanup() {
        val report = buildString {
            appendLine("noise-before")
            appendLine("ctx-1")
            appendLine("ctx0")
            appendLine("app/src/Foo.kt:12: Unresolved reference: bar")
            appendLine("e: file:///workspace/app/src/Foo.kt:12:5 Unresolved reference: bar")
            appendLine("java.lang.AssertionError: expected <2> but was <1>")
            appendLine("com.example.FooTest > sample FAILED")
            appendLine("java.lang.IllegalStateException: boom")
            appendLine("after-1")
            appendLine("after-2")
            appendLine("after-3-not-kept")
            repeat(30) { appendLine("Post job cleanup.") }
        }
        val out = OrchestratorBase.extractActionableCiError(report)
        assertTrue(out.contains("Foo.kt:12"))
        assertTrue(out.contains("e: file://"))
        assertTrue(out.contains("AssertionError"))
        assertTrue(out.contains("FAILED"))
        assertTrue(out.contains("IllegalStateException"))
        assertTrue(out.contains("ctx0"))
        assertTrue(out.contains("after-2"))
        assertFalse(out.contains("after-3-not-kept"))
        assertFalse(out.contains("Post job cleanup"))
        assertTrue(out.length <= 4_000)

        val tailOnly = "ok\n" + "Post job cleanup.\n".repeat(80)
        val fallback = OrchestratorBase.extractActionableCiError(tailOnly, 200)
        assertFalse(fallback.contains("Post job cleanup"))
    }

    @Test
    fun dagSharedPrefixIsByteStable() {
        val contract = TaskContract(
            architectModelId = "deepseek/locked",
            signatures = listOf("fun b()", "fun a()"),
            models = listOf("class Z", "class A"),
            ownership = mapOf("t2" to listOf("B.kt"), "t1" to listOf("A.kt")),
            acceptance = listOf("fun a()", "test a"),
            testExpectations = listOf("test a"),
            implementers = mapOf("t1" to "implementer"),
            conflict = false,
        )
        val a = OrchestratorBase.buildDagSharedPrefixSnapshot("project", "map", OrchestratorBase.renderLockedContractSummary(contract))
        val b = OrchestratorBase.buildDagSharedPrefixSnapshot("project", "map", OrchestratorBase.renderLockedContractSummary(contract))
        assertEquals(a, b)
        assertTrue(a.contains("=== PROJECT CONTEXT ==="))
        assertTrue(a.contains("=== REPO MAP ==="))
        assertTrue(a.contains("=== LOCKED CONTRACT ==="))
        assertTrue(a.contains("fun a()"))
        assertFalse(Regex("""\d{4}-\d{2}-\d{2}T""").containsMatchIn(a))
        assertFalse(OrchestratorBase.ALLOW_AUTO_MERGE)
        assertEquals(2, OrchestratorBase.MAX_CI_REPAIR_ROUNDS)
    }

    @Test
    fun hybridWatchdogIsLimitedToConfiguredHybridFeatureBranchesAndThreeRepairs() {
        assertTrue(OrchestratorBase.isHybridCiWatchdogBranch(ExecutionMode.HYBRID_PHONE_VPS, true, "feat/ci-watch"))
        assertTrue(OrchestratorBase.isHybridCiWatchdogBranch(ExecutionMode.HYBRID_PHONE_VPS, true, "evo/ci-watch"))
        assertTrue(OrchestratorBase.isHybridCiWatchdogBranch(ExecutionMode.HYBRID_PHONE_VPS, true, "fix/ci-watch"))
        assertFalse(OrchestratorBase.isHybridCiWatchdogBranch(ExecutionMode.ZERO_VPS_ACTIONS, true, "feat/ci-watch"))
        assertFalse(OrchestratorBase.isHybridCiWatchdogBranch(ExecutionMode.HYBRID_PHONE_VPS, false, "feat/ci-watch"))
        assertFalse(OrchestratorBase.isHybridCiWatchdogBranch(ExecutionMode.HYBRID_PHONE_VPS, true, "main"))
        assertEquals(3, OrchestratorBase.MAX_HYBRID_CI_REPAIR_CYCLES)
        assertEquals(10 * 60_000L, OrchestratorBase.HYBRID_CI_WATCHDOG_TIMEOUT_MS)
        assertEquals(25_000L, OrchestratorBase.HYBRID_CI_POLL_INTERVAL_MS)
        assertFalse(OrchestratorBase.ALLOW_AUTO_MERGE)
    }

    @Test
    fun zeroVpsWatchdogHandlesExplicitModeOrMissingSandboxAndCapsRepairsAtThree() {
        assertTrue(OrchestratorBase.isZeroVpsCiWatchdogBranch(ExecutionMode.ZERO_VPS_ACTIONS, true, "feat/ci-watch"))
        assertTrue(OrchestratorBase.isZeroVpsCiWatchdogBranch(ExecutionMode.HYBRID_PHONE_VPS, false, "fix/no-vps"))
        assertFalse(OrchestratorBase.isZeroVpsCiWatchdogBranch(ExecutionMode.HYBRID_PHONE_VPS, true, "feat/has-vps"))
        assertFalse(OrchestratorBase.isZeroVpsCiWatchdogBranch(ExecutionMode.ZERO_VPS_ACTIONS, true, "main"))
        assertFalse(OrchestratorBase.isZeroVpsCiWatchdogBranch(ExecutionMode.ZERO_VPS_ACTIONS, true, "master"))
        assertEquals(3, OrchestratorBase.zeroVpsRepairCycleLimit(30))
        assertEquals(2, OrchestratorBase.zeroVpsRepairCycleLimit(2))
        assertEquals(0, OrchestratorBase.zeroVpsRepairCycleLimit(-1))
        assertEquals(12 * 60_000L, OrchestratorBase.ZERO_VPS_CI_WATCHDOG_TIMEOUT_MS)
        assertEquals(25_000L, OrchestratorBase.ZERO_VPS_CI_POLL_INTERVAL_MS)
        assertEquals("tessera-verify.yml", OrchestratorBase.ZERO_VPS_VERIFY_WORKFLOW)
        assertFalse(OrchestratorBase.ALLOW_AUTO_MERGE)
    }

    @Test
    fun hybridCommitOpensDraftPrBeforeCheckingActionsEvenWithoutRequiresCi() = runBlocking {
        val savedApi = GitHub.API
        val savedPoll = ToolRegistry.CI_POLL_MS
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        val (gateServer, gateRequests) = newGateServer(
            """{"ok":true,"blocked":false,"findings":[{"tool":"gitleaks","status":"pass"},{"tool":"actionlint","status":"skipped"},{"tool":"ktlint","status":"skipped"}],"checklist":"## Security & Lint Gate\\n- Gitleaks: pass"}""",
        )
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            ToolRegistry.CI_POLL_MS = 1L
            world.ci = {
                assertTrue("Draft PR must exist before the Hybrid Actions watchdog starts", world.pulls.isNotEmpty())
                "success" to "BUILD SUCCESSFUL"
            }
            val agent = agent(world).apply {
                settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
                settings.sandboxUrl = gateServer.url("/").toString().trimEnd('/')
                settings.sandboxToken = "gate-test-token"
            }
            val runner = object : ContractDagRunner(agent, hooks()) {
                override suspend fun work(
                    local: MutableList<ChatMessage>, ui: AgentUi, plan: OrchestratorPlan, t: SubTask,
                    handoffs: List<String>, originals: MutableMap<String, String?>,
                    state: MutableMap<String, String?>, outputs: StringBuilder,
                ): ArchitectEditor.Outcome {
                    originals["Foo.kt"] = "package demo\nfun foo() = 1\n"
                    state["Foo.kt"] = "package demo\nfun foo() = 2\n"
                    return ArchitectEditor.Outcome(true, "changed Foo.kt")
                }
            }
            val noRequiresCi = ciPlan(world.repo, "feat/hybrid-ci").copy(
                tasks = ciPlan(world.repo, "feat/hybrid-ci").tasks.map { it.copy(requiresCi = false) },
            )
            val history = mutableListOf<ChatMessage>()
            val result = runner.run(history, quietUi(), noRequiresCi)
            val delivery = history.filterIsInstance<ChatMessage.Assistant>().last().text
            assertEquals(PlanState.DONE, result.state)
            assertTrue(world.pulls.single().getBoolean("draft"))
            assertTrue(delivery.contains("CI: GREEN"))
            assertTrue(delivery.contains("Foo.kt"))
            assertTrue(delivery.contains("NPU tasarrufu"))
            assertTrue(delivery.contains("https://github.com/${world.repo}/pull/1"))
            assertEquals(0, world.merges)
            assertEquals(1, gateRequests.count { it.path == "/v2/jobs/tools/security-gate" })
            val gateRequest = gateRequests.single { it.path == "/v2/jobs/tools/security-gate" }
            assertEquals("/v2/jobs/tools/security-gate", gateRequest.path)
            assertEquals("POST", gateRequest.method)
            assertEquals("main", JSONObject(gateRequest.body.readUtf8()).getString("baseBranch"))
        } finally {
            ToolRegistry.CI_POLL_MS = savedPoll
            GitHub.API = savedApi
            gateServer.shutdown()
            world.shutdown()
        }
    }

    @Test
    fun hybridSecurityGateBlocksDraftPrAndPausesPlan() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        val (gateServer, gateRequests) = newGateServer(
            """{"ok":false,"blocked":true,"findings":[{"tool":"gitleaks","status":"fail","detail":"secret detected"},{"tool":"actionlint","status":"skipped"},{"tool":"ktlint","status":"skipped"}],"checklist":"## Security & Lint Gate\\n- Gitleaks: fail"}""",
        )
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val agent = agent(world).apply {
                settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
                settings.sandboxUrl = gateServer.url("/").toString().trimEnd('/')
                settings.sandboxToken = "gate-test-token"
            }
            val runner = object : ContractDagRunner(agent, hooks()) {
                override suspend fun work(
                    local: MutableList<ChatMessage>, ui: AgentUi, plan: OrchestratorPlan, t: SubTask,
                    handoffs: List<String>, originals: MutableMap<String, String?>,
                    state: MutableMap<String, String?>, outputs: StringBuilder,
                ): ArchitectEditor.Outcome {
                    originals["Foo.kt"] = "package demo\nfun foo() = 1\n"
                    state["Foo.kt"] = "package demo\nfun foo() = 2\n"
                    return ArchitectEditor.Outcome(true, "changed Foo.kt")
                }
            }
            val history = mutableListOf<ChatMessage>()
            val result = runner.run(history, quietUi(), ciPlan(world.repo, "feat/security-blocked"))

            assertEquals(PlanState.PAUSED, result.state)
            assertTrue(result.note.orEmpty().contains("security gate blocked", ignoreCase = true))
            assertTrue(world.pulls.isEmpty())
            assertEquals(0, world.merges)
            assertEquals(1, gateRequests.count { it.path == "/v2/jobs/tools/security-gate" })
            val request = gateRequests.single { it.path == "/v2/jobs/tools/security-gate" }
            assertEquals("POST", request.method)
            assertEquals("/v2/jobs/tools/security-gate", request.path)
            assertEquals("Bearer gate-test-token", request.getHeader("Authorization"))
            assertTrue(history.filterIsInstance<ChatMessage.Assistant>().last().text.contains("security gate: BLOCKED"))
        } finally {
            GitHub.API = savedApi
            gateServer.shutdown()
            world.shutdown()
        }
    }

    @Test
    fun malformedHybridSecurityGateResultFailsClosed() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        val (gateServer, gateRequests) = newGateServer("""{"ok":true,"blocked":false}""")
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val agent = agent(world).apply {
                settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
                settings.sandboxUrl = gateServer.url("/").toString().trimEnd('/')
                settings.sandboxToken = "gate-test-token"
            }
            val runner = object : ContractDagRunner(agent, hooks()) {
                override suspend fun work(
                    local: MutableList<ChatMessage>, ui: AgentUi, plan: OrchestratorPlan, t: SubTask,
                    handoffs: List<String>, originals: MutableMap<String, String?>,
                    state: MutableMap<String, String?>, outputs: StringBuilder,
                ): ArchitectEditor.Outcome {
                    originals["Foo.kt"] = "package demo\nfun foo() = 1\n"
                    state["Foo.kt"] = "package demo\nfun foo() = 2\n"
                    return ArchitectEditor.Outcome(true, "changed Foo.kt")
                }
            }

            val result = runner.run(mutableListOf(), quietUi(), ciPlan(world.repo, "feat/malformed-gate"))

            assertEquals(PlanState.PAUSED, result.state)
            assertTrue(result.note.orEmpty().contains("security gate blocked", ignoreCase = true))
            assertTrue(world.pulls.isEmpty())
            assertEquals(1, gateRequests.count { it.path == "/v2/jobs/tools/security-gate" })
        } finally {
            GitHub.API = savedApi
            gateServer.shutdown()
            world.shutdown()
        }
    }

    @Test
    fun hybridDraftPrFailurePausesAndSkipsActionsWatchdog() = runBlocking {
        val savedApi = GitHub.API
        val savedPoll = ToolRegistry.CI_POLL_MS
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).apply {
            pullRequestCreateStatusCode = 422
        }.start()
        val (gateServer, gateRequests) = newGateServer(
            """{"ok":true,"blocked":false,"findings":[{"tool":"gitleaks","status":"pass"},{"tool":"actionlint","status":"skipped"},{"tool":"ktlint","status":"skipped"}],"checklist":"## Security & Lint Gate\\n- Gitleaks: pass"}""",
        )
        val ciCalls = AtomicInteger()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            ToolRegistry.CI_POLL_MS = 1L
            world.ci = {
                ciCalls.incrementAndGet()
                "success" to "BUILD SUCCESSFUL"
            }
            val agent = agent(world).apply {
                settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
                settings.sandboxUrl = gateServer.url("/").toString().trimEnd('/')
                settings.sandboxToken = "gate-test-token"
            }
            val runner = object : ContractDagRunner(agent, hooks()) {
                override suspend fun work(
                    local: MutableList<ChatMessage>, ui: AgentUi, plan: OrchestratorPlan, t: SubTask,
                    handoffs: List<String>, originals: MutableMap<String, String?>,
                    state: MutableMap<String, String?>, outputs: StringBuilder,
                ): ArchitectEditor.Outcome {
                    originals["Foo.kt"] = "package demo\nfun foo() = 1\n"
                    state["Foo.kt"] = "package demo\nfun foo() = 2\n"
                    return ArchitectEditor.Outcome(true, "changed Foo.kt")
                }
            }
            val history = mutableListOf<ChatMessage>()
            val result = runner.run(history, quietUi(), ciPlan(world.repo, "feat/pr-failure"))

            assertEquals(PlanState.PAUSED, result.state)
            assertTrue(result.note.orEmpty().contains("Draft PR açılamadı"))
            assertTrue(result.note.orEmpty().contains("watchdog başlatılmadı"))
            assertTrue(world.pulls.isEmpty())
            assertEquals(0, ciCalls.get())
            assertEquals(1, gateRequests.count { it.path == "/v2/jobs/tools/security-gate" })
            assertTrue(history.filterIsInstance<ChatMessage.Notice>().any { it.text.contains("CI watchdog başlatılmadı") })
        } finally {
            ToolRegistry.CI_POLL_MS = savedPoll
            GitHub.API = savedApi
            gateServer.shutdown()
            world.shutdown()
        }
    }

    @Test
    fun zeroMarginalEndpointsDoNotTriggerBudgetPauseButPaidEndpointsStillDo() {
        val world = FakeWorld().start()
        try {
            val agent = agent(world)
            val history = listOf(ChatMessage.UsageRecord("paid-model", "agent", com.suarez.coder.llm.Usage(), actualUsd = 25.0))
            assertTrue(agent.budgetPauseRequired(history, ModelRef(Provider.DEEPSEEK, "paid-model")))
            assertFalse(agent.budgetPauseRequired(history, ModelRef(Provider.QWEN, "qwen4-max")))
            assertFalse(agent.budgetPauseRequired(history, ModelRef(Provider.NVIDIA_NIM, "meta/llama")))
            assertFalse(agent.budgetPauseRequired(history, ModelRef(Provider.OPENROUTER, "coarena/zero-cost")))
        } finally {
            world.shutdown()
        }
    }

    @Test
    fun ensureDraftPrOpensDraftAndReusesExistingUrl() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val agent = agent(world)
            val probe = Probe(agent, hooks())
            val feature = plan(world.repo, "feat/draft-pr", "develop")
            val first = probe.open(feature, "özet")
            assertEquals("https://github.com/${world.repo}/pull/1", first)
            assertEquals(1, world.pulls.size)
            assertTrue(world.pulls[0].getBoolean("draft"))
            assertEquals("feat/draft-pr", world.pulls[0].getJSONObject("head").getString("ref"))
            assertEquals("main", world.pulls[0].getJSONObject("base").getString("ref"))
            assertEquals(0, world.merges)
            val second = probe.open(feature, "özet")
            assertEquals(first, second)
            assertEquals(1, world.pulls.size)
            assertNull(probe.open(plan(world.repo, "main", "develop"), "no"))
            assertNull(probe.open(plan(world.repo, "develop", "develop"), "no"))
            assertEquals(1, world.pulls.size)
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    @Test
    fun ensureDraftPrTargetsTheRepositorysRealDefaultBranch() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(defaultBranch = "master", files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val probe = Probe(agent(world), hooks())
            val created = probe.open(plan(world.repo, "feat/on-master", "master"), "özet")
            assertEquals("https://github.com/${world.repo}/pull/1", created)
            assertEquals("master", world.pulls[0].getJSONObject("base").getString("ref"))
            assertEquals(0, world.merges)
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    @Test
    fun ensureDraftPrDoesNotReuseWrongBaseAndFailsClosedForReadyMainPr() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val probe = Probe(agent(world), hooks())
            val feature = plan(world.repo, "feat/pr-base", "develop")
            world.pulls += JSONObject()
                .put("number", 1)
                .put("title", "existing other-base PR")
                .put("html_url", "https://github.com/${world.repo}/pull/1")
                .put("state", "open")
                .put("draft", true)
                .put("head", JSONObject().put("ref", "feat/pr-base"))
                .put("base", JSONObject().put("ref", "develop"))

            val created = probe.open(feature, "özet")

            assertEquals("https://github.com/${world.repo}/pull/2", created)
            assertEquals("main", world.pulls[1].getJSONObject("base").getString("ref"))
            assertTrue(world.pulls[1].getBoolean("draft"))
            world.pulls[1].put("draft", false)
            assertNull(probe.open(feature, "özet"))
            assertEquals(2, world.pulls.size)
            assertEquals(0, world.merges)
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    @Test
    fun contractDagRepairsCiThenOpensDraftPr() = runBlocking {
        val savedApi = GitHub.API
        val savedPoll = ToolRegistry.CI_POLL_MS
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            ToolRegistry.CI_POLL_MS = 1L
            val calls = AtomicInteger()
            world.ci = {
                if (calls.incrementAndGet() == 1) "failure" to ciLog() else "success" to "BUILD SUCCESSFUL"
            }
            world.script += { FakeWorld.reply(FakeWorld.diff("Foo.kt", "// broken", "// fixed")) }
            world.fallback = { FakeWorld.reply("PASS") }
            val agent = agent(world)
            val ui = quietUi()
            val runner = object : ContractDagRunner(agent, hooks()) {
                override suspend fun work(
                    local: MutableList<ChatMessage>,
                    ui: AgentUi,
                    plan: OrchestratorPlan,
                    t: SubTask,
                    handoffs: List<String>,
                    originals: MutableMap<String, String?>,
                    state: MutableMap<String, String?>,
                    outputs: StringBuilder,
                ): ArchitectEditor.Outcome {
                    originals["Foo.kt"] = "package demo\nfun foo() = 1\n"
                    state["Foo.kt"] = "package demo\nfun foo() = 1\n// broken\n"
                    return ArchitectEditor.Outcome(true, "ok")
                }
            }
            val history = mutableListOf<ChatMessage>()
            val result = runner.run(history, ui, ciPlan(world.repo, "feat/ci-repair"))
            assertEquals(PlanState.DONE, result.state)
            assertTrue(history.filterIsInstance<ChatMessage.Assistant>().any { it.text.contains("Kontratlı DAG tamamlandı") })
            assertTrue(history.filterIsInstance<ChatMessage.Assistant>().any { it.text.contains("https://github.com/${world.repo}/pull/1") })
            assertEquals(result.note, "https://github.com/${world.repo}/pull/1")
            assertTrue(world.pulls.single().getBoolean("draft"))
            assertEquals(0, world.merges)
            assertTrue(world.file("feat/ci-repair", "Foo.kt")!!.contains("// fixed"))
            assertTrue(calls.get() >= 2)
        } finally {
            ToolRegistry.CI_POLL_MS = savedPoll
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    @Test
    fun contractDagPausesAfterTwoFailedRepairRounds() = runBlocking {
        val savedApi = GitHub.API
        val savedPoll = ToolRegistry.CI_POLL_MS
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            ToolRegistry.CI_POLL_MS = 1L
            world.ci = { "failure" to ciLog() }
            world.script += { FakeWorld.reply(FakeWorld.diff("Foo.kt", "// broken", "// try1")) }
            world.script += { FakeWorld.reply(FakeWorld.diff("Foo.kt", "// try1", "// try2")) }
            world.fallback = { FakeWorld.reply("PASS") }
            val agent = agent(world)
            val runner = object : ContractDagRunner(agent, hooks()) {
                override suspend fun work(
                    local: MutableList<ChatMessage>,
                    ui: AgentUi,
                    plan: OrchestratorPlan,
                    t: SubTask,
                    handoffs: List<String>,
                    originals: MutableMap<String, String?>,
                    state: MutableMap<String, String?>,
                    outputs: StringBuilder,
                ): ArchitectEditor.Outcome {
                    originals["Foo.kt"] = "package demo\nfun foo() = 1\n"
                    state["Foo.kt"] = "package demo\nfun foo() = 1\n// broken\n"
                    return ArchitectEditor.Outcome(true, "ok")
                }
            }
            val history = mutableListOf<ChatMessage>()
            val result = runner.run(history, quietUi(), ciPlan(world.repo, "feat/ci-stuck"))
            assertEquals(PlanState.PAUSED, result.state)
            assertTrue(
                "Expected actionable CI failure summary, got: ${result.note}\nHistory: ${history.joinToString("\n")}\nMock errors: ${world.errors.joinToString { it.message.orEmpty() }}",
                result.note!!.contains("AssertionError"),
            )
            assertFalse(result.note!!.contains("Post job cleanup"))
            val assistants = history.filterIsInstance<ChatMessage.Assistant>().joinToString("\n") { it.text }
            assertFalse(assistants.contains("Kontratlı DAG tamamlandı"))
            assertTrue(assistants.contains("tamamlanmış sayılmadı"))
            assertEquals(1, world.pulls.size)
            assertTrue(world.pulls.single().getBoolean("draft"))
            assertEquals("main", world.pulls.single().getJSONObject("base").getString("ref"))
            assertEquals(0, world.merges)
        } finally {
            ToolRegistry.CI_POLL_MS = savedPoll
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    @Test
    fun dagNodesReuseOneSharedPrefix() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(
            files = mapOf(
                "T1.kt" to "package demo\nfun t1() = 1\n",
                "T2.kt" to "package demo\nfun t2() = 1\n",
            ),
        ).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            world.script += { FakeWorld.reply(FakeWorld.diff("T1.kt", "fun t1() = 1", "fun t1() = 2")) }
            world.script += { FakeWorld.reply(FakeWorld.diff("T2.kt", "fun t2() = 1", "fun t2() = 2")) }
            world.fallback = { FakeWorld.reply("PASS") }
            val agent = agent(world).apply {
                settings.executionMode = ExecutionMode.VPS_PERSISTENT
                settings.sandboxUrl = world.url() + "/no-vps" // Answers 404 at once. An unknown host is tried four times.
            }
            val plan = OrchestratorPlan(
                mode = OrchestratorMode.CONTRACT_DAG,
                request = "t1 ve t2",
                repo = world.repo,
                branch = "feat/dag-prefix",
                base = "main",
                commitMessage = "dag prefix",
                tasks = listOf(
                    SubTask("t1", "T1", "fun t1", listOf(TaskFile("T1.kt", "modify", "t1 = 2")), acceptance = listOf("fun t1()", "test t1")),
                    SubTask("t2", "T2", "fun t2", listOf(TaskFile("T2.kt", "modify", "t2 = 2")), acceptance = listOf("fun t2()", "test t2"), dependsOn = listOf("t1")),
                ),
            )
            val result = ContractDagRunner(agent, hooks()).run(mutableListOf(), quietUi(), plan)
            assertEquals(PlanState.DONE, result.state)
            val prefixes = world.llmRequests.mapNotNull { req ->
                userTexts(req).firstOrNull { it.contains("DAG SHARED PREFIX v1") }
            }
            assertTrue("shared prefix missing from ${world.llmRequests.size} calls", prefixes.size >= 2)
            assertEquals(prefixes.first(), prefixes[1])
            assertTrue(prefixes.first().contains("=== LOCKED CONTRACT ==="))
            assertTrue(prefixes.first().contains("fun t1()"))
            assertTrue(prefixes.first().contains("fun t2()"))
            assertTrue(world.pulls.single().getBoolean("draft"))
            assertEquals(0, world.merges)
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    private class Probe(agent: Agent, hooks: OrchestratorHooks) : OrchestratorBase(agent, hooks) {
        suspend fun open(plan: OrchestratorPlan, summary: String) = ensureDraftPrOpened(plan, summary)
    }

    private fun newGateServer(body: String): Pair<MockWebServer, CopyOnWriteArrayList<RecordedRequest>> {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return when (request.path) {
                    "/v2/jobs/health" -> MockResponse().setResponseCode(200).setBody("""{"installedTools":[]}""")
                    "/v2/jobs/tools/security-gate" -> MockResponse().setResponseCode(200).setBody(body)
                    else -> MockResponse().setResponseCode(404).setBody("""{"error":"not found"}""")
                }
            }
        }
        server.start()
        return server to requests
    }

    private fun hooks() = object : OrchestratorHooks {
        override fun save(plan: OrchestratorPlan) = Unit
        override fun pauseRequested() = false
        override fun clearPause() {}
    }

    private fun quietUi() = object : AgentUi {
        override fun update() {}
        override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
    }

    private fun agent(world: FakeWorld): Agent {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = Settings(ctx).apply {
            githubToken = "gh-tok"
            deepseekKey = "ds-key"
            deepseekBaseUrl = world.url()
            provider = Provider.DEEPSEEK
            architectModel = "deepseek/deepseek-v4-pro"
            editorModel = "deepseek/deepseek-chat"
            defaultRepo = world.repo
            quickCheck = false
            selfReview = false
            supplyChainCheck = false
            architecturalImmunityEnabled = false
            differentialVerifyEnabled = false
            autoRetryFailedSubtask = false
            executionBackend = "github"
            candidates = 1
            candidateTrigger = "off"
            maxExecutorRetries = 1
            repoMapForArchitect = false
            projectNotes = false
            flakyRetry = false
            budgetUsd = 20.0
        }
        return Agent(settings, tmp.newFolder())
    }

    private fun plan(repo: String, branch: String, base: String) = OrchestratorPlan(
        mode = OrchestratorMode.CONTRACT_DAG,
        request = "req",
        repo = repo,
        branch = branch,
        base = base,
        commitMessage = "msg",
        tasks = listOf(SubTask("t1", "t", "d", listOf(TaskFile("Foo.kt", "modify", "x")), acceptance = listOf("fun foo()", "test foo"))),
    )

    private fun ciPlan(repo: String, branch: String) = OrchestratorPlan(
        mode = OrchestratorMode.CONTRACT_DAG,
        request = "ci",
        repo = repo,
        branch = branch,
        base = "main",
        commitMessage = "ci repair",
        tasks = listOf(
            SubTask(
                "t1", "Foo", "fun foo",
                listOf(TaskFile("Foo.kt", "modify", "fix")),
                acceptance = listOf("fun foo()", "test foo"),
                requiresCi = true,
            ),
        ),
    )

    private fun ciLog() = buildString {
        appendLine("Downloading gradle")
        appendLine("ctx0")
        appendLine("Foo.kt:12: AssertionError: expected 2 but was 1")
        appendLine("java.lang.AssertionError: expected 2 but was 1")
        appendLine("com.example.FooTest > sample FAILED")
        appendLine("e: file:///workspace/Foo.kt:12:5 Unresolved reference")
        appendLine("after-1")
        appendLine("after-2")
        appendLine("after-3")
        repeat(20) { appendLine("Post job cleanup.") }
    }

    private fun userTexts(req: JSONObject): List<String> {
        val msgs = req.optJSONArray("messages") ?: return emptyList()
        return (0 until msgs.length()).mapNotNull { i ->
            val m = msgs.optJSONObject(i) ?: return@mapNotNull null
            if (m.optString("role") != "user") return@mapNotNull null
            when (val c = m.opt("content")) {
                is String -> c
                is org.json.JSONArray -> (0 until c.length()).joinToString("") { idx ->
                    c.optJSONObject(idx)?.optString("text").orEmpty().ifBlank { c.optString(idx) }
                }
                else -> m.optString("content").ifBlank { null }
            }
        }
    }
}
