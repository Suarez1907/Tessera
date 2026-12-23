package com.suarez.coder.execution

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import com.suarez.coder.llm.NoticeCode
import com.suarez.coder.llm.WorkStep
import org.json.JSONArray
import org.json.JSONObject

/**
 * Writes a job into the messages of its chat: what the model says, every step with its result, and what was delivered.
 * Everything it needs stands in [work] itself, so a chat that is opened again while the job runs goes on where it was.
 */
internal class JobTranscript(
    private val work: MutableList<ChatMessage>,
) {
    /** Takes an event of the job [jobId] that belongs into the chat. False for one that this class does not know, such as those of older runners. */
    fun take(
        kind: String,
        event: JSONObject?,
        jobId: String = "",
    ): Boolean {
        if (event == null) return false
        return synchronized(work) {
            when (kind) {
                "tool_call" -> event.isNumbered() && startStep(event)
                "tool_result" -> event.isNumbered() && endStep(event, jobId)
                "core_verify" -> addCheck(event)
                "contract_check" -> addGap(event)
                "pictures" -> addPictureWords(event)
                "delivered" -> deliver(event.optString("message"), deliveryOf(event), model = "")
                "code_back" -> tellOfCode(event.optString("message"), linesOf(event.optJSONArray("details")), event.optBoolean("failed"))
                else -> false
            }
        }
    }

    /**
     * Closes the chat's part of a job that ended well. Returns false when the runner sent no closing words, as older ones
     * do; the caller then shows its report.
     */
    fun finish(
        end: JobEvent,
        model: String,
    ): Boolean =
        synchronized(work) {
            closeSteps(WorkStep.State.DONE)
            val json = end.json
            if (json == null || end.answer.isEmpty()) return@synchronized false
            val delivery = deliveryOf(json)
            when {
                delivery.closed -> withdraw(end.answer, delivery, model)
                end.isAnswer || !delivery.isWorthShowing -> say(end.answer, model)
                else -> deliver(end.answer, delivery, model)
            }
        }

    /** Says what became of the code, at the place where the user went back or split the chat. False when there is no such place. */
    fun tellOfCode(
        news: String,
        details: List<String> = emptyList(),
        failed: Boolean = false,
    ): Boolean =
        synchronized(work) {
            val at = work.indexOfLast { ChatMark.isMark(it) }
            val mark = work.getOrNull(at) as? ChatMessage.Notice ?: return@synchronized false
            work[at] = ChatMark.told(mark, news, details, failed)
            true
        }

    /** The job is over although a step was still running. */
    fun abort() = synchronized(work) { closeSteps(WorkStep.State.FAILED) }

    // ---- steps -------------------------------------------------------------------------------------------------------

    /** Runners that number their steps also say what each was done to. */
    private fun JSONObject.isNumbered() = optInt("step") > 0 && has("target")

    private fun startStep(event: JSONObject): Boolean {
        val step = WorkStep(event.optInt("step"), event.optString("tool"), event.optString("target"))
        if (step.tool != FINISH && runningStep(step) < 0) work += notice(step, null)
        return true
    }

    private fun endStep(
        event: JSONObject,
        jobId: String,
    ): Boolean {
        val step =
            WorkStep(
                number = event.optInt("step"),
                tool = event.optString("tool"),
                target = event.optString("target"),
                state = if (event.optBoolean("failed") || event.optInt("exitCode") != 0) WorkStep.State.FAILED else WorkStep.State.DONE,
                added = event.optInt("added"),
                removed = event.optInt("removed"),
                exitCode = if (event.has("exitCode")) event.optInt("exitCode") else null,
                durationMs = event.optLong("durationMs"),
                picture = event.optInt("picture").takeIf { it > 0 }?.let { "$jobId/$it" },
            )
        if (step.tool == FINISH) return true
        val done = notice(step, detailOf(step, event))
        val at = runningStep(step)
        if (at >= 0) work[at] = done else work += done
        return true
    }

    /** What a tap on the step shows. A file that was read needs nothing: the chat would only grow. */
    private fun detailOf(
        step: WorkStep,
        event: JSONObject,
    ): String? {
        val output = event.optString("tail").let { tail -> if (tail.isEmpty()) event.optString("preview") else "…$tail" }
        return when {
            event.optString("diff").isNotEmpty() -> event.optString("diff")
            step.kind in LOOKS_UP -> output.takeIf { step.state == WorkStep.State.FAILED }
            else -> output
        }?.trim()?.ifEmpty { null }
    }

    private fun runningStep(step: WorkStep): Int =
        work.indexOfLast { m ->
            (m as? ChatMessage.Notice)?.step?.let { it.state == WorkStep.State.RUNNING && it.number == step.number && it.tool == step.tool } == true
        }

    private fun closeSteps(state: WorkStep.State) {
        for (i in work.indices.reversed()) {
            val m = work[i] as? ChatMessage.Notice ?: continue
            val step = m.step ?: continue
            if (step.state == WorkStep.State.RUNNING) work[i] = notice(step.copy(state = state), m.detail)
        }
    }

    /** The tests that the job itself runs before it accepts the end. */
    private fun addCheck(event: JSONObject): Boolean {
        val passed = event.optBoolean("passed")
        val failures = event.optInt("failures")
        val step =
            WorkStep(
                number = 0,
                tool = WorkStep.CHECK,
                target = event.optString("command"),
                state = if (passed) WorkStep.State.DONE else WorkStep.State.FAILED,
                exitCode = if (event.has("exit")) event.optInt("exit") else null,
            )
        work += notice(step, if (failures > 0) "$failures test başarısız" else null)
        return true
    }

    /** The job found something missing when the model wanted to end. */
    private fun addGap(event: JSONObject): Boolean {
        val gap = event.optString("message").trim()
        if (gap.isEmpty()) return true
        val step = WorkStep(number = 0, tool = WorkStep.GAP, target = gap)
        work += notice(step.copy(state = WorkStep.State.FAILED), null)
        return true
    }

    /** The model that works cannot see, so another one told it what the picture shows. The user can check those words. */
    private fun addPictureWords(event: JSONObject): Boolean {
        val words = event.optString("words").trim()
        val state = if (words.isEmpty()) WorkStep.State.FAILED else WorkStep.State.DONE
        val step = WorkStep(number = 0, tool = WorkStep.PICTURE, target = event.optString("model"), state = state, durationMs = event.optLong("durationMs"))
        work += notice(step, words.ifEmpty { event.optString("message").trim() })
        return true
    }

    private fun notice(
        step: WorkStep,
        detail: String?,
    ) = ChatMessage.Notice(step.title(), detail = detail, code = NoticeCode.VPS_STEP, step = step)

    // ---- words -------------------------------------------------------------------------------------------------------

    private fun say(
        text: String,
        model: String,
    ): Boolean {
        takeBack(text)
        work += ChatMessage.Assistant(text, model = model)
        return true
    }

    /**
     * Shows the work with its closing words. The same work can come twice, first when it is pushed and again at the end
     * with the verdict of CI: the message in the chat then only gets the news.
     */
    private fun deliver(
        text: String,
        delivery: Delivery,
        model: String,
    ): Boolean {
        val open = work.indexOfLast { (it as? ChatMessage.Assistant)?.delivery?.let { d -> d.ci == CI_PENDING && d.prUrl == delivery.prUrl } == true }
        val shown = work.getOrNull(open) as? ChatMessage.Assistant
        if (shown != null && (delivery.ci != CI_PENDING || closing(text, delivery) == shown.text)) {
            val before = shown.delivery!!
            work[open] =
                shown.copy(
                    model = model.ifEmpty { shown.model },
                    delivery = delivery.copy(files = delivery.files.ifEmpty { before.files }, checks = delivery.checks.ifEmpty { before.checks }),
                )
            return true
        }
        // More was pushed to the same pull request, so CI starts again and only the last delivery waits for it.
        if (shown != null) work[open] = shown.copy(delivery = shown.delivery?.copy(ci = ""))
        takeBack(text)
        work += ChatMessage.Assistant(closing(text, delivery), model = model, delivery = delivery)
        return true
    }

    /** The user took the change back, so the job closed its pull request. No card of it may offer to merge it any more. */
    private fun withdraw(
        text: String,
        delivery: Delivery,
        model: String,
    ): Boolean {
        for (i in work.indices) {
            val m = work[i] as? ChatMessage.Assistant ?: continue
            if (m.delivery?.prUrl == delivery.prUrl) work[i] = m.copy(delivery = m.delivery?.copy(closed = true))
        }
        takeBack(text)
        work += ChatMessage.Assistant(text, model = model, delivery = delivery)
        return true
    }

    /** The model often says its closing words just before it ends the job. They belong at the end, once. */
    private fun takeBack(text: String) {
        val at = work.indexOfLast { it is ChatMessage.User || it is ChatMessage.Assistant }
        val last = work.getOrNull(at) as? ChatMessage.Assistant ?: return
        if (last.delivery == null && last.text.trim() == text.trim()) work.removeAt(at)
    }

    private val Delivery.isWorthShowing get() = prUrl.isNotEmpty() || files.isNotEmpty()

    companion object {
        const val CI_PENDING = "PENDING"
        private const val FINISH = "finish"
        private val LOOKS_UP = setOf(WorkStep.Kind.READ, WorkStep.Kind.SEARCH, WorkStep.Kind.WEB)

        /**
         * The line with the pull request tells the model on the phone, exported chats and older versions of the app that
         * the task is delivered. The chat hides it, because the card below has the link.
         */
        fun closing(
            text: String,
            delivery: Delivery,
        ): String = if (delivery.prUrl.isEmpty()) text else "${text.trimEnd()}\n\nPR: ${delivery.prUrl}".trimStart()

        /** The words of a delivery without the line that [closing] added. */
        fun wordsOf(message: ChatMessage.Assistant): String = message.delivery?.let { message.text.removeSuffix("PR: ${it.prUrl}").trimEnd() } ?: message.text

        fun deliveryOf(event: JSONObject): Delivery =
            Delivery(
                prUrl = event.text("prUrl"),
                branch = event.text("branch"),
                ci = event.text("ciStatus"),
                failingChecks = linesOf(event.optJSONArray("failingChecks")),
                merged = event.optBoolean("merged"),
                closed = event.optBoolean("prClosed"),
                files = Delivery.filesFrom(event.optJSONArray("files")),
                checks = Delivery.checksFrom(event.optJSONArray("checks")),
                durationMs = event.optLong("durationMs"),
                costUsd = event.optDouble("estimatedUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
            )

        private fun linesOf(array: JSONArray?): List<String> = array?.let { (0 until it.length()).map(it::optString) }.orEmpty().filter { it.isNotBlank() }

        private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key).trim()
    }
}

private typealias JobEvent = PersistentVpsRunnerClient.JobEvent
