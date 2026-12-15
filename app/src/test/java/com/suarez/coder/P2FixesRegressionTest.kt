package com.suarez.coder

import com.suarez.coder.bots.BoardTaskStatus
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotRunnerPool
import com.suarez.coder.bots.DurableMailbox
import com.suarez.coder.bots.SharedTaskBoard
import com.suarez.coder.bots.WorkerModelPolicy
import com.suarez.coder.context.Turn0ContextPacker
import com.suarez.coder.data.SessionStore
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.memory.HybridMemoryStore
import com.suarez.coder.memory.MemoryEntry
import com.suarez.coder.memory.MemoryInjector
import com.suarez.coder.memory.MemoryKind
import com.suarez.coder.memory.SessionMemoryCrystallizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class P2FixesRegressionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun memoryCrystallizesAndInjectsIntoTurn0PackEvenWhenSourcesEmpty() {
        val store = HybridMemoryStore(tmp.newFolder("mem"))
        val crystallizer = SessionMemoryCrystallizer(store)
        val stored = crystallizer.crystallize(
            SessionMemoryCrystallizer.Session(
                sessionId = "s1",
                repoKey = "me/app",
                task = "OpenAiCompatClient stream düzeltmesi",
                messages = listOf(
                    SessionMemoryCrystallizer.Turn("user", "OpenAiCompatClient streaming neden ilerleme göstermiyor?"),
                    SessionMemoryCrystallizer.Turn("assistant", "Karar: Bundan sonra observeOnce içinde onProgress çağrısı 200ms throttle ile yapılmalıdır."),
                ),
                files = listOf("OpenAiCompatClient.kt"),
                rootCause = "observeOnce onProgress çağrısını atlıyordu; 200ms throttle ile düzeltildi.",
                succeeded = true,
            ),
        )
        assertTrue(stored.isNotEmpty())
        store.upsertWithSupersede(
            MemoryEntry(
                id = "",
                repoKey = "me/app",
                kind = MemoryKind.ARCHITECTURAL_DECISION,
                title = "OpenAiCompatClient akış kuralı",
                summary = "observeOnce mutlaka onProgress çağırmalı",
                relatedFiles = listOf("OpenAiCompatClient.kt"),
            ),
        )

        val recalled = MemoryInjector.recall(store, "me/app", "OpenAiCompatClient akışı")
        assertTrue(recalled.isNotEmpty())

        val pack = Turn0ContextPacker.pack(
            Turn0ContextPacker.Request(
                task = "OpenAiCompatClient güncelle",
                taskKind = Turn0ContextPacker.TaskKind.WRITE,
                sources = emptyList(),
                memories = recalled,
            ),
        )
        assertTrue(pack.used)
        assertTrue(pack.block.contains(MemoryInjector.HEADER))
        assertTrue(pack.block.contains("OpenAiCompatClient"))
    }

    @Test
    fun botPoolRunsMultiTurnSupervisorLoopAndUpdatesBoardAndMailbox() = runBlocking {
        val dir = tmp.newFolder("bots")
        val profiles = BotProfileStore(File(dir, "bot_profiles.json"))
        val queue = BotQueueStore(File(dir, "bot_queue.json"))
        val sessions = SessionStore(File(dir, "chats"))
        val board = SharedTaskBoard(File(dir, "taskboard.json"))
        val mailbox = DurableMailbox(File(dir, "mailbox.json"))

        val bot = BotProfile(
            id = "b1",
            name = "Otonom-1",
            roleInstruction = "Test yaz",
            defaultRepo = "me/app",
            branchPrefix = "bot/",
            workerModelPolicy = WorkerModelPolicy.BALANCED,
            autoAskArchitect = true,
            architectEscalationFailures = 2,
            maxCiRetries = 3,
            maxSupervisorTurns = 6,
        )
        profiles.save(bot)
        val mission = BotMission(botId = "b1", userIdea = "Hata düzelt", repo = "me/app", branchName = "bot/fix1")
        queue.enqueue(mission)

        val workerCalls = AtomicInteger(0)
        val architectCalls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pool = BotRunnerPool(
            scope = scope,
            queueStore = queue,
            profileStore = profiles,
            sessionStore = sessions,
            taskBoard = board,
            mailbox = mailbox,
            architectResponder = { _, _, q ->
                architectCalls.incrementAndGet()
                assertTrue(q.isNotBlank())
                "Foo.kt içinde null kontrolü ekle"
            },
            worker = { _, _, chat ->
                val call = workerCalls.incrementAndGet()
                when (call) {
                    1 -> chat.append(ChatMessage.Notice("CI başarısız", detail = "error: null pointer", isError = true))
                    2 -> chat.append(ChatMessage.Notice("CI başarısız", detail = "error: null pointer", isError = true))
                    else -> chat.append(ChatMessage.Assistant("Düzeltildi. https://github.com/me/app/pull/42"))
                }
            },
        )

        try {
            pool.kick()
            // Deterministic wait: the mission is COMPLETED and the pool job has fully finished (removed from the
            // jobs map in its finally block). The pool publishes the terminal queue status only after the board and
            // mailbox writes, so observing COMPLETED + quiescence guarantees every side effect is visible here.
            val deadline = System.currentTimeMillis() + 15_000L
            var completed = false
            while (System.currentTimeMillis() < deadline) {
                if (queue.get(mission.missionId)?.status == BotMissionStatus.COMPLETED && pool.activeCount() == 0) {
                    completed = true
                    break
                }
                delay(10)
            }
            if (!completed) {
                fail(
                    "Mission did not reach COMPLETED within 15s (status=" +
                        queue.get(mission.missionId)?.status + ", active=" + pool.activeCount() + ")",
                )
            }

            val finalMission = queue.get(mission.missionId)!!
            assertEquals(BotMissionStatus.COMPLETED, finalMission.status)
            assertEquals(3, workerCalls.get())
            assertEquals(1, architectCalls.get())
            assertEquals("https://github.com/me/app/pull/42", finalMission.finalReport?.prUrl)
            assertEquals(1, board.summary()[BoardTaskStatus.DONE])
            assertTrue(mailbox.all().any { it.toBotId == "architect" })
            assertTrue(mailbox.all().any { it.toBotId == "supervisor" })
        } finally {
            scope.cancel()
        }
    }
}
