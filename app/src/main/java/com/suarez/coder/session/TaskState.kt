package com.suarez.coder.session

import com.suarez.coder.agent.ReadOnlyMismatchRecovery
import com.suarez.coder.llm.ChatMessage

/**
 * The task a chat is working on, derived from the chat itself (one source of truth for every layer).
 *
 * The router, the read-only phase, the phone agent and the VPS job each used to guess the task from the last
 * message alone. A follow-up such as "durum ne" or "PR iznini veriyorum" then looked like a new chat question, the
 * session started read-only and the VPS job got no task (field report 5). Every layer now asks this instead.
 *
 * A task ends at a delivered PR; messages before it belong to a finished task.
 */
data class TaskState(
    /** The request that defines the task: the longest write-intent message since the last delivery. */
    val request: String,
    /** True while a write task has no delivered PR. */
    val open: Boolean,
    /** User messages after [request] (follow-ups, nudges). */
    val followUps: List<String>,
    /** Last non-empty assistant text, the most recent known state of the work. */
    val lastFinding: String?,
    val kind: Kind,
) {
    enum class Kind(val wire: String) { BUGFIX("bugfix"), FEATURE("feature"), RELEASE("release"), REFACTOR("refactor"), QUESTION("question") }

    companion object {
        /** Earlier user messages considered part of the same task. */
        const val LOOKBACK = 8

        private val DELIVERED_PR = Regex("(?i)PR:\\s*https?://\\S+/pull/\\d+")
        private val RELEASE = Regex("(?i)(sürüm|release|versiyon|version|yayınla|changelog)")
        private val BUGFIX = Regex("(?i)(hata|bug|düzelt|fix|çök|crash|sorun|bozuk)")
        private val REFACTOR = Regex("(?i)(refactor|yeniden düzenle|temizle|sadeleştir|böl)")

        val NONE = TaskState("", false, emptyList(), null, Kind.QUESTION)

        fun from(history: List<ChatMessage>): TaskState {
            val users = ArrayList<String>() // newest first
            var lastFinding: String? = null
            for (i in history.indices.reversed()) {
                val m = history[i]
                if (m is ChatMessage.Assistant && DELIVERED_PR.containsMatchIn(m.text)) {
                    if (users.isEmpty()) return NONE
                    break
                }
                if (m is ChatMessage.Assistant && lastFinding == null && users.isNotEmpty() && m.text.isNotBlank()) {
                    lastFinding = m.text.trim()
                }
                if (m is ChatMessage.User && !m.isHarnessInternal && m.text.isNotBlank()) {
                    users += m.text.trim()
                    if (users.size >= LOOKBACK) break
                }
            }
            if (users.isEmpty()) return NONE
            val writers = users.filter { ReadOnlyMismatchRecovery.hasWriteIntent(it) }
            val request = (writers.ifEmpty { users }).maxByOrNull { it.length }!!
            val idx = users.indexOf(request)
            val followUps = users.subList(0, idx).reversed()
            return TaskState(
                request = request,
                open = writers.isNotEmpty(),
                followUps = followUps,
                lastFinding = if (followUps.isEmpty()) null else lastFinding,
                kind = classify(request, writers.isNotEmpty()),
            )
        }

        fun classify(text: String, write: Boolean): Kind = when {
            !write -> Kind.QUESTION
            RELEASE.containsMatchIn(text) && !BUGFIX.containsMatchIn(text.take(200)) -> Kind.RELEASE
            BUGFIX.containsMatchIn(text) -> Kind.BUGFIX
            REFACTOR.containsMatchIn(text) -> Kind.REFACTOR
            else -> Kind.FEATURE
        }
    }
}
