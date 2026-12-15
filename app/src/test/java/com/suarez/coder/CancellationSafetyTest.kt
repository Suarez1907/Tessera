package com.suarez.coder

import com.suarez.coder.bots.BoardTaskStatus
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotRunnerPool
import com.suarez.coder.bots.SharedTaskBoard
import com.suarez.coder.bots.WorkerModelPolicy
import com.suarez.coder.data.SessionStore
import com.suarez.coder.decision.DecisionAnswer
import com.suarez.coder.decision.DecisionChain
import com.suarez.coder.decision.DecisionResult
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * P5: cooperative cancellation must always propagate. A cancelled suspend pipeline must stop the whole
 * mission/decision flow; it must never be converted into a "normal" failure result by a catch-all
 * (`catch (e: Exception)` / `runCatching`) because the next (often paid) step would then keep running.
 */
class CancellationSafetyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun decisionResult(key: String) = DecisionResult(
        answers = mapOf(key to DecisionAnswer(type = "noul", noul = 0.9, confidence = 0.9)),
        inputTokens = 1,
        latencyMs = 1,
    )

    /** DecisionChain: a real cancellation of the caller stops the chain; later providers are NOT tried. */
    @Test
    fun decisionChainRethrowsCancellationInsteadOfFallingThrough() = runBlocking {
        val secondCalls = AtomicInteger(0)
        val chain = DecisionChain(
            listOf(
                "p1" to { _, _ -> throw CancellationException("caller cancelled") },
                "p2" to { _, _ ->
                    secondCalls.incrementAndGet()
                    decisionResult("ok")
                },
            ),
        )
        try {
            chain.decide("input", emptyList())
            fail("CancellationException must propagate out of DecisionChain.decide")
        } catch (expected: CancellationException) {
            // correct: cancellation is not a provider failure
        }
        assertEquals(0, secondCalls.get())
    }

    /** DecisionChain: a provider TIMEOUT is a normal failure and moves to the next provider. */
    @Test
    fun decisionChainTreatsTimeoutAsProviderFailureAndContinues() = runBlocking {
        val chain = DecisionChain(
            listOf(
                "slow" to { _, _ ->
                    // Gerçek bir zaman aşımı: withTimeout içerde TimeoutCancellationException fırlatır.
                    withTimeout(1) {
                        delay(1_000)
                        decisionResult("never")
                    }
                },
                "fast" to { _, _ -> decisionResult("route") },
            ),
        )
        val result = chain.decide("input", emptyList())
        assertTrue(result.answers.containsKey("route"))
        assertEquals(listOf("slow: zaman aşımı"), chain.skipped)
    }

    /**
     * BotRunnerPool: when the locked-Architect responder is cancelled, the mission job must cancel too
     * (mission -> CANCELLED via the pool's CancellationException branch, board task -> BLOCKED).
     * Before the P5 fix `runCatching` swallowed the CancellationException and the mission was misreported
     * as PAUSED_FOR_USER ("waiting for the architect"), keeping the slot and the paid pipeline alive.
     */
    @Test
    fun botPoolPropagatesArchitectCancellationToMissionState() = runBlocking {
        val dir = tmp.newFolder("bots-cancel")
        val profiles = BotProfileStore(File(dir, "bot_profiles.json"))
        val queue = BotQueueStore(File(dir, "bot_queue.json"))
        val sessions = SessionStore(File(dir, "chats"))
        val board = SharedTaskBoard(File(dir, "taskboard.json"))

        profiles.save(
            BotProfile(
                id = "b1",
                name = "Cancel-Bot",
                roleInstruction = "Test yaz",
                defaultRepo = "me/app",
                branchPrefix = "bot/",
                workerModelPolicy = WorkerModelPolicy.BALANCED,
                autoAskArchitect = true,
                architectEscalationFailures = 1,
                maxCiRetries = 3,
                maxSupervisorTurns = 4,
            ),
        )
        val mission = BotMission(botId = "b1", userIdea = "Hata düzelt", repo = "me/app", branchName = "bot/cancel1")
        queue.enqueue(mission)

        val workerCalls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pool = BotRunnerPool(
            scope = scope,
            queueStore = queue,
            profileStore = profiles,
            sessionStore = sessions,
            taskBoard = board,
            architectResponder = { _, _, _ ->
                throw CancellationException("architect call cancelled")
            },
            worker = { _, _, chat ->
                workerCalls.incrementAndGet()
                chat.append(ChatMessage.Notice("CI başarısız", detail = "error: null pointer", isError = true))
            },
        )

        try {
            pool.kick()
            val deadline = System.currentTimeMillis() + 15_000L
            var settled = false
            while (System.currentTimeMillis() < deadline) {
                val status = queue.get(mission.missionId)?.status
                if ((status == BotMissionStatus.CANCELLED || status == BotMissionStatus.PAUSED_FOR_USER) &&
                    pool.activeCount() == 0
                ) {
                    settled = true
                    break
                }
                delay(10)
            }
            if (!settled) fail("Mission never settled (status=${queue.get(mission.missionId)?.status})")

            val finalMission = queue.get(mission.missionId)!!
            assertEquals(
                "CancellationException from the architect responder must cancel the mission, not pause it",
                BotMissionStatus.CANCELLED,
                finalMission.status,
            )
            assertEquals(1, workerCalls.get())
            assertEquals(1, board.summary()[BoardTaskStatus.BLOCKED])
        } finally {
            scope.cancel()
        }
    }
}
