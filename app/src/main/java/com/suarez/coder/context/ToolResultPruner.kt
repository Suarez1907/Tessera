package com.suarez.coder.context

import com.suarez.coder.llm.ChatMessage

/**
 * Deterministic, cache-friendly pruner for heavy tool results.
 *
 * Only [ChatMessage.ToolResult] content is rewritten, and only when it is old enough (outside the last
 * [DEFAULT_KEEP_RECENT_TURNS] user turns and outside the last [DEFAULT_KEEP_RECENT_TURNS] tool results) and
 * longer than [DEFAULT_MIN_CHARS]. User messages, assistant reasoning and notices are never touched, the
 * number and order of messages stays the same (in-place replace), and the placeholder format is stable so a
 * second pass is a no-op (idempotent). All work is wrapped in runCatching and never throws.
 */
object ToolResultPruner {
    data class Report(
        val prunedCount: Int,
        val savedChars: Int,
        val savedTokensEstimate: Int,
        val touchedTools: List<String>,
    )

    const val DEFAULT_KEEP_RECENT_TURNS = 3
    const val DEFAULT_MIN_CHARS = 2500
    private const val PLACEHOLDER_PREFIX = "[Budandı:"
    private const val MAX_LABEL = 60

    /** Tools whose output tends to be large; used by callers that want to prioritize pruning. */
    val HEAVY_TOOLS: Set<String> = setOf(
        "github_read_file",
        "ci_wait",
        "github_search_code",
        "github_list_symbols",
        "github_find_impact",
        "find_references",
        "gradle",
        "run_gradle",
    )

    private val pathRegex = Regex("[A-Za-z0-9_./-]+\\.[A-Za-z0-9]{1,6}")

    fun prune(
        history: MutableList<ChatMessage>,
        keepRecentTurns: Int = DEFAULT_KEEP_RECENT_TURNS,
        minChars: Int = DEFAULT_MIN_CHARS,
    ): Report = runCatching {
        if (history.isEmpty()) return@runCatching Report(0, 0, 0, emptyList())
        val keep = keepRecentTurns.coerceAtLeast(0)

        val userIdx = history.indices.filter { history[it] is ChatMessage.User }
        val protectFrom = if (keep <= 0) 0
        else if (userIdx.size > keep) userIdx[userIdx.size - keep]
        else (userIdx.firstOrNull() ?: 0)

        val resultIdx = history.indices.filter { history[it] is ChatMessage.ToolResult }
        val protectResultsFrom = if (keep <= 0) 0
        else if (resultIdx.size > keep) resultIdx[resultIdx.size - keep]
        else (resultIdx.firstOrNull() ?: 0)

        var pruned = 0
        var saved = 0
        val tools = LinkedHashSet<String>()

        for (i in history.indices) {
            val m = history[i]
            if (m !is ChatMessage.ToolResult) continue
            if (i >= protectFrom || i >= protectResultsFrom) continue
            val content = m.content
            if (content.length <= minChars) continue
            if (content.startsWith(PLACEHOLDER_PREFIX)) continue
            val tool = clip(m.name)
            val hint = hintOf(content)
            val placeholder = "[Budandı: $tool · $hint · ${content.length} krk]"
            // Never grow a message: a placeholder must be strictly shorter than the original content.
            if (placeholder.length >= content.length) continue
            history[i] = m.copy(content = placeholder)
            pruned++
            saved += content.length - placeholder.length
            tools.add(tool)
        }
        Report(pruned, saved, saved / 4, tools.toList())
    }.getOrElse { Report(0, 0, 0, emptyList()) }

    private fun hintOf(content: String): String {
        val head = if (content.length <= 2_048) content else content.take(2_048)
        val path = if ('.' in head) pathRegex.find(head)?.value else null
        if (path != null) return clip(path)
        val firstLine = head.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        return clip(firstLine ?: "-")
    }

    private fun clip(s: String): String {
        val t = s.trim()
        if (t.isEmpty()) return "-"
        return if (t.length <= MAX_LABEL) t else t.take(MAX_LABEL)
    }
}
