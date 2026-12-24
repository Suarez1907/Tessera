package com.suarez.coder.vps.core

import org.json.JSONObject

/**
 * Breaks a search that goes in circles. A turn is idle when it changed no file and its results hold almost no line the
 * conversation did not show before. Comparing the calls is not enough: a small model in such a loop changes its command
 * a little every time and gets the same lines back.
 *
 * After a few idle turns in a row the model is told so. When it goes on all the same, or makes the same calls over and over, these turns are cut from the end of
 * the conversation and one message lists them instead. Small models copy what they see themselves doing, so a page of
 * near-equal calls invites the next one; the list stays, because a model that cannot see what it tried tries it again.
 * Only the end is cut, so the cached beginning keeps its bytes. Nothing is forbidden. [CoreSession.standstills] counts
 * these notes, and [CoreLoop] asks for the answer when a chat that changed nothing collects several.
 */
internal class LoopLayer(
    private val host: CoreHost,
    /** In a chat the reading may be for a question, so the advice has a way out for that. */
    private val talk: Boolean = false,
) : CoreLayer {
    override val id = "loop"
    override val cost = LayerCost.FREE

    private class IdleTurn(
        /** Index of the model's reply in the conversation. */
        val start: Int,
        val calls: List<String>,
        val news: List<String>,
        val failedEdit: Boolean,
        /** True when the turn only looked something up. Waiting for a long command may well take the same call several times. */
        val lookups: Boolean,
    )

    private val seen = HashSet<String>()
    private val idle = ArrayList<IdleTurn>()
    private var editSeq = 0
    private var compactions = 0
    private var rewinds = 0

    /** Old output was shortened, so reading it again does bring something back. */
    private fun startAnewWhenShortened(session: CoreSession) {
        if (session.compactions == compactions) return
        compactions = session.compactions
        seen.clear()
        idle.clear()
    }

    /** The last replies made the very same calls. A model that is caught in this does not get out by a word at the end. */
    private val isCaught: Boolean get() = idle.size >= CAUGHT_AFTER && idle.takeLast(CAUGHT_AFTER).let { last -> last.all { it.lookups } && last.map { it.calls }.distinct().size == 1 }

    override suspend fun afterTurn(session: CoreSession): String {
        startAnewWhenShortened(session)
        var lines = 0
        val news = ArrayList<String>()
        for (result in session.turnResults) {
            val command = result.call.args.optString("command")
            for (line in result.text.lineSequence()) {
                val text = line.replaceFirst(LINE_PREFIX, "").trim()
                if (text.length < MIN_LINE_CHARS || NO_NEWS.containsMatchIn(text)) continue
                lines++
                // What the command itself printed, such as an `echo` between two parts, says nothing about the code.
                if (seen.add(text) && text !in command) news += line.trim()
            }
        }
        val changed = session.work.editSeq != editSeq
        editSeq = session.work.editSeq
        if (changed || (news.size > MAX_IDLE_NEWS && news.size * 10 >= lines)) {
            idle.clear()
            return ""
        }
        idle +=
            IdleTurn(
                start = session.messages.size - 1,
                calls = session.turnResults.map { describe(it.call) },
                news = news,
                failedEdit = session.turnResults.any { it.call.name == "edit_file" && it.text.startsWith("ERROR") },
                lookups = session.turnResults.all { it.call.name in CoreLoop.LOOKUPS },
            )
        if (idle.size != NOTE_AFTER) return ""
        session.advisedAtTurn = session.turns
        session.standstills++
        return "Your last $NOTE_AFTER replies changed no file and showed almost nothing you had not already seen. ${nextStep(session)}"
    }

    override suspend fun beforeCall(session: CoreSession) {
        startAnewWhenShortened(session)
        if (idle.size < REWIND_AFTER && !isCaught || rewinds >= MAX_REWINDS) return
        rewinds++
        val start = idle.first().start
        val cut = session.messages.subList(start, session.messages.size).toList()
        val text = rewindMessage(session)
        while (session.messages.size > start) session.messages.removeAt(session.messages.size - 1)
        // What the user or a delivery gate said in between still counts.
        session.messages += cut.filter { it.optString("role") == "user" }
        session.addUserMessage(text)
        session.contextTokens = 0L
        session.countedMessages = 0
        host.emit(
            "core_rewind",
            JSONObject().put("turn", session.turns).put("turnsCut", idle.size).put("message", "Döngü kırıldı: yeni bilgi getirmeyen son ${idle.size} tur konuşmadan çıkarıldı"),
        )
        idle.clear()
    }

    private fun rewindMessage(session: CoreSession): String =
        buildString {
            append("[harness] Your last ${idle.size} replies were taken out of this conversation, because they changed no file and showed almost nothing new. You had already run:")
            idle.flatMap { it.calls }.distinctBy { it.take(SAME_CALL_CHARS) }.takeLast(MAX_LISTED_CALLS).forEach { append("\n- ").append(it) }
            val news = idle.flatMap { it.news }.takeLast(MAX_LISTED_NEWS)
            if (news.isNotEmpty()) append("\nThe few new lines in them:\n").append(news.joinToString("\n") { it.take(MAX_NEWS_CHARS) })
            append("\nMore searching of this kind will not help. ").append(nextStep(session))
        }

    private fun nextStep(session: CoreSession): String =
        when {
            idle.any { it.failedEdit } ->
                "The edit does not apply because old_string is not in the file as you wrote it. Read the lines you want to change once more and copy two or three of them exactly."
            session.work.green -> "The change is tested. If nothing in the task is still open, call finish."
            session.work.editSeq > 0 -> "Go on with the change: make the next edit, or run the test that covers it."
            talk ->
                (if (session.work.siteLooks > 0) "What is empty in the example you opened stays empty however you read it: open another example, or say that it is not there. " else "") +
                    "If the user asked a question, answer it now from what you have read. If they asked for a change, name the files and functions you will change, and make the first edit in your next reply."
            else -> "You know enough to start: name the files and functions you will change, and make the first edit in your next reply. An edit that turns out wrong is quickly put right."
        }

    private fun describe(call: CoreToolCall): String {
        val args = call.args
        val what = args.optString("command").ifBlank { listOf("pattern", "path", "symbol", "start_line", "end_line").mapNotNull { k -> args.opt(k)?.toString()?.takeIf { it.isNotBlank() } }.joinToString(" ") }
        return "${call.name}: ${what.lineSequence().joinToString(" ") { it.trim() }.take(MAX_CALL_CHARS)}"
    }

    companion object {
        private const val NOTE_AFTER = 4
        private const val REWIND_AFTER = 8
        private const val CAUGHT_AFTER = 3
        private const val MAX_REWINDS = 3

        /** A turn with this many new lines, or fewer, taught the model next to nothing. */
        private const val MAX_IDLE_NEWS = 3
        private const val MIN_LINE_CHARS = 6

        /** Commands that start alike are one entry in the list of what was tried. */
        private const val SAME_CALL_CHARS = 80
        private const val MAX_LISTED_CALLS = 12
        private const val MAX_LISTED_NEWS = 20
        private const val MAX_CALL_CHARS = 160
        private const val MAX_NEWS_CHARS = 200

        /** `12|`, `12:`, `12-`, `path/File.kt:12:`: the same code line counts once, whichever tool showed it. */
        private val LINE_PREFIX = Regex("""^\s*(?:[\w@./-]+:)?\d+[|:\t-]""")

        /** Lines the harness or the shell adds. They differ from call to call without saying anything new. */
        private val NO_NEWS = Regex("""^(?:exit=|FILE |DIRECTORY |NO MATCHES|ERROR|SAME AS BEFORE|SKIPPED|BLOCKED|FINISH REJECTED|BUILD SUCCESSFUL|BUILD FAILED|\.\.\. \[|\[)""")
    }
}
