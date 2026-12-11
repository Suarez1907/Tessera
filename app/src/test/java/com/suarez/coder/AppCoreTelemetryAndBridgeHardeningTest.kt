package com.suarez.coder

import com.suarez.coder.ui.send
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionReport
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.FreeModelRateLimiter
import com.suarez.coder.bots.MissionChat
import com.suarez.coder.data.Provider
import com.suarez.coder.data.SessionStore
import com.suarez.coder.data.Settings
import com.suarez.coder.evolution.AdaptiveRouting
import com.suarez.coder.evolution.AdaptiveRoutingStore
import com.suarez.coder.evolution.CostToGreenScorer
import com.suarez.coder.evolution.EvolutionProposalStore
import com.suarez.coder.evolution.RuleSource
import com.suarez.coder.evolution.ScopedRuleStore
import com.suarez.coder.evolution.SessionTrace
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.notifications.CoderMissionService
import com.suarez.coder.ui.ChatViewModel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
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
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppCoreTelemetryAndBridgeHardeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val servers = ArrayList<MockWebServer>()

    @After
    fun tearDown() {
        ChatViewModel.testPersistentRunnerFactoryOverride = null
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
    }

    private fun app(): Application = ApplicationProvider.getApplicationContext()

    private fun pump(stopWhen: () -> Boolean) {
        var ticks = 0
        while (!stopWhen() && ticks++ < 400) {
            Thread.sleep(10)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun fix1_chatViewModelUpdatesVpsUsageRecordInPlaceToFinalCumulativeTelemetry() {
        val app = app()
        val server =
            MockWebServer().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val p = request.path.orEmpty()
                            return when {
                                p == "/health" -> {
                                    MockResponse().setResponseCode(200).setBody("""{"ok":true,"persistent_runner":true}""")
                                }

                                p.startsWith("/v1/events") -> {
                                    MockResponse().setResponseCode(200).setBody("""{"events":[]}""")
                                }

                                p == "/v2/jobs" && request.method == "POST" -> {
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody(
                                            JSONObject()
                                                .put(
                                                    "jobId",
                                                    "job-live-tel-1",
                                                ).put("status", "queued")
                                                .put("branch", "fix/tel")
                                                .toString(),
                                        )
                                }

                                p == "/v2/jobs/job-live-tel-1/events" -> {
                                    val t1 =
                                        JSONObject()
                                            .put("type", "telemetry")
                                            .put("durationMs", 12_000L)
                                            .put("inputTokens", 12_000L)
                                            .put("outputTokens", 400L)
                                            .put("cachedTokens", 6_000L)
                                            .put("estimatedUsd", 0.029)
                                            .put("model", "moonshotai/kimi-k3.1-pro")
                                    val t2 =
                                        JSONObject()
                                            .put("type", "telemetry")
                                            .put("durationMs", 65_000L)
                                            .put("inputTokens", 120_000L)
                                            .put("outputTokens", 4_500L)
                                            .put("cachedTokens", 80_000L)
                                            .put("estimatedUsd", 0.185)
                                            .put("model", "moonshotai/kimi-k3.1-pro")
                                    val done =
                                        JSONObject()
                                            .put("type", "completed")
                                            .put("terminal", true)
                                            .put("durationMs", 180_000L)
                                            .put("inputTokens", 540_000L)
                                            .put("outputTokens", 18_000L)
                                            .put("cachedTokens", 400_000L)
                                            .put("estimatedUsd", 0.840)
                                            .put("model", "moonshotai/kimi-k3.1-pro")
                                            .put("summary", "Teslimat tamamlandı")
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setHeader("Content-Type", "text/event-stream")
                                        .setBody(
                                            "id: 1\nevent: telemetry\ndata: $t1\n\n" +
                                                "id: 2\nevent: telemetry\ndata: $t2\n\n" +
                                                "id: 3\nevent: completed\ndata: $done\n\n",
                                        )
                                }

                                else -> {
                                    MockResponse().setResponseCode(404).setBody("{}")
                                }
                            }
                        }
                    }
                start()
            }
        servers += server
        ChatViewModel.testPersistentRunnerFactoryOverride = { baseUrl, token ->
            PersistentVpsRunnerClient(baseUrl, token, http = OkHttpClient(), maxReconnectAttempts = 1, reconnectBackoffMs = 5L)
        }

        val vm =
            ChatViewModel(app).apply {
                settings.executionMode = ExecutionMode.VPS_PERSISTENT
                settings.sandboxUrl = server.url("/").toString().trimEnd('/')
                settings.sandboxToken = "tok-live-tel"
                settings.provider = Provider.AZURE_AI
                settings.azureAiKey = "test-azure-key"
                settings.azureAiBaseUrl = "https://example.services.ai.azure.com"
                settings.azureAiModel = "Kimi-K3.1-Pro"
                settings.defaultRepo = "Suarez1907/Tessera"
                settings.defaultBranch = "main"
                settings.tier0Classify = false
                settings.tier0Redact = false
                settings.specApproval = false
                settings.smartRouting = false
                settings.architectMode = false
                settings.pipelining = false
                settings.quickCheck = false
                settings.useDecision1 = false
                settings.modelPresetsEnabled = false
                settings.contextualRouting = false
                settings.similarTasks = false
                settings.docsLookup = false
                settings.repoMapForArchitect = false
                messages.clear()
                refreshSettings()
            }

        vm.send("Uzun VPS görevi maliyeti canlı güncelle")
        pump { !vm.running && vm.messages.any { it is ChatMessage.Assistant } }

        assertFalse(vm.running)
        val vpsRecords = vm.messages.filterIsInstance<ChatMessage.UsageRecord>().filter { it.role == "vps" }
        assertEquals("Multi-event stream must update single UsageRecord in-place", 1, vpsRecords.size)
        val finalRec = vpsRecords.single()
        assertEquals(540_000L, finalRec.usage.input)
        assertEquals(18_000L, finalRec.usage.output)
        assertEquals(400_000L, finalRec.usage.cached)
        assertEquals(0.840, finalRec.actualUsd ?: 0.0, 1e-6)
        assertEquals(0.840, vm.agent.sessionCost(vm.messages.toList()), 1e-6)
    }

    @Test
    fun fix3_agentBotWorkerHoldsAndStopsCoderMissionServiceDuringVpsPersistentRun() =
        runBlocking {
            val app = app()
            val shadowApp = Shadows.shadowOf(app)
            shadowApp.clearStartedServices()

            val server =
                MockWebServer().apply {
                    dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                val p = request.path.orEmpty()
                                return when {
                                    p == "/health" -> {
                                        MockResponse()
                                            .setResponseCode(
                                                200,
                                            ).setBody("""{"ok":true,"persistent_runner":true,"mode":"vps_persistent"}""")
                                    }

                                    p == "/v2/jobs/health" -> {
                                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"installedTools":[]}""")
                                    }

                                    p == "/v2/jobs" && request.method == "POST" -> {
                                        MockResponse()
                                            .setResponseCode(200)
                                            .setBody(
                                                JSONObject()
                                                    .put(
                                                        "jobId",
                                                        "job-bot-fg-1",
                                                    ).put("status", "queued")
                                                    .put("branch", "feat/bot-fg")
                                                    .toString(),
                                            )
                                    }

                                    p == "/v2/jobs/job-bot-fg-1/events" -> {
                                        val done =
                                            JSONObject()
                                                .put("type", "completed")
                                                .put("terminal", true)
                                                .put("summary", "Bot VPS işi bitti")
                                                .put("inputTokens", 10_000L)
                                                .put("outputTokens", 1_000L)
                                                .put("cachedTokens", 5_000L)
                                                .put("estimatedUsd", 0.05)
                                        MockResponse()
                                            .setResponseCode(200)
                                            .setHeader("Content-Type", "text/event-stream")
                                            .setBody("id: 1\nevent: completed\ndata: $done\n\n")
                                    }

                                    else -> {
                                        MockResponse().setResponseCode(404).setBody("{}")
                                    }
                                }
                            }
                        }
                    start()
                }
            servers += server

            Settings(app).apply {
                sandboxUrl = server.url("/").toString().trimEnd('/')
                sandboxToken = "tok-bot-fg"
                geminiKey = "test-gem-key"
                defaultRepo = "Suarez1907/Tessera"
                executionMode = ExecutionMode.VPS_PERSISTENT
            }

            val coder = BotProfileStore.defaultTemplates().first { it.handle == "@kodcu" }
            val mission = BotMission(botId = coder.id, userIdea = "Foreground hold test", repo = "Suarez1907/Tessera")
            val chat =
                MissionChat(
                    linkedChatId = mission.linkedChatId,
                    repo = "Suarez1907/Tessera",
                    sessionStore = SessionStore(File(app.filesDir, "sessions")),
                    seed = emptyList(),
                )

            val worker =
                com.suarez.coder.bots.AgentBotWorker(
                    context = app,
                    rateLimiter = FreeModelRateLimiter(),
                    vpsClientFactory = { baseUrl, token ->
                        PersistentVpsRunnerClient(baseUrl, token, http = OkHttpClient(), maxReconnectAttempts = 1, reconnectBackoffMs = 5L)
                    },
                )

            worker.run(mission, coder, chat)

            val startedIntent = shadowApp.nextStartedService
            assertNotNull("CoderMissionService must be started during VPS Persistent bot run", startedIntent)
            assertEquals(CoderMissionService::class.java.name, startedIntent!!.component?.className)
            assertTrue(startedIntent.getStringExtra("stage").orEmpty().contains("VPS Persistent"))

            val stoppedIntent = shadowApp.nextStoppedService
            assertNotNull("CoderMissionService must be stopped in finally", stoppedIntent)
            assertEquals(CoderMissionService::class.java.name, stoppedIntent!!.component?.className)
        }

    @Test
    fun fix4_botMissionReportAndOpenedEvolutionPrRejectJsonNullAndLiteralNullStrings() {
        val reportWithNulls =
            BotMissionReport.fromJson(
                JSONObject()
                    .put("summary", "Completed cleanly")
                    .put("prUrl", JSONObject.NULL)
                    .put("artifactInfo", "null"),
            )
        assertNull(reportWithNulls.prUrl)
        assertNull(reportWithNulls.artifactInfo)

        val reportWithBlankAndUpperNull =
            BotMissionReport.fromJson(
                JSONObject()
                    .put("summary", "Completed")
                    .put("prUrl", " NULL ")
                    .put("artifactInfo", JSONObject.NULL),
            )
        assertNull(reportWithBlankAndUpperNull.prUrl)
        assertNull(reportWithBlankAndUpperNull.artifactInfo)

        val reportWithRealPr =
            BotMissionReport.fromJson(
                JSONObject()
                    .put("summary", "Done")
                    .put("prUrl", "https://github.com/Suarez1907/Tessera/pull/123"),
            )
        assertEquals("https://github.com/Suarez1907/Tessera/pull/123", reportWithRealPr.prUrl)

        val jsonNullPr =
            JSONObject()
                .put("proposalId", "p1")
                .put("prNumber", 42)
                .put("prUrl", JSONObject.NULL)
        assertNull(EvolutionProposalStore.OpenedEvolutionPr.fromJson(jsonNullPr))

        val literalNullPr =
            JSONObject()
                .put("proposalId", "p2")
                .put("prNumber", 42)
                .put("prUrl", "null")
        assertNull(EvolutionProposalStore.OpenedEvolutionPr.fromJson(literalNullPr))
    }

    @Test
    fun fix8_scopedRuleStoreAndAdaptiveRoutingStorePersistAtomicallyWithoutTmpLeftovers() {
        val dir = tmp.newFolder("atomic-stores")

        val rulesFile = File(dir, "rules.json")
        val rulesStore = ScopedRuleStore(rulesFile)
        val added =
            rulesStore.add(
                repo = "Suarez1907/Tessera",
                scopeGlobs = listOf("app/src/**/*.kt"),
                ruleText = "Always flush telemetry atomically on terminal outcomes",
                source = RuleSource.CI_VERIFIED,
                createdAt = 1_000L,
            )
        assertNotNull(added)
        rulesStore.selectForTurn("Suarez1907/Tessera", listOf("app/src/Main.kt"), now = 2_000L)

        val reloadedRules = ScopedRuleStore(rulesFile).all()
        assertEquals(1, reloadedRules.size)
        assertEquals(added!!.id, reloadedRules.single().id)
        assertEquals(1, reloadedRules.single().hitCount)

        val routingFile = File(dir, "routing.json")
        val statsFile = File(dir, "routing-stats.json")
        val routingStore = AdaptiveRoutingStore(routingFile, statsFile, CostToGreenScorer(File(dir, "ctg.json")))
        routingStore.save(AdaptiveRouting(complexityThreshold = 1.85))
        routingStore.record(
            SessionTrace(
                id = "tr-1",
                sessionId = "s-1",
                repo = "Suarez1907/Tessera",
                at = 5_000L,
                request = "fix telemetry",
                modelsUsed = listOf("moonshotai/kimi-k3.1-pro"),
                turnCount = 3,
                cacheHitPercent = 70,
                totalCostUsd = 0.42,
                diffErrorCount = 0,
                diffErrorSamples = emptyList(),
                ciFailureCount = 0,
                ciSignatures = emptyList(),
                escalations = emptyList(),
                routing = "COMPLEX",
                upgradedToArchitect = false,
                stopped = false,
            ),
        )

        val reloadedRoutingStore = AdaptiveRoutingStore(routingFile, statsFile)
        assertEquals(1.85, reloadedRoutingStore.current().complexityThreshold, 1e-6)
        val stat = reloadedRoutingStore.stats()["COMPLEX|moonshotai/kimi-k3.1-pro"]
        assertNotNull(stat)
        assertEquals(1, stat!!.runs)
        assertEquals(1, stat.successes)

        val leftoverTmps = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("No .tmp files should remain after atomic writes: $leftoverTmps", leftoverTmps.isEmpty())
    }
}
