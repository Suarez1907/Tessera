package com.suarez.coder.vps.core

import com.suarez.coder.vps.llm.PictureParts
import org.json.JSONObject

/**
 * Shortens old tool output when the conversation nears the size limit.
 *
 * Every change to old messages makes the provider read the whole tail again at the full price, and a model that lost a file
 * reads it again. So this runs late (about 150K tokens), keeps the newest messages whole, removes as much as it can in
 * one go, and does not run again until the history has really grown.
 */
internal class HistoryCompactor(
    private var triggerTokens: Long,
    private val keepRecentMessages: Int,
) {
    private var nextTrigger = triggerTokens
    private var refusedAtTurn = -1

    fun compactIfNeeded(
        session: CoreSession,
        emit: (String, JSONObject) -> Unit,
    ): Boolean {
        if (sizeOf(session) < nextTrigger) return false
        return shortenUpTo(session.messages.size - keepRecentMessages, session, emit)
    }

    /**
     * Shortens newer output too, after the provider refused the conversation as too long, and all of it when that was not
     * enough. The window is smaller than assumed then, so later runs start earlier as well. False when nothing is left to
     * shorten.
     */
    fun makeRoom(
        session: CoreSession,
        emit: (String, JSONObject) -> Unit,
    ): Boolean {
        triggerTokens = minOf(triggerTokens, (sizeOf(session) * SHARE_OF_REFUSED).toLong())
        val refusedAgain = session.turns == refusedAtTurn
        refusedAtTurn = session.turns
        return (!refusedAgain && shortenUpTo(session.messages.size - KEEP_WHEN_REFUSED, session, emit)) || shortenUpTo(session.messages.size, session, emit)
    }

    private fun shortenUpTo(
        cutoff: Int,
        session: CoreSession,
        emit: (String, JSONObject) -> Unit,
    ): Boolean {
        if (cutoff <= FIRST_COMPACTABLE) return false
        val before = sizeOf(session)
        var savedChars = 0L
        for (i in FIRST_COMPACTABLE until cutoff) {
            val message = session.messages[i]
            val shorter = shorten(message) ?: continue
            savedChars += visibleChars(message) - visibleChars(shorter)
            session.messages[i] = shorter
        }
        val savedTokens = (savedChars / CHARS_PER_TOKEN).toLong()
        val after = (before - savedTokens).coerceAtLeast(0L)
        // The next run waits until the history grew by a useful amount, even when little could be removed now.
        nextTrigger = maxOf(triggerTokens, after + triggerTokens / 3)
        if (savedChars <= 0L) return false
        session.forgetSignedThoughts()
        session.compactions++
        session.contextTokens = after
        session.countedMessages = session.messages.size
        session.addUserMessage(stateNote(session))
        emit(
            "context_compacted",
            JSONObject()
                .put("harness", "core")
                .put("estimatedTokensBefore", before)
                .put("estimatedTokensAfter", after)
                .put("savedChars", savedChars)
                .put("message", "Eski araç çıktıları kısaltıldı: ~$before → ~$after token"),
        )
        return true
    }

    private fun stateNote(session: CoreSession): String =
        buildString {
            append("[harness] Older tool output in this conversation was shortened to save space. The files on disk are unchanged.")
            val edited = session.work.editedFiles
            if (edited.isNotEmpty()) append("\nFiles you edited so far: ").append(edited.joinToString(", "))
            session.work.lastCheck?.let { check ->
                val stale = if (check.editSeq == session.work.editSeq) "" else ", before your latest edits"
                append("\nLast check: ").append(check.command.take(200)).append(if (check.passed) " passed" else " failed").append(stale)
                if (check.failures.isNotEmpty()) append("\n").append(check.failures.take(6).joinToString("\n") { "- ${it.take(200)}" })
            }
            append("\nGo on with the task.")
        }

    companion object {
        /** The system message and the task are never touched. */
        private const val FIRST_COMPACTABLE = 2
        private const val KEEP_WHEN_REFUSED = 4
        private const val SHARE_OF_REFUSED = 0.7
        private const val KEEP_TOOL_CHARS = 300
        private const val KEEP_ARG_CHARS = 200
        private const val STUB_MARGIN = 200
        private const val CHARS_PER_TOKEN = 3.5
        private val BULKY_ARGS = listOf("content", "old_string", "new_string", "command")

        /**
         * [messages] with the bulky parts of all but the newest [keep] cut down. This is for a chat that goes on after a
         * pause: the provider has forgotten the conversation by then and reads all of it at the full price anyway. The
         * private reasoning goes too, because some providers accept it only behind the very messages it was written after.
         */
        fun shortened(
            messages: List<JSONObject>,
            keep: Int,
        ): List<JSONObject> = withoutReasoning(messages.mapIndexed { i, message -> if (i in FIRST_COMPACTABLE until messages.size - keep) shorten(message) ?: message else message })

        /** [messages] for another model than the one that wrote them. */
        fun withoutReasoning(messages: List<JSONObject>): List<JSONObject> =
            messages.map { message -> if (CoreLoop.REASONING_KEYS.none(message::has)) message else JSONObject(message.toString()).also { copy -> CoreLoop.REASONING_KEYS.forEach(copy::remove) } }

        /** A shorter copy of an old message, or null when there is nothing worth removing. */
        private fun shorten(message: JSONObject): JSONObject? {
            when (message.optString("role")) {
                "tool" -> {
                    val content = message.optString("content")
                    if (content.length <= KEEP_TOOL_CHARS + STUB_MARGIN) return null
                    val stub = content.take(KEEP_TOOL_CHARS) + "\n... [older output shortened by ${content.length - KEEP_TOOL_CHARS} chars; call the tool again if you need it]"
                    return JSONObject(message.toString()).put("content", stub)
                }
                "assistant" -> {
                    val copy = JSONObject(message.toString())
                    var changed = false
                    for (key in CoreLoop.REASONING_KEYS) if (copy.remove(key) != null) changed = true
                    val calls = copy.optJSONArray("tool_calls")
                    for (c in 0 until (calls?.length() ?: 0)) {
                        val fn = calls!!.optJSONObject(c)?.optJSONObject("function") ?: continue
                        val args = runCatching { JSONObject(fn.optString("arguments")) }.getOrNull() ?: continue
                        val edits = args.optJSONArray("edits")
                        for (part in listOf(args) + (0 until (edits?.length() ?: 0)).mapNotNull { edits!!.optJSONObject(it) }) {
                            if (shortenArgs(part)) changed = true
                        }
                        fn.put("arguments", args.toString())
                    }
                    return copy.takeIf { changed }
                }
                else -> return null
            }
        }

        private fun shortenArgs(args: JSONObject): Boolean {
            var changed = false
            for (key in BULKY_ARGS) {
                val value = args.opt(key) as? String ?: continue
                if (value.length <= KEEP_ARG_CHARS + STUB_MARGIN) continue
                args.put(key, value.take(KEEP_ARG_CHARS) + " ... [${value.length - KEEP_ARG_CHARS} more chars, already applied]")
                changed = true
            }
            return changed
        }

        /** Size of the conversation in tokens: what the provider counted, plus an estimate for the messages added since. */
        fun sizeOf(session: CoreSession): Long {
            val counted = if (session.contextTokens > 0L) session.countedMessages.coerceIn(0, session.messages.size) else 0
            val added = session.messages.subList(counted, session.messages.size).sumOf(::visibleChars)
            return session.contextTokens + (added / CHARS_PER_TOKEN).toLong()
        }

        /**
         * Length of a message without the model's private reasoning. Some providers return that as an encrypted block many
         * times longer than the tokens they count for it, which made a 44K-token history look like 94K.
         */
        private fun visibleChars(message: JSONObject): Long =
            PictureParts.lengthOf(message) - CoreLoop.REASONING_KEYS.sumOf { message.opt(it)?.toString()?.length?.toLong() ?: 0L }
    }
}
