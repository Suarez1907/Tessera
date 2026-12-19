package com.suarez.coder.edge.guards

/** Kinds of secret the on-device masker recognizes. [labelTr] is the Turkish name shown in the UI. */
enum class SecretCategory(val labelTr: String) {
    GITHUB_TOKEN("GitHub erişim anahtarı"),
    GOOGLE_KEY("Google API anahtarı"),
    LLM_API_KEY("LLM API anahtarı"),
    AWS_KEY("AWS erişim anahtarı"),
    SLACK_TOKEN("Slack token"),
    BEARER_TOKEN("Bearer token"),
    PRIVATE_KEY("Özel anahtar (PEM)"),
    CREDENTIAL_ASSIGNMENT("Parola/anahtar ataması"),
}

/**
 * Outcome of masking one text.
 * [redactedCount] counts the secrets that were replaced. [detectedCategories] lists the kinds found.
 */
data class MaskResult(
    val maskedText: String,
    val redactedCount: Int,
    val detectedCategories: Set<SecretCategory>,
) {
    /** Badge text for the UI ("2 gizli anahtar maskelendi"), or null when nothing was masked. */
    fun badgeTr(): String? = if (redactedCount > 0) "$redactedCount gizli anahtar maskelendi" else null
}

/**
 * Deterministic, offline secret scanner. It runs on the phone before a message goes to a cloud LLM.
 *
 * Each secret is replaced with [REDACTED]. A `Bearer ` prefix and a `password=` style key name stay in the
 * text, so the reader still sees what was removed. Masking is idempotent: a second pass finds nothing new.
 * Patterns are linear regexes with no nested quantifiers over unbounded input.
 */
object OnDeviceSecretMasker {
    const val REDACTED = "***REDACTED***"

    /** [keepPrefix]: when true, capture group 1 stays in the output and only the rest is replaced. */
    private class Rule(val category: SecretCategory, val pattern: Regex, val keepPrefix: Boolean = false)

    // Order matters: multi-line PEM blocks and provider-specific tokens run before the generic credential rule.
    private val RULES = listOf(
        Rule(
            SecretCategory.PRIVATE_KEY,
            Regex("""-----BEGIN (?:[A-Z]+ )*PRIVATE KEY-----[\s\S]*?(?:-----END (?:[A-Z]+ )*PRIVATE KEY-----|\z)"""),
        ),
        Rule(SecretCategory.GITHUB_TOKEN, Regex("""gh[pousr]_[A-Za-z0-9]{20,}""")),
        Rule(SecretCategory.GITHUB_TOKEN, Regex("""github_pat_[A-Za-z0-9_]{20,}""")),
        Rule(SecretCategory.GOOGLE_KEY, Regex("""AIza[0-9A-Za-z_\-]{30,}""")),
        Rule(SecretCategory.GOOGLE_KEY, Regex("""(?<![A-Za-z0-9])AQ\.[A-Za-z0-9_\-]{20,}""")),
        Rule(SecretCategory.LLM_API_KEY, Regex("""(?<![A-Za-z0-9])sk-[A-Za-z0-9_\-]{16,}""")),
        Rule(SecretCategory.AWS_KEY, Regex("""(?:AKIA|ASIA)[0-9A-Z]{16}""")),
        Rule(SecretCategory.SLACK_TOKEN, Regex("""xox[baprs]-[A-Za-z0-9-]{10,}""")),
        Rule(SecretCategory.BEARER_TOKEN, Regex("""(?i)(\bBearer\s+)[A-Za-z0-9._~+/\-]{16,}=*"""), keepPrefix = true),
        Rule(
            SecretCategory.CREDENTIAL_ASSIGNMENT,
            Regex(
                """(?i)((?<![A-Za-z])(?:password|passwd|secret|client_secret|api[_-]?key|access[_-]?token|auth[_-]?token)""" +
                    """(?![A-Za-z])\s*[:=]\s*["']?)[^\s"',;]{6,}""",
            ),
            keepPrefix = true,
        ),
    )

    /** Returns [text] with every detected secret replaced by [REDACTED]. Safe on empty input. */
    fun mask(text: String): MaskResult {
        if (text.isEmpty()) return MaskResult(text, 0, emptySet())
        var out = text
        var count = 0
        val found = mutableSetOf<SecretCategory>()
        for (rule in RULES) {
            if (!rule.pattern.containsMatchIn(out)) continue
            out = rule.pattern.replace(out) { m ->
                val keep = if (rule.keepPrefix) m.groupValues[1] else ""
                val secret = m.value.substring(keep.length)
                if (secret == REDACTED) {
                    // Already masked by an earlier rule. Do not count it twice.
                    m.value
                } else {
                    count++
                    found += rule.category
                    keep + REDACTED
                }
            }
        }
        return MaskResult(out, count, found)
    }
}
