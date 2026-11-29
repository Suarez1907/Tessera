package com.suarez.coder.diff

/**
 * Deterministik (\$0) kademe-4 onarımı: başarısız bir SEARCH bloğu için dosyada en benzer bölgeyi bulur ve
 * bloğu o bölgenin gerçek satırlarıyla yeniden yazar. Model çağrısı, ağ erişimi veya fuzzy kütüphanesi yoktur;
 * skor satır bazlı birebir/trim eşitliğinden gelir ve tek aday yeterince benzerse kabul edilir.
 */
object FuzzyPatchRepairEngine {

    data class Repair(val search: String, val score: Int, val startLine: Int, val matched: Int, val total: Int)

    private const val MIN_RATIO = 0.6

    /** En iyi aday: skor = 2* eşleşen − uyuşmayan; yalnızca benzersiz ve yeterliyse döner. */
    fun repair(fileContent: String, search: String): Repair? {
        val want = search.split("\n").let { trimBlank(it) }
        if (want.isEmpty()) return null
        val have = fileContent.replace("\r\n", "\n").split("\n")
        if (have.isEmpty()) return null
        val first = want.first { it.isNotBlank() }.trim()
        var best: Repair? = null
        var ties = 0
        for (start in have.indices) {
            if (have[start].trim() != first) continue
            val window = have.subList(start, minOf(have.size, start + want.size))
            var matched = 0
            var miss = 0
            for (i in want.indices) {
                val a = want[i].trim()
                if (a.isEmpty()) continue
                val b = window.getOrNull(i)?.trim()
                if (a == b) matched++ else miss++
            }
            if (matched < ceil(want.size * MIN_RATIO).toInt()) continue
            val score = 2 * matched - miss
            if (best == null || score > best.score) { best = Repair(window.joinToString("\n"), score, start + 1, matched, want.size); ties = 1 }
            else if (score == best.score) ties++
        }
        if (best == null || ties != 1) return null
        return best
    }

    /** Tekrar dene: onarılmış SEARCH ile [SearchReplace.replaceOnce]. Bulunamazsa null. */
    fun repairAndApply(fileContent: String, search: String, replace: String): SearchReplace.Match? {
        val r = repair(fileContent, search) ?: return null
        return SearchReplace.replaceOnce(fileContent, r.search, replace)
    }

    private fun trimBlank(lines: List<String>): List<String> {
        var a = 0; var b = lines.size
        while (a < b && lines[a].isBlank()) a++
        while (b > a && lines[b - 1].isBlank()) b--
        return lines.subList(a, b)
    }

    private fun ceil(v: Double): Double = Math.ceil(v)
}
