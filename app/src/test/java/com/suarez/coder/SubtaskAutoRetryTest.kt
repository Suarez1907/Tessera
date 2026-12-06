package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.orchestrator.OrchestratorHooks
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.orchestrator.SequentialOrchestrator
import com.suarez.coder.orchestrator.SubTask
import com.suarez.coder.orchestrator.TaskFile
import com.suarez.coder.orchestrator.TaskStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubtaskAutoRetryTest {
    private lateinit var settings: Settings
    private val saved = ArrayList<OrchestratorPlan>()

    private val hooks = object : OrchestratorHooks {
        override fun save(plan: OrchestratorPlan) { saved += plan }
        override fun pauseRequested() = false
        override fun clearPause() {}
    }

    private val ui = object : AgentUi {
        override fun update() {}
        override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
    }

    @Before
    fun setUp() {
        settings = Settings(ApplicationProvider.getApplicationContext())
        settings.deepseekKey = "k"
        settings.provider = Provider.DEEPSEEK
        settings.architectMode = true
        settings.smartRouting = false
        settings.architectModel = "deepseek/arch"
        settings.editorModel = "deepseek/edit"
        settings.budgetUsd = 1.0
        settings.executionMode = com.suarez.coder.execution.ExecutionMode.VPS_PERSISTENT
        settings.sandboxUrl = "https://vps.invalid"
    }

    @Test
    fun defaultAutoRetrySettingsAreEnabled() {
        assertTrue(settings.autoRetryFailedSubtask)
        assertEquals(2, settings.maxSubtaskAutoRetries)
    }

    @Test
    fun preflightFailureRetriesAutomaticallyAndSucceedsOnSecondAttempt() = runBlocking {
        var attempts = 0
        val receivedHandoffs = ArrayList<List<String>>()
        val agent = Agent(settings)
        val orchestrator = object : SequentialOrchestrator(agent, hooks) {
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
                attempts++
                receivedHandoffs += handoffs.toList()
                return if (attempts == 1) {
                    ArchitectEditor.Outcome(false, "Ön-kontrol hatası: Foo.kt parantez dengesiz")
                } else {
                    ArchitectEditor.Outcome(true, "düzeltildi")
                }
            }
        }

        val plan = OrchestratorPlan(
            mode = OrchestratorMode.LIGHT_SEQUENTIAL,
            request = "Foo.kt oluştur",
            repo = "me/app",
            branch = "feat/auto-retry",
            base = null,
            commitMessage = "feat: add Foo",
            tasks = listOf(
                SubTask(
                    id = "t1",
                    title = "Foo ekle",
                    description = "Foo.kt dosyasını oluştur",
                    files = listOf(TaskFile("Foo.kt", "create", "fun ok() = Unit")),
                ),
            ),
            state = PlanState.RUNNING,
        )

        val history = mutableListOf<ChatMessage>()
        val result = orchestrator.run(history, ui, plan)

        assertEquals(2, attempts)
        assertEquals(PlanState.DONE, result.state)
        assertEquals(TaskStatus.DONE, result.tasks.first().status)
        assertTrue("Plan should never pause when auto-retry recovers", saved.none { it.state == PlanState.PAUSED })
        assertTrue(
            "Second attempt must receive the preflight error from the first attempt",
            receivedHandoffs[1].any { it.contains("parantez dengesiz") },
        )
        assertTrue(
            "History should contain automatic retry notice",
            history.filterIsInstance<ChatMessage.Notice>().any { it.toString().contains("otomatik yeniden deneniyor") },
        )
    }
}
