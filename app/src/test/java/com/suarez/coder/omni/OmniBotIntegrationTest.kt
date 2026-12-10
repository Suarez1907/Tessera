package com.suarez.coder.omni

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.bots.BotMentionRouter
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotPolicyGateway
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotRunnerPool
import com.suarez.coder.bots.BotVpsJobPlanner
import com.suarez.coder.bots.OmniBotDispatcher
import com.suarez.coder.bots.OmniBotProfile
import com.suarez.coder.bots.ResearcherBotProfile
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.SessionStore
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.ui.BotsScreen
import com.suarez.coder.ui.ChatScreen
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.CoderTheme
import com.suarez.coder.ui.shader.AgslQualityMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class OmniBotIntegrationTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private fun testSettings(ctx: Application): Settings =
        Settings(ctx).apply {
            themeMode = "spatial"
            agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
            executionMode = ExecutionMode.ZERO_VPS_ACTIONS
            sandboxUrl = ""
            provider = Provider.OPENROUTER
            openrouterKey = "test-or-key"
            openrouterModel = "google/gemma-3-27b-it:free"
            freeOnlyMode = true
            defaultRepo = "Suarez1907/Tessera"
            defaultBranch = "main"
            architectMode = false
            smartRouting = false
            tier0Classify = false
            specApproval = false
            omniRouterEnabled = false
        }

    @Test
    fun omniBotIsRegisteredAlongsideExistingBotsAndMentionRouterResolvesHandles() {
        val store = BotProfileStore(File(tempFolder.root, "bot_profiles.json"))
        val bots = store.all()

        assertTrue(bots.any { it.id == OmniBotProfile.BOT_ID && it.handle == "@tessera" })
        assertTrue(bots.any { it.handle == "@kodcu" })
        assertTrue(bots.any { it.id == ResearcherBotProfile.BOT_ID && it.readOnly })
        assertTrue(bots.any { it.handle == "@evrim" })
        assertTrue(bots.any { it.handle == "@ci" })
        assertTrue(bots.any { it.handle == "@testci" })

        val omniMatch = BotMentionRouter.resolve("@tessera ChatScreen.kt düzelt", bots)
        assertNotNull(omniMatch)
        assertEquals(OmniBotProfile.BOT_ID, omniMatch!!.bot.id)
        assertEquals("ChatScreen.kt düzelt", omniMatch.cleanPrompt)

        val kodcuMatch = BotMentionRouter.resolve("@kodcu yeni buton ekle", bots)
        assertEquals("template-feature-builder", kodcuMatch!!.bot.id)

        val researcherMatch = BotMentionRouter.resolve("@arastirmaci son 30 günün Android AGSL yenilikleri", bots)
        assertEquals(ResearcherBotProfile.BOT_ID, researcherMatch!!.bot.id)
    }

    @Test
    fun researchReadOnlyCapabilityEnforcesResearcherBotAndBlocksAllWriteTools() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val settings = testSettings(ctx)
        val bots = BotProfileStore(File(tempFolder.root, "bots.json")).all()

        val dispatch =
            OmniBotDispatcher.route(
                prompt = "@tessera Son 30 günün AGSL literatürünü araştır, kod değiştirme",
                settings = settings,
                bots = bots,
                repo = "Suarez1907/Tessera",
            )
        assertEquals(OmniCapability.RESEARCH_READ_ONLY, dispatch.decision.primaryCapability)
        assertTrue(dispatch.effectiveReadOnly)
        assertFalse(dispatch.useVpsAllowed)
        assertFalse(dispatch.allowAutoMerge)

        val roBot = dispatch.targetBot!!
        assertEquals(ResearcherBotProfile.BOT_ID, roBot.id)
        assertTrue(roBot.readOnly)
        assertFalse(roBot.enableShellTool)
        assertFalse(roBot.preferVpsPersistent)
        assertFalse(roBot.allowAutoMerge)

        val mission =
            BotMission(
                botId = roBot.id,
                userIdea = dispatch.cleanPrompt,
                repo = "Suarez1907/Tessera",
                branchName = "research/test",
            )
        assertFalse(
            BotPolicyGateway
                .evaluate(
                    roBot,
                    mission,
                    BotPolicyGateway.BotAction.InvokeTool("run_shell", isShellWrite = true),
                ).allowed,
        )
        assertFalse(
            BotPolicyGateway
                .evaluate(
                    roBot,
                    mission,
                    BotPolicyGateway.BotAction.InvokeTool("github_write_files"),
                ).allowed,
        )
        assertFalse(
            BotPolicyGateway
                .evaluate(
                    roBot,
                    mission,
                    BotPolicyGateway.BotAction.OpenPullRequest("research/test"),
                ).allowed,
        )
        assertTrue(
            BotPolicyGateway
                .evaluate(
                    roBot,
                    mission,
                    BotPolicyGateway.BotAction.InvokeTool("web_search"),
                ).allowed,
        )

        val vpsPlan =
            BotVpsJobPlanner.plan(
                profile = roBot,
                mission = mission,
                vpsUrl = "https://vps.example.com",
                baseBranch = "main",
                worker = PersistentVpsRunnerClient.ModelBindingPayload("implementer", "OPENROUTER", "m", "", "", locked = false),
                architect =
                    PersistentVpsRunnerClient.ModelBindingPayload(
                        "architect",
                        "ANTHROPIC",
                        "claude-opus-4-6",
                        "",
                        "",
                        locked = true,
                    ),
            )
        assertFalse(vpsPlan.useVps)
        assertNull(vpsPlan.request)

        val agent = Agent(settings, tempFolder.root)
        OmniBotDispatcher.enforceReadOnlyOnAgent(agent, roBot)
        assertTrue(agent.forcedReadOnly)
        assertNotNull(
            agent.tools.github.writeGuard
                ?.invoke("Suarez1907/Tessera", "feat/x"),
        )
    }

    @Test
    fun lockedRoleBindingsAndBotLocksAreNeverOverwrittenAcrossAllCapabilities() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val settings =
            testSettings(ctx).apply {
                freeOnlyMode = false
                anthropicKey = "ant-key"
                qwenKey = "qwen-key"
                setRoleBinding(
                    AgentRole.ARCHITECT,
                    RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-4-6", locked = true),
                )
                setRoleBinding(
                    AgentRole.IMPLEMENTER,
                    RoleEndpointBinding(Provider.QWEN, "qwen3-coder-plus", locked = true),
                )
            }
        val bots =
            BotProfileStore(File(tempFolder.root, "bots_locked.json")).all().map { bot ->
                if (bot.handle == "@kodcu") {
                    bot.copy(
                        endpointBinding = RoleEndpointBinding(Provider.ANTHROPIC, "claude-sonnet-4-6", locked = true),
                    )
                } else {
                    bot
                }
            }

        val prompts =
            listOf(
                "ChatScreen.kt içinde düzeltme yap ve PR aç",
                "Son 30 günün Android gelişmelerini araştır",
                "Playwright ile web UI test et",
                "Bu diff'i eleştirel incele",
                "Konsey bu konuyu tartışsın",
                "Merhaba",
            )
        prompts.forEach { p ->
            val dispatch = OmniBotDispatcher.route(p, settings, bots, repo = "Suarez1907/Tessera")
            assertFalse(dispatch.allowAutoMerge)
            assertEquals("claude-opus-4-6", settings.roleBindingFor(AgentRole.ARCHITECT)?.modelId)
            assertTrue(settings.isRoleLocked(AgentRole.ARCHITECT))
            assertEquals("qwen3-coder-plus", settings.roleBindingFor(AgentRole.IMPLEMENTER)?.modelId)
            assertTrue(settings.isRoleLocked(AgentRole.IMPLEMENTER))
            if (dispatch.decision.suggestedBotId == "template-feature-builder") {
                assertEquals("claude-sonnet-4-6", dispatch.resolvedEndpoint?.ref?.model)
                assertTrue(dispatch.resolvedEndpoint?.locked == true)
            }
        }
    }

    @Test
    fun poolDispatchMentionRoutesOmniToSpecialistBotWithAppendOnlyRouteInfo() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val settings = testSettings(ctx)
        val dir = tempFolder.newFolder("pool_omni")
        val profiles = BotProfileStore(File(dir, "bot_profiles.json"))
        val queue = BotQueueStore(File(dir, "bot_queue.json"))
        val sessions = SessionStore(File(dir, "chats"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val pool =
                BotRunnerPool(
                    scope = scope,
                    queueStore = queue,
                    profileStore = profiles,
                    sessionStore = sessions,
                    settings = settings,
                    worker = { _, _, _ -> },
                )
            val result = pool.dispatchMention("@tessera Son 30 günün Kotlin yeniliklerini araştır, salt-okunur")
            assertNotNull(result)
            val (match, mission) = result!!
            assertEquals(ResearcherBotProfile.BOT_ID, match.bot.id)
            assertTrue(match.bot.readOnly)
            assertFalse(match.bot.allowAutoMerge)
            assertEquals(ResearcherBotProfile.BOT_ID, mission.botId)

            // dispatchMention kicks an async drain on Dispatchers.IO; wait for the
            // mission worker to finish before cancelling the scope, otherwise a
            // late IO failure surfaces as UncaughtExceptionsBeforeTest on CI.
            runBlocking {
                withTimeoutOrNull(10_000) {
                    while (pool.activeCount() > 0) {
                        Thread.sleep(20)
                    }
                }
            }

            val loaded = sessions.load(mission.linkedChatId)
            val routeMsg = loaded.filterIsInstance<ChatMessage.RouteInfo>().firstOrNull()
            assertNotNull(routeMsg)
            assertEquals(OmniCapability.RESEARCH_READ_ONLY.name, routeMsg!!.omniCapability)
            assertTrue(routeMsg.omniReadOnly)
        } finally {
            scope.cancel()
            runBlocking { scope.coroutineContext[Job]?.join() }
        }
    }

    @Test
    fun omniRouteInfoIsAppendOnlyAndPreservesDeterministicPromptPrefix() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val settings = testSettings(ctx)
        val agent = Agent(settings, tempFolder.root)
        val sysTurn1 = agent.agentSystem()
        val qTurn1 = agent.questionSystem()

        val client =
            OpenAiCompatClient(
                name = "OpenRouter",
                baseUrl = "https://openrouter.ai/api/v1",
                apiKey = "test",
                model = "anthropic/claude-sonnet-4.5",
                openRouter = true,
                cacheControl = true,
            )
        val baseHistory =
            listOf(
                ChatMessage.User("İlk görev"),
                ChatMessage.Assistant("İlk yanıt"),
            )
        val beforeMessages = client.messagesForTest(sysTurn1, baseHistory).toString()

        val bots = BotProfileStore(File(tempFolder.root, "bots_prefix.json")).all()
        val dispatch = OmniBotDispatcher.route("@kodcu ChatScreen.kt düzelt", settings, bots)
        val extendedHistory =
            baseHistory +
                listOf(
                    ChatMessage.User("ChatScreen.kt düzelt"),
                    dispatch.routeInfo,
                )
        val afterJson = client.messagesForTest(agent.agentSystem(), extendedHistory)

        // System prompt and prior prefix messages stay byte-identical; RouteInfo never leaks into model payload.
        assertEquals(sysTurn1, agent.agentSystem())
        assertEquals(qTurn1, agent.questionSystem())
        val beforeArr = org.json.JSONArray(beforeMessages)
        assertEquals(beforeArr.getJSONObject(0).toString(), afterJson.getJSONObject(0).toString())
        assertEquals(beforeArr.getJSONObject(1).toString(), afterJson.getJSONObject(1).toString())
        assertEquals(beforeArr.getJSONObject(2).toString(), afterJson.getJSONObject(2).toString())
        assertFalse(afterJson.toString().contains("Omni →"))
    }

    @Test
    fun chatScreenRendersCompactOmniRoutingChipOnRoutedTurnAndBotsScreenShowsTessera() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val vm =
            ChatViewModel(ctx).apply {
                settings.themeMode = "spatial"
                settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
                settings.executionMode = ExecutionMode.ZERO_VPS_ACTIONS
                settings.sandboxUrl = ""
                settings.provider = Provider.OPENROUTER
                settings.openrouterKey = "test-or"
                settings.openrouterModel = "google/gemma-3-27b-it:free"
                settings.freeOnlyMode = true
                settings.defaultRepo = "Suarez1907/Tessera"
                refreshSettings()
                messages.clear()
            }

        val bots = vm.botProfileStore.all()
        val dispatch = OmniBotDispatcher.route("@kodcu ChatScreen.kt padding hatasını düzelt ve PR aç", vm.settings, bots)
        vm.messages.add(ChatMessage.User("ChatScreen.kt padding hatasını düzelt ve PR aç"))
        vm.messages.add(dispatch.routeInfo)
        vm.messages.add(ChatMessage.Assistant("Düzenleme tamamlandı."))

        compose.setContent {
            CoderTheme("spatial") {
                ChatScreen(vm = vm, onOpenSettings = {})
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        compose.waitForIdle()

        compose.onNodeWithTag("omni_routing_chip").assertIsDisplayed()
        compose.onNodeWithTag("omni_routing_chip").assertTextContains("Omni → Kodcu", substring = true)
        compose.onNodeWithTag("omni_mode_toggle").assertIsDisplayed()

        // Tapping chip expands the rationale detail without disturbing chat flow.
        compose.onNodeWithTag("omni_routing_chip").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("allowAutoMerge=false", substring = true).assertIsDisplayed()
    }

    @Test
    fun chatScreenOmitsOmniRoutingChipOnNonRoutedTurns() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val vm =
            ChatViewModel(ctx).apply {
                settings.themeMode = "spatial"
                settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
                settings.omniRouterEnabled = false
                refreshSettings()
                messages.clear()
            }
        vm.messages.add(ChatMessage.User("Sadece normal sohbet"))
        vm.messages.add(ChatMessage.Assistant("Merhaba, yardımcı olayım."))

        compose.setContent {
            CoderTheme("spatial") {
                ChatScreen(vm = vm, onOpenSettings = {})
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        compose.waitForIdle()

        compose.onNodeWithTag("omni_routing_chip").assertDoesNotExist()
    }

    @Test
    fun botsScreenListsUnifiedTesseraOmniBotAlongsideExistingBots() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val vm =
            ChatViewModel(ctx).apply {
                settings.themeMode = "spatial"
                settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
                refreshSettings()
            }
        assertTrue(vm.botProfileStore.all().any { it.id == OmniBotProfile.BOT_ID })

        compose.setContent {
            CoderTheme("spatial") {
                BotsScreen(vm = vm, onOpenChatSession = {}, onOpenSettings = {})
            }
        }
        var ticks = 0
        while (ticks++ < 80) {
            Thread.sleep(25)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            compose.waitForIdle()
            if (compose
                    .onAllNodesWithText("Bot Profilleri (", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            ) {
                break
            }
        }

        compose.onNodeWithTag("bots_lazy_list").performScrollToKey("bot-${OmniBotProfile.BOT_ID}")
        compose.waitForIdle()
        compose.onAllNodesWithText("Tessera Omni-Bot", substring = true).onFirst().assertIsDisplayed()
        compose.onAllNodesWithText("@tessera", substring = false).onFirst().assertIsDisplayed()
        compose.onNodeWithTag("omni_open_chat_button").assertIsDisplayed()
        compose.onNodeWithText("Omni Router", substring = true).assertIsDisplayed()

        compose.onNodeWithTag("bots_lazy_list").performScrollToKey("bot-template-feature-builder")
        compose.waitForIdle()
        compose.onAllNodesWithText("Feature Builder Bot", substring = true).onFirst().assertIsDisplayed()
    }
}
