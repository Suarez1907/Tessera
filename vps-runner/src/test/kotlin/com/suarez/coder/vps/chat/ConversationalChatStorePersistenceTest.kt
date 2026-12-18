package com.suarez.coder.vps.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConversationalChatStorePersistenceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `created sessions and multi-turn history survive reopening`() {
        val dir = temporaryFolder.newFolder()
        val session = ConversationalChatStore(dir).createSession()
        val turns =
            listOf(
                ChatMessage(role = "user", content = "Merhaba"),
                ChatMessage(role = "assistant", content = "Merhaba!"),
                ChatMessage(role = "user", content = "What is the latest Kotlin?"),
                ChatMessage(role = "assistant", toolCalls = listOf(ChatToolCall("s1", "web_search", """{"query":"kotlin"}"""))),
                ChatMessage(role = "tool", content = "2.2.0 released", toolCallId = "s1"),
                ChatMessage(role = "assistant", content = "Kotlin 2.2.0 is the latest."),
            )
        turns.forEach { ConversationalChatStore(dir).appendMessage(session.id, it) }

        val reopened = ConversationalChatStore(dir)
        val restored = reopened.getSession(session.id)
        assertEquals(session.id, restored?.id)
        assertEquals(session.createdAtMs, restored?.createdAtMs)
        assertEquals(turns, restored?.messages)
        assertEquals(turns, reopened.history(session.id))
        assertNull(restored?.pendingConfirmation)
    }

    @Test
    fun `pending confirmation survives a restart and clears durably`() {
        val dir = temporaryFolder.newFolder()
        val store = ConversationalChatStore(dir)
        val session = store.createSession()
        val pending =
            PendingConfirmation(
                turnId = "turn-8",
                toolCall = ChatToolCall("job-1", "start_coding_job", """{"prompt":"Fix the null check","branch":"fix/null"}"""),
                request = ChatTurnRequest("Fix the null check", repo = "owner/repo", baseBranch = "main", modelProfile = "fast"),
                prompt = "Fix the null check",
                branch = "fix/null",
                estimatedBudgetUsd = 0.25,
                createdAtMs = 1_700_000_000_000L,
            )
        store.setPendingConfirmation(session.id, pending)

        assertEquals(pending, ConversationalChatStore(dir).getSession(session.id)?.pendingConfirmation)
        ConversationalChatStore(dir).clearPendingConfirmation(session.id)
        assertNull(ConversationalChatStore(dir).getSession(session.id)?.pendingConfirmation)
    }

    @Test
    fun `pending confirmation keeps nullable fields null across a restart`() {
        val dir = temporaryFolder.newFolder()
        val store = ConversationalChatStore(dir)
        val session = store.createSession()
        val pending =
            PendingConfirmation(
                turnId = "turn-1",
                toolCall = ChatToolCall("job", "start_coding_job"),
                request = ChatTurnRequest("Change the code"),
                prompt = "Change the code",
                branch = null,
                estimatedBudgetUsd = null,
                createdAtMs = 5L,
            )
        store.setPendingConfirmation(session.id, pending)
        assertEquals(pending, ConversationalChatStore(dir).getSession(session.id)?.pendingConfirmation)
    }

    @Test
    fun `deleted sessions stay deleted after a restart`() {
        val dir = temporaryFolder.newFolder()
        val store = ConversationalChatStore(dir)
        val kept = store.createSession()
        val removed = store.createSession()
        store.appendMessage(removed.id, ChatMessage(role = "user", content = "bye"))

        assertTrue(store.deleteSession(removed.id))
        assertFalse(store.deleteSession(removed.id))

        val reopened = ConversationalChatStore(dir)
        assertNull(reopened.getSession(removed.id))
        assertEquals(listOf(kept.id), reopened.listSessions().map { it.id })
    }

    @Test
    fun `corrupt and mismatched session files are skipped and never overwritten`() {
        val dir = temporaryFolder.newFolder()
        val store = ConversationalChatStore(dir)
        val good = store.createSession()
        val corrupt = store.createSession()
        val mismatched = store.createSession()
        File(dir, "${corrupt.id}.json").writeText("{not json")
        // A valid file stored under another session's name must not be served as that session.
        File(dir, "${mismatched.id}.json").writeText(File(dir, "${good.id}.json").readText())

        val reopened = ConversationalChatStore(dir)
        assertEquals(listOf(good.id), reopened.listSessions().map { it.id })
        assertNull(reopened.getSession(corrupt.id))
        assertNull(reopened.getSession(mismatched.id))
        assertThrows(IllegalArgumentException::class.java) {
            reopened.appendMessage(corrupt.id, ChatMessage(role = "user", content = "overwrite?"))
        }
        assertEquals("{not json", File(dir, "${corrupt.id}.json").readText())
    }

    @Test
    fun `leftover temp files from an interrupted write are removed on open`() {
        val dir = temporaryFolder.newFolder()
        ConversationalChatStore(dir).createSession()
        File(dir, ".chat-12345.tmp").writeText("partial")

        ConversationalChatStore(dir)

        assertFalse(File(dir, ".chat-12345.tmp").exists())
    }

    @Test
    fun `every write leaves only session files in the directory`() {
        val dir = temporaryFolder.newFolder()
        val store = ConversationalChatStore(dir)
        val session = store.createSession()
        repeat(5) { store.appendMessage(session.id, ChatMessage(role = "user", content = "turn $it")) }
        store.setPendingConfirmation(session.id, PendingConfirmation("t", ChatToolCall("c", "start_coding_job"), ChatTurnRequest("m"), "m", null, null, 1L))
        store.clearPendingConfirmation(session.id)

        assertEquals(listOf("${session.id}.json"), dir.list()?.toList())
    }

    @Test
    fun `session ids are validated before any file is touched`() {
        val root = temporaryFolder.newFolder()
        val dir = File(root, "chat")
        val store = ConversationalChatStore(dir)
        listOf("../escape", "not-a-uuid", "00000000-0000-0000-0000-00000000000Z").forEach { id ->
            assertThrows(IllegalArgumentException::class.java) { store.getSession(id) }
            assertThrows(IllegalArgumentException::class.java) { store.deleteSession(id) }
        }
        assertEquals(listOf("chat"), root.list()?.toList())
        assertEquals(emptyList<String>(), dir.list()?.toList())
    }

    @Test
    fun `in-memory store keeps sessions for its own instance only`() {
        val store = ConversationalChatStore()
        val session = store.createSession()
        store.appendMessage(session.id, ChatMessage(role = "user", content = "hi"))
        store.setPendingConfirmation(session.id, PendingConfirmation("t", ChatToolCall("c", "start_coding_job"), ChatTurnRequest("m"), "m", null, null, 1L))

        assertEquals(listOf("hi"), store.history(session.id).map { it.content })
        assertEquals(listOf(session.id), store.listSessions().map { it.id })
        assertNull(ConversationalChatStore().getSession(session.id))

        assertTrue(store.deleteSession(session.id))
        assertNull(store.getSession(session.id))
    }
}
