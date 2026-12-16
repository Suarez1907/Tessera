package com.suarez.coder.vps

import java.util.Locale

/**
 * PR başlığı sadeleştirme ve geçici/araç artefaktlarını git staging'den dışlama.
 */
object PrHygiene {
    private const val TITLE_MAX = 72

    fun sanitizeTitle(raw: String): String {
        val first =
            raw
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() }
                .orEmpty()
        val stripped =
            first
                .replace(Regex("(?i)^(task|görev|prompt|user)\\s*[:\\-]\\s*"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { "feat(vps): apply requested changes" }
        return if (stripped.length <= TITLE_MAX) stripped else stripped.take(TITLE_MAX - 1).trimEnd() + "…"
    }

    fun shouldExcludeFromStaging(rawPath: String): Boolean {
        val clean =
            rawPath
                .trim()
                .removeSurrounding("\"")
                .replace('\\', '/')
                .removePrefix("./")
        if (clean.isBlank()) return false
        val lower = clean.lowercase(Locale.ROOT)
        val name = lower.substringAfterLast('/')
        if (name == "pr-body.md") return true
        if (name.endsWith(".tmp")) return true
        if (name.startsWith(".tessera-tmp")) return true
        if (lower.contains("/.tessera-tmp") || lower.startsWith(".tessera-tmp")) return true
        if (lower.startsWith(".local/state/gh/") || lower.contains("/.local/state/gh/")) return true
        return false
    }

    fun extraUnstageArgs(dirtyPaths: List<String>): List<String> =
        dirtyPaths.filter(::shouldExcludeFromStaging).distinct()
}
