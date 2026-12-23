package com.suarez.coder.ui.chat

import com.suarez.coder.execution.ChatMark
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import com.suarez.coder.llm.WorkStep
import com.suarez.coder.ui.chat.WayBack.Fate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WayBackTest {
    private fun user(text: String) = ChatMessage.User(text)

    private fun step(
        tool: String,
        target: String,
        state: WorkStep.State = WorkStep.State.DONE,
    ) = WorkStep(1, tool, target, state).let { ChatMessage.Notice(it.title(), step = it) }

    private fun delivered(
        number: Int,
        vararg files: String,
        merged: Boolean = false,
        closed: Boolean = false,
    ) = ChatMessage.Assistant(
        "Tamam.",
        delivery = Delivery(prUrl = "https://github.com/o/r/pull/$number", merged = merged, closed = closed, files = files.map { Delivery.ChangedFile(it, 1, 0) }),
    )

    @Test
    fun onlyChangesSinceTheMessageCount() {
        val chat =
            listOf(
                user("u1"), step("edit_file", "src/a.py"), ChatMessage.Assistant("Oldu."),
                user("u2"), step("read_file", "src/b.py"), step("edit_file", "src/c.py", WorkStep.State.FAILED), ChatMessage.Assistant("Bakındım."),
                user("u3"), step("edit_file", "src/a.py"), step("write_file", "src/d.py"), step("edit_file", "src/a.py"),
            )
        assertEquals(listOf("src/a.py", "src/d.py"), WayBack.of(chat, 2).files)
        assertEquals(listOf("2 dosyadaki değişiklik geri alınır: a.py, d.py"), wordsFor(WayBack.of(chat, 1)))
        assertFalse(WayBack.of(chat.take(7), 1).changesCode)
        assertFalse("there is no such message", WayBack.of(chat, 3).changesCode)
    }

    @Test
    fun everyPullRequestHasItsFate() {
        val chat =
            listOf(
                user("u1"), delivered(6, "a.py", merged = true), delivered(7, "b.py"),
                user("u2"), delivered(7, "b.py", "c.py"), delivered(8, "d.py"), delivered(9, "e.py", closed = true), delivered(10, "f.py", merged = true),
            )
        assertEquals(listOf(7 to Fate.GOES_BACK, 8 to Fate.IS_CLOSED, 10 to Fate.STAYS_MERGED), WayBack.of(chat, 1).pulls)
        assertEquals(listOf(6 to Fate.STAYS_MERGED, 7 to Fate.IS_CLOSED, 8 to Fate.IS_CLOSED, 10 to Fate.STAYS_MERGED), WayBack.of(chat, 0).pulls)
        assertEquals(
            listOf("PR #7 o anki hâline döner.", "PR #8 o andan sonra açıldı, kapatılır.", "PR #10 birleştirilmiş, değişikliği ana dalda kalır."),
            wordsFor(WayBack.of(chat, 1)),
        )
    }

    @Test
    fun theOtherChatKeepsItsPullRequests() {
        val source = listOf(user("u1"), delivered(7, "a.py"), user("u2"), delivered(7, "b.py"), user("u3"))
        val split = ChatMark.splitOff(source, 4, "one")
        assertFalse("nothing was done in the new chat yet", WayBack.of(split, 1).changesCode)
        val used = split + user("u4") + delivered(8, "c.py")
        assertEquals(listOf(8 to Fate.IS_CLOSED), WayBack.of(used, 2).pulls)
        val way = WayBack.of(used, 1)
        assertEquals("the new chat goes on without what the message changed", listOf("b.py", "c.py"), way.files)
        assertEquals(listOf(8 to Fate.IS_CLOSED), way.pulls)
        assertTrue(way.changesCode)
    }
}
