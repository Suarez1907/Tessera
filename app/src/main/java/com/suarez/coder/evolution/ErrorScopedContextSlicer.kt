package com.suarez.coder.evolution

/**
 * Derleyici hatasına odaklı, küçük modele verilecek minimum bağlamı üretir:
 * ±15 satırlık kaynak penceresi + hata satırı + sembol imzası.
 * Gradle log gürültüsü (ilgisiz satırlar) sayılıp raporlanır.
 */
object ErrorScopedContextSlicer {

    data class SlicedContext(
        val windowLines: List<Pair<Int, String>>,
        val errorLine: String,
        val symbolSignature: String,
        val gradleNoiseLinesStripped: Int,
    )

    private val errorRegex =
        Regex("""\b([A-Za-z0-9_/.]+\.kt):(\d+):\d+: (error|warning): (.*)""")

    private val WINDOW = 15

    fun slice(gradleLog: String, sourceByPath: Map<String, String>, repoRoot: String): SlicedContext {
        val logLines = gradleLog.lines()
        val match = errorRegex.find(gradleLog)
        val noise = (logLines.size - 1).coerceAtLeast(0)
        if (match == null) {
            return SlicedContext(emptyList(), "", "", noise)
        }
        val relPath = match.groupValues[1]
        val lineNumber = match.groupValues[2].toIntOrNull() ?: 0
        val message = match.groupValues[4].trim()

        val candidates = sequence {
            yieldAll(sourceByPath.keys.filter { it.endsWith(relPath) })
            yield(repoRoot.trimEnd('/') + "/" + relPath)
            yield(relPath)
        }
        val source = candidates.mapNotNull { sourceByPath[it] }.firstOrNull()
        if (source == null) {
            return SlicedContext(emptyList(), message, "", noise)
        }

        val srcLines = source.lines()
        if (srcLines.isEmpty()) {
            return SlicedContext(emptyList(), message, "", noise)
        }
        val from = (lineNumber - WINDOW).coerceAtLeast(1)
        val to = (lineNumber + WINDOW).coerceAtMost(srcLines.size)
        val window = (from..to).map { it to srcLines[it - 1] }
        val signature = findSymbolSignature(srcLines, lineNumber)
        return SlicedContext(window, message, signature, (noise - window.size).coerceAtLeast(0))
    }

    /** Hata satırını çevreleyen en yakın fun/class/object imzasını bulur. */
    private fun findSymbolSignature(lines: List<String>, errorLine: Int): String {
        val sigRegex = Regex("""^\s*(?:@\w+(?:\([^)]*\))?\s*)*(?:public |private |internal |open |abstract |override |suspend |inline |sealed |data )*(fun|class|object|interface|enum class)\s+([A-Za-z0-9_<>?, .]+?)[({]""")
        for (i in errorLine downTo 1) {
            val line = lines[i - 1]
            if (Regex("""\b(package|import)\b""").containsMatchIn(line)) return ""
            val m = sigRegex.find(line) ?: continue
            return line.trim().trimEnd('{').trim()
        }
        return ""
    }
}
