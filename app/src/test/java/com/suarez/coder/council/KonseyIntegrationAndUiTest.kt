package com.suarez.coder.council

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.LlmResponse
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.llm.Usage
import com.suarez.coder.memory.MemoryRuntime
import com.suarez.coder.memory.SemanticMemoryHub
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.CoderTheme
import com.suarez.coder.ui.HistoryDrawer
import com.suarez.coder.ui.KonseyScreen
import com.suarez.coder.ui.shader.AgslQualityMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class KonseyIntegrationAndUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun testVm(): ChatViewModel {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        return ChatViewModel(ctx).apply {
            settings.themeMode = "spatial"
            settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
            settings.konseyConfigJson = ""
            clearKonseyAgenda()
            resetKonseyConfigAutoSeed()
            refreshSettings()
        }
    }

    @Test
    fun lockedRoleBindingsAreNeverOverwrittenByKonseyConfigChanges() {
        val vm = testVm()
        val lockedArch = RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-4-6", effortOverride = "high", locked = true)
        val lockedImpl = RoleEndpointBinding(Provider.GEMINI, "gemini-3.8-flash", effortOverride = "low", locked = true)
        vm.settings.setRoleBinding(AgentRole.ARCHITECT, lockedArch)
        vm.settings.setRoleBinding(AgentRole.IMPLEMENTER, lockedImpl)

        vm.resetKonseyConfigAutoSeed()
        val custom = vm.konseyConfig.copy(
            chairman = ModelRef(Provider.OPENROUTER, "openai/gpt-5.4"),
            chairmanDisplayName = "gpt-5.4",
        )
        vm.updateKonseyConfig(custom)

        val archAfter = vm.settings.roleBindingFor(AgentRole.ARCHITECT)
        val implAfter = vm.settings.roleBindingFor(AgentRole.IMPLEMENTER)
        assertEquals(lockedArch, archAfter)
        assertEquals(lockedImpl, implAfter)
        assertTrue(vm.settings.isRoleLocked(AgentRole.ARCHITECT))
        assertTrue(vm.settings.isRoleLocked(AgentRole.IMPLEMENTER))
    }

    @Test
    fun endToEndApprovalArchivesToSemanticMemoryAndDispatchesSafeKodcuMission() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val vm = testVm()
        vm.settings.defaultRepo = "Suarez1907/Tessera"
        vm.konseyClientFactoryOverride = CouncilClientFactory { ref ->
            object : LlmClient {
                override val model: String = ref.model
                override suspend fun complete(
                    system: String,
                    history: List<ChatMessage>,
                    tools: List<ToolSpec>,
                    options: CallOptions,
                ): LlmResponse {
                    val prompt = (history.last() as ChatMessage.User).text
                    if (ref.model == vm.konseyConfig.chairman.model && prompt.contains("Konsey Başkanı")) {
                        return LlmResponse(
                            ChatMessage.Assistant(
                                """
                                    ## Nihai Öneri & Gerekçe
                                    SQLite tabanlı kalıcı kuyruk kur.

                                    ## Üye Uzlaşma / İtiraz Özeti
                                    5 üye hemfikir.

                                    ## Açık Sorular / Riskler
                                    - Şema migrasyon testi ekle
                                """.trimIndent(),
                            ),
                            Usage(200, 70),
                        )
                    }
                    if (prompt.contains("FINAL RANKING:")) {
                        return LlmResponse(
                            ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B\n3. Response C\n4. Response D\n5. Response E"),
                            Usage(120, 25),
                        )
                    }
                    return LlmResponse(ChatMessage.Assistant("Üye yanıtı: ${ref.model}"), Usage(100, 30))
                }

                override suspend fun listModels(): List<String> = emptyList()
            }
        }

        vm.sendKonseyMessage("Kalıcı kuyruk mimarisi tasarla")
        val deadline = System.currentTimeMillis() + 5_000L
        while (vm.konseyState.latestVerdict == null && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val verdict = vm.konseyState.latestVerdict
        assertNotNull(verdict)
        assertEquals(ConsensusState.DRAFT_VERDICT, verdict!!.consensusState)
        assertTrue(vm.konseyState.unreadCount > 0)

        // Open clears unread badge
        vm.openKonsey()
        assertEquals(0, vm.konseyState.unreadCount)

        // Approve archives architectural decision to SemanticMemoryHub
        val approved = vm.approveKonseyVerdict(verdict.verdictId)
        assertNotNull(approved)
        assertEquals(ConsensusState.APPROVED, vm.konseyState.latestVerdict?.consensusState)
        Thread.sleep(150)
        val hubHits = MemoryRuntime.semanticMemoryHub(ctx).searchOffline(
            query = "SQLite kuyruk",
            kinds = setOf(SemanticMemoryHub.RecordKind.ARCHITECTURAL_DECISION),
        )
        assertTrue(hubHits.any { it.record.id == "konsey-${verdict.verdictId}" })

        // Dispatch to @kodcu respects allowAutoMerge = false
        val dispatchedDone = CompletableDeferred<String>()
        vm.sendKonseyVerdictToKodcu(verdict.verdictId) { mission ->
            dispatchedDone.complete(mission.missionId)
        }
        val waitDeadline = System.currentTimeMillis() + 5_000L
        while (!dispatchedDone.isCompleted && System.currentTimeMillis() < waitDeadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dispatchedDone.isCompleted)

        val kodcuMission = vm.botQueueStore.get(dispatchedDone.await())
        assertNotNull(kodcuMission)
        val kodcuProfile = vm.botProfileStore.get(kodcuMission!!.botId)!!
        assertEquals("@kodcu", kodcuProfile.handle)
        assertFalse(kodcuProfile.allowAutoMerge)
        assertTrue(kodcuMission.userIdea.contains("allowAutoMerge = false"))
        assertEquals(kodcuMission.missionId, vm.konseyState.latestVerdict?.sentToKodcuMissionId)

        // Store persistence works cleanly
        val reloaded = vm.konseyStore.load()
        assertEquals(verdict.verdictId, reloaded.latestVerdict?.verdictId)
        assertEquals(ConsensusState.APPROVED, reloaded.latestVerdict?.consensusState)
    }

    @Test
    fun pinnedDrawerRowHasNoDeleteButtonAndShowsPreviewAndUnreadBadge() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        KonseyStore(java.io.File(ctx.filesDir, "konsey/session.json")).save(
            KonseyState(
                agendaId = "ag-drawer",
                topic = "Önbellek tasarımı",
                phase = KonseyPhase.IDLE,
                unreadCount = 3,
            ),
        )
        val vmWithUnread = ChatViewModel(ctx).apply {
            settings.themeMode = "spatial"
            settings.konseyConfigJson = ""
            resetKonseyConfigAutoSeed()
        }
        val waitUntil = System.currentTimeMillis() + 5_000L
        while (vmWithUnread.konseyState.unreadCount == 0 && System.currentTimeMillis() < waitUntil) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, vmWithUnread.konseyState.unreadCount)

        compose.setContent {
            CoderTheme("spatial") {
                HistoryDrawer(
                    vm = vmWithUnread,
                    onOpen = {},
                    onNewChat = {},
                    onDashboard = {},
                    onOpenKonsey = { vmWithUnread.openKonsey() },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("pinned_konsey_row").assertIsDisplayed()
        compose.onNodeWithText("Konsey").assertIsDisplayed()
        compose.onNodeWithText("Sabit").assertIsDisplayed()
        compose.onNode(hasText("5 üye hazır · Başkan:", substring = true)).assertIsDisplayed()
        compose.onNodeWithTag("konsey_unread_badge", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("3", useUnmergedTree = true).assertIsDisplayed()

        // Must NOT have a delete button inside the pinned Konsey row
        assertFalse(
            hasAnyDescendant(hasContentDescription("Sil"))
                .matches(compose.onNodeWithTag("pinned_konsey_row").fetchSemanticsNode()),
        )

        compose.onNodeWithTag("pinned_konsey_row").performClick()
        compose.waitForIdle()
        assertTrue(vmWithUnread.konseyOpen)
        assertEquals(0, vmWithUnread.konseyState.unreadCount)
    }

    @Test
    fun konseyScreenKeepsComposerUnlockedDuringDebateAndTransitionsVerdictConsensusUi() {
        val vm = testVm()
        val pauseLatch = CompletableDeferred<Unit>()
        val firstSpeakerStarted = CompletableDeferred<Unit>()

        vm.konseyClientFactoryOverride = CouncilClientFactory { ref ->
            object : LlmClient {
                override val model: String = ref.model
                override suspend fun complete(
                    system: String,
                    history: List<ChatMessage>,
                    tools: List<ToolSpec>,
                    options: CallOptions,
                ): LlmResponse {
                    val prompt = (history.last() as ChatMessage.User).text
                    if (ref.model == "global.amazon.ergo-1.0" && prompt.contains("TUR 1")) {
                        firstSpeakerStarted.complete(Unit)
                        pauseLatch.await()
                    }
                    if (ref.model == vm.konseyConfig.chairman.model && prompt.contains("Konsey Başkanı")) {
                        return LlmResponse(
                            ChatMessage.Assistant(
                                "## Nihai Öneri & Gerekçe\nKarar hazır.\n\n## Üye Uzlaşma / İtiraz Özeti\nTam uyum.\n\n## Açık Sorular / Riskler\n- Risk yok",
                            ),
                            Usage(150, 50),
                        )
                    }
                    if (prompt.contains("FINAL RANKING:")) {
                        return LlmResponse(
                            ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B"),
                            Usage(80, 20),
                        )
                    }
                    return LlmResponse(ChatMessage.Assistant("Görüş: ${ref.model}"), Usage(70, 25))
                }

                override suspend fun listModels(): List<String> = emptyList()
            }
        }

        vm.openKonsey()
        vm.sendKonseyMessage("Yeni mimari önerisi")
        runBlocking { firstSpeakerStarted.await() }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        compose.setContent {
            CoderTheme("spatial") {
                KonseyScreen(vm = vm, onBack = {})
            }
        }
        compose.waitForIdle()

        // Header, always-unlocked composer, live speaking text, and "Başkan Karar Versin" chip
        compose.onNodeWithText("Konsey · 5 Üye").assertIsDisplayed()
        compose.onNodeWithTag("konsey_input_field").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("konsey_live_status_text").assertIsDisplayed()
        compose.onNodeWithTag("konsey_chairman_now_chip").assertIsDisplayed()

        // Tap "Başkan Karar Versin" and release latch -> reaches Chairman Decision Card
        compose.onNodeWithTag("konsey_chairman_now_chip").performClick()
        pauseLatch.complete(Unit)

        val deadline = System.currentTimeMillis() + 5_000L
        while (vm.konseyState.latestVerdict == null && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()

        compose.onNodeWithTag("konsey_verdict_card").assertIsDisplayed()
        compose.onNodeWithTag("konsey_cost_chip").assertIsDisplayed()
        compose.onNodeWithTag("konsey_approve_button").assertIsDisplayed().performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()

        compose.onNodeWithTag("konsey_approved_badge").assertIsDisplayed()
        compose.onNodeWithTag("konsey_revise_button").assertIsDisplayed()
        compose.onNodeWithTag("konsey_send_kodcu_button").assertIsDisplayed()
    }
}
