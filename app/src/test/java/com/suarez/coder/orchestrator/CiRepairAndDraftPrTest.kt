package com.suarez.coder.orchestrator

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.e2e.FakeWorld
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.runBlocking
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
    fun ensureDraftPrOpensDraftAndReusesExistingUrl() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val agent = agent(world)
            val probe = Probe(agent, hooks())
            val feature = plan(world.repo, "feat/draft-pr", "main")
            val first = probe.open(feature, "özet")
            assertEquals("https://github.com/${world.repo}/pull/1", first)
            assertEquals(1, world.pulls.size)
            assertTrue(world.pulls[0].getBoolean("draft"))
            assertEquals("feat/draft-pr", world.pulls[0].getJSONObject("head").getString("ref"))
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
            assertTrue(result.note!!.contains("AssertionError"))
            assertFalse(result.note!!.contains("Post job cleanup"))
            val assistants = history.filterIsInstance<ChatMessage.Assistant>().joinToString("\n") { it.text }
            assertFalse(assistants.contains("Kontratlı DAG tamamlandı"))
            assertTrue(assistants.contains("tamamlanmış sayılmadı"))
            assertTrue(world.pulls.isEmpty())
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
            val agent = agent(world)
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
