package com.suarez.coder.handoff

/**
 * Devir paketi bütçeye/loga girmeden önce sırları maskeler. Idempotenttir:
 * redact(redact(x)) == redact(x).
 */
object HandoffRedactor {
    const val MASK: String = "[REDACTED]"

    private val PRIVATE_KEY = Regex(
        "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|$)",
    )

    private val TOKEN_PATTERNS = listOf(
        Regex("github_pat_[A-Za-z0-9_]{20,}"),
        Regex("gh[pousr]_[A-Za-z0-9]{20,}"),
        Regex("sk-(?:ant-|proj-|live-|test-)?[A-Za-z0-9_\\-]{16,}"),
        Regex("(?:AKIA|ASIA)[0-9A-Z]{16}"),
        Regex("AIza[0-9A-Za-z_\\-]{30,}"),
        Regex("xox[abprs]-[A-Za-z0-9\\-]{10,}"),
        Regex("glpat-[A-Za-z0-9_\\-]{20,}"),
        Regex("eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}"),
    )

    private val BEARER = Regex("(?i)\\b(Bearer)(\\s+)([A-Za-z0-9._~+/=\\-]{12,})")

    private val KEY_VALUE = Regex(
        "(?i)(?<![A-Za-z0-9])((?:[A-Za-z0-9]+[_\\-.])*(?:token|password|passwd|secret|api[_\\-]?key|access[_\\-]?key|private[_\\-]?key|client[_\\-]?secret))" +
            "(\\s*[:=]\\s*)(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s,;&\"'<>]+)",
    )

    fun redact(text: String, sensitiveValues: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return text
        var out = text
        sensitiveValues
            .filter { it.isNotBlank() && it.length >= 3 && it != MASK && !MASK.contains(it) }
            .distinct()
            .sortedWith(compareByDescending<String> { it.length }.thenBy { it })
            .forEach { out = out.replace(it, MASK) }
        out = PRIVATE_KEY.replace(out, MASK)
        for (p in TOKEN_PATTERNS) out = p.replace(out, MASK)
        out = BEARER.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + MASK }
        out = KEY_VALUE.replace(out) { m ->
            val value = m.groupValues[3]
            val bare = value.trim('"', '\'')
            if (bare == MASK || bare.isEmpty() || bare.startsWith(MASK)) m.value
            else m.groupValues[1] + m.groupValues[2] + MASK
        }
        return out
    }

    fun containsSecret(text: String): Boolean = redact(text) != text
}
