package com.suarez.coder.wheel

import com.suarez.coder.ui.onDeviceIntelligenceTelemetry
import android.app.Application
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentPrompts
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.memory.OnnxEmbeddingEngine
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.OrchestratorPlanner
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.orchestrator.SubTask
import com.suarez.coder.orchestrator.TaskFile
import com.suarez.coder.proof.InvariantMiner
import com.suarez.coder.proof.ProofCarryingPatchGate
import com.suarez.coder.ui.ChatScreen
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.CockpitScreen
import com.suarez.coder.ui.CoderTheme
import com.suarez.coder.ui.OnDeviceNpuScreen
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class SemanticWheelBusV2Test {

    @get:Rule
    val compose = createComposeRule()

    private fun unitVec(dim: Int = 768, vararg weights: Pair<Int, Float>): FloatArray {
        val raw = FloatArray(dim)
        weights.forEach { (idx, v) -> if (idx in raw.indices) raw[idx] = v }
        return OnnxEmbeddingEngine.normalizeL2(raw, dim)
    }

    @Test
    fun `l1 wheel state ledger serializes conflicting same file tasks runs disjoint files in parallel and keeps l1 authority`() = runBlocking {
        val mmu = NpuVirtualMemoryMmu(
            embedderOverride = { text, _, _ ->
                when {
                    text.contains("PaymentRepo") || text.contains("idempotency") -> unitVec(768, 2 to 1.0f)
                    else -> unitVec(768, 15 to 1.0f)
                }
            },
        )
        val ledger = mmu.ledger
        ledger.configureBudget(maxTokens = 100_000L, maxCostUsd = 4.0)
        ledger.recordSpend(tokens = 2_500L, costUsd = 0.25)
        ledger.recordModifiedFiles(listOf("./app/src/PaymentRepo.kt"))
        ledger.registerContract(
            symbol = "pay",
            signature = "fun pay(idempotencyKey: String): PaymentReceipt",
            ownerFile = "app/src/PaymentRepo.kt",
        )
        ledger.recordGradleOutcome(
            exitCode = 1,
            rawOutput = "PaymentTest > idempotencyCheck FAILED\nAssertionError: expected:<200> but was:<409>",
        )

        // L2 carries a stale/conflicting vector hit for the same file -> L1 deterministic facts stay authoritative
        mmu.indexArchitecturalFailureToL2(
            sourceLabel = "app/src/PaymentRepo.kt",
            rootCauseContent = "Eski L2 kaydı: fun pay(legacyToken: Int) kullanılmıştı",
            affectedFiles = listOf("app/src/PaymentRepo.kt"),
        )
        val dual = mmu.recallDualHub("PaymentRepo idempotency")
        assertEquals(setOf("app/src/PaymentRepo.kt"), dual.l1Snapshot.activeModifiedFiles)
        assertEquals("fun pay(idempotencyKey: String): PaymentReceipt", dual.l1Snapshot.symbolContracts["pay"]?.signature)
        assertEquals(1, dual.l1Snapshot.lastGradleExitCode)
        assertTrue(dual.l1Snapshot.failedTestNames.any { it.contains("PaymentTest > idempotencyCheck") })
        assertEquals(97_500L, dual.l1Snapshot.remainingTokenBudget)
        assertEquals(3.75, dual.l1Snapshot.remainingCostUsd, 1e-6)
        assertTrue(dual.l1DeterministicSummary.contains("fun pay(idempotencyKey: String): PaymentReceipt"))
        assertTrue(dual.l2SemanticHits.isNotEmpty())
        assertTrue(dual.l2SemanticHits.first().signals.contains("l1_otorite_altinda"))

        // 1) Same-file contention: two tasks targeting Shared.kt must serialize (peak == 1, no race condition)
        val activeOnShared = AtomicInteger(0)
        val peakOnShared = AtomicInteger(0)
        val sharedOrder = Collections.synchronizedList(ArrayList<String>())
        val lockDecisions = Collections.synchronizedList(ArrayList<String>())

        // Verify direct concurrent withFileLocks contention arbitration
        val directResults = listOf("worker-A", "worker-B").map { wid ->
            async {
                ledger.withFileLocks(wid, listOf("./src/Shared.kt")) {
                    val now = activeOnShared.incrementAndGet()
                    peakOnShared.updateAndGet { p -> maxOf(p, now) }
                    lockDecisions += "${wid}:${ledger.fileLocks["src/Shared.kt"]}"
                    delay(45L)
                    sharedOrder += wid
                    activeOnShared.decrementAndGet()
                    wid
                }
            }
        }.awaitAll()

        assertEquals(listOf("worker-A", "worker-B"), directResults)
        assertEquals("Two workers writing the same file must never overlap", 1, peakOnShared.get())
        assertTrue("Lock conflict must be recorded when two workers contend for Shared.kt", ledger.lockConflictCount >= 1)
        assertEquals(listOf("worker-A:worker-A", "worker-B:worker-B"), lockDecisions.sorted())
        assertTrue("All locks must be released after completion", ledger.fileLocks.isEmpty())

        // Verify scheduleWaves + executeLockGuardedTasks also serializes colliding tasks
        val collidingTasks = listOf(
            "task-1" to listOf("src/Shared.kt"),
            "task-2" to listOf("src/Shared.kt"),
        )
        val collidingSchedule = ledger.scheduleWaves(
            tasks = collidingTasks,
            workerIdOf = { it.first },
            filesOf = { it.second },
            maxParallel = 3,
        )
        assertEquals(2, collidingSchedule.waves.size)
        assertTrue(collidingSchedule.serializedConflicts.contains("src/Shared.kt"))

        // 2) Disjoint files: 3 independent tasks run concurrently in parallel outer lanes
        val activeDisjoint = AtomicInteger(0)
        val peakDisjoint = AtomicInteger(0)
        val observedLocks = Collections.synchronizedMap(HashMap<String, WorkerId?>())
        val disjointTasks = listOf(
            "worker-1" to listOf("src/FeatureA.kt"),
            "worker-2" to listOf("src/FeatureB.kt"),
            "worker-3" to listOf("src/FeatureC.kt"),
        )
        val parallelOut = ledger.executeLockGuardedTasks(
            tasks = disjointTasks,
            workerIdOf = { it.first },
            filesOf = { it.second },
            maxParallel = 3,
        ) { (wid, files) ->
            val now = activeDisjoint.incrementAndGet()
            peakDisjoint.updateAndGet { p -> maxOf(p, now) }
            observedLocks[files.single()] = ledger.fileLocks[files.single()]
            delay(70L)
            activeDisjoint.decrementAndGet()
            wid
        }

        assertEquals(listOf("worker-1", "worker-2", "worker-3"), parallelOut)
        assertTrue("Disjoint tasks should execute in parallel (>= 2, expected 3), got ${peakDisjoint.get()}", peakDisjoint.get() >= 2)
        assertEquals("worker-1", observedLocks["src/FeatureA.kt"])
        assertEquals("worker-2", observedLocks["src/FeatureB.kt"])
        assertEquals("worker-3", observedLocks["src/FeatureC.kt"])
        assertTrue(ledger.fileLocks.isEmpty())
    }

    @Test
    fun `failure chord routes local defects to worker and architectural defects directly to planner with npu l2 indexing`() = runBlocking {
        val mmu = NpuVirtualMemoryMmu(
            embedderOverride = { text, _, _ ->
                when {
                    text.contains("PaymentGateway") || text.contains("imza") || text.contains("Sözleşme") ->
                        unitVec(768, 4 to 1.0f, 5 to 0.3f)
                    else -> unitVec(768, 20 to 1.0f)
                }
            },
        )
        val bus = SemanticWheelBus(
            embedderOverride = { text, _, _ ->
                when {
                    text.contains("PaymentGateway") || text.contains("imza") || text.contains("Sözleşme") ->
                        unitVec(768, 4 to 1.0f, 5 to 0.3f)
                    else -> unitVec(768, 20 to 1.0f)
                }
            },
            memoryMmu = mmu,
        )

        // 1. LOCAL_DEFECT (single-file syntax/import/test error) -> routes along ring edge directly to WORKER
        val localRes = bus.routeVerifierFailure(
            findings = listOf("Http.kt:42 Unresolved reference: retryDelayMs"),
            affectedFiles = listOf("Http.kt"),
            fullErrorOrStacktrace = "e: file:///app/src/Http.kt:42: Unresolved reference: retryDelayMs",
            consecutiveLocalFailures = 0,
            round = 1,
            queryForIntent = "Http retryDelayMs",
        )
        assertTrue(localRes is SemanticWheelBus.VerifierFailureResolution.LocalBackEdge)
        val localEdge = localRes as SemanticWheelBus.VerifierFailureResolution.LocalBackEdge
        assertEquals(SemanticWheelBus.VerifierDefectClass.LOCAL_DEFECT, localEdge.defectClass)
        assertEquals(WheelNode.WORKER, localEdge.targetNode)
        assertEquals(WheelNode.WORKER, bus.stats().activeNode)
        assertEquals(0, bus.stats().failureChordCount)

        // 2a. ARCHITECTURAL_DEFECT (contract mismatch) -> skips ROUTER and routes directly to PLANNER + indexes L2
        val contractChordRes = bus.routeVerifierFailure(
            findings = listOf("SymbolContractGuard: PaymentGateway.charge imzası sözleşme ile uyumsuz"),
            affectedFiles = listOf("PaymentGateway.kt"),
            brokenContract = "interface PaymentGateway { suspend fun charge(amountCents: Long, idempotencyKey: String): Receipt }",
            diffSummary = "=== PaymentGateway.kt\n- fun charge(amountCents: Long, idempotencyKey: String)\n+ fun charge(amount: Double)",
            fullErrorOrStacktrace = "SymbolContractGuard (1 imza/sembol ihlali):\nPaymentGateway.kt:42: signature mismatch",
            consecutiveLocalFailures = 0,
            round = 1,
            queryForIntent = "PaymentGateway charge imza",
        )
        assertTrue(contractChordRes is SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord)
        val chord1 = contractChordRes as SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord
        assertEquals(SemanticWheelBus.VerifierDefectClass.ARCHITECTURAL_DEFECT, chord1.defectClass)
        assertEquals(WheelNode.PLANNER, chord1.targetNode)
        assertTrue(chord1.bypassedRouter)
        assertEquals(WheelNode.PLANNER, chord1.packet.toNode)
        assertTrue(chord1.packet.bypassedRouter)
        assertEquals(WheelNode.PLANNER, bus.stats().activeNode)
        assertEquals(1, bus.stats().failureChordCount)
        assertTrue("ROUTER must be completely skipped by FailureChord", bus.ringHistory().none { it.toNode == WheelNode.ROUTER })
        assertTrue(chord1.packet.renderCompact().contains("VERIFIER ⇢ PLANNER"))
        assertTrue(chord1.packet.renderCompact().contains("PaymentGateway"))

        // Verify simultaneous NPU L2 indexing on both Hub and MMU pages
        assertNotNull(chord1.packet.l2HubEntryId)
        assertNotNull(chord1.packet.l2MemoryPageId)
        val hubRecall = bus.recallFromHub(
            query = "PaymentGateway charge imza sözleşme",
            topK = 3,
            allowedKinds = setOf(SemanticWheelBus.HubArtifactKind.ERROR),
        )
        assertTrue(hubRecall.usedVectorBackend)
        assertTrue(hubRecall.hits.any { it.entry.id == chord1.packet.l2HubEntryId })
        val mmuHits = mmu.searchMemoryPages("PaymentGateway charge imza", topK = 3)
        assertTrue(mmuHits.any { it.page.pageId == chord1.packet.l2MemoryPageId })

        // 2b. ARCHITECTURAL_DEFECT via multi-file design conflict
        val multiFileRes = bus.routeVerifierFailure(
            findings = listOf("Client.kt ve ServerContract.kt arasında şema ve arayüz tasarım çakışması var"),
            affectedFiles = listOf("Client.kt", "ServerContract.kt"),
            diffSummary = "=== Client.kt & ServerContract.kt",
            fullErrorOrStacktrace = "Type mismatch across Client.kt and ServerContract.kt",
            consecutiveLocalFailures = 0,
            round = 2,
        )
        assertTrue(multiFileRes is SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord)
        assertEquals(2, bus.stats().failureChordCount)

        // 2c. ARCHITECTURAL_DEFECT via 2 consecutive failed local fixes
        val streakRes = bus.routeVerifierFailure(
            findings = listOf("Http.kt:42 hâlâ syntax hatası"),
            affectedFiles = listOf("Http.kt"),
            fullErrorOrStacktrace = "e: file:///app/src/Http.kt:42: Expecting ')'",
            consecutiveLocalFailures = 2,
            round = 3,
        )
        assertTrue(streakRes is SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord)
        assertEquals(3, bus.stats().failureChordCount)

        // 3. Integration: OrchestratorPlanner.replanFromFailureChord sends FailureChord directly to PLANNER without hitting ROUTER
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                val argsJson = JSONObject()
                    .put("repo", "Suarez1907/coder")
                    .put("branch", "feat/fix-contract")
                    .put("commit_message", "Fix PaymentGateway contract")
                    .put(
                        "tasks",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "t1")
                                .put("title", "Sözleşmeyi onar")
                                .put("description", "PaymentGateway imzasını düzelt")
                                .put(
                                    "files",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("path", "PaymentGateway.kt")
                                            .put("action", "modify")
                                            .put("instructions", "charge imzasını düzelt"),
                                    ),
                                )
                                .put("acceptance_criteria", JSONArray().put("fun charge(amountCents: Long, idempotencyKey: String): Receipt")),
                        ),
                    )
                val msg = JSONObject()
                    .put("role", "assistant")
                    .put("content", "")
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "tc-replan")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "submit_task_plan")
                                        .put("arguments", argsJson.toString()),
                                ),
                        ),
                    )
                assertTrue("PLANNER call must contain FailureChord payload", body.contains("HATA KİRİŞİ") && body.contains("PaymentGateway"))
                return MockResponse()
                    .setResponseCode(200)
                    .setBody(JSONObject().put("choices", JSONArray().put(JSONObject().put("message", msg))).toString())
            }
        }
        server.start()
        try {
            val ctx = ApplicationProvider.getApplicationContext<Application>()
            val settings = Settings(ctx).apply {
                defaultRepo = "Suarez1907/coder"
                defaultBranch = "ccr-cb1cf617-73w6ci"
                deepseekKey = "test-key"
                deepseekBaseUrl = server.url("/").toString().trimEnd('/')
                provider = Provider.DEEPSEEK
                deepseekModel = "planner-model"
                setRoleBinding(
                    AgentRole.PLANNER,
                    RoleEndpointBinding(Provider.DEEPSEEK, "planner-model", effortOverride = null, locked = false),
                )
            }
            val agent = Agent(settings)
            val ui = object : AgentUi {
                override fun update() = Unit
                override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
            }
            val oldPlan = OrchestratorPlan(
                mode = OrchestratorMode.FULL_MULTI_AGENT,
                request = "Ödeme sözleşmesini uygula",
                repo = "Suarez1907/coder",
                branch = "feat/fix-contract",
                base = "main",
                commitMessage = "Init",
                tasks = listOf(SubTask("t0", "Eski", "eski", listOf(TaskFile("PaymentGateway.kt", "modify", "eski")))),
                state = PlanState.RUNNING,
            )
            val revised = OrchestratorPlanner(agent).replanFromFailureChord(
                history = mutableListOf(),
                ui = ui,
                currentPlan = oldPlan,
                chord = chord1.packet,
            )
            assertNotNull(revised)
            assertEquals(1, server.requestCount)
            assertEquals(1, revised!!.reviewRound)
            assertEquals(WheelRing.INNER_STRATEGY, agent.wheelController.currentRing)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `hyper wheel broadcasts byte identical immutable prefix hash to all parallel workers and blind verifier`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val settings = Settings(ctx).apply {
            defaultRepo = "Suarez1907/coder"
            defaultBranch = "ccr-cb1cf617-73w6ci"
        }
        val agent = Agent(settings)
        val staticPrefix = agent.staticWheelPromptPrefix()
        assertEquals("AgentPrompts static prefix must be byte-identical", staticPrefix, AgentPrompts(agent).header())

        // Build two independent Dual-Hub instances populated in reverse insertion order & different timestamps
        val embedder: suspend (String, com.suarez.coder.memory.EmbeddingRole, String?) -> FloatArray? = { text, _, _ ->
            when {
                text.contains("Http") -> unitVec(768, 1 to 1.0f)
                text.contains("Ledger") -> unitVec(768, 2 to 1.0f)
                else -> unitVec(768, 3 to 1.0f)
            }
        }
        var tA = 1_000L
        val mmuA = NpuVirtualMemoryMmu(embedderOverride = embedder, clockMs = { tA++ })
        val busA = SemanticWheelBus(embedderOverride = embedder, clockMs = { tA++ }, memoryMmu = mmuA)

        var tB = 900_000L
        val mmuB = NpuVirtualMemoryMmu(embedderOverride = embedder, clockMs = { tB += 7; tB })
        val busB = SemanticWheelBus(embedderOverride = embedder, clockMs = { tB += 7; tB }, memoryMmu = mmuB)

        // Populate A in forward order
        mmuA.ledger.configureBudget(150_000L, 3.0)
        mmuA.ledger.recordModifiedFiles(listOf("Agent.kt", "Http.kt"))
        mmuA.ledger.registerContract("retry", "fun retry(): Boolean", "Http.kt")
        mmuA.ledger.registerContract("sync", "fun sync(): Unit", "Agent.kt")
        mmuA.ledger.recordGradleOutcome(0)
        busA.publishToHub(WheelNode.ROUTER, SemanticWheelBus.HubArtifactKind.INTENT, "Niyet", "Http retry kuralı", listOf("Http.kt"))
        busA.publishToHub(WheelNode.PLANNER, SemanticWheelBus.HubArtifactKind.PLAN, "Plan", "Ledger senkronizasyonu", listOf("Agent.kt"))
        mmuA.indexArchitecturalFailureToL2("Http.kt", "Http pingInterval 20sn olmalı", listOf("Http.kt"))

        // Populate B in reverse order (different timestamps & internal IDs)
        mmuB.ledger.configureBudget(150_000L, 3.0)
        mmuB.ledger.recordModifiedFiles(listOf("Http.kt", "Agent.kt"))
        mmuB.ledger.registerContract("sync", "fun sync(): Unit", "Agent.kt")
        mmuB.ledger.registerContract("retry", "fun retry(): Boolean", "Http.kt")
        mmuB.ledger.recordGradleOutcome(0)
        busB.publishToHub(WheelNode.PLANNER, SemanticWheelBus.HubArtifactKind.PLAN, "Plan", "Ledger senkronizasyonu", listOf("Agent.kt"))
        busB.publishToHub(WheelNode.ROUTER, SemanticWheelBus.HubArtifactKind.INTENT, "Niyet", "Http retry kuralı", listOf("Http.kt"))
        mmuB.indexArchitecturalFailureToL2("Http.kt", "Http pingInterval 20sn olmalı", listOf("Http.kt"))

        val snapA = busA.broadcastContextSnapshot(staticPrefix, mmuA, query = "Http retry Ledger", topK = 3, explicitRoundId = 1)
        val snapB = busB.broadcastContextSnapshot(staticPrefix, mmuB, query = "Http retry Ledger", topK = 3, explicitRoundId = 1)

        assertEquals(64, snapA.prefixSha256.length)
        assertEquals(snapA.renderedSharedPrefix, snapB.renderedSharedPrefix)
        assertEquals(snapA.prefixSha256, snapB.prefixSha256)

        // Deliver frozen snapshot to 3 parallel workers + 1 Blind Verifier in the same round
        val w1 = busA.consumeBroadcastSnapshot("worker-1")!!
        val w2 = busA.consumeBroadcastSnapshot("worker-2")!!
        val w3 = busA.consumeBroadcastSnapshot("worker-3")!!
        val verifier = busA.consumeBroadcastSnapshot("verifier")!!

        assertEquals(snapA.prefixSha256, w1.prefixSha256)
        assertEquals(snapA.prefixSha256, w2.prefixSha256)
        assertEquals(snapA.prefixSha256, w3.prefixSha256)
        assertEquals(snapA.prefixSha256, verifier.prefixSha256)
        assertEquals(w1.renderedSharedPrefix, verifier.renderedSharedPrefix)
        assertEquals(1, busA.recipientPrefixHashesForCurrentRound().values.toSet().size)

        val stats = busA.stats()
        assertEquals(1, stats.snapshotBroadcastCount)
        assertEquals(4, stats.snapshotDeliveryCount)
        assertEquals(3, stats.snapshotReuseCount)
        assertEquals(1.0, stats.prefixCacheReuseRate, 1e-6)
    }

    @Test
    fun `single subtask falls back gracefully to gear 1 or 2 single track and enforces ring thinking and red lines`() {
        val controller = WheelGearAndThinkingController()

        // 1. Small single-subtask job (1 file) -> GEAR_1_FAST + SINGLE_TRACK without parallel lanes
        val smallPlan = controller.planConcentricExecution(
            subtaskFileGroups = listOf(listOf("Http.kt")),
            requestedMaxParallel = 3,
        )
        assertEquals(WheelRing.SINGLE_TRACK, smallPlan.ring)
        assertEquals(WheelGear.GEAR_1_FAST, smallPlan.effectiveGear)
        assertEquals(1, smallPlan.parallelWorkerLanes)
        assertFalse(smallPlan.useParallelOuterRing)
        assertTrue(smallPlan.gracefulSingleTrackFallback)
        assertEquals(ThinkingEffort.LOW, smallPlan.workerThinking)

        // 2. Single-subtask job with 4 files starting from Gear 3 -> gracefully steps down to GEAR_2_BALANCED single track
        controller.selectGear(WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 7))
        assertEquals(WheelGear.GEAR_3_ARCHITECT, controller.currentGear)
        val singleFourFiles = controller.planConcentricExecution(
            subtaskFileGroups = listOf(listOf("A.kt", "B.kt", "C.kt", "D.kt")),
            requestedMaxParallel = 3,
        )
        assertEquals(WheelRing.SINGLE_TRACK, singleFourFiles.ring)
        assertEquals(WheelGear.GEAR_2_BALANCED, singleFourFiles.effectiveGear)
        assertEquals(1, singleFourFiles.parallelWorkerLanes)
        assertFalse(singleFourFiles.useParallelOuterRing)
        assertTrue(singleFourFiles.gracefulSingleTrackFallback)

        // 3. Disjoint multi-subtask job -> OUTER_PARALLEL_WORKERS (2-3 lanes)
        val parallelPlan = controller.planConcentricExecution(
            subtaskFileGroups = listOf(listOf("A.kt"), listOf("B.kt"), listOf("C.kt")),
            requestedMaxParallel = 3,
        )
        assertEquals(WheelRing.OUTER_PARALLEL_WORKERS, parallelPlan.ring)
        assertEquals(3, parallelPlan.parallelWorkerLanes)
        assertTrue(parallelPlan.useParallelOuterRing)
        assertFalse(parallelPlan.gracefulSingleTrackFallback)

        // 4. Overlapping multi-subtask job -> serializes cleanly onto SINGLE_TRACK (no race)
        val overlappingPlan = controller.planConcentricExecution(
            subtaskFileGroups = listOf(listOf("Shared.kt"), listOf("Shared.kt")),
            requestedMaxParallel = 3,
        )
        assertEquals(WheelRing.SINGLE_TRACK, overlappingPlan.ring)
        assertEquals(1, overlappingPlan.parallelWorkerLanes)
        assertFalse(overlappingPlan.useParallelOuterRing)
        assertTrue(overlappingPlan.gracefulSingleTrackFallback)

        // 5. Concentric Ring Thinking Levels:
        //    Inner Strategy (ROUTER / PLANNER / VERIFIER) -> HIGH on plan/audit turns (Carbon clamped from XHIGH -> HIGH)
        val innerPlanner = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-carbon",
                manualThinkingOverride = "auto",
                wheelNode = WheelNode.PLANNER,
                activeRing = WheelRing.INNER_STRATEGY,
                isPlanOrAuditTurn = true,
            ),
        )
        assertEquals("high", innerPlanner.wireValue)
        assertEquals(ThinkingEffort.HIGH, innerPlanner.bucket)
        assertFalse(innerPlanner.allowTemperature)

        val innerVerifier = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-neon",
                manualThinkingOverride = "auto",
                wheelNode = WheelNode.VERIFIER,
                activeRing = WheelRing.INNER_STRATEGY,
                isPlanOrAuditTurn = true,
            ),
        )
        assertEquals("high", innerVerifier.wireValue)
        assertEquals(ThinkingEffort.HIGH, innerVerifier.bucket)

        //    Outer Parallel Worker -> LOW (read/search) or MEDIUM (patch)
        val outerWorkerRead = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "qwen4-max",
                manualThinkingOverride = "auto",
                isReadOnlyOrSearch = true,
                activeRing = WheelRing.OUTER_PARALLEL_WORKERS,
                isOuterParallelWorker = true,
            ),
        )
        assertEquals("low", outerWorkerRead.wireValue)
        assertEquals(ThinkingEffort.LOW, outerWorkerRead.bucket)

        val outerWorkerPatch = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "qwen4-max",
                manualThinkingOverride = "auto",
                isReadOnlyOrSearch = false,
                isSingleFilePatch = true,
                touchedFileCount = 1,
                activeRing = WheelRing.OUTER_PARALLEL_WORKERS,
                isOuterParallelWorker = true,
            ),
        )
        assertEquals("medium", outerWorkerPatch.wireValue)
        assertEquals(ThinkingEffort.MEDIUM, outerWorkerPatch.bucket)

        // 6. Red lines + Outer worker qwen4-max selection vs locked role protection
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val vm = ChatViewModel(ctx)
        vm.settings.qwenKey = "test-qwen-key"
        vm.settings.qwenModel = "qwen4-max"
        vm.settings.architectModel = "anthropic/claude-opus-5-5"
        vm.settings.setRoleBinding(
            AgentRole.ARCHITECT,
            RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-5-5", effortOverride = "high", locked = true),
        )
        vm.settings.setRoleBinding(
            AgentRole.IMPLEMENTER,
            RoleEndpointBinding(Provider.DEEPSEEK, "deepseek-chat", effortOverride = "low", locked = false),
        )
        assertEquals(ModelRef(Provider.QWEN, "qwen4-max"), vm.agent.resolveOuterRingWorkerRef())

        // Locked IMPLEMENTER MUST NEVER be overridden by qwen4-max
        vm.settings.setRoleBinding(
            AgentRole.IMPLEMENTER,
            RoleEndpointBinding(Provider.DEEPSEEK, "deepseek-chat", effortOverride = "low", locked = true),
        )
        assertEquals(ModelRef(Provider.DEEPSEEK, "deepseek-chat"), vm.agent.resolveOuterRingWorkerRef())
        assertEquals("anthropic/claude-opus-5-5", vm.agent.architectRef().key)
        assertTrue(vm.settings.isRoleLocked(AgentRole.ARCHITECT))
        assertFalse(BotProfile(name = "Safe", roleInstruction = "r", allowAutoMerge = true).sanitized().allowAutoMerge)

        // ProofCarryingPatchGate still blocks broken invariants
        val proof = ProofCarryingPatchGate.verifyChanges(
            changes = listOf(Triple("app/src/Core.kt", "val x = 1", "val y = 2")),
            invariants = listOf(
                InvariantMiner.Invariant(
                    id = "inv-1",
                    category = InvariantMiner.Category.BEHAVIORAL,
                    targetPathPattern = "Core.kt",
                    description = "x must remain",
                    requiredToken = "val x",
                ),
            ),
        )
        assertTrue(proof.blocked)

        // 7. Non-breaking v2 Telemetry UI verification (Chat + Cockpit + NPU)
        vm.settings.themeMode = "spatial"
        vm.settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
        runBlocking {
            vm.agent.memoryMmu.ledger.recordModifiedFiles(listOf("Core.kt"))
            vm.agent.wheelController.planConcentricExecution(listOf(listOf("A.kt"), listOf("B.kt")), 2)
            vm.agent.wheelBus.broadcastContextSnapshot(vm.agent.staticWheelPromptPrefix(), vm.agent.memoryMmu, "Core.kt")
            vm.agent.wheelBus.consumeBroadcastSnapshot("worker-1")
            vm.agent.wheelBus.consumeBroadcastSnapshot("worker-2")
            vm.agent.notifyWheelTelemetry()
        }
        val intel = vm.onDeviceIntelligenceTelemetry()
        assertEquals(2, intel.wheelParallelWorkers)
        assertEquals(100, intel.wheelPrefixReusePercent)
        assertTrue(intel.wheelPrefixHash.isNotBlank())

        val stage = mutableIntStateOf(0)
        compose.setContent {
            CoderTheme("spatial") {
                when (stage.intValue) {
                    0 -> ChatScreen(vm) {}
                    1 -> CockpitScreen(vm) {}
                    else -> OnDeviceNpuScreen(vm) {}
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Dış Halka · İşçi:2").performScrollTo().assertIsDisplayed()

        compose.runOnIdle { stage.intValue = 1 }
        compose.waitForIdle()
        // Kök neden (CI yarışı): CockpitScreen açılışta harness telemetrisi ve sağlayıcı
        // bakiyelerini Dispatchers.IO üzerinden asenkron yükler (ChatViewModel.loadHarnessTelemetry /
        // fetchProviderBalances). waitForIdle yalnızca Compose + main looper'ı boşaltır; IO işleri
        // bitmeden scroll edilirse, sonradan gelen recomposition kart yüksekliklerini/scroll konumunu
        // değiştirip düğümü görünür alan dışına itebiliyordu. Assertion'dan önce yüklemelerin
        // tamamlanmasını deterministik biçimde bekle (main looper'ı idle'layarak IO devamını işle).
        val cockpitSettleDeadline = System.currentTimeMillis() + 10_000L
        while ((vm.harnessTelemetry == null || vm.providerBalances.isEmpty()) &&
            System.currentTimeMillis() < cockpitSettleDeadline
        ) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        compose.waitForIdle()
        compose.onNodeWithText("Gelişmiş Telemetri").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Harness v5 — Atomik Mesh Telemetrisi").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Wheel v2: Dış Halka", substring = true).performScrollTo().assertIsDisplayed()

        compose.runOnIdle { stage.intValue = 2 }
        compose.waitForIdle()
        val npuList = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        compose.onNode(npuList).performScrollToNode(hasText("NPU Wheel v2 · Dual-Hub & Hiperçark"))
        compose.waitForIdle()
        compose.onNodeWithText("NPU Wheel v2 · Dual-Hub & Hiperçark").assertIsDisplayed()
    }
}
