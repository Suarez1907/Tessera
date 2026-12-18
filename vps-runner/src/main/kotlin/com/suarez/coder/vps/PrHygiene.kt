package com.suarez.coder.vps

import java.util.Locale

/**
 * PR başlığı sadeleştirme ve geçici/araç artefaktlarını git staging'den dışlama.
 */
object PrHygiene {
    private const val TITLE_MAX = 72

    fun sanitizeTitle(raw: String, branchName: String = ""): String {
        val explicit = Regex("(?im)^\\s*(FEATURE|FIX)\\s*:\\s*([^\\r\\n]+)").find(raw)
        val stripped =
            if (explicit != null) {
                val type = if (explicit.groupValues[1].equals("FIX", ignoreCase = true)) "fix" else "feat"
                "$type: ${explicit.groupValues[2].trim()}"
            } else {
                val first = raw.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
                val cleaned =
                    first
                        .replace(Regex("(?i)^feat\\(vps\\)\\s*:\\s*"), "")
                        .replace(Regex("(?i)^(task|görev|prompt|user)\\s*[:\\-]\\s*"), "")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                if (isResumeOrEnvironmentBoilerplate(cleaned)) branchTitle(branchName) else cleaned
            }.ifBlank { "feat(vps): apply requested changes" }
        return if (stripped.length <= TITLE_MAX) stripped else stripped.take(TITLE_MAX - 1).trimEnd() + "…"
    }

    private fun isResumeOrEnvironmentBoilerplate(text: String): Boolean =
        Regex("(?i)^(?:finish|resume|retry)\\b").containsMatchIn(text) ||
            Regex("(?i)^\\([^)]*\\bresume\\b[^)]*\\)").containsMatchIn(text) ||
            Regex("(?i)^your repo is\\b").containsMatchIn(text) ||
            Regex("(?i)^shell rules\\s*:").containsMatchIn(text)

    private fun branchTitle(branchName: String): String {
        val branch = branchName.trim().removePrefix("refs/heads/")
        if (branch.isBlank()) return ""
        val rawType = branch.substringBefore('/').lowercase(Locale.ROOT)
        val type = if (rawType in setOf("feat", "fix", "chore", "docs", "refactor", "perf", "test", "build", "ci")) rawType else "feat"
        val slug = branch.substringAfter('/', branch).replace(Regex("[_/\\-]+"), " ").replace(Regex("\\s+"), " ").trim()
        return if (slug.isBlank()) "" else "$type: $slug"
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
        if (lower.startsWith(".tessera/tmp/") || lower.contains("/.tessera/tmp/")) return true
        return false
    }

    fun extraUnstageArgs(dirtyPaths: List<String>): List<String> =
        dirtyPaths.filter(::shouldExcludeFromStaging).distinct()
}
