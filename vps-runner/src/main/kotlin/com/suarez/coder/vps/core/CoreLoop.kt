package com.suarez.coder.vps.core

import com.suarez.coder.diff.UnifiedDiff
import com.suarez.coder.vps.llm.ClaudeMessagesClient
import com.suarez.coder.vps.llm.Picture
import com.suarez.coder.vps.llm.UserMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

/**
 * The worker loop of a Tessera job: one conversation, the model calls tools until it calls `finish`.
 *
 * The rules the measurements left standing:
 * - The history only grows. Old messages keep their bytes, so almost all input is read from the provider's cache.
 *   The one exception is [HistoryCompactor], which runs late and rarely.
 * - Nothing blocks the model from reading or running commands. Only the turn and budget limits end a job.
 * - The job ends with an explicit `finish`, and the harness checks the work itself before it accepts one. In a chat ([talk])
 *   it also ends with a plain answer, as long as no file changed.
 * - Everything else is a [CoreLayer] that can be switched off, and one that breaks is dropped without ending the job.
 */
internal class CoreLoop(
    private val toolbox: CoreToolbox,
    private val layers: List<CoreLayer>,
    private val limits: CoreLimits,
    private val host: CoreHost,
    private val compactor: HistoryCompactor = HistoryCompactor(limits.compactAtTokens, limits.keepRecentMessages),
    /** Leaves the model's private reasoning out of the history, which makes every later call smaller. */
    private val dropReasoning: Boolean = false,
    /** True when the job is one message of a running chat, which may need an answer instead of work. */
    private val talk: Boolean = false,
) {
    suspend fun run(session: CoreSession): CoreOutcome =
        try {
            work(session)
        } finally {
            toolbox.endCommands()
        }

    private suspend fun work(session: CoreSession): CoreOutcome {
        toolbox.sync(session)
        session.passes++
        session.finishRejections = 0
        val editsBefore = session.work.editSeq
        var standstillsBefore = session.standstills
        var emptyReplies = 0
        var textOnlyReplies = 0
        var announced: Announced? = null
        var hasPlanned = false
        while (true) {
            host.checkpoint()
            host.userMessages().forEach {
                session.hear(it)
                announced = null
                hasPlanned = false
                standstillsBefore = session.standstills
            }

            fun changedNothing() = session.work.editSeq == editsBefore && toolbox.changedPaths().isEmpty()
            limitReached(session)?.let { limit ->
                return (if (talk && changedNothing()) lastWord(session) else null) ?: forcedStop(session, limit)
            }
            if (talk && session.standstills - standstillsBefore >= MAX_STANDSTILLS && changedNothing()) {
                host.emit("status", JSONObject().put("message", "Arama aynı yerde dönüyor (adım ${session.turns}); işçiden bulduklarını yazması istendi"))
                lastWord(session, STANDSTILL_WORD)?.let { word ->
                    val plan = TalkReply.planIn(word.summary) ?: return word
                    if (hasPlanned) return answered(session, plan)
                    // The user asked for a change and the model knows which one, so it goes on by itself, once.
                    hasPlanned = true
                    say(session, plan)
                    session.addUserMessage(GO_ON)
                }
                standstillsBefore = session.standstills
            }
            compactor.compactIfNeeded(session, host::emit)
            layers.forEach { layer -> guarded(session, layer, Unit) { layer.beforeCall(session) } }

            session.turns++
            val startedNs = System.nanoTime()
            val reply =
                try {
                    WrittenCalls.recovered(host.callWorker(session.messages.toList(), toolbox.definitions), toolbox.names)
                } catch (e: IOException) {
                    if (CONTEXT_OVERFLOW.containsMatchIn(e.message.orEmpty()) && compactor.makeRoom(session, host::emit)) {
                        session.turns--
                        continue
                    }
                    if (REFUSED_THOUGHTS.containsMatchIn(e.message.orEmpty()) && session.forgetSignedThoughts()) {
                        session.turns--
                        continue
                    }
                    if (REFUSED_PICTURES.containsMatchIn(e.message.orEmpty()) && session.replacePictures(host::inWords)) {
                        session.turns--
                        continue
                    }
                    if (isEmptyReplyError(e)) null else announced?.let { return answeredBefore(session, it) } ?: throw e
                }
            if (reply != null) account(session, reply, startedNs)

            val lost = reply?.lostCall
            if (reply == null || (reply.toolCalls.isEmpty() && (reply.text.isBlank() || lost != null))) {
                emptyReplies++
                // A reply that is only reasoning goes back as it came, so the model can continue the thought.
                val thought = reply?.takeIf { !dropReasoning && hasReasoning(it.rawMessage) }
                val cut = reply?.truncated == true
                emitRetry(session, if (lost != null) "core_lost_call" else if (cut && thought != null) "core_cut_thought" else "core_empty_response", emptyReplies)
                if (emptyReplies > MAX_EMPTY_REPLIES) return forcedStop(session, CoreStop.EMPTY)
                if (thought != null) session.messages += historyMessage(thought)
                session.addUserMessage(if (lost != null) lostCallNudge(lost) else if (!cut) EMPTY_REPLY_NUDGE else if (thought != null) CUT_THOUGHT_NUDGE else CUT_REPLY_NUDGE)
                continue
            }
            emptyReplies = 0
            session.messages += historyMessage(reply)
            if (talk && reply.toolCalls.isEmpty() && (session.work.editSeq == editsBefore || toolbox.changedPaths().isEmpty() || host.isTakenBack())) {
                val earlier = announced
                if (earlier != null && TalkReply.isDone(reply.text)) return answeredBefore(session, earlier)
                if (earlier != null || !TalkReply.announces(reply.text)) return answered(session, reply.text)
                announced = Announced(reply.text, session.messages.size)
                say(session, reply.text)
                session.addUserMessage(TalkReply.ANNOUNCED_NUDGE)
                continue
            }
            announced = null
            if (reply.text.isNotBlank()) {
                session.lastSummary = reply.text
                if (talk) say(session, reply.text)
            }

            if (reply.toolCalls.isEmpty()) {
                textOnlyReplies++
                emitRetry(session, "core_text_only", textOnlyReplies)
                // The first plain text gets a reminder; the next one counts as a finish and is checked like one.
                if (textOnlyReplies <= MAX_TEXT_ONLY_NUDGES) {
                    session.addUserMessage(TEXT_ONLY_NUDGE)
                    continue
                }
                val rejection = finishRejection(session, reply.text) ?: return finished(session)
                session.addUserMessage(rejection)
                showPictures(session, emptyMap())
                continue
            }
            textOnlyReplies = 0
            if (runTools(session, reply)) return finished(session)
            if (lost != null) session.addUserMessage(lostCallNudge(lost))
        }
    }

    /** A reply that may only have said what comes next, and how long the conversation was with it. */
    private class Announced(
        val text: String,
        val messages: Int,
    )

    /** The reply was the answer after all. The question about it leaves the conversation again; nothing behind it depends on it. */
    private fun answeredBefore(
        session: CoreSession,
        reply: Announced,
    ): CoreOutcome {
        session.messages.subList(reply.messages, session.messages.size).clear()
        return answered(session, reply.text)
    }

    private fun answered(
        session: CoreSession,
        text: String,
    ): CoreOutcome {
        session.lastSummary = text
        toolbox.endCommands()
        return outcome(session, CoreStop.ANSWERED)
    }

    /** Who asked something gets an answer for the money and the time, not only the news that they are used up. Null when the model gives none. */
    private suspend fun lastWord(
        session: CoreSession,
        nudge: String = LAST_WORD,
    ): CoreOutcome? {
        val before = session.messages.size
        session.addUserMessage(nudge)
        session.turns++
        val startedNs = System.nanoTime()
        // The tools stay, because some providers refuse a conversation with calls but without tools. None of them runs.
        val reply =
            try {
                WrittenCalls.recovered(host.callWorker(session.messages.toList(), toolbox.definitions), toolbox.names)
            } catch (_: IOException) {
                null
            }
        reply?.let { account(session, it, startedNs) }
        val finish = reply?.toolCalls?.map(ToolCallNormalizer::normalize)?.firstOrNull { it.name == FINISH }
        val text = finish?.args?.optString("summary").orEmpty().ifBlank { reply?.text.orEmpty() }.trim()
        if (text.isEmpty()) {
            session.messages.subList(before, session.messages.size).clear()
            // The user reads the number of steps of the work, and this was none.
            session.turns--
            return null
        }
        session.messages += JSONObject().put("role", "assistant").put("content", text)
        return answered(session, text)
    }

    /** What the user reads when a chat's money or its steps end in the middle of a change. Null when the model says nothing. */
    suspend fun partingWord(session: CoreSession): String? = lastWord(session, PARTING_WORD)?.summary

    /** Shows the user what the model writes on its way. */
    private fun say(
        session: CoreSession,
        text: String,
    ) = host.emit("assistant", JSONObject().put("turn", session.turns).put("progress", true).put("message", text))

    /** Runs the calls of one reply in order. Returns true when a `finish` was accepted. */
    private suspend fun runTools(
        session: CoreSession,
        reply: CoreReply,
    ): Boolean {
        var accepted = false
        var failedEdit: String? = null
        var failedCheck = false
        val results = ArrayList<JSONObject>(reply.toolCalls.size)
        val seen = ArrayList<CoreToolResult>(reply.toolCalls.size)
        // An edit that did not fit is often put right by reading the same lines again.
        val readsAnew = session.turnResults.any { toolbox.isEdit(it.call) && it.text.startsWith("ERROR") }
        val pictures = LinkedHashMap<String, Picture>()
        for (raw in reply.toolCalls) {
            val call = ToolCallNormalizer.normalize(raw)
            host.checkpoint()
            session.toolCalls++
            emitToolCall(session, call)
            val startedNs = System.nanoTime()
            val editBefore = failedEdit
            var outcome: CoreToolbox.ToolResult? = null
            val text =
                when {
                    accepted -> "SKIPPED: finish was accepted earlier in this reply."
                    call.name == FINISH && editBefore != null ->
                        "FINISH REJECTED: the edit of $editBefore in this reply failed. Fix it and check again before finishing."
                    call.name == FINISH && failedCheck ->
                        "FINISH REJECTED: the check in this reply failed. Fix the cause, or say in the summary why it has nothing to do with your change, and call finish again."
                    call.name == FINISH -> {
                        val summary = call.args.optString("summary").trim().ifBlank { reply.text.trim() }
                        if (summary.isNotBlank()) session.lastSummary = summary
                        val rejection = finishRejection(session, summary)
                        accepted = rejection == null
                        rejection ?: "OK: Finished."
                    }
                    editBefore != null && toolbox.isCheck(call) ->
                        "SKIPPED: the edit of $editBefore in this reply failed, so this check would test the old code. Fix the edit first."
                    else -> {
                        val checks = session.work.checks.size
                        val swap = swapFor(session, call)
                        if (!toolbox.isAboutASite(call)) host.beforeTool(toolbox.isEdit(call) || toolbox.isCheck(call))
                        val told = if (swap == null) call else CoreToolCall(call.id, call.name, JSONObject(call.args.toString()).put("command", swap.command))
                        // A job that is stopped interrupts the thread, so a build does not run on without it.
                        outcome = runInterruptible(Dispatchers.IO) { toolbox.execute(told, session) }
                        outcome.failedEditPath?.let { failedEdit = it }
                        if (session.work.checks.size > checks) failedCheck = session.work.lastCheck?.passed == false
                        when {
                            swap != null -> "${outcome.text}\n[harness] ${swap.note}"
                            call.name in LOOKUPS && !readsAnew && stands(outcome.text, session.messages + results) -> SAME_AGAIN
                            else -> outcome.text
                        }
                    }
                }
            emitToolResult(session, call, text, outcome, startedNs)
            seen += CoreToolResult(call, text)
            outcome?.picture?.let { pictures[toolbox.targetOf(call)] = it }
            results +=
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", raw.id)
                    .put("name", raw.name)
                    .put("content", text)
        }
        session.turnResults = seen
        if (!accepted) {
            val notes = toolbox.commandNews(session) + layers.map { layer -> guarded(session, layer, "") { layer.afterTurn(session) } }.filter { it.isNotBlank() }
            if (notes.isNotEmpty()) {
                val last = results.last()
                last.put("content", last.optString("content") + notes.joinToString("") { "\n\n[harness] $it" })
                host.emit("core_note", JSONObject().put("turn", session.turns).put("message", notes.joinToString(" · ").take(400)))
            }
        }
        session.messages += results
        if (!accepted) showPictures(session, pictures)
        return accepted
    }

    /** Shows the worker what it [opened] and what the harness wants it to see. */
    private suspend fun showPictures(
        session: CoreSession,
        opened: Map<String, Picture>,
    ) {
        val pictures = opened + session.toShow
        session.toShow.clear()
        if (pictures.isNotEmpty()) session.show(host.forWorker(UserMessage(PictureWords.opened(pictures.keys), pictures.values.toList())))
    }

    /** True when a tool result in [messages] already says all of [text]. */
    private fun stands(
        text: String,
        messages: List<JSONObject>,
    ): Boolean = text.length >= MIN_REPEATED_CHARS && messages.any { it.optString("role") == "tool" && (it.opt("content") as? String)?.startsWith(text) == true }

    private suspend fun swapFor(
        session: CoreSession,
        call: CoreToolCall,
    ): CommandSwap? {
        if (call.name != "run_shell") return null
        val command = call.args.optString("command")
        return layers.firstNotNullOfOrNull { layer -> guarded(session, layer, null) { layer.onCommand(command, session) } }
    }

    /** Asks the layers whether the job may end. Null accepts the finish. */
    private suspend fun finishRejection(
        session: CoreSession,
        summary: String,
    ): String? {
        if (session.finishRejections >= MAX_FINISH_REJECTIONS || host.isTakenBack()) return null
        val running = toolbox.openCommands()
        if (running.isNotEmpty()) return rejected(session, "commands", running)
        if (toolbox.endCommands()) toolbox.sync(session)
        for (layer in layers) {
            val gaps = guarded(session, layer, emptyList()) { layer.onFinish(session, summary) }
            if (gaps.isEmpty()) continue
            return rejected(session, layer.id, gaps)
        }
        return null
    }

    private fun rejected(
        session: CoreSession,
        by: String,
        gaps: List<String>,
    ): String {
        session.finishRejections++
        host.emit(
            "contract_check",
            JSONObject()
                .put("turn", session.turns)
                .put("layer", by)
                .put("nudge", session.finishRejections)
                .put("maxNudges", MAX_FINISH_REJECTIONS)
                .put("gapCount", gaps.size)
                .put("message", gaps.joinToString(" · ").take(300)),
        )
        return gaps.joinToString("\n", prefix = "FINISH REJECTED. Do this first, then call finish again:\n") { "- $it" }
    }

    private fun limitReached(session: CoreSession): CoreStop? =
        when {
            limits.maxBudgetUsd > 0.0 && spent(session) >= limits.maxBudgetUsd -> CoreStop.BUDGET
            session.turns >= limits.maxTurns + (session.passes - 1) * CoreLimits.REPAIR_TURNS -> CoreStop.TURNS
            else -> null
        }

    private suspend fun forcedStop(
        session: CoreSession,
        stop: CoreStop,
    ): CoreOutcome {
        host.emit(
            "status",
            JSONObject().put(
                "message",
                "Çekirdek döngü durdu: ${stop.wire} (tur ${session.turns}/${limits.maxTurns}, " +
                    "${usd(spent(session))} / ${if (limits.maxBudgetUsd > 0.0) usd(limits.maxBudgetUsd) else "sınırsız"} USD)",
            ),
        )
        if (toolbox.endCommands()) toolbox.sync(session)
        layers.forEach { layer -> guarded(session, layer, Unit) { layer.onForcedStop(session, stop) } }
        return outcome(session, stop)
    }

    private fun finished(session: CoreSession): CoreOutcome = outcome(session, CoreStop.FINISHED)

    private fun outcome(
        session: CoreSession,
        stop: CoreStop,
    ): CoreOutcome =
        CoreOutcome(
            stop = stop,
            summary =
                session.lastSummary.ifBlank {
                    "Worker stopped (${stop.wire}) after ${session.turns} turns and ${session.toolCalls} tool calls."
                },
            turns = session.turns,
            toolCalls = session.toolCalls,
            changedFiles = toolbox.changedPaths(),
            costUsd = session.costUsd,
            verified = session.work.green,
        )

    /** Runs one hook. A layer that throws is dropped for the rest of the job; an error that ends the job passes through. */
    private suspend inline fun <T> guarded(
        session: CoreSession,
        layer: CoreLayer,
        fallback: T,
        block: () -> T,
    ): T {
        if (layer.id in session.disabledLayers) return fallback
        return try {
            block()
        } catch (t: Throwable) {
            if (host.endsJob(t)) throw t
            session.disabledLayers += layer.id
            host.emit(
                "core_layer_off",
                JSONObject()
                    .put("layer", layer.id)
                    .put("turn", session.turns)
                    .put("error", t.javaClass.simpleName)
                    .put("message", "Katman kapatıldı, iş sürüyor: ${layer.id} (${t.javaClass.simpleName})"),
            )
            fallback
        }
    }

    private fun account(
        session: CoreSession,
        reply: CoreReply,
        startedNs: Long,
    ) {
        session.costUsd += reply.costUsd
        if (reply.promptTokens > 0L) {
            session.contextTokens = reply.promptTokens + reply.completionTokens
            session.countedMessages = session.messages.size + 1 // this reply is added next
        }
        val cachePct = if (reply.promptTokens > 0L) reply.cachedTokens * 100L / reply.promptTokens else 0L
        host.emit(
            "cache",
            JSONObject()
                .put("round", session.turns)
                .put("inputTokens", reply.promptTokens)
                .put("cachedTokens", reply.cachedTokens)
                .put("outputTokens", reply.completionTokens)
                .put("cachePct", cachePct)
                .put("toolCalls", reply.toolCalls.size)
                .put("truncated", reply.truncated)
                .put("durationMs", (System.nanoTime() - startedNs) / 1_000_000L)
                .put("costUsd", reply.costUsd)
                .put("message", "KV-cache · tur ${session.turns} · %$cachePct"),
        )
    }

    private fun spent(session: CoreSession): Double = host.spentUsd() ?: session.costUsd

    private fun historyMessage(reply: CoreReply): JSONObject {
        val message = JSONObject(reply.rawMessage.toString())
        if (message.optString("role").isBlank()) message.put("role", "assistant")
        if (dropReasoning) REASONING_KEYS.forEach { message.remove(it) }
        return message
    }

    private fun emitRetry(
        session: CoreSession,
        reason: String,
        attempt: Int,
    ) = host.emit(
        "llm_retry",
        JSONObject()
            .put("turn", session.turns)
            .put("attempt", attempt)
            .put("reason", reason)
            .put(
                "message",
                when (reason) {
                    "core_text_only" -> "Araçsız metin yanıtı; araç ya da finish istendi"
                    "core_cut_thought" -> "Uzayan düşünme kesildi; düşünce korundu, araç çağrısı istendi"
                    else -> "Boş yanıt ($attempt/$MAX_EMPTY_REPLIES); devam ediliyor"
                },
            ),
    )

    private fun emitToolCall(
        session: CoreSession,
        call: CoreToolCall,
    ) = host.emit(
        "tool_call",
        JSONObject()
            .put("turn", session.turns)
            .put("step", session.toolCalls)
            .put("tool", call.name)
            .put("argsPreview", call.args.toString().take(300))
            .put("target", toolbox.targetOf(call))
            .put("message", "[${session.turns}] ${call.name}"),
    )

    private fun emitToolResult(
        session: CoreSession,
        call: CoreToolCall,
        text: String,
        outcome: CoreToolbox.ToolResult?,
        startedNs: Long,
    ) {
        val changes = outcome?.changes.orEmpty()
        val payload =
            JSONObject()
                .put("turn", session.turns)
                .put("step", session.toolCalls)
                .put("tool", call.name)
                .put("target", toolbox.targetOf(call))
                .put("durationMs", (System.nanoTime() - startedNs) / 1_000_000L)
                .put("failed", text.startsWith("ERROR") || text.startsWith("BLOCKED"))
                .put("testsGreen", session.work.green && session.work.lastCheck?.kind == BuildCommands.Kind.TEST)
                .put("chars", text.length)
                .put("preview", text.take(PREVIEW_CHARS))
        // What went wrong stands at the end of a command's output.
        if (call.name == "run_shell" && text.length > PREVIEW_CHARS) payload.put("tail", text.takeLast(TAIL_CHARS))
        EXIT_CODE.matchAt(text, 0)?.let { payload.put("exitCode", it.groupValues[1].toInt()) }
        if (changes.isNotEmpty()) {
            payload
                .put("diff", changes.joinToString("\n") { it.text }.take(MAX_DIFF_CHARS))
                .put("added", changes.sumOf { it.added })
                .put("removed", changes.sumOf { it.removed })
        }
        outcome?.picture?.let(host::keepPicture)?.let { payload.put("picture", it) }
        host.emit("tool_result", payload)
    }

    companion object {
        const val FINISH = "finish"
        const val MAX_EMPTY_REPLIES = 6
        const val MAX_TEXT_ONLY_NUDGES = 1

        /** After this many rejections the finish is accepted, so a wrong check can never trap a job. */
        const val MAX_FINISH_REJECTIONS = 8

        /** Message keys that carry the model's private reasoning, per provider. */
        val REASONING_KEYS =
            listOf("reasoning_content", "converse_reasoning_blocks", ClaudeMessagesClient.BLOCKS, "reasoning", "reasoning_details", "thinking", "thinking_signature")

        /** Tools that only show something, so the same result may be told by pointing to it. */
        val LOOKUPS = setOf("read_file", "rg_search")
        private const val MIN_REPEATED_CHARS = 400
        const val SAME_AGAIN =
            "SAME AS BEFORE: this shows exactly what you already have. The result stands further up in this conversation and is still right, so use it from there, or look for something else."
        const val LAST_WORD =
            "[harness] The budget of this message (its money or its number of steps) is used up, so this is your last reply and no tool runs any more. Answer the user now, in their language and as text: what you found, " +
                "with files and lines, and what you could not look up. If they asked for a change, say that nothing is changed yet and what you would change. They can write again to go on."

        /**
         * After this many notes of [LoopLayer] a chat that changed nothing ends with what was found, or, when a change was asked for, with a plan
         * that it then follows. In the recorded jobs, those that got to their end had one such note at most, and those that went in circles had
         * five to eight and no end. One user had to write "do all that you suggest" to a model that had searched for 50 replies; it then
         * changed three files without another search.
         */
        const val MAX_STANDSTILLS = 3
        const val STANDSTILL_WORD =
            "[harness] You have looked at the same things again and again and learned nothing new, so no tool runs for this reply. Write to the user now, in their language and as text.\n" +
                "If they asked a question, answer it: what you found, with files or addresses, what is not there, and what you would try next, such as another example when a field was empty in the one you opened.\n" +
                "If they asked for a change, or told you what does not work, say what you will change, file by file and in the order you will do it, and write the word GO alone on the last line. You then make these changes yourself. " +
                "Leave GO out only when you cannot start without an answer from them."
        const val GO_ON =
            "[harness] Go on: make the first of these changes in your next reply, then the others, and check them. What you could not find out belongs in the summary at the end."

        const val PARTING_WORD =
            "[harness] The budget of this message (its money or its number of steps) is used up, so this is your last reply and no tool runs any more. Your change is not delivered yet. It is kept in this chat, and the user can write again to go on " +
                "from here. Tell them now, in their language and in a few short sentences: what is done, what is still open, and what you found out that matters for the rest."

        const val EMPTY_REPLY_NUDGE = "Continue. Call the next tool, or call finish when the work is done and checked."
        private const val IN_PARTS = "Write a long file in parts: create it with the first part, then add the rest with edit_file."

        fun lostCallNudge(tool: String) = "You wrote a call to $tool into your text, where it broke off, so it did not run and nothing of it is there. Make it as a real tool call. $IN_PARTS"

        const val CUT_REPLY_NUDGE = "Your reply hit the output limit before it reached a tool call. Think less and call one tool now. $IN_PARTS"
        const val CUT_THOUGHT_NUDGE =
            "Your reply was cut off before it reached a tool call. Your thoughts so far are kept. Act on them now with the next tool calls, " +
                "and think on once you see the results. $IN_PARTS"
        const val TEXT_ONLY_NUDGE =
            "Text alone does nothing here. Call a tool to go on, or call finish when every requirement is done and checked: " +
                "with an empty summary the text you just wrote is kept as the summary."
        const val USER_MESSAGE_PREFIX = "The user sent this while you were working. The original task still stands; take this into account:\n"

        /** What clients get to show of the edits of one call. */
        private const val MAX_DIFF_CHARS = 8_000
        private const val PREVIEW_CHARS = 400
        private const val TAIL_CHARS = 1_200
        private val EXIT_CODE = Regex("""exit=(-?\d{1,5})\b""")

        private fun hasReasoning(message: JSONObject): Boolean = REASONING_KEYS.any { message.has(it) && !message.isNull(it) }

        /** The provider refused a conversation that does not fit into the model's window. Every provider has its own words for it. */
        private val CONTEXT_OVERFLOW =
            Regex(
                """^LLM HTTP 4(?:00|13|22)\b.*(?:context.?(?:length|window)|maximum context|too many (?:input )?tokens|(?:prompt|input)\b.{0,60}(?:too long|longer than|exceeds))""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            )

        /** Claude signs its thoughts and refuses them once anything before them has changed. */
        private val REFUSED_THOUGHTS = Regex("""^LLM HTTP 400\b.*\bthinking\b""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

        /** The model cannot see after all. Some servers do not take the message, others have no such model for it. */
        private val REFUSED_PICTURES =
            Regex("""^LLM HTTP 4(?:00|04|15|22)\b.*(?:\bimages?\b|image_url|multi-?modal|\bvision\b)""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

        /** The runner reports an empty model reply as an [IOException] with one of these texts. */
        private fun isEmptyReplyError(e: IOException): Boolean {
            val text = e.message.orEmpty()
            return text.contains("boş yanıt", ignoreCase = true) || text.contains("empty response", ignoreCase = true)
        }

        private fun usd(value: Double): String = String.format(Locale.ROOT, "%.2f", value)
    }
}
