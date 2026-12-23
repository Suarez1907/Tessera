package com.suarez.coder.data

import com.suarez.coder.llm.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.concurrent.thread

/** The list of chats is one file. Whoever reads it while it is written must see the old list or the new one, never none. */
class SessionIndexTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun theListIsNeverSeenHalfWritten() {
        val dir = tmp.newFolder("chats")
        val writer = SessionStore(dir)
        repeat(CHATS) { writer.save("chat-$it", listOf(ChatMessage.User("görev $it")), "o/r", 0.0) }
        val reader = SessionStore(dir)
        val writing = thread { repeat(400) { writer.updateVpsJob("chat-1", "job-$it", "e$it") } }
        val seen = HashSet<Int>()
        while (writing.isAlive) seen += reader.list().size
        assertEquals("the reader would save a list without the chats it did not see", setOf(CHATS), seen)
    }

    @Test
    fun theWholeAppUsesOneStore() {
        val files = tmp.newFolder("files")
        assertSame(SessionStore.of(files), SessionStore.of(files))
    }

    private companion object {
        const val CHATS = 40
    }
}
