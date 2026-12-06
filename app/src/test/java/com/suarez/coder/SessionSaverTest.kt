package com.suarez.coder

import com.suarez.coder.cost.Ledger
import com.suarez.coder.cost.LedgerEntry
import com.suarez.coder.data.SessionStore
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Usage
import com.suarez.coder.ui.ChatSessionTarget
import com.suarez.coder.ui.SessionSaver
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionSaverTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun coalescesWritesAndLogsEachCostOnce() = runBlocking {
        val store = SessionStore(tmp.newFolder("chats"))
        val ledgerFile = java.io.File(tmp.root, "ledger.jsonl")
        val ledger = Ledger(ledgerFile)
        var lists = 0
        val saver = SessionSaver(this, store, ledger, ledgerFile, HashSet(),
            { id, repo, r -> LedgerEntry(r.at, id, repo, r.role, r.model, r.usage.input, r.usage.cached, r.usage.output, 0.01) },
            { 0.0 }, { "me/app" }, { lists++ }, debounceMs = 50)
        val rec = ChatMessage.UsageRecord("m", "agent", Usage(10, 1), at = 1)
        val msgs = mutableListOf<ChatMessage>(ChatMessage.User("merhaba"), rec)
        repeat(20) { msgs += ChatMessage.Notice("adım $it"); saver.save("s1", msgs) }
        saver.writePending()
        assertEquals(1, lists) // twenty updates, one write
        assertEquals(msgs.size, store.load("s1").size)
        // Another writer (the queue worker) appends to the ledger: the same record is not logged twice.
        ledger.append(listOf(LedgerEntry(2, "q-1", "me/app", "agent", "m", 5, 0, 1, 0.02)))
        saver.save("s1", msgs + ChatMessage.Notice("son"), now = true)
        saver.writePending()
        kotlinx.coroutines.delay(100)
        assertEquals(2, ledger.readAll().size) // s1's record once + the worker's
    }

    @Test fun targetedAssistantOnlyThreadPersistsWelcomeMessage() {
        val store = SessionStore(tmp.newFolder("bot-welcome-chats"))
        val welcome = ChatMessage.Assistant("Merhaba, ben Kodcu.")

        store.save(
            "bot-profile-kodcu",
            listOf(welcome),
            "Suarez1907/Tessera",
            0.0,
            branch = "main",
            projectId = "bot-profile-kodcu",
        )

        assertEquals(listOf(welcome), store.load("bot-profile-kodcu"))
        assertEquals("Suarez1907/Tessera", store.getMeta("bot-profile-kodcu")?.repo)
    }

    @Test fun pendingSessionsPersistAndAttributeCostsToTheirCapturedTargets() = runBlocking {
        val store = SessionStore(tmp.newFolder("target-chats"))
        val ledgerFile = java.io.File(tmp.root, "target-ledger.jsonl")
        val ledger = Ledger(ledgerFile)
        val targetA = ChatSessionTarget("Suarez1907/TeTi", "feature/a", "project-a")
        val targetB = ChatSessionTarget("Suarez1907/Tessera", "feature/b", "project-b")
        val saver = SessionSaver(
            this,
            store,
            ledger,
            ledgerFile,
            HashSet(),
            { id, repo, r -> LedgerEntry(r.at, id, repo, r.role, r.model, r.usage.input, r.usage.cached, r.usage.output, 0.01) },
            { 0.0 },
            { "wrong/global-repo" },
            { },
            targetFor = { id -> if (id == "chat-a") targetA else targetB },
        )
        val usageA = ChatMessage.UsageRecord("m", "agent", Usage(10, 1), at = 11)
        val usageB = ChatMessage.UsageRecord("m", "agent", Usage(20, 2), at = 22)

        saver.save("chat-a", listOf(ChatMessage.User("A"), usageA))
        saver.save("chat-b", listOf(ChatMessage.User("B"), usageB))
        saver.writePending()

        assertEquals(targetA.repo, store.getMeta("chat-a")?.repo)
        assertEquals(targetA.branch, store.getMeta("chat-a")?.branch)
        assertEquals(targetA.projectId, store.getMeta("chat-a")?.projectId)
        assertEquals(targetB.repo, store.getMeta("chat-b")?.repo)
        assertEquals(targetB.branch, store.getMeta("chat-b")?.branch)
        assertEquals(targetB.projectId, store.getMeta("chat-b")?.projectId)
        assertEquals(targetA.repo, ledger.readAll().first { it.session == "chat-a" }.repo)
        assertEquals(targetB.repo, ledger.readAll().first { it.session == "chat-b" }.repo)
    }
}
