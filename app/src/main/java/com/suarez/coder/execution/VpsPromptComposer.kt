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
    const val MAX_TASK_CHARS = 16_000
    const val MAX_NOTE_CHARS = 2_000

    fun compose(history: List<ChatMessage>): String {
        val current = (history.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal } as? ChatMessage.User)
            ?.text?.trim().orEmpty()
        val state = com.suarez.coder.session.TaskState.from(history)
        if (state.request.isBlank() || state.followUps.isEmpty()) return current
        val task = state.request
        val others = state.followUps.dropLast(1)
        val lastFinding = state.lastFinding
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
