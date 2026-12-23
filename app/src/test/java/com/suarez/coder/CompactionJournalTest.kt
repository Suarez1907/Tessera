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

class CompactionJournalTest {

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
}
