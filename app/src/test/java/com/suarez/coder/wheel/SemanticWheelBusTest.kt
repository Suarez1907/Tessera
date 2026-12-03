package com.suarez.coder.wheel

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentPrompts
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.llm.OpenRouterCatalog
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.memory.OnnxEmbeddingEngine
import com.suarez.coder.orchestrator.OrchestratorHooks
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.OrchestratorPlanner
import com.suarez.coder.tools.ToolException
import com.suarez.coder.tools.ToolRegistry
import com.suarez.coder.ui.ChatScreen
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.CoderTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class SemanticWheelBusTest {

    @get:Rule
    val compose = createComposeRule()

    private fun unitVec(dim: Int = 768, vararg weights: Pair<Int, Float>): FloatArray {
        val raw = FloatArray(dim)
        weights.forEach { (idx, v) -> if (idx in raw.indices) raw[idx] = v }
        return OnnxEmbeddingEngine.normalizeL2(raw, dim)
    }

    @Test
    fun `ring handoff packet caps payload to 1500 tokens without forwarding full history`() {
        val bus = SemanticWheelBus()
        val hugeSummary = "GÖREV DETAYI: ".repeat(1_500)
        val hugeEvidence = "LOG SATIRI: build ok & unit tests passed. ".repeat(1_500)
        val manyFiles = (1..50).map { "app/src/main/java/com/suarez/coder/f$it.kt" }
        val manyCriteria = (1..20).map { "Ölçüt #$it: davranış doğru kalmalı ve bozulmamalı ".repeat(4) }

        val sent = bus.sendRingHandoff(
            SemanticWheelBus.WheelHandoffPacket(
                fromNode = WheelNode.PLANNER,
                toNode = WheelNode.WORKER,
                taskSummary = hugeSummary,
                changedFiles = manyFiles,
                buildTestEvidence = hugeEvidence,
                acceptanceCriteria = manyCriteria,
                gear = WheelGear.GEAR_2_BALANCED,
            ),
        )

        val rendered = sent.renderCompact()
        assertTrue("Rendered ring packet must stay <= 6000 chars (~1.5k tokens), got ${rendered.length}", rendered.length <= SemanticWheelBus.MAX_RING_PACKET_CHARS)
        assertTrue("Estimated tokens must be <= 1500, got ${sent.estimatedTokens()}", sent.estimatedTokens() <= SemanticWheelBus.MAX_RING_PACKET_TOKENS)
        assertTrue(rendered.contains("PLANNER → WORKER"))
        assertEquals(24, sent.changedFiles.size)
        assertEquals(8, sent.acceptanceCriteria.size)
        assertEquals(WheelNode.WORKER, bus.stats().activeNode)
        assertEquals(1, bus.stats().ringHandoffCount)
        assertNotNull(bus.latestRingHandoff(WheelNode.WORKER))
    }

    @Test
    fun `npu spoke recalls router intent for verifier using 768-dim vector and bm25 fallback`() = runBlocking {
        // 1. Vector 768-dim mode
        val vectorBus = SemanticWheelBus(
            embedderOverride = { text, _, _ ->
                when {
                    text.contains("ROUTER") || text.contains("ödeme") || text.contains("kriter") ->
                        unitVec(768, 0 to 1.0f, 1 to 0.25f)
                    text.contains("WORKER") || text.contains("tema") ->
                        unitVec(768, 12 to 1.0f)
                    else -> unitVec(768, 40 to 1.0f)
                }
            },
        )
        vectorBus.publishToHub(
            node = WheelNode.ROUTER,
            kind = SemanticWheelBus.HubArtifactKind.INTENT,
            title = "Asıl Kullanıcı Niyeti",
            content = "Ödeme akışında 5G kopunca tekrar dene ve çift tahsilatı engelle. Kriter: idempotency key zorunlu.",
            files = listOf("PaymentRepo.kt"),
        )
        vectorBus.publishToHub(
            node = WheelNode.PLANNER,
            kind = SemanticWheelBus.HubArtifactKind.PLAN,
            title = "Kabul Ölçütleri",
            content = "1) PaymentRepo idempotency header ekler 2) Unit test 409 çakışmasını doğrular.",
            files = listOf("PaymentRepo.kt", "PaymentTest.kt"),
        )
        vectorBus.publishToHub(
            node = WheelNode.WORKER,
            kind = SemanticWheelBus.HubArtifactKind.PATCH,
            title = "Görsel Tema Düzenlemesi",
            content = "Arayüzdeki renk paleti ve kenar boşlukları güncellendi.",
            files = listOf("Theme.kt"),
        )

        val vecRecall = vectorBus.recallFromHub(
            query = "ödeme akışı kriter doğrulaması",
            topK = 3,
            allowedNodes = setOf(WheelNode.ROUTER, WheelNode.PLANNER),
        )
        assertTrue(vecRecall.usedVectorBackend)
        assertTrue(vecRecall.hits.isNotEmpty())
        assertEquals(WheelNode.ROUTER, vecRecall.hits.first().entry.node)
        assertTrue(vecRecall.renderedContext.contains("idempotency"))
        assertTrue(vecRecall.estimatedTokens <= SemanticWheelBus.MAX_SPOKE_RECALL_TOKENS)
        assertTrue(vecRecall.renderedContext.length <= SemanticWheelBus.MAX_SPOKE_RECALL_CHARS)

        // 2. Zero-NPU BM25 fallback mode (embedder returns null)
        val bm25Bus = SemanticWheelBus(embedderOverride = null)
        bm25Bus.publishToHub(
            node = WheelNode.ROUTER,
            kind = SemanticWheelBus.HubArtifactKind.INTENT,
            title = "Kullanıcı Niyeti",
            content = "AllowAutoMerge daima false kalmalı ve kilitli architectModel değişmemeli.",
            files = listOf("Agent.kt"),
        )
        bm25Bus.publishToHub(
            node = WheelNode.WORKER,
            kind = SemanticWheelBus.HubArtifactKind.PATCH,
            title = "Yama Notu",
            content = "Buton rengi mavi yapıldı.",
            files = listOf("Theme.kt"),
        )
        val bm25Recall = bm25Bus.recallFromHub(
            query = "architectModel allowAutoMerge",
            topK = 3,
            allowedNodes = setOf(WheelNode.ROUTER, WheelNode.PLANNER),
        )
        assertFalse(bm25Recall.usedVectorBackend)
        assertEquals(1, bm25Recall.hits.size)
        assertEquals(WheelNode.ROUTER, bm25Recall.hits.first().entry.node)
        assertTrue(bm25Recall.hits.first().signals.contains("bm25"))
        assertTrue(bm25Recall.renderedContext.contains("AllowAutoMerge"))
    }

    @Test
    fun `verifier reverse backpressure emits surgical capsule and preserves kv cache`() = runBlocking {
        val bus = SemanticWheelBus()
        bus.publishToHub(
            node = WheelNode.ROUTER,
            kind = SemanticWheelBus.HubArtifactKind.INTENT,
            title = "Asıl Hedef",
            content = "Yalnızca RetryAfter başlığını oku ve 30 sn ile sınırla.",
            files = listOf("Http.kt"),
        )
        val capsule = bus.emitBackpressure(
            findings = listOf("Http.kt:42 RetryAfter negatif değerde clamp yapılmamış"),
            affectedFiles = listOf("Http.kt"),
            buildOrTestEvidence = "FAIL: HttpRetryTest#negativeHeader",
            round = 2,
            queryForIntent = "RetryAfter Http.kt",
        )
        val rendered = capsule.renderCompact()
        assertTrue(capsule.preserveKvCache)
        assertEquals(WheelNode.VERIFIER, capsule.fromNode)
        assertEquals(WheelNode.WORKER, capsule.toNode)
        assertTrue(rendered.contains("GERİ-AKIŞ VERIFIER→WORKER"))
        assertTrue(rendered.contains("KV-CACHE KORUNUR"))
        assertTrue(rendered.contains("RetryAfter"))
        assertTrue(capsule.estimatedTokens() <= SemanticWheelBus.MAX_RING_PACKET_TOKENS)
        assertEquals(1, bus.stats().backpressureCount)
        assertEquals(WheelNode.WORKER, bus.stats().activeNode)
        assertTrue(bus.latestRingHandoff(WheelNode.WORKER)?.isBackpressure == true)
    }

    @Test
    fun `short circuit bypass skips stalled planner, steps down gear, and preserves locked architect`() = runBlocking {
        val bus = SemanticWheelBus()
        val controller = WheelGearAndThinkingController()
        val initialGear = controller.selectGear(
            WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 8),
        )
        assertEquals(WheelGear.GEAR_3_ARCHITECT, initialGear)

        // Timeout stall inside 1 turn
        val timeoutBypass = bus.executeNodeWithBypass<String>(
            node = WheelNode.PLANNER,
            timeoutMs = 40L,
            currentGear = controller.currentGear,
        ) {
            delay(400L)
            "never reached"
        }
        assertTrue(timeoutBypass.bypassed)
        assertNull(timeoutBypass.value)
        assertEquals(WheelNode.PLANNER, timeoutBypass.bypassedNode)
        assertEquals(WheelGear.GEAR_3_ARCHITECT, timeoutBypass.previousGear)
        assertEquals(WheelGear.GEAR_2_BALANCED, timeoutBypass.effectiveGear)
        controller.stepDownGear(timeoutBypass.reason)
        assertEquals(WheelGear.GEAR_2_BALANCED, controller.currentGear)
        assertEquals(1, bus.stats().shortCircuitBypassCount)

        // Integration check with OrchestratorPlanner on timeout -> delegates cleanly and leaves locked architectModel intact
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return if (body.contains("slow-planner")) {
                    MockResponse()
                        .setBodyDelay(500, TimeUnit.MILLISECONDS)
                        .setResponseCode(200)
                        .setBody("""{"choices":[{"message":{"role":"assistant","content":"too late"}}]}""")
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"choices":[{"message":{"role":"assistant","content":"Kısa devre sonrası işçi görevi tamamladı."}}],"usage":{"prompt_tokens":20,"completion_tokens":10}}""")
                }
            }
        }
        server.start()
        try {
            val ctx = ApplicationProvider.getApplicationContext<Application>()
            val base = server.url("/").toString().trimEnd('/')
            val settings = Settings(ctx).apply {
                defaultRepo = "Suarez1907/coder"
                defaultBranch = "ccr-cb1cf617-73w6ci"
                deepseekKey = "test-ds-key"
                deepseekBaseUrl = base
                provider = Provider.DEEPSEEK
                deepseekModel = "fast-worker"
                architectModel = "anthropic/claude-opus-5-5"
                editorModel = "deepseek/fast-worker"
                setRoleBinding(
                    AgentRole.ARCHITECT,
                    RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-5-5", effortOverride = "high", locked = true),
                )
                setRoleBinding(
                    AgentRole.PLANNER,
                    RoleEndpointBinding(Provider.DEEPSEEK, "slow-planner", effortOverride = "low", locked = false),
                )
                setRoleBinding(
                    AgentRole.IMPLEMENTER,
                    RoleEndpointBinding(Provider.DEEPSEEK, "fast-worker", effortOverride = "low", locked = true),
                )
            }
            val agent = Agent(settings)
            agent.wheelBus.publishToHub(
                node = WheelNode.ROUTER,
                kind = SemanticWheelBus.HubArtifactKind.INTENT,
                title = "Hedef",
                content = "Geciken planlayıcı atlanınca bu hedef işçiye ulaşmalı.",
            )
            agent.wheelController.selectGear(
                WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 5),
            )
            val history = mutableListOf<ChatMessage>(ChatMessage.User("Çoklu dosya düzenlemesi yap"))
            val ui = object : AgentUi {
                override fun update() = Unit
                override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
            }
            val planner = OrchestratorPlanner(agent, plannerTimeoutMs = 50L)
            val planOut = planner.plan(history, ui, OrchestratorMode.LIGHT_SEQUENTIAL)
            assertNull(planOut)
            assertTrue(history.any { it is ChatMessage.Notice && it.text.contains("Kısa Devre Bypass") })
            assertTrue(history.any { it is ChatMessage.Assistant && it.text.contains("işçi görevi tamamladı") })
            assertEquals(WheelGear.GEAR_1_FAST, agent.wheelController.currentGear)
            assertEquals("anthropic/claude-opus-5-5", agent.settings.architectModel)
            assertTrue(agent.settings.isRoleLocked(AgentRole.ARCHITECT))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `l1 l2 mmu evicts old over-1200-char outputs, keeps last 3 turns, and restores losslessly via tool`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val settings = Settings(ctx).apply {
            defaultRepo = "Suarez1907/coder"
            defaultBranch = "ccr-cb1cf617-73w6ci"
            lazyToolSchemas = true
        }
        val reg = ToolRegistry(settings)
        val mmu = NpuVirtualMemoryMmu(
            embedderOverride = { text, _, _ ->
                when {
                    text.contains("Http.kt") || text.contains("pingInterval") -> unitVec(768, 3 to 1.0f)
                    else -> unitVec(768, 25 to 1.0f)
                }
            },
        )
        reg.memoryMmu = mmu

        val oldBigContent = buildString {
            appendLine("// file: app/src/main/java/com/suarez/coder/llm/Http.kt")
            for (line in 1..60) {
                appendLine("val pingIntervalLine$line = \"okHttp pingInterval 20_000L retryOnConnectionFailure=true #$line\"")
            }
        }
        assertTrue(oldBigContent.length > NpuVirtualMemoryMmu.DEFAULT_EVICT_MIN_CHARS)
        val oldSmallContent = "short output <= 1200 chars"
        val recentBigContent = "RECENT TURN FULL L1 OUTPUT " + "x".repeat(1_500)

        val history = mutableListOf<ChatMessage>(
            // Turn 1 (old, big -> should move to L2)
            ChatMessage.User("Http.kt dosyasını oku"),
            ChatMessage.Assistant("", listOf(ToolCall("t1", "github_read_file", JSONObject()))),
            ChatMessage.ToolResult("t1", "github_read_file", oldBigContent),
            // Turn 2 (old, small -> stays in L1)
            ChatMessage.User("Kısa araç çağrısı"),
            ChatMessage.Assistant("", listOf(ToolCall("t2", "github_get_tree", JSONObject()))),
            ChatMessage.ToolResult("t2", "github_get_tree", oldSmallContent),
            // Turn 3 (recent 3 -> stays in L1)
            ChatMessage.User("Tur 3"),
            ChatMessage.Assistant("", listOf(ToolCall("t3", "github_read_file", JSONObject()))),
            ChatMessage.ToolResult("t3", "github_read_file", recentBigContent),
            // Turn 4 (recent 2 -> stays in L1)
            ChatMessage.User("Tur 4"),
            ChatMessage.Assistant("", listOf(ToolCall("t4", "github_read_file", JSONObject()))),
            ChatMessage.ToolResult("t4", "github_read_file", recentBigContent),
            // Turn 5 (recent 1 -> stays in L1)
            ChatMessage.User("Tur 5"),
            ChatMessage.Assistant("", listOf(ToolCall("t5", "github_read_file", JSONObject()))),
            ChatMessage.ToolResult("t5", "github_read_file", recentBigContent),
        )

        val report = mmu.evictEligibleToL2Async(history)
        assertEquals(1, report.pagedCount)
        assertEquals(listOf(1), report.pageIds)
        assertTrue(report.savedChars > 1_000)

        val evictedMsg = history[2] as ChatMessage.ToolResult
        assertTrue(evictedMsg.content.startsWith("[SAYFA #1 | "))
        assertTrue(evictedMsg.content.contains("satır · read_memory_page(1) ile geri getir]"))
        assertTrue("Pointer must fit cleanly under HistoryPruner.OLD_TOOL_RESULT_CHARS", evictedMsg.content.length < 180)

        // Small old output and last 3 turns remain untouched in L1
        assertEquals(oldSmallContent, (history[5] as ChatMessage.ToolResult).content)
        assertEquals(recentBigContent, (history[8] as ChatMessage.ToolResult).content)
        assertEquals(recentBigContent, (history[11] as ChatMessage.ToolResult).content)
        assertEquals(recentBigContent, (history[14] as ChatMessage.ToolResult).content)

        // Second eviction pass is idempotent
        val secondPass = mmu.evictEligibleToL2Async(history)
        assertEquals(0, secondPass.pagedCount)

        // ToolRegistry exposes both tools cleanly (core, read-only, no approval, static AgentPrompts untouched)
        assertTrue(reg.activeSpecs(writer = true).any { it.name == "read_memory_page" })
        assertTrue(reg.activeSpecs(writer = false).any { it.name == "search_memory_pages" })
        assertFalse(reg.needsApproval(ToolCall("r1", "read_memory_page", JSONObject().put("page_id", 1))))
        assertNull(ToolRegistry.accessError("read_memory_page", null, readOnly = true, allowOps = false))
        assertNull(ToolRegistry.architectDenied("search_memory_pages", null))

        // Lossless retrieval via ToolRegistry
        val restored = reg.execute(
            ToolCall("r1", "read_memory_page", JSONObject().put("page_id", 1)),
            readOnly = true,
            role = "architect",
        )
        assertTrue(restored.contains(oldBigContent))

        // Semantic search via ToolRegistry
        val searchOut = reg.execute(
            ToolCall("s1", "search_memory_pages", JSONObject().put("query", "Http.kt pingInterval").put("top_k", 3)),
            readOnly = true,
            role = "agent",
        )
        assertTrue(searchOut.contains("SAYFA #1"))
        assertTrue(searchOut.contains("vektor"))

        // AgentPrompts static prefix remains deterministic & unchanged
        val prompts = AgentPrompts(Agent(settings))
        assertEquals(prompts.header(), prompts.header())
        assertEquals(prompts.agentSystem(), prompts.agentSystem())
    }

    @Test
    fun `three gears map accurately to file scope`() {
        val controller = WheelGearAndThinkingController()

        val g1 = controller.selectGear(WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 1))
        assertEquals(WheelGear.GEAR_1_FAST, g1)
        assertEquals(listOf(WheelNode.WORKER, WheelNode.VERIFIER), g1.activeNodes)

        val g1Two = controller.selectGear(WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 2))
        assertEquals(WheelGear.GEAR_1_FAST, g1Two)

        val g2Three = controller.selectGear(WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 3))
        assertEquals(WheelGear.GEAR_2_BALANCED, g2Three)
        assertEquals(listOf(WheelNode.PLANNER, WheelNode.WORKER, WheelNode.VERIFIER), g2Three.activeNodes)

        val g2Six = controller.selectGear(WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 6))
        assertEquals(WheelGear.GEAR_2_BALANCED, g2Six)

        val g3Seven = controller.selectGear(WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 7))
        assertEquals(WheelGear.GEAR_3_ARCHITECT, g3Seven)
        assertEquals(WheelNode.entries.toList(), g3Seven.activeNodes)
    }

    @Test
    fun `per turn dynamic effort selects low medium high xhigh and clamps carbon and gemini4 rules`() {
        val controller = WheelGearAndThinkingController()

        // 1. Routine read/search (0 errors) -> LOW
        val lowDec = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-neon",
                roleEffortOverride = null,
                manualThinkingOverride = "auto",
                isReadOnlyOrSearch = true,
                touchedFileCount = 0,
            ),
            recordTelemetry = true,
        )
        assertEquals("low", lowDec.wireValue)
        assertEquals(ThinkingEffort.LOW, lowDec.bucket)
        assertFalse(lowDec.allowTemperature)

        // 2. Standard single-file patch -> MEDIUM
        val medDec = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-neon",
                manualThinkingOverride = "auto",
                isReadOnlyOrSearch = false,
                isSingleFilePatch = true,
                touchedFileCount = 1,
            ),
            recordTelemetry = true,
        )
        assertEquals("medium", medDec.wireValue)
        assertEquals(ThinkingEffort.MEDIUM, medDec.bucket)

        // 3. First compile/test/verifier backpressure or multi-file -> HIGH
        val highCompile = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-neon",
                manualThinkingOverride = "auto",
                isFirstCompileOrTestFailure = true,
            ),
            recordTelemetry = true,
        )
        assertEquals("high", highCompile.wireValue)
        assertEquals(ThinkingEffort.HIGH, highCompile.bucket)

        val highBackpressure = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-neon",
                manualThinkingOverride = "auto",
                isVerifierBackpressure = true,
            ),
        )
        assertEquals("high", highBackpressure.wireValue)

        val highMulti = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-neon",
                manualThinkingOverride = "auto",
                touchedFileCount = 3,
            ),
        )
        assertEquals("high", highMulti.wireValue)

        // 4. 2+ repeated errors / architect recovery -> XHIGH on gemini-4-neon
        val xhighNeon = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-neon",
                manualThinkingOverride = "auto",
                repeatedErrorCount = 2,
                isArchitectRecovery = true,
            ),
            recordTelemetry = true,
        )
        assertEquals("xhigh", xhighNeon.wireValue)
        assertEquals(ThinkingEffort.XHIGH, xhighNeon.bucket)
        assertFalse(xhighNeon.clampedForCarbon)

        // 5. gemini-4-carbon MUST clamp XHIGH to HIGH, never MINIMAL, never temperature
        val carbonClamped = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-carbon",
                manualThinkingOverride = "auto",
                repeatedErrorCount = 3,
                isArchitectRecovery = true,
            ),
        )
        assertEquals("high", carbonClamped.wireValue)
        assertEquals(ThinkingEffort.HIGH, carbonClamped.bucket)
        assertTrue(carbonClamped.clampedForCarbon)
        assertFalse(carbonClamped.allowTemperature)

        val gemini4MinClamped = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-argon",
                roleEffortOverride = "minimal",
            ),
        )
        assertEquals("low", gemini4MinClamped.wireValue)
        assertTrue(gemini4MinClamped.clampedMinimalForGemini4)
        assertFalse(gemini4MinClamped.allowTemperature)

        // Verify GeminiClient wire payload obeys Carbon & Gemini 4 rules directly
        val carbonBody = GeminiClient("k", "gemini-4-carbon").requestBodyForTest(
            system = "SYS",
            history = listOf(ChatMessage.User("ping")),
            options = CallOptions(
                thinkingLevel = carbonClamped.wireValue,
                temperature = if (carbonClamped.allowTemperature) 0.7 else null,
            ),
        )
        val genCfg = carbonBody.getJSONObject("generationConfig")
        assertEquals("high", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertFalse(genCfg.has("temperature"))

        // 6. Manual lock (non-auto) is never overridden by dynamic effort
        val lockedRole = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "claude-sonnet-4-6",
                roleEffortOverride = "low",
                repeatedErrorCount = 5,
                isArchitectRecovery = true,
            ),
        )
        assertFalse(lockedRole.isDynamicAuto)
        assertEquals("low", lockedRole.wireValue)
        assertTrue(lockedRole.allowTemperature)

        val counts = controller.effortCounts()
        assertEquals(1, counts.low)
        assertEquals(1, counts.medium)
        assertEquals(1, counts.high)
        assertEquals(1, counts.xHigh)
    }

    @Test
    fun `agent supports all 3 execution modes, preserves red lines, and renders live telemetry in ChatScreen`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val vm = ChatViewModel(ctx)

        // All 3 execution modes keep Agent wheel components consistent without touching locked architect or allowAutoMerge
        vm.settings.architectModel = "anthropic/claude-opus-5-5"
        vm.settings.setRoleBinding(
            AgentRole.ARCHITECT,
            RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-5-5", effortOverride = "high", locked = true),
        )
        for (mode in ExecutionMode.entries) {
            vm.settings.executionMode = mode
            assertEquals(mode, vm.settings.executionMode)
            assertTrue(vm.settings.isRoleLocked(AgentRole.ARCHITECT))
            assertEquals("anthropic/claude-opus-5-5", vm.agent.architectRef().key)
            assertFalse(BotProfile(name = "Test", roleInstruction = "r", allowAutoMerge = true).sanitized().allowAutoMerge)
        }

        // Update telemetry snapshot and verify ChatScreen displays active gear, L2 pages, and effort distribution
        vm.agent.wheelController.selectGear(WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 4))
        vm.agent.wheelController.recordEffort(ThinkingEffort.LOW)
        vm.agent.wheelController.recordEffort(ThinkingEffort.MEDIUM)
        vm.agent.wheelController.recordEffort(ThinkingEffort.HIGH)
        vm.agent.notifyWheelTelemetry()

        compose.setContent {
            CoderTheme("spatial") {
                ChatScreen(vm) {}
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Otonom Sinir Ağı Akışı").assertIsDisplayed()
        compose.onNodeWithText("Vites 2").assertIsDisplayed()
        compose.onNodeWithText("L2 Sayfa: 0").assertIsDisplayed()
        compose.onNodeWithText("LOW:1 MED:1 HIGH:1").assertIsDisplayed()
    }
}
