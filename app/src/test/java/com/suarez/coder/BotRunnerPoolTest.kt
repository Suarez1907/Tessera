package com.suarez.coder

import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotRunnerPool
import com.suarez.coder.data.SessionStore
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BotRunnerPoolTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun profile(id: String, repo: String) = BotProfile(
        id = id,
        name = "Bot-$id",
        roleInstruction = "test",
        defaultRepo = repo,
        branchPrefix = "bot/",
    )

    private class Rig(
        folder: File,
        maxConcurrent: Int,
        val gate: CompletableDeferred<Unit>,
        val started: MutableList<String> = mutableListOf(),
    ) {
        val profiles = BotProfileStore(File(folder, "bot_profiles.json"))
        val queue = BotQueueStore(File(folder, "bot_queue.json"))
        val sessions = SessionStore(File(folder, "chats"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pool = BotRunnerPool(
            scope = scope,
            queueStore = queue,
            profileStore = profiles,
            sessionStore = sessions,
            maxConcurrent = { maxConcurrent },
            worker = { mission, _, chat ->
                synchronized(started) { started.add(mission.missionId) }
                gate.await()
                chat.append(ChatMessage.Assistant("done ${mission.missionId}"))
            },
        )
    }

    private fun enqueue(rig: Rig, botId: String, repo: String, branch: String): BotMission {
        rig.profiles.save(profile(botId, repo))
        val mission = BotMission(
            botId = botId,
            userIdea = "fikir-$botId",
            repo = repo,
            branchName = branch,
            status = BotMissionStatus.QUEUED,
        )
        rig.queue.enqueue(mission)
        return mission
    }

    /** (a) 5 bot on 5 different repos are all RUNNING at the same time. */
    @Test
    fun fiveBotsOnDifferentReposRunInParallel() {
        runBlocking {
            val rig = Rig(tempFolder.newFolder(), maxConcurrent = 5, gate = CompletableDeferred())
            val repos = (1..5).map { "owner/repo$it" }
            repos.forEach { repo -> enqueue(rig, "bot-$repo", repo, "bot/m") }

            rig.pool.kick()
            waitUntil { synchronized(rig.started) { rig.started.size } == 5 }

            val running = rig.queue.all().count { it.status == BotMissionStatus.RUNNING }
            assertEquals(5, running)
            rig.gate.complete(Unit)
        }
    }

    /** (b) Two missions on the same repo+branch run one after the other. */
    @Test
    fun sameRepoAndBranchAreSerialized() {
        runBlocking {
            val rig = Rig(tempFolder.newFolder(), maxConcurrent = 5, gate = CompletableDeferred())
            enqueue(rig, "bot-a", "owner/shared", "bot/same")
            enqueue(rig, "bot-b", "owner/shared", "bot/same")

            rig.pool.kick()
            waitUntil { synchronized(rig.started) { rig.started.size } == 1 }

            val states = rig.queue.all().map { it.status }.sortedBy { it.name }
            assertEquals(listOf(BotMissionStatus.QUEUED, BotMissionStatus.RUNNING), states)

            rig.gate.complete(Unit)
            waitUntil { rig.queue.all().none { it.status == BotMissionStatus.QUEUED } }
        }
    }

    /** (c) The linked chat session exists and holds the user idea + brief as soon as the mission starts. */
    @Test
    fun linkedChatIsSeededWithBriefWhenMissionStarts() {
        runBlocking {
            val rig = Rig(tempFolder.newFolder(), maxConcurrent = 2, gate = CompletableDeferred())
            val mission = enqueue(rig, "bot-c", "owner/linked", "bot/linked")

            rig.pool.kick()
            waitUntil { rig.sessions.load(mission.linkedChatId).isNotEmpty() }

            val msgs = rig.sessions.load(mission.linkedChatId)
            assertTrue("ilk mesaj kullanici fikri olmali", msgs.first() is ChatMessage.User)
            val joined = msgs.filterIsInstance<ChatMessage.Assistant>().joinToString("\n") { it.text }
            assertTrue("brief doldurulmaliydi: $joined", joined.contains("BOT GÖREV BRİFİ"))
            rig.gate.complete(Unit)
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(20)
        }
        throw AssertionError("Kosul zaman asimina ugradi")
    }
}
