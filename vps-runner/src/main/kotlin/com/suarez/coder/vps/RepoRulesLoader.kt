package com.suarez.coder.vps

import java.io.File

/** Loads repository-authored agent instructions without making them a job-start requirement. */
object RepoRulesLoader {
    const val MAX_CHARS = 8_000
    private val RULE_FILES = listOf("AGENTS.md", "TESSERA.md", "CLAUDE.md")

    fun load(worktree: File, maxChars: Int = MAX_CHARS): String {
        if (maxChars <= "[REPO_RULES]\n".length) return ""
        val out = StringBuilder("[REPO_RULES]\n")
        for (name in RULE_FILES) {
            val file = File(worktree, name)
            if (!file.isFile) continue
            val header = "## $name\n"
            val contentBudget = maxChars - out.length - header.length
            if (contentBudget <= 0) break
            val content = runCatching { readUpTo(file, contentBudget).trim() }.getOrNull().orEmpty()
            if (content.isEmpty()) continue
            out.append(header).append(content)
            if (out.length < maxChars) out.append('\n')
        }
        return if (out.toString() == "[REPO_RULES]\n") "" else out.toString().take(maxChars)
    }

    private fun readUpTo(file: File, limit: Int): String {
        val buffer = CharArray(limit)
        var offset = 0
        file.bufferedReader().use { reader ->
            while (offset < limit) {
                val read = reader.read(buffer, offset, limit - offset)
                if (read < 0) break
                offset += read
            }
        }
        return String(buffer, 0, offset)
    }
}
