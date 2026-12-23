package com.suarez.coder.execution

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Usage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMarkTest {
    private fun cost(at: Long) = ChatMessage.UsageRecord("ergo", "worker", Usage(10, 0, 5), at = at)

    private fun user(text: String) = ChatMessage.User(text)

    private fun answer(text: String) = ChatMessage.Assistant(text)

    /** A chat as short words: what was said, `$` for costs, `<` for a way back, `<~` for one of the talk only, `>id` for a split. */
    private fun words(chat: List<ChatMessage>) =
        chat.joinToString(" ") { m ->
            when {
                m is ChatMessage.User -> m.text
                m is ChatMessage.Assistant -> m.text
                m is ChatMessage.UsageRecord -> "$${m.at}"
                ChatMark.sourceOf(m) != null -> ">${ChatMark.sourceOf(m)}"
                ChatMark.isWayBack(m) -> if ((m as ChatMessage.Notice).text.contains("Kod olduğu gibi")) "<~" else "<"
                else -> "?"
            }
        }

    private val chat = listOf(user("u1"), answer("a1"), cost(1), user("u2"), answer("a2"), cost(2), user("u3"), answer("a3"), cost(3))

    @Test
    fun theChatEndsBeforeTheMessageAndItsCostsStay() {
        assertEquals("u1 a1 $1 < $2 $3", words(ChatMark.cut(chat, 3, keepsCode = false)))
        assertEquals("<~ $1 $2 $3", words(ChatMark.cut(chat, 0, keepsCode = true)))
    }

    @Test
    fun whoGoesBackTwiceInARowStandsAtTheSecondPlaceOnly() {
        val once = ChatMark.cut(chat, 6, keepsCode = true)
        assertEquals("u1 a1 $1 u2 a2 $2 <~ $3", words(once))
        assertEquals("u1 a1 $1 < $2 $3", words(ChatMark.cut(once, 3, keepsCode = false)))
        val again = once + user("u4") + answer("a4") + cost(4)
        assertEquals("u1 a1 $1 u2 a2 $2 < $3 $4", words(ChatMark.cut(again, again.size - 3, keepsCode = false)))
        val later = again + user("u5")
        assertEquals("what was said after it keeps the first mark", "u1 a1 $1 u2 a2 $2 <~ $3 u4 a4 $4 <", words(ChatMark.cut(later, later.size - 1, keepsCode = false)))
    }

    @Test
    fun aNewChatTakesTheTalkButNotItsCosts() {
        val marked = ChatMark.cut(chat, 6, keepsCode = false) + user("u4")
        val split = ChatMark.splitOff(marked, marked.size - 1, "one")
        assertEquals("u1 a1 u2 a2 >one", words(split))
        assertEquals("the runner has never heard of the new chat yet", "u1 a1 >one", words(ChatMark.splitOff(split, 2, "two")))
        val used = split + user("u5") + answer("a5")
        assertEquals("u1 a1 u2 a2 >two", words(ChatMark.splitOff(used, 5, "two")))
    }

    @Test
    fun goingBackBeforeASplitKeepsWhereTheChatCameFrom() {
        val split = ChatMark.splitOff(chat, 6, "one")
        assertEquals("nothing was said in it yet", "u1 a1 >one", words(ChatMark.cut(split, 2, keepsCode = false)))
        val used = split + user("u5") + answer("a5") + cost(5)
        assertEquals("u1 a1 >one < $5", words(ChatMark.cut(used, 2, keepsCode = false)))
        assertEquals("u1 a1 u2 a2 >one < $5", words(ChatMark.cut(used, 5, keepsCode = false)))
    }

    @Test
    fun theNewsOfTheCodeCanBeToldAgain() {
        val mark = ChatMark.cut(chat, 0, keepsCode = false).first() as ChatMessage.Notice
        assertEquals("Sohbet buraya geri sarıldı" to "", ChatMark.partsOf(mark))
        val failed = ChatMark.told(mark, "Kod geri alınamadı", listOf("PR #7", "PR #8"), failed = true)
        assertEquals("Sohbet buraya geri sarıldı" to "Kod geri alınamadı", ChatMark.partsOf(failed))
        assertEquals("PR #7\nPR #8" to true, failed.detail to failed.isError)
        val done = ChatMark.told(failed, "Kod o ana döndü")
        assertEquals("Sohbet buraya geri sarıldı · Kod o ana döndü", done.text)
        assertNull(done.detail)
        assertTrue(ChatMark.isWayBack(done) && !done.isError)
    }
}
