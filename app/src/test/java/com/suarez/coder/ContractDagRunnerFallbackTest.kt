package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.e2e.FakeWorld
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.orchestrator.ContractDagOrchestrator
import com.suarez.coder.orchestrator.ContractDagRunner
import com.suarez.coder.orchestrator.DagNode
import com.suarez.coder.orchestrator.FileEdit
import com.suarez.coder.orchestrator.NodeResult
import com.suarez.coder.orchestrator.OrchestratorHooks
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.orchestrator.SubTask
import com.suarez.coder.orchestrator.TaskFile
import com.suarez.coder.orchestrator.TaskStatus
import com.suarez.coder.tools.GitHub
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContractDagRunnerFallbackTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun orchestratorFallbackPreservesDoneNodesAndTheirStagedEdits() = runBlocking {
        val arch = "gemini/architect-lock"
        val orch = ContractDagOrchestrator(arch, maxConcurrency = 3)
        val nodes = listOf(
            DagNode("t1", emptyList(), listOf("T1.kt"), listOf("fun t1()", "test t1"), "t1"),
            DagNode("t2", emptyList(), listOf("T2.kt"), listOf("fun t2()", "test t2"), "t2"),
            DagNode("t3", emptyList(), listOf("T3.kt"), listOf("fun t3()", "test t3"), "t3"),
            DagNode("t4", listOf("t1", "t2", "t3"), listOf("T4.kt"), listOf("fun t4()", "test t4"), "t4"),
        )
        val invocations = HashMap<String, Int>()
        var t4Calls = 0
        val run = orch.execute(nodes) { node, _ ->
            invocations[node.id] = (invocations[node.id] ?: 0) + 1
            if (node.id != "t4") {
                NodeResult.Ok(listOf(FileEdit(node.ownedFiles.single(), null, "class ${node.id.uppercase()}")))
            } else {
                t4Calls++
                if (t4Calls <= 2) NodeResult.Fail("transient t4 failure #$t4Calls")
                else NodeResult.Ok(listOf(FileEdit("T4.kt", null, "class T4")))
            }
        }

        assertTrue(run.fellBack)
        assertTrue(run.committed)
        assertEquals(1, invocations["t1"])
        assertEquals(1, invocations["t2"])
        assertEquals(1, invocations["t3"])
        assertEquals(3, invocations["t4"])
        assertEquals(setOf("T1.kt", "T2.kt", "T3.kt", "T4.kt"), run.staged.edits().map { it.path }.toSet())
    }

    @Test
    fun dagRunnerFallbackNeverResetsAlreadyDoneTasksToPending() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(
            files = mapOf(
                "T1.kt" to "class T1",
                "T2.kt" to "class T2",
                "T3.kt" to "class T3",
                "T4.kt" to "class T4",
            ),
        ).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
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
            }
            val agent = Agent(settings, tmp.newFolder("dag-fallback"))
            val saved = ArrayList<OrchestratorPlan>()
            val hooks = object : OrchestratorHooks {
                override fun save(plan: OrchestratorPlan) { saved += plan }
                override fun pauseRequested() = false
                override fun clearPause() {}
            }
            val ui = object : AgentUi {
                override fun update() {}
                override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
            }

            // Fail t4 without calling tools (text-only answer fails ArchitectEditor), while t1..t3 are already DONE.
            world.fallback = { FakeWorld.reply("yapamadim") }

            val startPlan = OrchestratorPlan(
                mode = OrchestratorMode.CONTRACT_DAG,
                request = "t4'u tamamla",
                repo = world.repo,
                branch = "feat/dag-preserve",
                base = "main",
                commitMessage = "dag test",
                tasks = listOf(
                    SubTask("t1", "T1", "d1", listOf(TaskFile("T1.kt", "modify", "x")), acceptance = listOf("fun t1", "test t1"), status = TaskStatus.DONE, handoff = "T1 done"),
                    SubTask("t2", "T2", "d2", listOf(TaskFile("T2.kt", "modify", "x")), acceptance = listOf("fun t2", "test t2"), status = TaskStatus.DONE, handoff = "T2 done"),
                    SubTask("t3", "T3", "d3", listOf(TaskFile("T3.kt", "modify", "x")), acceptance = listOf("fun t3", "test t3"), status = TaskStatus.DONE, handoff = "T3 done"),
                    SubTask("t4", "T4", "d4", listOf(TaskFile("T4.kt", "modify", "x")), dependsOn = listOf("t1", "t2", "t3"), acceptance = listOf("fun t4", "test t4"), status = TaskStatus.PENDING),
                ),
                state = PlanState.RUNNING,
            )

            val history = mutableListOf<ChatMessage>()
            val result = ContractDagRunner(agent, hooks).run(history, ui, startPlan)

            assertEquals(TaskStatus.DONE, result.task("t1")?.status)
            assertEquals(TaskStatus.DONE, result.task("t2")?.status)
            assertEquals(TaskStatus.DONE, result.task("t3")?.status)
            assertFalse("t1..t3 must never be reset to PENDING in any saved snapshot",
                saved.any { p -> listOf("t1", "t2", "t3").any { id -> p.task(id)?.status == TaskStatus.PENDING } })
            assertEquals(TaskStatus.FAILED, result.task("t4")?.status)
            assertEquals(PlanState.PAUSED, result.state)
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }
}
