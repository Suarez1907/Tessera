package com.suarez.coder.orchestrator

/**
 * Sahte/placeholder sır tarayıcısı.
 *
 * Örnek anahtarlar (`AIza...`, demo token) kırmızı çizgi değildir: bulgu kurtarılabilir sayılır, değer maskelenir
 * ve iş akışı devam eder. Bulgular satır ve sütun ile raporlanır; aynı satırdaki farklı sırlar ayrı kayıt olur.
 */
object SecretScanner {

    data class Finding(
        val path: String,
        val line: Int,
        val column: Int,
        val kind: String,
        val preview: String,
        /** true = sahte/placeholder değer (engel değil, yalnızca maskele). */
        val placeholder: Boolean,
    )

    private val GOOGLE_KEY = Regex("AIza[0-9A-Za-z_\\-]{10}")
    private val TOKENS = Regex(
        "ghp_[A-Za-z0-9]{10}|github_pat_[A-Za-z0-9_]{10}|sk-ant-[A-Za-z0-9_\\-]{10}|sk-or-[A-Za-z0-9_\\-]{10}",
    )
    private val PRIVATE_KEY = Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----")
    private val PLACEHOLDER_WORDS = listOf(
        "placeholder", "example", "changeme", "change_me", "replace_me", "dummy", "fake", "redacted",
        "not_a_secret", "yourtoken", "your_key",
    )

    fun isPlaceholder(value: String): Boolean {
        val v = value.lowercase()
        if (PLACEHOLDER_WORDS.any { it in v }) return true
        if (v.length >= 8 && v.toSet().size == 1) return true
        return v.count { it == 'x' || it == '*' } > v.length / 2
    }

    fun scan(text: String, path: String = ""): List<Finding> {
        val out = ArrayList<Finding>()
        fun collect(regex: Regex, kind: String) {
            regex.findAll(text).forEach { m ->
                val line = text.take(m.range.first).count { it == '\n' } + 1
                val prevBreak = text.lastIndexOf('\n', (m.range.first - 1).coerceAtLeast(0))
                val lineStart = if (prevBreak < 0) 0 else prevBreak + 1
                out += Finding(
                    path = path,
                    line = line,
                    column = m.range.first - lineStart + 1,
                    kind = kind,
                    preview = m.value.take(6) + "…" + m.value.takeLast(4),
                    placeholder = kind != "private_key" && isPlaceholder(m.value),
                )
            }
        }
        collect(GOOGLE_KEY, "google_ai_key")
        collect(TOKENS, "provider_token")
        collect(PRIVATE_KEY, "private_key")
        return out
    }

    /** Sırları metinden temizler (commit edilecek güvenli içerik). */
    fun mask(text: String): String = text
        .replace(GOOGLE_KEY, "***REDACTED***")
        .replace(TOKENS, "***REDACTED***")
        .replace(PRIVATE_KEY, "***REDACTED KEY HEADER***")

    /** Elle düzeltilmesi gereken (gerçek görünen) sırlar. */
    fun blocking(text: String, path: String = ""): List<Finding> = scan(text, path).filterNot { it.placeholder }

    /** Sinyal metni sır sızıntısına mı benziyor? Kırmızı çizgi değil, kurtarılabilir engel. */
    fun looksLikeSecretSignal(text: String): Boolean =
        GOOGLE_KEY.containsMatchIn(text) || TOKENS.containsMatchIn(text) || PRIVATE_KEY.containsMatchIn(text)
}
