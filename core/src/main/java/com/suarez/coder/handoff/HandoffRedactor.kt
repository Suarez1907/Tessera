package com.suarez.coder.handoff

/**
 * ModelHandoffPacket için TEK sır maskeleme giriş noktası.
 *
 * Maskeleme, bütçe ölçümünden ve loglamadan ÖNCE çalışır. Bilinen token kalıpları
 * (`ghp_`, `github_pat_`, `sk-`, `AKIA`, `AIza`, `Bearer`, özel anahtar blokları) ve
 * `key/password/secret/token/apiKey` atamaları [MASK] ile değiştirilir. Ek olarak
 * [sensitiveValues] ile verilen birebir değerler (ör. gerçek binding API anahtarları)
 * kalıba uymasa bile maskelenir.
 *
 * Deterministiktir: aynı girdi + aynı hassas değerler → bayt bayt aynı çıktı.
 * Idempotenttir: [MASK] hiçbir kalıpla eşleşmez, tekrar maskeleme çıktıyı değiştirmez.
 */
object HandoffRedactor {
    const val MASK = "[REDACTED]"

    private val TOKEN_PATTERNS =
        listOf(
            Regex("""ghp_[A-Za-z0-9]{8,}"""),
            Regex("""gho_[A-Za-z0-9]{8,}"""),
            Regex("""github_pat_[A-Za-z0-9_]{8,}"""),
            Regex("""\bsk-ant-[A-Za-z0-9_\-]{8,}"""),
            Regex("""\bsk-or-[A-Za-z0-9_\-]{8,}"""),
            Regex("""\bsk-[A-Za-z0-9_\-]{8,}"""),
            Regex("""\bxai-[A-Za-z0-9_\-]{8,}"""),
            Regex("""nvapi-[A-Za-z0-9_\-]{8,}"""),
            Regex("""AKIA[0-9A-Z]{16}"""),
            Regex("""AIza[0-9A-Za-z_\-]{10,}"""),
            Regex("""xox[baprs]-[A-Za-z0-9-]{10,}"""),
        )

    private val PRIVATE_KEY_BLOCK =
        Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----""")
    private val PRIVATE_KEY_HEADER = Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----""")
    private val BEARER = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-]{6,}""")

    /**
     * `apiKey=...`, `token: ...`, `password="..."` gibi atamalar. Anahtar adı ve ayraç korunur,
     * değer maskelenir. Köşeli parantez değerden dışlanır ki [MASK] tekrar eşleşmesin (idempotent).
     */
    private val ASSIGNMENT =
        Regex(
            """(?i)\b(api[_-]?key|access[_-]?token|auth[_-]?token|refresh[_-]?token|secret|password|passwd|token|key)""" +
                """(\s*[:=]\s*)("[^"\n]*"|'[^'\n]*'|[^\s"',;}\[\]]+)""",
        )

    /**
     * [text] içindeki sırları maskeler. [sensitiveValues] birebir değerlerdir (uzundan kısaya
     * sıralanır ki iç içe geçmiş değerler önce maskelensin); boş/çok kısa değerler yok sayılır.
     */
    fun redact(
        text: String,
        sensitiveValues: Collection<String> = emptyList(),
    ): String {
        if (text.isEmpty()) return text
        var out = text
        val exact =
            sensitiveValues
                .filter { it.isNotBlank() && it.length >= 4 }
                .distinct()
                .sortedWith(compareByDescending<String> { it.length }.thenBy { it })
        for (secret in exact) out = out.replace(secret, MASK)
        out = PRIVATE_KEY_BLOCK.replace(out, MASK)
        out = PRIVATE_KEY_HEADER.replace(out, MASK)
        for (pattern in TOKEN_PATTERNS) out = pattern.replace(out, MASK)
        out = BEARER.replace(out, "Bearer $MASK")
        out = ASSIGNMENT.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + MASK }
        // Last: the shared detector covers the shapes this list does not (JWT, Slack, Stripe, URL credentials...).
        out = com.suarez.coder.security.SecretDetector.mask(out).replace("***REDACTED PRIVATE KEY***", MASK).replace("***REDACTED***", MASK)
        return out
    }

    /** Metinde hâlâ maskelenmemiş bir sır kalıbı var mı? (test/güvenlik ağı) */
    fun containsSecret(text: String): Boolean =
        TOKEN_PATTERNS.any { it.containsMatchIn(text) } ||
            PRIVATE_KEY_HEADER.containsMatchIn(text) ||
            BEARER.containsMatchIn(text) ||
            ASSIGNMENT.containsMatchIn(text)
}
