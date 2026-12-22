package com.suarez.coder

import com.suarez.coder.ui.hasActiveRunForTest
import com.suarez.coder.ui.launchRunForTest
import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentPrompts
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.e2e.FakeWorld
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.notifications.CoderMissionNotification
import com.suarez.coder.notifications.TaskNotificationOutcome
import com.suarez.coder.orchestrator.ContractDagRunner
import com.suarez.coder.orchestrator.OrchestratorHooks
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.orchestrator.RecoveryVerdict
import com.suarez.coder.orchestrator.RedLineCheck
import com.suarez.coder.orchestrator.SerialUi
import com.suarez.coder.orchestrator.SubTask
import com.suarez.coder.orchestrator.TaskFile
import com.suarez.coder.orchestrator.TaskStatus
import com.suarez.coder.repair.AutoRecoveryLedger
import com.suarez.coder.repair.AutoRecoveryPolicy
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolException
import com.suarez.coder.tools.ToolRegistry
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.npuPresetSizeLabel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoreHardeningDagAndToolsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun toolRegistry_updateTool_recordsStateAndKeepsAgentPromptsPrefixStatic() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val settings = Settings(ctx).apply {
            defaultRepo = "Suarez1907/coder"
            defaultBranch = "ccr-cb1cf617-73w6ci"
            lazyToolSchemas = true
            architectModel = "anthropic/claude-opus-5-5"
        }
        val reg = ToolRegistry(settings)

        // Core tools include `update` for both writer and read-only / architect modes
        assertTrue(reg.specs.any { it.name == "update" })
        assertTrue(reg.readOnlySpecs.any { it.name == "update" })
        assertTrue(reg.activeSpecs(writer = true).any { it.name == "update" })
        assertTrue(reg.activeSpecs(writer = false).any { it.name == "update" })

        val spec = reg.specs.first { it.name == "update" }
        val reqArr = spec.parameters.getJSONArray("required")
        val reqFields = (0 until reqArr.length()).map { reqArr.getString(it) }.toSet()
        assertEquals(setOf("previous_step", "plan", "next_step"), reqFields)

        val call = ToolCall(
            id = "u1",
            name = "update",
            args = JSONObject()
                .put("previous_step", "Http.kt 5G DNS retry eklendi")
                .put("plan", "1. Http retry; 2. DAG watchdog; 3. Testler")
                .put("next_step", "ContractDagRunner testini çalıştır"),
        )
        assertFalse(reg.needsApproval(call))
        assertNull(ToolRegistry.accessError("update", null, readOnly = true, allowOps = false))
        assertNull(ToolRegistry.architectDenied("update", null))

        val out = reg.execute(call, readOnly = true, role = "architect")
        assertTrue(out.contains("Durum kaydedildi"))
        assertTrue(out.contains("Http.kt 5G DNS retry eklendi"))
        assertEquals(1, reg.stateUpdates().size)
        assertEquals("ContractDagRunner testini çalıştır", reg.lastStateUpdate()?.nextStep)

        try {
            reg.execute(
                ToolCall("u2", "update", JSONObject().put("previous_step", "x").put("plan", "y")),
                readOnly = false,
            )
            fail("Missing next_step must throw ToolException")
        } catch (e: ToolException) {
            assertTrue(e.message.orEmpty().contains("next_step"))
        }

        // AgentPrompts static prefix stays byte-identical
        val prompts = AgentPrompts(Agent(settings))
        assertEquals(prompts.header(), prompts.header())
        assertEquals(prompts.agentSystem(), prompts.agentSystem())
    }

    @Test
    fun contractDagRunner_watchdog3MinHandsOffToLockedArchitectAndRecovers() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("Foo.kt" to "package demo\nfun foo() = 1\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()

            val ctx = ApplicationProvider.getApplicationContext<Application>()
            val lockedArch = "gemini/gemini-4-neon"
            val settings = Settings(ctx).apply {
                githubToken = "gh-tok"
                geminiKey = "gem-key"
                deepseekKey = "ds-key"
                deepseekBaseUrl = world.url()
                provider = Provider.DEEPSEEK
                architectModel = lockedArch
                editorModel = "deepseek/deepseek-chat"
                defaultRepo = world.repo
                quickCheck = false
                selfReview = false
                supplyChainCheck = false
                architecturalImmunityEnabled = false
                differentialVerifyEnabled = false
                autoRetryFailedSubtask = true
                maxSubtaskAutoRetries = 2
                executionBackend = "github"
                executionMode = com.suarez.coder.execution.ExecutionMode.VPS_PERSISTENT
                sandboxUrl = world.url() + "/no-vps" // Answers 404 at once. An unknown host is tried four times.
            }

            val agent = Agent(settings, tmp.newFolder("dag-wd-3m"))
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

            val fakeClock = AtomicLong(1_000_000L)
            val workCalls = AtomicInteger(0)
            val architectCalls = AtomicInteger(0)
            val receivedHandoffs = ArrayList<List<String>>()

            val runner = object : ContractDagRunner(
                agent = agent,
                hooks = hooks,
                watchdogFactory = { _, wui ->
                    ExecutionWatchdog(
                        clock = { fakeClock.get() },
                        onProgressUpdated = { ts -> wui.meaningfulProgress(ts) },
                    )
                },
                watchdogPollIntervalMs = 20L,
            ) {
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
                    receivedHandoffs += handoffs.toList()
                    return if (workCalls.incrementAndGet() == 1) {
                        fakeClock.addAndGet(185_000L) // >3 dk ilerlemesiz -> Seviye 2 Mimar devri
                        ArchitectEditor.Outcome(false, "compile error: unresolved reference bar")
                    } else {
                        originals["Foo.kt"] = "package demo\nfun foo() = 1\n"
                        state["Foo.kt"] = "package demo\nfun foo() = 2\n"
                        ArchitectEditor.Outcome(true, "tamam")
                    }
                }

                override suspend fun consultLockedArchitect(
                    history: MutableList<ChatMessage>,
                    ui: AgentUi,
                    plan: OrchestratorPlan,
                    t: SubTask,
                    errorLog: String,
                ): String {
                    architectCalls.incrementAndGet()
                    return "Cerrahi yönlendirme ($lockedArch): bar tanımını ekle."
                }
            }

            val plan = OrchestratorPlan(
                mode = OrchestratorMode.CONTRACT_DAG,
                request = "Foo.kt güncelle",
                repo = world.repo,
                branch = "feat/wd-3m",
                base = "main",
                commitMessage = "fix: watchdog handoff",
                tasks = listOf(
                    SubTask(
                        id = "t1",
                        title = "Foo güncelle",
                        description = "fun foo() düzelt",
                        files = listOf(TaskFile("Foo.kt", "modify", "foo() = 2 yap")),
                        acceptance = listOf("fun foo()", "test foo"),
                    ),
                ),
                state = PlanState.RUNNING,
            )

            val history = mutableListOf<ChatMessage>()
            val result = runner.run(history, ui, plan)

            assertEquals(PlanState.DONE, result.state)
            assertEquals(TaskStatus.DONE, result.task("t1")?.status)
            assertEquals(2, workCalls.get())
            assertEquals(1, architectCalls.get())
            assertEquals(lockedArch, settings.architectModel)
            assertTrue(
                "History must record Watchdog Level 2 handoff notice",
                history.filterIsInstance<ChatMessage.Notice>().any { it.text.contains("Watchdog Seviye 2") },
            )
            assertTrue(
                "Attempt 2 must receive Locked Architect surgical guidance",
                receivedHandoffs[1].any { it.contains("Cerrahi yönlendirme ($lockedArch)") },
            )
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    @Test
    fun contractDagRunner_watchdog6MinSafelyStopsAndPostsAndroidNotification() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(
            files = mapOf(
                "Done.kt" to "package demo\nfun done() = 1\n",
                "Stuck.kt" to "package demo\nfun stuck() = 1\n",
            ),
        ).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()

            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val nm = app.getSystemService(NotificationManager::class.java)
            nm.cancelAll()

            val settings = Settings(app).apply {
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
                autoRetryFailedSubtask = true
                maxSubtaskAutoRetries = 3
                executionBackend = "github"
            }

            val agent = Agent(settings, tmp.newFolder("dag-wd-6m"))
            val hooks = object : OrchestratorHooks {
                override fun save(plan: OrchestratorPlan) = Unit
                override fun pauseRequested() = false
                override fun clearPause() {}
            }
            val ui = object : AgentUi {
                override fun update() {}
                override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
            }

            val fakeClock = AtomicLong(2_000_000L)
            val workCalls = AtomicInteger(0)

            val runner = object : ContractDagRunner(
                agent = agent,
                hooks = hooks,
                watchdogFactory = { _, wui ->
                    ExecutionWatchdog(
                        clock = { fakeClock.get() },
                        onProgressUpdated = { ts -> wui.meaningfulProgress(ts) },
                    )
                },
                watchdogPollIntervalMs = 20L,
                notificationContext = app,
            ) {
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
                    workCalls.incrementAndGet()
                    fakeClock.addAndGet(185_000L) // 1. deneme: 3 dk, 2. deneme: 6 dk+
                    return ArchitectEditor.Outcome(false, "network timeout on api.github.com")
                }

                override suspend fun consultLockedArchitect(
                    history: MutableList<ChatMessage>,
                    ui: AgentUi,
                    plan: OrchestratorPlan,
                    t: SubTask,
                    errorLog: String,
                ): String = "Mimar önerisi: tekrar dene"
            }

            val plan = OrchestratorPlan(
                mode = OrchestratorMode.CONTRACT_DAG,
                request = "Stuck.kt güncelle",
                repo = world.repo,
                branch = "feat/wd-6m",
                base = "main",
                commitMessage = "fix: watchdog hard stop",
                tasks = listOf(
                    SubTask(
                        id = "t0",
                        title = "Tamamlanan iş",
                        description = "done",
                        files = listOf(TaskFile("Done.kt", "modify", "ok")),
                        acceptance = listOf("fun done()", "test done"),
                        status = TaskStatus.DONE,
                        handoff = "Done.kt tamam",
                    ),
                    SubTask(
                        id = "t1",
                        title = "Takılan iş",
                        description = "fun stuck() güncelle",
                        dependsOn = listOf("t0"),
                        files = listOf(TaskFile("Stuck.kt", "modify", "stuck() = 2")),
                        acceptance = listOf("fun stuck()", "test stuck"),
                        status = TaskStatus.PENDING,
                    ),
                ),
                state = PlanState.RUNNING,
            )

            val history = mutableListOf<ChatMessage>()
            val result = runner.run(history, ui, plan)

            assertEquals(PlanState.PAUSED, result.state)
            assertEquals(TaskStatus.DONE, result.task("t0")?.status)
            assertEquals(TaskStatus.FAILED, result.task("t1")?.status)
            assertTrue(result.note.orEmpty().contains("Watchdog Durdurdu"))
            assertFalse(
                "Watchdog Level 3 stop must NOT fall back to SequentialOrchestrator",
                history.filterIsInstance<ChatMessage.Notice>().any { it.text.contains("Sıralı moda geçildi") },
            )
            assertTrue(
                history.filterIsInstance<ChatMessage.Notice>().any { it.text.contains("Watchdog Seviye 3") },
            )

            val notifications = Shadows.shadowOf(nm).allNotifications
            assertEquals(1, notifications.size)
            val posted = notifications.first()
            val title = posted.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()
            assertTrue("Expected Watchdog notification title, got: $title", title.contains("Watchdog durdurdu"))
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    @Test
    fun contractDagRunner_autoRecoveryRedLineHardStop_haltsAndNotifies() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val settings = Settings(ctx).apply {
            githubToken = "gh-tok"
            deepseekKey = "ds-key"
            provider = Provider.DEEPSEEK
            architectModel = "deepseek/deepseek-v4-pro"
            editorModel = "deepseek/deepseek-chat"
            defaultRepo = "Suarez1907/coder"
            autoRetryFailedSubtask = true
            maxSubtaskAutoRetries = 2
        }
        val agent = Agent(settings, tmp.newFolder("dag-redline"))
        val hooks = object : OrchestratorHooks {
            override fun save(plan: OrchestratorPlan) = Unit
            override fun pauseRequested() = false
            override fun clearPause() {}
        }
        val ui = object : AgentUi {
            override fun update() {}
            override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
        }
        val emitted = ArrayList<Triple<TaskNotificationOutcome, String, String>>()
        val runner = object : ContractDagRunner(
            agent = agent,
            hooks = hooks,
            notifyOutcome = { o, s, d -> emitted += Triple(o, s, d) },
        ) {
            override suspend fun work(
                local: MutableList<ChatMessage>,
                ui: AgentUi,
                plan: OrchestratorPlan,
                t: SubTask,
                handoffs: List<String>,
                originals: MutableMap<String, String?>,
                state: MutableMap<String, String?>,
                outputs: StringBuilder,
            ): ArchitectEditor.Outcome = ArchitectEditor.Outcome(false, "allowAutoMerge=true kuralı zorlandı")
        }

        val plan = OrchestratorPlan(
            mode = OrchestratorMode.CONTRACT_DAG,
            request = "Red line test",
            repo = "Suarez1907/coder",
            branch = "fix/test",
            base = "ccr-cb1cf617-73w6ci",
            commitMessage = "test",
            tasks = listOf(
                SubTask(
                    id = "t1",
                    title = "Kırmızı çizgi testi",
                    description = "d",
                    files = listOf(TaskFile("A.kt", "modify", "x")),
                    acceptance = listOf("fun a()", "test a"),
                ),
            ),
            state = PlanState.RUNNING,
        )

        val history = mutableListOf<ChatMessage>()
        val result = runner.run(history, ui, plan)

        assertEquals(PlanState.PAUSED, result.state)
        assertTrue(result.note.orEmpty().contains("KIRMIZI ÇİZGİ"))
        assertEquals(1, emitted.size)
        assertEquals(TaskNotificationOutcome.HARD_STOP, emitted.single().first)
    }

    @Test
    fun autoRecoveryDeduplication_singleRepairSourceCoversAllOrchestratorAndRepairCalls() {
        val appDir = File(System.getProperty("user.dir") ?: ".").let {
            if (it.name == "app") it else File(it, "app")
        }
        assertFalse(
            "Duplicate orchestrator/AutoRecoveryPolicy.kt must be removed",
            File(appDir, "src/main/java/com/suarez/coder/orchestrator/AutoRecoveryPolicy.kt").exists(),
        )
        assertFalse(
            "Duplicate orchestrator/AutoRecoveryLedger.kt must be removed",
            File(appDir, "src/main/java/com/suarez/coder/orchestrator/AutoRecoveryLedger.kt").exists(),
        )

        val signals = listOf(
            "SecretScanner: AIzaPlaceholder00000000000",
            "UnknownHostException: api.github.com",
            "CrossModelDiffVerifier kör diff BLOCKER",
            "SymbolContractGuard imza ihlali",
            "allowAutoMerge=true",
        )
        for (sig in signals) {
            val dec = AutoRecoveryPolicy.classifyDecision(sig)
            val overloaded = AutoRecoveryPolicy.classify(sig, RedLineCheck.from(sig))
            assertEquals(dec, overloaded)
        }
        assertEquals(
            RecoveryVerdict.HARD_STOP,
            AutoRecoveryPolicy.classify("allowAutoMerge=true", RedLineCheck.from("allowAutoMerge=true")).verdict,
        )

        val ledger = AutoRecoveryLedger()
        assertTrue(ledger.isEmpty())
        assertEquals("", ledger.orchestratorReport())

        val decision = AutoRecoveryPolicy.classifyDecision("UnknownHostException: api.github.com")
        ledger.record("t1", 1, decision)
        ledger.noteArchitect("t1")
        assertEquals(1, ledger.size())
        assertTrue(ledger.entries().single().architectConsulted)
        assertTrue(ledger.orchestratorReport().contains("3. denemede Kilitli Mimar devreye girdi"))
    }

    @Test
    fun contractDagRunner_parallelWheelV2AndExceptionCleanup_clearsRunningLockAndWatchdog() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val settings = Settings(ctx).apply {
            githubToken = "gh-tok"
            deepseekKey = "ds-key"
            provider = Provider.DEEPSEEK
            architectModel = "deepseek/deepseek-v4-pro"
            editorModel = "deepseek/deepseek-chat"
            defaultRepo = "Suarez1907/coder"
            orchMaxParallel = 2
            autoRetryFailedSubtask = false
        }
        val agent = Agent(settings, tmp.newFolder("dag-parallel-cleanup"))
        val savedPlans = ArrayList<OrchestratorPlan>()
        val hooks = object : OrchestratorHooks {
            override fun save(plan: OrchestratorPlan) { savedPlans += plan }
            override fun pauseRequested() = false
            override fun clearPause() {}
        }
        val progressTimestamps = ArrayList<Long>()
        val stepsRecorded = ArrayList<Pair<Int, String?>>()
        val baseUi = object : AgentUi {
            override fun update() {}
            override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
            override fun step(stepNumber: Int, toolName: String?) { stepsRecorded += stepNumber to toolName }
            override fun meaningfulProgress(atMs: Long) { progressTimestamps += atMs }
        }
        val serialUi = SerialUi(baseUi)
        serialUi.step(3, "patch_file")
        serialUi.meaningfulProgress(99_999L)
        assertEquals(listOf(3 to "patch_file"), stepsRecorded)
        assertEquals(listOf(99_999L), progressTimestamps)

        var sawRunningInsideWorker = false
        var sawWatchdogInsideWorker = false
        val t0 = System.currentTimeMillis()
        val runner = object : ContractDagRunner(
            agent = agent,
            hooks = hooks,
            watchdogPollIntervalMs = 15L,
        ) {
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
                sawRunningInsideWorker = isRunning
                sawWatchdogInsideWorker = agent.activeWatchdog != null
                if (t.id == "t1") {
                    return ArchitectEditor.Outcome(false, "allowAutoMerge=true zorlandı")
                }
                delay(2_000L)
                return ArchitectEditor.Outcome(true, "ok")
            }
        }

        val plan = OrchestratorPlan(
            mode = OrchestratorMode.CONTRACT_DAG,
            request = "Parallel cleanup test",
            repo = "Suarez1907/coder",
            branch = "fix/test",
            base = "ccr-cb1cf617-73w6ci",
            commitMessage = "test",
            tasks = listOf(
                SubTask(
                    id = "t1",
                    title = "Birinci iş",
                    description = "d1",
                    files = listOf(TaskFile("A.kt", "modify", "x")),
                    acceptance = listOf("fun a()", "test a"),
                ),
                SubTask(
                    id = "t2",
                    title = "İkinci iş",
                    description = "d2",
                    files = listOf(TaskFile("B.kt", "modify", "y")),
                    acceptance = listOf("fun b()", "test b"),
                ),
            ),
            state = PlanState.RUNNING,
        )

        val result = runner.run(mutableListOf(), baseUi, plan)
        val elapsedMs = System.currentTimeMillis() - t0

        assertEquals(PlanState.PAUSED, result.state)
        assertTrue("Sibling worker t2 should abort promptly on HARD_STOP (< 1500ms), got ${elapsedMs}ms", elapsedMs < 1_500L)
        assertTrue(sawRunningInsideWorker)
        assertTrue(sawWatchdogInsideWorker)
        assertFalse("runner.isRunning must always clear after HARD_STOP", runner.isRunning)
        assertNull("agent.activeWatchdog must be cleared in finally", agent.activeWatchdog)
        assertFalse(agent.budgetDeferred)
        assertFalse(agent.wheelOuterParallelWorker)
        assertEquals(PlanState.PAUSED, savedPlans.lastOrNull()?.state)

        // Case B: Mid-flight coroutine cancellation must also clear runner.isRunning, activeWatchdog, and mark plan PAUSED
        val savedPlans2 = java.util.Collections.synchronizedList(ArrayList<OrchestratorPlan>())
        val hooks2 = object : OrchestratorHooks {
            override fun save(plan: OrchestratorPlan) { savedPlans2 += plan }
            override fun pauseRequested() = false
            override fun clearPause() {}
        }
        val workerStarted = CompletableDeferred<Unit>()
        val runner2 = object : ContractDagRunner(
            agent = agent,
            hooks = hooks2,
            watchdogPollIntervalMs = 15L,
        ) {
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
                workerStarted.complete(Unit)
                delay(10_000L)
                return ArchitectEditor.Outcome(true, "unreachable")
            }
        }
        val job = launch(Dispatchers.Default) {
            runner2.run(mutableListOf(), baseUi, plan)
        }
        workerStarted.await()
        assertTrue(runner2.isRunning)
        job.cancelAndJoin()

        assertFalse("runner2.isRunning must clear after cancellation", runner2.isRunning)
        assertNull("agent.activeWatchdog must be cleared after cancellation", agent.activeWatchdog)
        assertFalse(agent.budgetDeferred)
        assertFalse(agent.wheelOuterParallelWorker)
        assertEquals(PlanState.PAUSED, savedPlans2.lastOrNull()?.state)
    }

    @Test
    fun chatViewModel_contractDagRunnerWatchdogStop_clearsIsRunningAndAllowsNextRun() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = ChatViewModel(app)
        val hooks = object : OrchestratorHooks {
            override fun save(plan: OrchestratorPlan) = Unit
            override fun pauseRequested() = false
            override fun clearPause() {}
            override fun notificationContext() = app
        }
        val fakeClock = AtomicLong(5_000_000L)
        lateinit var dagRunner: ContractDagRunner

        val job = vm.launchRunForTest { work, agentUi ->
            val agent = Agent(vm.settings, tmp.newFolder("vm-dag-watchdog"))
            dagRunner = object : ContractDagRunner(
                agent = agent,
                hooks = hooks,
                watchdogFactory = { _, wui ->
                    ExecutionWatchdog(
                        clock = { fakeClock.get() },
                        onProgressUpdated = { ts -> wui.meaningfulProgress(ts) },
                    )
                },
                watchdogPollIntervalMs = 15L,
                notificationContext = app,
            ) {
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
                    fakeClock.addAndGet(365_000L) // >6 dk -> Watchdog Seviye 3 durdurma
                    delay(100L)
                    return ArchitectEditor.Outcome(false, "stagnant")
                }
            }
            val plan = OrchestratorPlan(
                mode = OrchestratorMode.CONTRACT_DAG,
                request = "Watchdog VM lock test",
                repo = "Suarez1907/coder",
                branch = "fix/test",
                base = "ccr-cb1cf617-73w6ci",
                commitMessage = "test",
                tasks = listOf(
                    SubTask(
                        id = "t1",
                        title = "Takılan düğüm",
                        description = "d",
                        files = listOf(TaskFile("C.kt", "modify", "x")),
                        acceptance = listOf("fun c()", "test c"),
                    ),
                ),
                state = PlanState.RUNNING,
            )
            val stoppedPlan = withContext(Dispatchers.Default) {
                dagRunner.run(work, agentUi, plan)
            }
            hooks.save(stoppedPlan)
        }
        assertNotNull(job)
        var ticks = 0
        while (job?.isCompleted != true && ticks++ < 120) {
            Shadows.shadowOf(app.mainLooper).idleFor(Duration.ofMillis(25))
            Shadows.shadowOf(app.mainLooper).idle()
            delay(15)
        }
        Shadows.shadowOf(app.mainLooper).idle()

        assertTrue("Expected DAG job to finish", job?.isCompleted == true)
        assertFalse("ContractDagRunner.isRunning must be false", dagRunner.isRunning)
        assertFalse("ChatViewModel.isRunning must be false after DAG Watchdog stop", vm.isRunning)
        assertFalse("ChatViewModel.running must be false after DAG Watchdog stop", vm.running)
        assertFalse(vm.hasActiveRunForTest())
        assertTrue(vm.runError.orEmpty().contains("Watchdog"))

        // Follow-up run in the same session must succeed cleanly
        var secondExecuted = false
        val nextJob = vm.launchRunForTest { _, _ -> secondExecuted = true }
        var ticks2 = 0
        while (nextJob?.isCompleted != true && ticks2++ < 80) {
            Shadows.shadowOf(app.mainLooper).idleFor(Duration.ofMillis(15))
            Shadows.shadowOf(app.mainLooper).idle()
            delay(10)
        }
        Shadows.shadowOf(app.mainLooper).idle()
        assertTrue(secondExecuted)
        assertFalse(vm.isRunning)
    }

    @Test
    fun onDeviceNpuScreen_embeddingGemma2LabelUses330MbAndAdaptsToSelection() {
        val unselected = npuPresetSizeLabel(
            preset = OnDeviceEmbeddingManager.ModelPreset.EMBEDDING_GEMMA_2,
            fallbackLabel = "~330 MB · 768-dim / 256-dim MRL",
            targetVectorDim = OnDeviceEmbeddingManager.NATIVE_DIMS,
            selected = false,
        )
        assertEquals("~330 MB · 768-dim / 256-dim MRL", unselected)

        val selected768 = npuPresetSizeLabel(
            preset = OnDeviceEmbeddingManager.ModelPreset.EMBEDDING_GEMMA_2,
            fallbackLabel = "~330 MB · 768-dim / 256-dim MRL",
            targetVectorDim = OnDeviceEmbeddingManager.NATIVE_DIMS,
            selected = true,
        )
        assertEquals("~330 MB · 768-dim / 256-dim MRL (768-dim)", selected768)

        val selected256 = npuPresetSizeLabel(
            preset = OnDeviceEmbeddingManager.ModelPreset.EMBEDDING_GEMMA_2,
            fallbackLabel = "~330 MB · 768-dim / 256-dim MRL",
            targetVectorDim = OnDeviceEmbeddingManager.MATRYOSHKA_DIMS,
            selected = true,
        )
        assertEquals("~330 MB · 768-dim / 256-dim MRL (256-dim MRL)", selected256)

        val other = npuPresetSizeLabel(
            preset = OnDeviceEmbeddingManager.ModelPreset.MINILM_L6_V2,
            fallbackLabel = "~22 MB · Hızlı",
            targetVectorDim = OnDeviceEmbeddingManager.NATIVE_DIMS,
            selected = true,
        )
        assertEquals("~22 MB · Hızlı", other)
    }
}
