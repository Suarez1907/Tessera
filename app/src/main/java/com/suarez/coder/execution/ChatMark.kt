package com.suarez.coder.execution

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.NoticeCode

/**
 * A line in the chat that marks a place: the user went back to it, or this chat was split off from another one there. The
 * runner learns from it where the talk was cut, and what became of the code is written behind its words.
 */
internal object ChatMark {
    private const val SEPARATOR = " · "

    fun isMark(m: ChatMessage?): Boolean = isWayBack(m) || sourceOf(m) != null

    fun isWayBack(m: ChatMessage?): Boolean = m is ChatMessage.Notice && (m.code == NoticeCode.WENT_BACK || m.code == NoticeCode.WENT_BACK_TALK_ONLY)

    /** The id of the chat that this one was split off from at [m], or null when [m] is something else. */
    fun sourceOf(m: ChatMessage?): String? = (m as? ChatMessage.Notice)?.code?.takeIf { it.startsWith(NoticeCode.SPLIT_FROM) }?.removePrefix(NoticeCode.SPLIT_FROM)

    /** [chat] after the user went back to the message at [at]: it and everything behind it is gone, and what that cost stays counted. */
    fun cut(
        chat: List<ChatMessage>,
        at: Int,
        keepsCode: Boolean,
    ): List<ChatMessage> {
        val back = if (keepsCode) told(mark(NoticeCode.WENT_BACK_TALK_ONLY), "Kod olduğu gibi duruyor") else mark(NoticeCode.WENT_BACK)
        val split = chat.drop(at).firstOrNull { sourceOf(it) != null }
        val marks =
            when {
                split == null -> listOf(back)
                // The chat now begins earlier than where it was split off. When nothing was said in it yet, it was simply split off here.
                chat.dropWhile { it !== split }.none(::isSaid) -> listOf(splitFrom(sourceOf(split)!!))
                else -> listOf(splitFrom(sourceOf(split)!!), back)
            }
        // Whoever goes back twice in a row stands at the second place only.
        val stood = chat.take(at).indexOfLast { !isWayBack(it) && it !is ChatMessage.UsageRecord } + 1
        val before = chat.subList(stood, at).indexOfFirst(::isWayBack).let { if (it < 0) at else stood + it }
        return chat.take(before) + marks + chat.drop(before).filterIsInstance<ChatMessage.UsageRecord>()
    }

    /** How a new chat begins that goes on from right before the message at [at] in [chat]. What it cost so far belongs to [chat]. */
    fun splitOff(
        chat: List<ChatMessage>,
        at: Int,
        id: String,
    ): List<ChatMessage> {
        val split = chat.indexOfLast { sourceOf(it) != null }
        // The runner does not know a chat in which nothing was said since it was split off, only the one it came from.
        val source = if (split >= 0 && chat.drop(split).none(::isSaid)) sourceOf(chat[split])!! else id
        return chat.take(at).filterNot { it is ChatMessage.UsageRecord || isMark(it) } + splitFrom(source)
    }

    private fun splitFrom(chat: String) = told(mark(NoticeCode.SPLIT_FROM + chat), "Öncekisi olduğu gibi duruyor")

    /** [mark] with the news about the code. Older news of it are replaced, so the same can be told twice. */
    fun told(
        mark: ChatMessage.Notice,
        news: String,
        details: List<String> = emptyList(),
        failed: Boolean = false,
    ): ChatMessage.Notice {
        val words = listOf(wordsOf(mark.code.orEmpty()), news.trim()).filter { it.isNotEmpty() }
        return mark.copy(text = words.joinToString(SEPARATOR), detail = details.joinToString("\n").ifBlank { null }, isError = failed)
    }

    /** What [mark] says about the place, and what it says about the code. */
    fun partsOf(mark: ChatMessage.Notice): Pair<String, String> = wordsOf(mark.code.orEmpty()).let { it to mark.text.removePrefix(it).removePrefix(SEPARATOR) }

    private fun mark(code: String) = ChatMessage.Notice(wordsOf(code), code = code)

    private fun wordsOf(code: String): String = if (code.startsWith(NoticeCode.SPLIT_FROM)) "Yeni sohbet buradan başlıyor" else "Sohbet buraya geri sarıldı"

    private fun isSaid(m: ChatMessage) = m is ChatMessage.User
}
