package com.suarez.coder.vps.core

import org.json.JSONObject

/**
 * Puts a request into the words of the code, so that [PlaceSearch] can look it up: code is written in English, and a
 * request in Turkish shares hardly a word with it. The worker does this itself: with its words the search brought the right
 * file among the first five for 26 of 42 requests, with those of the small Nova for 21.
 */
internal object RequestWords {
    const val ROLE = "words"

    /** The search only helps, so a job does not wait long for it. Ergo needs three seconds, most of them while the worktree is made. */
    const val LIMIT_MS = 8_000L

    /** With room for a model that thinks before it writes. */
    const val MAX_TOKENS = 2_000
    private const val MAX_TASK_CHARS = 4_000
    private const val MIN_WORDS = 3
    private val WORD = Regex("""[\p{L}\d]+""")

    private val SYSTEM =
        """
        The message was written to an AI coding agent about its code base. Translate it into plain English, in the words a programmer would use in the names and comments of that code. Keep every part of it, and keep names, file names and error texts as they are. Behind the translation add other words for the same things that the code may use instead.

        Answer with one line and nothing else. When the message is only talk and not about any code, answer with -
        """.trimIndent()

    private const val GOES_ON = "It stands in a running chat that you cannot see. When it only goes on with what was said there and does not name what it is about, answer with - too."

    /** False when [task] names its places itself, which [TaskMap] looks up, or says too little to search for. */
    fun isWorthASearch(task: String): Boolean = WORD.findAll(task).count() >= MIN_WORDS && !TaskMap.namesCode(task)

    /** Null when [task] is in English already. [goesOn] is true for a message in a running chat. */
    fun question(
        task: String,
        goesOn: Boolean = false,
    ): List<JSONObject>? =
        if (LanguageLayer.isEnglish(task)) {
            null
        } else {
            listOf(JSONObject().put("role", "system").put("content", if (goesOn) "$SYSTEM $GOES_ON" else SYSTEM), JSONObject().put("role", "user").put("content", task.take(MAX_TASK_CHARS)))
        }

    /** What to look up, or blank when there is nothing. */
    fun read(answer: String): String = answer.replace(Regex("""\s+"""), " ").trim().takeIf { WORD.findAll(it).count() >= MIN_WORDS }.orEmpty()
}
