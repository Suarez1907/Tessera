package com.suarez.coder

import com.suarez.coder.bots.DurableMailbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DurableMailboxCompactionTest {
    @Test
    fun logIsCompactedAndUnackedMessagesSurviveReopen() {
        val dir = Files.createTempDirectory("mailbox").toFile()
        val file = File(dir, "mailbox.json")
        val box = DurableMailbox(file)
        val keep = box.post(toBotId = "b", fromBotId = "a", body = "unacked")
        repeat(DurableMailbox.COMPACT_AT_LINES) { i ->
            val m = box.post(toBotId = "b", fromBotId = "a", body = "m$i")
            box.ack(m.id)
        }
        val lines = file.readLines().count { it.isNotBlank() }
        assertTrue("log was not compacted: $lines lines", lines < 2 * DurableMailbox.COMPACT_AT_LINES)

        val reopened = DurableMailbox(file)
        assertEquals(listOf(keep.id), reopened.inbox("b").map { it.id })
        assertEquals(box.inbox("b").map { it.id }, reopened.inbox("b").map { it.id })
        assertTrue(reopened.ack(keep.id))
        assertTrue(DurableMailbox(file).inbox("b").isEmpty())
        dir.deleteRecursively()
    }
}
