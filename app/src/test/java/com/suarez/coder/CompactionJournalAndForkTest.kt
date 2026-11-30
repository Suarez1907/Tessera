package com.suarez.coder

import com.suarez.coder.data.CompactionJournal
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CompactionJournalAndForkTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun journal(): CompactionJournal = CompactionJournal(tmp.newFile("journal.jsonl"))

    @Test
    fun beginThenEndUnlocks() {
        val j = journal()
        j.begin("s1")
        j.end("s1")
        assertFalse(j.isLocked("s1"))
        assertTrue(j.recoverOrphans().isEmpty())
    }

    @Test
    fun beginWithoutEndIsLocked() {
        val j = journal()
        j.begin("s2")
        assertTrue(j.isLocked("s2"))
        assertTrue(j.lockedSessions().contains("s2"))
    }

    @Test
    fun recoverOrphansIsIdempotent() {
        val j = journal()
        j.begin("a")
        j.begin("b")
        val first = j.recoverOrphans()
        assertEquals(setOf("a", "b"), first)
        assertFalse(j.isLocked("a"))
        assertFalse(j.isLocked("b"))
        assertTrue(j.recoverOrphans().isEmpty())
    }

    @Test
    fun corruptLineDoesNotCrash() {
        val f = tmp.newFile("corrupt.jsonl")
        f.appendText("{not json at all}\n")
        f.appendText(JSONObject().put("sessionId", "ok").put("kind", "COMPACTION_START").put("at", 1L).toString() + "\n")
        val j = CompactionJournal(f)
        val entries = j.entries()
        assertEquals(1, entries.size)
        assertTrue(j.isLocked("ok"))
    }

    @Test
    fun recoveryNoticeContent() {
        val j = journal()
        assertNull(j.recoveryNotice(emptySet()))
        val notice = j.recoveryNotice(setOf("x", "y"))
        assertNotNull(notice)
        assertTrue(notice!!.contains("x"))
        assertTrue(notice.contains("y"))
    }

    @Test
    fun forkCopyTakesZeroToIndex() {
        // Pure logic mirror of ChatViewModel.forkSessionAt: copy 0..index inclusive.
        val messages = (0 until 10).map { "m$it" }
        val index = 4
        val copy = copyMessagesForFork(messages, index)
        assertNotNull(copy)
        assertEquals(5, copy!!.size)
        assertEquals("m0", copy.first())
        assertEquals("m4", copy.last())

        assertEquals(1, copyMessagesForFork(messages, 0)!!.size)
        assertEquals(10, copyMessagesForFork(messages, 9)!!.size)
        assertEquals(1, copyMessagesForFork(messages, 0)!!.size)
        assertEquals(10, copyMessagesForFork(messages, 9)!!.size)
        assertNull(copyMessagesForFork(messages, -1))
        assertNull(copyMessagesForFork(messages, 10))
    }

    private fun copyMessagesForFork(messages: List<String>, index: Int): List<String>? {
        if (index < 0 || index >= messages.size) return null
        return messages.subList(0, index + 1).toList()
    }
}
