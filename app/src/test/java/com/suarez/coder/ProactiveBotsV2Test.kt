package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import androidx.work.NetworkType
import com.suarez.coder.bots.AttentionTriageFilter
import com.suarez.coder.bots.BoardTask
import com.suarez.coder.bots.BoardTaskStatus
import com.suarez.coder.bots.BotEventTrigger
import com.suarez.coder.bots.BotMentionRouter
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionReport
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotPlaybookStore
import com.suarez.coder.bots.BotPolicyGateway
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotSupervisorEngine
import com.suarez.coder.bots.BotWalletGuard
import com.suarez.coder.bots.DurableMailbox
import com.suarez.coder.bots.OngoingDotJob
import com.suarez.coder.bots.OngoingDotScheduler
import com.suarez.coder.bots.OngoingDotStore
import com.suarez.coder.bots.ProactiveBriefingEngine
import com.suarez.coder.bots.ResearchReport
import com.suarez.coder.bots.ResearchReportStore
import com.suarez.coder.bots.ResearchSkillIndexEntry
import com.suarez.coder.bots.ResearchSkillLoader
import com.suarez.coder.bots.ResearcherBotProfile
import com.suarez.coder.bots.WorkerModelPolicy
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProactiveBotsV2Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun botWalletGuardEnforcesDailyCapsResetsOnNewDayAndDropsInlineApprovalCard() {
        val dir = tempFolder.newFolder("wallet")
        var day = "2026-12-01"
        val profileStore = BotProfileStore(File(dir, "profiles.json"))
        val queueStore = BotQueueStore(File(dir, "queue.json"))
        val mailbox = DurableMailbox(File(dir, "mailbox.jsonl"))
        val guard = BotWalletGuard(
            file = File(dir, "wallets.json"),
            profileStore = profileStore,
            dayKeyProvider = { day },
        )

        val bot = profileStore.save(
            BotProfile(
                id = "bot-kodcu",
                name = "Kodcu",
                handle = "@kodcu",
                roleInstruction = "Kod yaz",
                workerModelPolicy = WorkerModelPolicy.BALANCED,
                dailyUsdCap = 1.00,
                dailyTokenCap = 10_000L,
            ),
        )
        val mission = queueStore.enqueue(BotMission(botId = bot.id, userIdea = "Özellik ekle"))

        assertTrue(guard.check(bot).allowed)
        guard.recordSpend(bot, tokens = 4_000L, usd = 0.60)
        assertTrue(guard.check(bot).allowed)

        // Exceeds daily USD cap
        guard.recordSpend(bot, tokens = 1_000L, usd = 0.45)
        val exceeded = guard.check(bot)
        assertFalse(exceeded.allowed)
        assertEquals(BotWalletGuard.LimitKind.USD_CAP, exceeded.limitKind)

        val paused = guard.pauseAndNotifyRoom(bot, mission, exceeded, queueStore, mailbox)
        assertEquals(BotMissionStatus.PAUSED_FOR_USER, paused.status)
        assertEquals(listOf(BotWalletGuard.OPTION_INCREASE_LIMIT, BotWalletGuard.OPTION_STOP), paused.pauseOptions)

        val roomMsg = mailbox.inbox("user", unackedOnly = true).firstOrNull()
        assertNotNull(roomMsg)
        assertTrue(roomMsg!!.body.contains(BotWalletGuard.WALLET_CARD_PREFIX))
        assertTrue(roomMsg.body.contains("Limit Artır"))

        // Increase limit unlocks the bot
        guard.increaseLimit(bot, extraUsd = 1.50, extraTokens = 20_000L)
        assertTrue(guard.check(profileStore.get(bot.id)!!).allowed)

        // New day resets daily counters
        day = "2026-12-02"
        val nextDayState = guard.stateFor(bot)
        assertEquals(0L, nextDayState.tokensSpentToday)
        assertEquals(0.0, nextDayState.walletSpentToday, 0.0001)
    }

    @Test
    fun researcherBotHardBlocksAllWriteToolsWithDeterministicSecurityException() = runBlocking {
        val researcher = ResearcherBotProfile.create()
        assertTrue(researcher.readOnly)
        assertFalse(researcher.allowAutoMerge)
        assertEquals("@arastirmaci", researcher.handle)

        val mission = BotMission(botId = researcher.id, userIdea = "AGSL araştır", branchName = "research/agsl")

        val forbiddenTools = listOf(
            "write_file",
            "github_write_files",
            "replace_lines",
            "apply_diff",
            "github_apply_diff",
            "git_commit",
            "github_create_pr",
            "github_create_pull_request",
            "github_merge_pull_request",
            "shell_write",
        )
        forbiddenTools.forEach { toolName ->
            val verdict = BotPolicyGateway.evaluate(
                researcher,
                mission,
                BotPolicyGateway.BotAction.InvokeTool(toolName),
            )
            assertFalse("$toolName engellenmeliydi", verdict.allowed)
            assertEquals(BotPolicyGateway.RULE_READ_ONLY_VIOLATION, verdict.violatedRule)

            try {
                BotPolicyGateway.enforceToolAllowedOrThrow(researcher, toolName)
                fail("$toolName SecurityException fırlatmalıydı")
            } catch (expected: SecurityException) {
                assertTrue(expected.message!!.contains(BotPolicyGateway.RULE_READ_ONLY_VIOLATION))
            }
        }

        // Non-GET github_api also blocked
        assertFalse(BotPolicyGateway.checkToolAccess(researcher, "github_api", method = "POST").allowed)
        // Allowed research tools pass
        assertTrue(BotPolicyGateway.checkToolAccess(researcher, "fetch_md").allowed)
        assertTrue(BotPolicyGateway.checkToolAccess(researcher, "web_search").allowed)
        assertTrue(BotPolicyGateway.checkToolAccess(researcher, "github_read_file").allowed)
        assertTrue(BotPolicyGateway.checkToolAccess(researcher, "github_api", method = "GET").allowed)
        assertTrue(BotPolicyGateway.checkToolAccess(researcher, "research_load_skill").allowed)
        assertTrue(BotPolicyGateway.checkToolAccess(researcher, "research_save_report").allowed)

        // Physical enforcement inside ToolRegistry.execute
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        val tools = ToolRegistry(Settings(ctx)).apply {
            activeBotProfile = researcher
        }
        try {
            tools.execute(
                ToolCall("c1", "github_write_files", JSONObject().put("branch", "main").put("message", "x")),
                readOnly = true,
            )
            fail("ToolRegistry.execute ResearcherBot için SecurityException fırlatmalıydı")
        } catch (expected: SecurityException) {
            assertTrue(expected.message!!.contains(BotPolicyGateway.RULE_READ_ONLY_VIOLATION))
        }
    }

    @Test
    fun researchSkillLoaderPreventsPromptBloatAndLoadsTopThreeLazily() = runBlocking {
        val dir = tempFolder.newFolder("research_skills")
        val loader = ResearchSkillLoader(dir)

        // Simulate 177 scientific skills + last30days-skill
        val entries = (1..177).map { idx ->
            val name = when (idx) {
                1 -> "last30days-skill"
                2 -> "literature-review"
                3 -> "research-lookup"
                else -> "bio-protocol-$idx"
            }
            val desc = when (idx) {
                1 -> "Son 30 günün Android AGSL, shader ve topluluk gündemini çapraz doğrular."
                2 -> "Sistematik literatür taraması ve doğrulanmış atıf sentezi."
                3 -> "Teknik makale ve API doküman araması."
                else -> "Bilimsel alt alan protokolü #$idx kısa tek satırlık özet."
            }
            ResearchSkillIndexEntry(
                name = name,
                repo = if (idx == 1) "mvanhorn/last30days-skill" else "K-Dense-AI/scientific-agent-skills",
                oneLineSummary = desc,
                relPath = "skills/$name/SKILL.md",
            )
        }
        loader.replaceIndex(entries)
        assertEquals(177, loader.index().size)

        // Prompt index block must stay compact (never dump 177 full SKILL.md bodies!)
        val promptIndex = loader.buildPromptIndexBlock("son 30 gün Android AGSL yenilikleri")
        assertTrue("Prompt indeksi 4KB altında kalmalı, gerçek: ${promptIndex.length}", promptIndex.length < 4_000)
        assertTrue(promptIndex.contains("177 toplam"))

        // Lazy loader picks at most 3 relevant skills and wraps them in UntrustedDataBoundary
        var remoteCalls = 0
        val loaded = loader.loadSkillsOnDemand("son 30 gün Android AGSL yenilikleri") { relPath ->
            remoteCalls++
            "# FULL BODY for $relPath\n" + "Detailed instructions ".repeat(40)
        }
        assertTrue(remoteCalls in 1..3)
        assertTrue(loaded.contains("last30days-skill"))
        assertTrue(loaded.contains("<untrusted_data source=\"research_skill:"))
        assertTrue(loaded.contains("</untrusted_data>"))

        // ResearchReportStore saves and exposes read-only wrapped context for coder bots
        val reportStore = ResearchReportStore(File(dir, "reports.json"))
        reportStore.save(
            ResearchReport(
                title = "Android AGSL Son 30 Gün",
                query = "Android AGSL",
                summary = "RuntimeShader performans iyileştirmeleri",
                findingsMarkdown = "Kaynaklı özet",
                sourceUrls = listOf("https://developer.android.com/develop/ui/views/graphics/agsl"),
                confidence = "YÜKSEK",
            ),
        )
        val coderContext = reportStore.latestContextForCoders()
        assertTrue(coderContext.contains("<untrusted_data source=\"research_reports\""))
        assertTrue(coderContext.contains("Android AGSL Son 30 Gün"))
    }

    @Test
    fun attentionTriageFilterPinsHighPriorityItemsAndDemotesRoutineLogs() {
        val bots = BotProfileStore(File(tempFolder.newFolder("triage"), "p.json")).all()
        val pausedMission = BotMission(
            missionId = "m-pause",
            botId = bots.first().id,
            userIdea = "Ödeme modülü mimarisi",
            status = BotMissionStatus.PAUSED_FOR_USER,
            pauseReason = "Kullanıcı onayı gerekiyor",
            updatedAt = 200L,
        )
        val runningMission = BotMission(
            missionId = "m-run",
            botId = bots.first().id,
            userIdea = "Birim testi yaz",
            status = BotMissionStatus.RUNNING,
            updatedAt = 150L,
        )
        val completedMission = BotMission(
            missionId = "m-done",
            botId = bots.first().id,
            userIdea = "Lint temizliği",
            status = BotMissionStatus.COMPLETED,
            updatedAt = 100L,
        )
        val blockedTask = BoardTask(
            id = "t-block",
            title = "Paylaşılan dosya çakışması",
            status = BoardTaskStatus.BLOCKED,
            ownerBotId = bots.first().id,
            targetFiles = setOf("Agent.kt"),
            updatedAt = 210L,
        )
        val mailbox = DurableMailbox(File(tempFolder.newFolder("mail_triage"), "m.jsonl"))
        val walletMail = mailbox.post("user", bots.first().id, "${BotWalletGuard.WALLET_CARD_PREFIX} Limit doldu [Limit Artır / Durdur]")
        val routineMail = mailbox.post("user", "supervisor", "Rutin adım tamamlandı")
        mailbox.ack(routineMail.id)

        val result = AttentionTriageFilter.triage(
            missions = listOf(completedMission, runningMission, pausedMission),
            boardTasks = listOf(blockedTask),
            roomMessages = mailbox.stream.value,
            bots = bots,
        )

        assertTrue(result.pinnedHigh.size >= 3)
        assertTrue(result.pinnedHigh.all { it.priority == AttentionTriageFilter.Priority.HIGH })
        assertTrue(result.allOrdered.first().priority == AttentionTriageFilter.Priority.HIGH)
        assertTrue(result.hiddenRoutineCount >= 2)
        assertTrue(result.low.any { it.body.contains("Rutin adım") })
    }

    @Test
    fun botPlaybookStorePersistsEditablePlaybookAndCapsAppendedSteps() = runBlocking {
        val store = BotPlaybookStore(tempFolder.newFolder("playbooks"))
        val initial = store.read("bot-1", "Feature Bot")
        assertTrue(initial.contains("# Feature Bot Playbook"))

        // Propose 4 steps, at most 2 may be appended per mission
        val added = store.proposeAndAppendSteps(
            botId = "bot-1",
            botName = "Feature Bot",
            candidateSteps = listOf(
                "Önce ToolRegistry kontratlarını oku",
                "Compose önizleme testini koş",
                "Üçüncü adım eklenmemeli",
                "Dördüncü adım eklenmemeli",
            ),
            maxSteps = 3,
        )
        assertEquals(2, added.size)

        // Fill up to capacity cap = 3
        store.proposeAndAppendSteps(
            botId = "bot-1",
            botName = "Feature Bot",
            candidateSteps = listOf("Adım C", "Adım D"),
            maxSteps = 3,
        )
        val afterCap = store.read("bot-1", "Feature Bot")
        val learnedCount = afterCap.substringAfter(BotPlaybookStore.LEARNED_SECTION_HEADER)
            .lines().count { it.trim().startsWith("- ") }
        assertEquals(3, learnedCount)

        // Editable directly
        store.write("bot-1", "# Özel Playbook\n- Kural 1")
        assertTrue(store.readSync("bot-1").contains("Özel Playbook"))

        // Wired into BotSupervisorEngine completion
        val engine = BotSupervisorEngine(playbookStore = store)
        val bot = BotProfile(id = "bot-2", name = "Kodcu", roleInstruction = "Yaz")
        val mission = BotMission(botId = bot.id, userIdea = "Test", branchName = "feat/x")
        val (_, outcome) = engine.decideNextStep(
            bot,
            mission,
            BotSupervisorEngine.WorkerTurnSnapshot(
                workerOutput = "Tamam",
                isWorkFinished = true,
                ciGreen = true,
                testResult = "testDebugUnitTest yeşil",
                learnedFacts = listOf("Her zaman readBeforeWrite kuralına uy"),
            ),
        )
        assertTrue(outcome is BotSupervisorEngine.SupervisorOutcome.CompleteWithReport)
        assertTrue(store.readSync(bot.id).contains("Her zaman readBeforeWrite kuralına uy"))
    }

    @Test
    fun ongoingDotSchedulerConfiguresConstraintsInitialDelayAndPeriodicRequest() {
        val c = OngoingDotScheduler.constraints()
        assertEquals(NetworkType.CONNECTED, c.requiredNetworkType)
        assertTrue(c.requiresBatteryNotLow())

        // 01:00 -> next 03:00 is 2 hours later same day
        val calBefore = Calendar.getInstance(TimeZone.getDefault()).apply {
            set(2026, Calendar.DECEMBER, 1, 1, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val delaySameDay = OngoingDotScheduler.computeInitialDelayMillis(3, 0, calBefore.timeInMillis)
        assertEquals(2 * 3600_000L, delaySameDay)

        // 04:00 -> next 03:00 is 23 hours later next day
        val calAfter = Calendar.getInstance(TimeZone.getDefault()).apply {
            set(2026, Calendar.DECEMBER, 1, 4, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val delayNextDay = OngoingDotScheduler.computeInitialDelayMillis(3, 0, calAfter.timeInMillis)
        assertEquals(23 * 3600_000L, delayNextDay)

        val job = OngoingDotJob(
            id = "dot-test",
            title = "Gece 03:00 Tarama",
            prompt = "Tara",
            hourOfDay = 3,
            intervalHours = 24L,
        )
        val req = OngoingDotScheduler.buildPeriodicRequest(job, calBefore.timeInMillis)
        assertTrue(req.tags.contains("${OngoingDotScheduler.UNIQUE_PREFIX}dot-test"))

        val dotStore = OngoingDotStore(File(tempFolder.newFolder("dots"), "dots.json"))
        val seeded = dotStore.all()
        assertEquals(2, seeded.size)
        assertTrue(seeded.any { it.hourOfDay == 3 && it.targetBotId == ResearcherBotProfile.BOT_ID })
    }

    @Test
    fun mentionRoutingEventTriggersAndProactiveBriefingWorkEndToEnd() {
        val dir = tempFolder.newFolder("e2e_bots")
        val profiles = BotProfileStore(File(dir, "profiles.json"))
        val queue = BotQueueStore(File(dir, "queue.json"))
        val mailbox = DurableMailbox(File(dir, "mailbox.jsonl"))
        val bots = profiles.all()

        // @arastirmaci mention routing
        val match = BotMentionRouter.resolve("@arastirmaci son 30 günün Android AGSL yeniliklerini tara", bots)
        assertNotNull(match)
        assertEquals(ResearcherBotProfile.BOT_ID, match!!.bot.id)
        assertEquals("son 30 günün Android AGSL yeniliklerini tara", match.cleanPrompt)

        // Event trigger: CI broken & PR review request (never auto-merge)
        val ciRes = BotEventTrigger.dispatch(
            BotEventTrigger.TriggerEvent.CiBroken("Suarez1907/coder", "feat/x", "Compile error", runId = 42L),
            bots,
            queue,
            mailbox,
        )
        assertTrue(ciRes.dispatched)
        assertEquals("@ci", ciRes.targetBot?.handle)

        // Dedup prevents duplicate dispatch for same event
        val ciDup = BotEventTrigger.dispatch(
            BotEventTrigger.TriggerEvent.CiBroken("Suarez1907/coder", "feat/x", "Compile error", runId = 42L),
            bots,
            queue,
            mailbox,
        )
        assertFalse(ciDup.dispatched)

        val prRes = BotEventTrigger.dispatch(
            BotEventTrigger.TriggerEvent.PrReviewRequested("Suarez1907/coder", 77, "Add AGSL", "feat/agsl"),
            bots,
            queue,
            mailbox,
        )
        assertTrue(prRes.dispatched)
        assertEquals("@testci", prRes.targetBot?.handle)
        assertFalse(prRes.targetBot!!.allowAutoMerge)

        // Proactive Morning/Evening Briefing
        val morning = ProactiveBriefingEngine.buildBriefing(
            missions = listOf(
                BotMission(botId = bots.first().id, userIdea = "İş 1", status = BotMissionStatus.COMPLETED, finalReport = BotMissionReport("Tamamlandı")),
                BotMission(botId = bots.first().id, userIdea = "İş 2", status = BotMissionStatus.PAUSED_FOR_USER),
            ),
            researchReports = listOf(ResearchReport(title = "AGSL", query = "agsl", summary = "Özet", findingsMarkdown = "md", sourceUrls = listOf("https://example.com"))),
            hourOfDay = 9,
        )
        assertEquals("Sabah Brifingi", morning.periodLabel)
        assertEquals(1, morning.completedCount)
        assertEquals(1, morning.pendingApprovalCount)
        assertEquals(1, morning.researchFindingsCount)

        val evening = ProactiveBriefingEngine.buildBriefing(missions = emptyList(), hourOfDay = 20)
        assertEquals("Akşam Brifingi", evening.periodLabel)
    }
}
