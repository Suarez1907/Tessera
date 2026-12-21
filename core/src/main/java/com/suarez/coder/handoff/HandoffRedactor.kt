package com.suarez.coder.handoff

/**
 * Masks secrets in handoff text **before** it is budgeted, logged or sent to another model.
 *
 * Two passes, both deterministic and idempotent:
 * 1. Exact sensitive values supplied by the caller (longest first, so a value that contains a shorter
 *    one is masked as a whole).
 * 2. Known token shapes (GitHub/AWS/Slack/OpenAI/Anthropic/Google keys, JWTs, `Bearer` tokens,
 *    PEM private keys) and `key = value` assignments whose key names a secret.
 */
object HandoffRedactor {

    const val MASK = "[REDACTED]"

    /** Values shorter than this are too ambiguous to mask as exact substrings. */
    private const val MIN_EXACT_VALUE_LENGTH = 3

    private val PRIVATE_KEY = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|$)""",
    )

    private val TOKEN_PATTERNS: List<Regex> = listOf(
        Regex("""\bgithub_pat_[A-Za-z0-9_]{20,}"""),
        Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}"""),
        Regex("""\bsk-ant-[A-Za-z0-9_\-]{16,}"""),
        Regex("""\bsk-(?:proj-|live-|test-)?[A-Za-z0-9_\-]{20,}"""),
        Regex("""\b(?:AKIA|ASIA)[0-9A-Z]{16}\b"""),
        Regex("""\bxox[abposr]-[A-Za-z0-9\-]{10,}"""),
        Regex("""\bAIza[0-9A-Za-z_\-]{35}"""),
        Regex("""\bglpat-[A-Za-z0-9_\-]{20,}"""),
        Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.eyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}"""),
    )

    /** `Bearer <token>` — keeps the scheme word, masks the credential. */
    private val BEARER = Regex("""(?i)\b(bearer)(\s+)[A-Za-z0-9._~+/\-]{8,}=*""")

    private const val SECRET_KEY_NAME =
        """[A-Za-z0-9_.\-]*(?:api[_\-]?key|apikey|secret|token|passw(?:or)?d|pwd|access[_\-]?key|private[_\-]?key|client[_\-]?secret|credentials?|auth[_\-]?key)[A-Za-z0-9_\-]*"""

    /** Quoted assignment: `password = "x"`, `"api_key": 'y'`. Any non-empty quoted value is masked. */
    private val KV_QUOTED = Regex(
        """(?i)(["']?\b$SECRET_KEY_NAME["']?\s*[:=]\s*)(["'])([^"'\r\n]+)\2""",
    )

    /** Unquoted assignment: `GITHUB_TOKEN=abc123`, `password: hunter2`. */
    private val KV_UNQUOTED = Regex(
        """(?i)(\b$SECRET_KEY_NAME\s*[:=]\s*)([^\s"',;)(\]\[{}]+)""",
    )

    private val CODE_LIKE_VALUES = setOf("null", "true", "false", "none", "undefined", "nil", "empty")

    fun redact(text: String, sensitiveValues: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return text
        var out = text
        for (value in orderedSensitiveValues(sensitiveValues)) {
            if (out.contains(value)) out = out.replace(value, MASK)
        }
        out = PRIVATE_KEY.replace(out, MASK)
        for (re in TOKEN_PATTERNS) out = re.replace(out, MASK)
        out = BEARER.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + MASK }
        out = KV_QUOTED.replace(out) { m ->
            val quote = m.groupValues[2]
            m.groupValues[1] + quote + MASK + quote
        }
        out = KV_UNQUOTED.replace(out) { m ->
            val value = m.groupValues[2]
            if (looksLikeSecretValue(value)) m.groupValues[1] + MASK else m.value
        }
        return out
    }

    fun containsSecret(text: String): Boolean = text.isNotEmpty() && redact(text) != text

    /** Longest first; ties broken lexicographically so the result never depends on input order. */
    internal fun orderedSensitiveValues(values: Collection<String>): List<String> =
        values.asSequence()
            .filter { it.isNotBlank() && it.length >= MIN_EXACT_VALUE_LENGTH }
            .filter { !MASK.contains(it) }
            .distinct()
            .sortedWith(compareByDescending<String> { it.length }.thenBy { it })
            .toList()

    private fun looksLikeSecretValue(value: String): Boolean {
        if (value == MASK || value.contains(MASK)) return false
        if (value.length < 4) return false
        if (value.lowercase() in CODE_LIKE_VALUES) return false
        // Prose words ("password: reset") carry neither digits nor symbols; real secrets nearly always do.
        val hasDigit = value.any { it.isDigit() }
        val hasSymbol = value.any { it in "_-./+=@$!#%&*~^" }
        return hasDigit || hasSymbol || value.length >= 16
    }
}
