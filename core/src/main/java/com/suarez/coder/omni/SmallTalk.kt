package com.suarez.coder.omni

/**
 * Answers a message that is nothing but a greeting, thanks or a goodbye. There is no task in it, so it needs no model, no
 * network and no money, and the answer is there at once. One word more, and the message goes to the model as always.
 */
object SmallTalk {
    private enum class Kind { GREETING, THANKS, GOODBYE }

    private class Phrase(
        val words: List<String>,
        val kind: Kind,
        val answer: String,
    )

    private const val ASK = "Ne yapalım?"
    private const val ASK_ENGLISH = "What shall we do?"
    private const val WELCOME = "Rica ederim."
    private const val WELCOME_ENGLISH = "You're welcome."
    private const val BYE = "Görüşürüz!"
    private const val BYE_ENGLISH = "See you!"
    private const val MAX_CHARS = 60

    /** Written without Turkish letters, like the message they are compared with. Longer phrases come first. */
    private val PHRASES =
        listOf(
            phrase("selamun aleykum", Kind.GREETING, "Aleyküm selam!"),
            phrase("selamunaleykum", Kind.GREETING, "Aleyküm selam!"),
            phrase("iyi aksamlar", Kind.GREETING, "İyi akşamlar!"),
            phrase("iyi gunler", Kind.GREETING, "İyi günler!"),
            phrase("good morning", Kind.GREETING, "Good morning!"),
            phrase("good evening", Kind.GREETING, "Good evening!"),
            phrase("gunaydin", Kind.GREETING, "Günaydın!"),
            phrase("merhabalar", Kind.GREETING, "Merhaba!"),
            phrase("merhaba", Kind.GREETING, "Merhaba!"),
            phrase("mrb", Kind.GREETING, "Merhaba!"),
            phrase("selamlar", Kind.GREETING, "Selam!"),
            phrase("selam", Kind.GREETING, "Selam!"),
            phrase("slm", Kind.GREETING, "Selam!"),
            phrase("hello", Kind.GREETING, "Hello!"),
            phrase("hi", Kind.GREETING, "Hi!"),
            phrase("hey", Kind.GREETING, "Hey!"),
            phrase("tesekkur ederim", Kind.THANKS, WELCOME),
            phrase("tesekkur ederiz", Kind.THANKS, WELCOME),
            phrase("tesekkurler", Kind.THANKS, WELCOME),
            phrase("sag ol", Kind.THANKS, WELCOME),
            phrase("sag olun", Kind.THANKS, WELCOME),
            phrase("sagol", Kind.THANKS, WELCOME),
            phrase("sagolun", Kind.THANKS, WELCOME),
            phrase("eyvallah", Kind.THANKS, WELCOME),
            phrase("thank you", Kind.THANKS, WELCOME_ENGLISH),
            phrase("thanks", Kind.THANKS, WELCOME_ENGLISH),
            phrase("iyi geceler", Kind.GOODBYE, "İyi geceler!"),
            phrase("good night", Kind.GOODBYE, "Good night!"),
            phrase("gorusuruz", Kind.GOODBYE, BYE),
            phrase("hosca kal", Kind.GOODBYE, BYE),
            phrase("hoscakal", Kind.GOODBYE, BYE),
            phrase("see you", Kind.GOODBYE, BYE_ENGLISH),
            phrase("bye", Kind.GOODBYE, BYE_ENGLISH),
        ).sortedByDescending { it.words.size }

    /** Words that may stand beside such a phrase without giving the message another meaning. */
    private val BESIDE = setOf("tessera", "cok", "tekrar", "hocam", "a", "lot", "very", "much", "so", "there")

    /** What to say to [message], or null when it needs a model. */
    fun replyTo(message: String): String? {
        if (message.length > MAX_CHARS || '?' in message) return null
        val words = OmniCapabilityRouter.foldTurkish(message).split(NO_LETTER).filter { it.isNotEmpty() }
        if (message.any { it.isDigit() }) return null
        val found = ArrayList<Phrase>()
        var at = 0
        while (at < words.size) {
            val phrase = PHRASES.firstOrNull { words.subList(at, words.size).take(it.words.size) == it.words }
            if (phrase == null && words[at] !in BESIDE) return null
            phrase?.let(found::add)
            at += phrase?.words?.size ?: 1
        }
        // Who says hello and thanks in one message has said thanks, and who says goodbye wants nothing more.
        val meant = found.maxByOrNull { it.kind } ?: return null
        if (meant.kind != Kind.GREETING) return meant.answer
        return "${meant.answer} ${if (meant.answer in ENGLISH_GREETINGS) ASK_ENGLISH else ASK}"
    }

    private val ENGLISH_GREETINGS = setOf("Good morning!", "Good evening!", "Hello!", "Hi!", "Hey!")
    private val NO_LETTER = Regex("[^\\p{L}]+")

    private fun phrase(
        words: String,
        kind: Kind,
        answer: String,
    ) = Phrase(words.split(' '), kind, answer)
}
