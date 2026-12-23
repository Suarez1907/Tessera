package com.suarez.coder.vps.conversation

/** How much of a stored chat the user still sees. It is all of it, unless they went back to an earlier point. */
internal class ShownPart(
    /** How many of the things that the user said are still there. */
    val said: Int,
    /** The first entry of the client's history that stands behind the last of them. */
    val next: Int,
) {
    companion object {
        /** Null when nothing of the stored chat is in [chat], so nobody can tell. */
        fun of(
            stored: List<Said>,
            chat: ConversationSpec,
        ): ShownPart? {
            val known =
                chat.history
                    .mapIndexedNotNull { i, turn -> if (turn.fromUser) i to StoredConversation.fingerprint(turn.text) else null }
                    .filter { (_, text) -> stored.any { it.text == text } }
            val last = known.lastOrNull() ?: return null

            // The same words can stand in a chat more than once, "go on" for example. What was said before them tells which these are.
            fun alikeUpTo(at: Int): Int = (0..minOf(at, known.lastIndex)).takeWhile { stored[at - it].text == known[known.lastIndex - it].second }.size
            val places = stored.indices.filter { stored[it].text == last.second }
            val at = (if (chat.showsAll) places else places.asReversed()).maxBy(::alikeUpTo)
            return ShownPart(at + 1, last.first + 1)
        }
    }
}
