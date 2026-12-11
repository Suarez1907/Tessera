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

    fun scan(text: String, path: String = ""): List<Finding> =
        com.suarez.coder.security.SecretDetector.find(text).map { h ->
            val line = text.take(h.range.first).count { it == '\n' } + 1
            val prevBreak = text.lastIndexOf('\n', (h.range.first - 1).coerceAtLeast(0))
            val lineStart = if (prevBreak < 0) 0 else prevBreak + 1
            val v = h.value
            Finding(
                path = path,
                line = line,
                column = h.range.first - lineStart + 1,
                kind = h.kind,
                preview = if (h.kind == "private_key") "-----BEGIN …" else v.take(4) + "…" + (if (v.length > 12) v.takeLast(2) else ""),
                placeholder = h.kind != "private_key" && isPlaceholder(v),
            )
        }

    /** Removes every secret from the text (safe content to commit). Whole tokens are masked, not a prefix. */
    fun mask(text: String): String = com.suarez.coder.security.SecretDetector.mask(text)

    /** Elle düzeltilmesi gereken (gerçek görünen) sırlar. */
    fun blocking(text: String, path: String = ""): List<Finding> = scan(text, path).filterNot { it.placeholder }

    /** Sinyal metni sır sızıntısına mı benziyor? Kırmızı çizgi değil, kurtarılabilir engel. */
    fun looksLikeSecretSignal(text: String): Boolean = com.suarez.coder.security.SecretDetector.containsSecret(text)
}
