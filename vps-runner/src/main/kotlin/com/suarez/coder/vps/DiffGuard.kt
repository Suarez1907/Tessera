package com.suarez.coder.vps

import java.io.File
import java.util.Locale

/**
 * Commit/PR öncesi junk (işe yaramaz) dosya denetimi.
 * Yalnızca gerçek placeholder/boş/yorum-stub dosyalarını reddeder; kısa geçerli kodu kabul eder.
 */
object DiffGuard {
    private val PLACEHOLDERS =
        setOf("...", "…", "todo", "tbd", "placeholder")

    data class Verdict(
        val junkPaths: List<String>,
    ) {
        val blocked: Boolean get() = junkPaths.isNotEmpty()

        fun message(): String =
            "DIFF GUARD: junk/placeholder dosyalar commit edilemez: ${junkPaths.joinToString(", ")}"
    }

    fun inspect(
        root: File,
        dirtyPaths: List<String>,
    ): Verdict {
        val junk = ArrayList<String>()
        for (raw in dirtyPaths) {
            val path = raw.trim().replace('\\', '/')
            if (path.isBlank()) continue
            val file = File(root, path)
            if (!file.isFile) continue
            val content = runCatching { file.readText() }.getOrDefault("")
            if (isJunkContent(content)) junk += path
        }
        return Verdict(junk)
    }

    fun isJunkContent(content: String): Boolean {
        if (content.isEmpty()) return true
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.lowercase(Locale.ROOT) in PLACEHOLDERS) return true
        return isCommentOnlyStub(trimmed)
    }

    private fun isCommentOnlyStub(trimmed: String): Boolean {
        val lines = trimmed.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return true
        return lines.all { line ->
            line.startsWith("//") ||
                line.startsWith("#") ||
                line.startsWith("/*") ||
                line.startsWith("*") ||
                line.startsWith("<!--") ||
                line == "*/" ||
                line.endsWith("*/")
        }
    }
}
