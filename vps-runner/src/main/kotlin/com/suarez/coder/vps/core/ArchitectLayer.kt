package com.suarez.coder.vps.core

import org.json.JSONObject
import java.util.Locale

/**
 * A stronger model beside a cheap worker. The worker keeps the conversation: it reads, edits and tests. The architect
 * answers single questions from a short brief, so its price counts a few times and not in every reply, and the worker's
 * prompt cache stays warm. An easy job never needs it. It is asked for a plan when the worker is still looking around
 * after [LOOK_AROUND] replies, and for the cause when failures outlive several edits.
 *
 * Off unless a job asks for it: with Ergo beside Qwen4-35B, seven jobs on five tasks ended as they do without it. Five took
 * 38 to 75% longer, two were 18% faster, and each cost about nine times as much or more. A pair with a wider gap between the
 * two models has not been measured.
 */
internal class ArchitectLayer(
    private val host: CoreHost,
    private val toolbox: CoreToolbox,
    private val limits: CoreLimits,
    private val diffOf: (List<String>) -> String,
    /** A question in a chat may take some reading too, but it needs no plan. */
    private val isQuestion: Boolean = false,
) : CoreLayer {
    override val id = "architect"
    override val cost = LayerCost.PAID
    override val onByDefault = false

    private var planned = false
    private var rescues = 0

    /** [WorkState.editSeq] when the architect last looked at a failure. Older checks say nothing about its advice. */
    private var rescuedAt = -1

    override suspend fun afterTurn(session: CoreSession): String {
        // The finish check has just said what to do next.
        if (isQuestion || session.turnResults.any { it.call.name == CoreLoop.FINISH } || spendsTooMuch(session)) return ""
        return when {
            !planned && session.work.editSeq == 0 && session.turns >= LOOK_AROUND -> {
                planned = true
                advice(session, "plan", PLAN, "TASK\n${taskOf(session)}\n\nTHE CODE THE ENGINEER HAS READ\n${readSoFar(session, MAX_READ_CHARS)}")
                    ?.let { "A senior engineer, another model, has read the task and the code you have seen. Their plan:\n\n$it\n\nWork from it now, with several edits in one reply. Where it differs from the task or the code, the task and the code are right." }
                    .orEmpty()
            }
            rescues < MAX_RESCUES && isStuck(session.work) -> {
                rescues++
                rescuedAt = session.work.editSeq
                advice(session, "rescue", RESCUE, stuckBrief(session))
                    ?.let { "A senior engineer, another model, has looked at your change and at what fails:\n\n$it\n\nDo this next. Where it differs from what the code or the output shows, those are right." }
                    .orEmpty()
            }
            else -> ""
        }
    }

    private fun spendsTooMuch(session: CoreSession): Boolean = limits.maxBudgetUsd > 0.0 && (host.spentUsd() ?: session.costUsd) >= limits.maxBudgetUsd * MAX_BUDGET_SHARE

    private fun isStuck(work: WorkState): Boolean {
        val failed = work.checks.filter { it.editSeq > rescuedAt }.takeLastWhile { !it.passed }
        val same = failed.takeLastWhile { it.failures.isNotEmpty() && it.failures == failed.last().failures }
        return same.map { it.editSeq }.distinct().size >= SAME_FAILURE || failed.map { it.editSeq }.distinct().size >= FAILED_CHECKS
    }

    private suspend fun advice(
        session: CoreSession,
        purpose: String,
        instructions: String,
        brief: String,
    ): String? {
        host.emit("status", JSONObject().put("message", if (purpose == "plan") "Mimar plan hazırlıyor" else "Mimar hatanın nedenini arıyor"))
        val startedNs = System.nanoTime()
        val reply = host.ask(PURPOSE, instructions, brief) ?: return null
        session.costUsd += reply.costUsd
        val text = reply.text.trim().take(MAX_ADVICE_CHARS)
        val ms = (System.nanoTime() - startedNs) / 1_000_000L
        val outcome = if (text.isEmpty()) "Mimar yanıta varamadı, işçi kendi yolunda sürüyor" else if (purpose == "plan") "Mimar planı verdi" else "Mimar nedeni söyledi"
        host.emit(
            "core_architect",
            JSONObject()
                .put("turn", session.turns)
                .put("purpose", purpose)
                .put("model", host.architect.orEmpty())
                .put("advice", text)
                .put("durationMs", ms)
                .put("costUsd", reply.costUsd)
                .put("inputTokens", reply.promptTokens)
                .put("outputTokens", reply.completionTokens)
                .put("message", outcome + String.format(Locale.US, " · %d sn · $%.3f", ms / 1_000, reply.costUsd)),
        )
        session.advisedAtTurn = session.turns
        return text.ifBlank { null }
    }

    private fun stuckBrief(session: CoreSession): String {
        val check = session.work.lastCheck
        val change = toolbox.changedPaths().takeIf { it.isNotEmpty() }?.let(diffOf).orEmpty()
        return "TASK\n${taskOf(session)}\n\nTHE CHANGE SO FAR\n${change.take(MAX_DIFF_CHARS)}\n\n" +
            "THE CHECK THAT FAILS\n${check?.command.orEmpty()}\n${check?.failures.orEmpty().take(MAX_FAILURES).joinToString("\n")}\n\n" +
            "WHAT THE ENGINEER SAW LAST\n${readSoFar(session, MAX_LAST_SEEN_CHARS)}"
    }

    /** The task with the notes that stand under it, such as where its names are in the code. */
    private fun taskOf(session: CoreSession): String = session.messages[session.taskAt].optString("content").take(MAX_TASK_CHARS)

    /** What the tools showed the worker in this job, in its order. The newest results count most when there is not room for all. */
    private fun readSoFar(
        session: CoreSession,
        maxChars: Int,
    ): String {
        val calls = HashMap<String, String>()
        val seen = ArrayList<Pair<String, String>>()
        for (message in session.messages.drop(session.taskAt + 1)) {
            message.optJSONArray("tool_calls")?.let { all ->
                for (i in 0 until all.length()) {
                    val call = all.optJSONObject(i) ?: continue
                    calls[call.optString("id")] = call.optJSONObject("function")?.let { "${it.optString("name")} ${it.optString("arguments")}" }.orEmpty()
                }
            }
            if (message.optString("role") == "tool") seen += calls[message.optString("tool_call_id")].orEmpty() to message.optString("content")
        }
        session.turnResults.forEach { seen += "${it.call.name} ${it.call.args}" to it.text }
        var left = maxChars
        return seen
            .asReversed()
            .filterNot { (_, text) -> text.startsWith("ERROR") || text.startsWith("NO MATCHES") || text.startsWith("SKIPPED") }
            .map { (call, text) -> "> ${call.take(MAX_CALL_CHARS)}\n${text.take(MAX_RESULT_CHARS)}" }
            .takeWhile {
                left -= it.length
                left >= 0
            }.asReversed()
            .joinToString("\n\n")
    }

    companion object {
        /** For [CoreHost.ask]. */
        const val PURPOSE = "architect"

        /**
         * Easy jobs made their first edit in reply 4 to 10, hard ones in 13 to 51 (41 jobs, three models). Someone who has
         * read six times without a change is mostly in one of the hard ones, and has read what a plan needs.
         */
        private const val LOOK_AROUND = 6
        private const val SAME_FAILURE = 2
        private const val FAILED_CHECKS = 4
        private const val MAX_RESCUES = 2
        private const val MAX_BUDGET_SHARE = 0.6

        private const val MAX_TASK_CHARS = 30_000
        private const val MAX_READ_CHARS = 120_000
        private const val MAX_RESULT_CHARS = 32_000
        private const val MAX_LAST_SEEN_CHARS = 40_000
        private const val MAX_DIFF_CHARS = 60_000
        private const val MAX_FAILURES = 20
        private const val MAX_CALL_CHARS = 200
        private const val MAX_ADVICE_CHARS = 9_000

        const val PLAN =
            """You are the senior engineer on a change that another engineer carries out. They read and edit quickly, but on a large task they lose time looking around and miss points. You get the task and the code they have read so far. You cannot open files or run anything.

Write the plan they will work from:
1. The design in two or three sentences: where the change belongs and why there.
2. The edits in the order to make them. For each one the file, the place in it, and what changes: names, signatures, parameter order, defaults, exact strings and numbers as the task gives them. Write code only where its exact form matters.
3. Points of the task that are easy to miss, copied from the task.
4. The test that proves each part.
5. What you could not see and they still have to look up, by file and name.

Write only what helps to make this change, in at most 700 words. No introduction and no general advice."""

        const val RESCUE =
            """You are the senior engineer on a change that another engineer carries out. They are stuck: check after check fails. You get the task, their change so far, the failing check and what they saw last. You cannot open files or run anything.

Find the cause and answer in at most 300 words:
1. The cause, with the line of the output or the code that proves it.
2. The exact fix: file, place and code. If their approach itself is wrong, say so and name the one to take.
3. Only if the evidence does not decide it: the one experiment that does."""
    }
}
