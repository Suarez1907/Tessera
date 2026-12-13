package com.suarez.coder.execution

import com.suarez.coder.llm.ChatMessage

/**
 * Builds the prompt of a VPS job from the conversation, not just the last message.
 *
 * A VPS job starts in a fresh worktree with no chat history. When the user's last message is a follow-up
 * ("PR açma iznini veriyorum", "durum ne", "devam et"), sending it alone gave the runner nothing to do: the
 * field report showed two jobs that ended with an empty diff and no PR while the real task (three fixes and
 * a release bump) sat two messages earlier. This carries the unfinished task and the last findings along.
 */
object VpsPromptComposer {
    /** Earlier user messages considered part of the same task. */
    const val LOOKBACK = 6
    const val MAX_TASK_CHARS = 16_000
    const val MAX_NOTE_CHARS = 2_000

    private val DELIVERED_PR = Regex("(?i)PR:\\s*https?://\\S+/pull/\\d+")

    fun compose(history: List<ChatMessage>): String {
        val users = ArrayList<String>()
        var lastFinding: String? = null
        for (i in history.indices.reversed()) {
            val m = history[i]
            if (m is ChatMessage.Assistant && DELIVERED_PR.containsMatchIn(m.text)) break
            if (m is ChatMessage.Assistant && lastFinding == null && users.isNotEmpty() && m.text.isNotBlank()) {
                lastFinding = m.text.trim()
            }
            if (m is ChatMessage.User && !m.isHarnessInternal && m.text.isNotBlank()) {
                users += m.text.trim()
                if (users.size >= LOOKBACK) break
            }
        }
        if (users.isEmpty()) return ""
        val current = users.first()
        if (users.size == 1) return current
        val earlier = users.drop(1).reversed()
        // The task is the longest earlier message: follow-ups are short, the real request is detailed.
        val task = earlier.maxByOrNull { it.length }!!
        val others = earlier.filter { it !== task }
        return buildString {
            appendLine("Bu iş, aynı sohbette henüz bitmemiş bir görevin devamıdır. Görevi baştan sona tamamla;")
            appendLine("yalnızca son mesajı değil, aşağıdaki asıl görevi uygula.")
            appendLine()
            appendLine("## Asıl görev")
            appendLine(task.take(MAX_TASK_CHARS))
            if (others.isNotEmpty()) {
                appendLine()
                appendLine("## Ara mesajlar")
                others.forEach { appendLine("- " + it.replace('\n', ' ').take(400)) }
            }
            lastFinding?.let {
                appendLine()
                appendLine("## Önceki denemenin son durumu (doğrulanmamış; kodda tekrar kontrol et)")
                appendLine(it.take(MAX_NOTE_CHARS))
            }
            appendLine()
            appendLine("## Kullanıcının son mesajı")
            append(current.take(MAX_NOTE_CHARS))
        }.trim()
    }
}
