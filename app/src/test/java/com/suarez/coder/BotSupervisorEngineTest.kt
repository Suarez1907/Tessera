package com.suarez.coder

import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotSupervisorEngine
import com.suarez.coder.bots.WorkerModelPolicy
import com.suarez.coder.notifications.MissionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BotSupervisorEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun transitionsAcrossAllFiveSupervisorDecisions() {
        val store = BotProfileStore(File(tempFolder.root, "bot_profiles.json"))
        val notifications = mutableListOf<MissionSnapshot>()
        val engine = BotSupervisorEngine(profileStore = store, onNotify = { notifications += it })

        val bot = store.all().first() // Feature Builder Bot: $2.00, 15 turns, 2 failures -> architect, 3 CI retries
        var mission = BotMission(botId = bot.id, userIdea = "Add autonomous bots tab", branchName = "feat/bots")

        // 1. CONTINUE
        val (m1, o1) = engine.decideNextStep(
            bot,
            mission,
            BotSupervisorEngine.WorkerTurnSnapshot(workerOutput = "Created models", turnCostUsd = 0.25),
        )
        assertTrue(o1 is BotSupervisorEngine.SupervisorOutcome.Continue)
        assertEquals(BotMissionStatus.RUNNING, m1.status)
        assertEquals(1, m1.supervisorTurnsUsed)
        mission = m1

        // 2. ASK_LOCKED_ARCHITECT (consecutiveFailures >= 2)
        val (m2, o2) = engine.decideNextStep(
            bot,
            mission,
            BotSupervisorEngine.WorkerTurnSnapshot(consecutiveFailures = 2, turnCostUsd = 0.20),
        )
        assertTrue(o2 is BotSupervisorEngine.SupervisorOutcome.AskLockedArchitect)
        assertEquals(BotMissionStatus.WAITING_ARCHITECT, m2.status)
        mission = m2

        // 3. RETRY_WITH_HINT (CI failed, within maxCiRetries = 3)
        val (m3, o3) = engine.decideNextStep(
            bot,
            mission,
            BotSupervisorEngine.WorkerTurnSnapshot(
                ciFailed = true,
                ciErrorLog = "e: BotModels.kt:12 error: Unresolved reference",
                turnCostUsd = 0.15,
            ),
        )
        assertTrue(o3 is BotSupervisorEngine.SupervisorOutcome.RetryWithHint)
        assertEquals(1, m3.ciRetriesUsed)
        assertTrue((o3 as BotSupervisorEngine.SupervisorOutcome.RetryWithHint).ciErrorSummary.contains("Unresolved reference"))
        mission = m3

        // 4. PAUSE_FOR_USER (explicit product decision)
        val (m4, o4) = engine.decideNextStep(
            bot,
            mission,
            BotSupervisorEngine.WorkerTurnSnapshot(
                needsUserProductDecision = "Bottom bar mı yoksa drawer mı tercih edersiniz?",
                userDecisionOptions = listOf("Bottom Bar", "Drawer"),
            ),
        )
        assertTrue(o4 is BotSupervisorEngine.SupervisorOutcome.PauseForUser)
        assertEquals(BotMissionStatus.PAUSED_FOR_USER, m4.status)
        assertEquals(1, notifications.size)
        mission = m4

        // 5. COMPLETE_WITH_REPORT (work finished + CI green)
        val (m5, o5) = engine.decideNextStep(
            bot,
            mission,
            BotSupervisorEngine.WorkerTurnSnapshot(
                workerOutput = "Botlar sekmesi ve testler tamamlandı.",
                isWorkFinished = true,
                ciGreen = true,
                prUrl = "https://github.com/Suarez1907/coder/pull/99",
                testResult = "All unit tests passed",
                learnedFacts = listOf("BotPolicyGateway must remain fail-closed"),
                turnCostUsd = 0.10,
            ),
        )
        assertTrue(o5 is BotSupervisorEngine.SupervisorOutcome.CompleteWithReport)
        assertEquals(BotMissionStatus.COMPLETED, m5.status)
        assertNotNull(m5.finalReport)
        assertEquals("https://github.com/Suarez1907/coder/pull/99", m5.finalReport?.prUrl)
        assertEquals(2, notifications.size)
        assertTrue(store.get(bot.id)!!.persistentMemory.any { it.text == "BotPolicyGateway must remain fail-closed" })
    }

    @Test
    fun pausesWhenCiRetriesExhausted() {
        val engine = BotSupervisorEngine()
        val bot = BotProfile(
            name = "Fixer",
            roleInstruction = "Fix",
            workerModelPolicy = WorkerModelPolicy.BALANCED,
            maxBudgetUsd = 2.0,
            maxCiRetries = 1,
        )
        val mission = BotMission(botId = bot.id, userIdea = "Fix CI", ciRetriesUsed = 1)
        val (next, outcome) = engine.decideNextStep(
            bot,
            mission,
            BotSupervisorEngine.WorkerTurnSnapshot(ciFailed = true, ciErrorLog = "FAILED test"),
        )
        assertTrue(outcome is BotSupervisorEngine.SupervisorOutcome.PauseForUser)
        assertEquals(BotMissionStatus.PAUSED_FOR_USER, next.status)
    }
}
