package com.suarez.coder.vps.core

/**
 * In a chat a reply without a tool call is the answer. Small models also stop at "Let me look at the file:" although they
 * meant to go on, so a reply that reads like that gets one more question before it counts.
 */
internal object TalkReply {
    const val ANNOUNCED_NUDGE =
        "[harness] If that reply announced something you still have to do, do it now with your tools. If it was your whole answer, reply with the one word done."

    private const val MAX_ANNOUNCEMENT_CHARS = 700
    private const val MAX_DONE_CHARS = 24
    private val NEXT_STEP =
        Regex(
            """[:…]\s*$|\.\.\.\s*$|\b(?:I'll|I’ll|I will|let me|I'm going to|I am going to|next,? I)\b""" +
                """|\p{L}+(?:eceğim|acağım)\b|\b(?:bakı|inceli|oku|arı|başlı|açı|düzelti|ekli|yazı|çalıştırı|kontrol edi|test edi|geçi|yapı)yorum\b""",
            RegexOption.IGNORE_CASE,
        )

    /** True when the last sentence of [text] says what comes next. A long text is an answer whatever its end says. */
    fun announces(text: String): Boolean {
        val whole = text.trim()
        if (whole.isEmpty() || whole.length > MAX_ANNOUNCEMENT_CHARS) return false
        val lastLine = whole.lines().last { it.isNotBlank() }
        return NEXT_STEP.containsMatchIn(lastLine.split(SENTENCE_END).last { it.isNotBlank() })
    }

    /**
     * The plan in the answer to [CoreLoop.STANDSTILL_WORD]: [text] without its last line, when that line is the word that
     * the model writes if it is to go on by itself. Null for an answer.
     */
    fun planIn(text: String): String? {
        val lines = text.trimEnd().lines()
        if (!GO.matches(lines.last())) return null
        return lines.dropLast(1).joinToString("\n").trimEnd().ifEmpty { null }
    }

    private val GO = Regex("""\s*[*_`]*GO[*_`]*[.!]?[*_`]*\s*""")

    fun isDone(text: String): Boolean = text.trim().length <= MAX_DONE_CHARS && text.contains("done", ignoreCase = true)

    private val SENTENCE_END = Regex("""(?<=[.!?])\s+""")
}
