package com.suarez.coder.mesh

/**
 * 8B. SmartToolOutputCompressor.
 *
 * `read_file` veya `search` çıktısı [LINE_THRESHOLD] (180) satırı aştığında eşleşme/odak çevresini
 * korur; kalan gövdeyi satır-numaralı iskelet özetine (paket/sınıf/fonksiyon bildirimleri +
 * atlanan aralık belirteçleri) sıkıştırarak KV-cache ve bağlam penceresi şişmesini önler.
 */
object SmartToolOutputCompressor {

    const val LINE_THRESHOLD = 180
    const val MIN_LINE_THRESHOLD = 90
    const val MAX_LINE_THRESHOLD = 280
    const val CONTEXT_RADIUS = 10

    @Volatile
    var activeLineThreshold: Int = LINE_THRESHOLD
        private set

    fun applyLineThreshold(next: Int): Int {
        val clamped = next.coerceIn(MIN_LINE_THRESHOLD, MAX_LINE_THRESHOLD)
        activeLineThreshold = clamped
        return clamped
    }

    fun resetLineThreshold() {
        activeLineThreshold = LINE_THRESHOLD
    }

    private val SKELETON_DECL = Regex(
        """^\s*(package |import |@?(?:public|private|internal|protected|open|abstract|data|sealed|enum|suspend|override|companion|object|class|interface|fun|def|async def|class\s+|export |function ))""",
    )

    fun compressIfLarge(
        toolName: String,
        rawOutput: String,
        focusKeywords: List<String> = emptyList(),
        lineThreshold: Int = activeLineThreshold,
    ): String {
        if (toolName !in TARGET_TOOLS) return rawOutput
        val lines = rawOutput.lines()
        if (lines.size <= lineThreshold) return rawOutput

        val keep = BooleanArray(lines.size)
        // İlk 15 ve son 10 satırı her zaman koru
        for (i in 0 until minOf(15, lines.size)) keep[i] = true
        for (i in (lines.size - 10).coerceAtLeast(0) until lines.size) keep[i] = true

        val lowerTerms = focusKeywords.map { it.trim().lowercase() }.filter { it.length >= 2 }
        for (i in lines.indices) {
            val l = lines[i]
            val low = l.lowercase()
            if (SKELETON_DECL.containsMatchIn(l)) {
                keep[i] = true
            }
            if (lowerTerms.any { it in low } || l.contains(">>>") || l.contains("ERROR") || l.contains("FAILED")) {
                val from = (i - CONTEXT_RADIUS).coerceAtLeast(0)
                val to = (i + CONTEXT_RADIUS).coerceAtMost(lines.lastIndex)
                for (j in from..to) keep[j] = true
            }
        }

        return buildString {
            appendLine("[SmartToolOutputCompressor: $toolName ${lines.size} satırdan iskelet + odak özetine sıkıştırıldı]")
            var i = 0
            while (i < lines.size) {
                if (keep[i]) {
                    appendLine("${i + 1}| ${lines[i]}")
                    i++
                } else {
                    val startSkip = i + 1
                    while (i < lines.size && !keep[i]) i++
                    val endSkip = i
                    appendLine("... [satır $startSkip-$endSkip sıkıştırıldı (${endSkip - startSkip + 1} satır); gerekirse start_line/end_line ile oku] ...")
                }
            }
        }.trimEnd()
    }

    private val TARGET_TOOLS = setOf(
        "github_read_file",
        "github_read_files",
        "github_search_code",
    )
}
