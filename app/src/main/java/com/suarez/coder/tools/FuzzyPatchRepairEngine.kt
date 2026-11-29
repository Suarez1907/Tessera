package com.suarez.coder.tools

/**
 * Deterministik 3-kademeli küçük-model yama onarım motoru.
 *
 * Kademe 1 [RepairStage.SEPARATOR]: bozuk ayırıcı ('=======', '<<<<<<<', '>>>>>>>') varsa sıralı çift
 * ayırıcıyı (---/+++ veya @@..@@) tek-ayırıcı SEARCH/REPLACE biçimine çevirir.
 * Kademe 2 [RepairStage.LINE_ENDINGS]: CRLF -> LF ve baştaki TAB -> 4 boşluk normalizasyonu.
 * Kademe 3 [RepairStage.NEAR_MATCH]: tam eşleşme yoksa %92..%97 benzerlikte TEK aday bulunursa onu döndürür.
 *
 * Model çağrısı yoktur; $0 maliyetlidir. Onarım günlüğü [repairLog] en fazla 100 giriş tutar.
 */
enum class RepairStage { SEPARATOR, LINE_ENDINGS, NEAR_MATCH }

/** Onarım sonucu: başarı [Repaired], başarısızlık [Rejected], onarıma gerek yok [AlreadyValid]. */
sealed class RepairOutcome {
    data class Repaired(val fixed: String, val stage: RepairStage, val candidates: Int) : RepairOutcome()
    data class Rejected(val reason: String, val stage: RepairStage) : RepairOutcome()
    object AlreadyValid : RepairOutcome()
}

object FuzzyPatchRepairEngine {

    private const val MAX_LOG = 100
    private const val MIN_SIMILARITY = 0.92
    private const val MAX_SIMILARITY = 0.999

    private val BAD_MARKERS = listOf("=======", "<<<<<<<", ">>>>>>>")
    private val OLD_SEPARATOR = Regex("^-{3} .*$")
    private val NEW_SEPARATOR = Regex("^\\+{3}.*$")
    private val HUNK_SEPARATOR = Regex("^@@.*@@.*$")
    private val LEADING_TABS = Regex("^\t+")

    /** Onarım günlüğü: anahtar -> sayı; en fazla [MAX_LOG] giriş saklanır. */
    val repairLog = LinkedHashMap<String, Int>()

    private fun log(key: String) {
        repairLog[key] = (repairLog[key] ?: 0) + 1
        while (repairLog.size > MAX_LOG) repairLog.remove(repairLog.keys.first())
    }

    /**
     * Bozuk bir yamayı [original] (dosyanın mevcut içeriği) against deterministik olarak onarır.
     * Hiçbir şey gerekmiyorsa [RepairOutcome.AlreadyValid], onarılabiliyorsa [RepairOutcome.Repaired],
     * onarılamıyorsa [RepairOutcome.Rejected] döner.
     */
    fun repair(input: String, original: String): RepairOutcome {
        var text = input

        // Kademe 1: bozuk ayırıcı.
        if (BAD_MARKERS.any { text.contains(it) }) {
            text = repairSeparators(text) ?: run {
                log("bozuk_ayırıcı")
                return RepairOutcome.Rejected("bozuk_ayırıcı", RepairStage.SEPARATOR)
            }
        }

        // Kademe 2: satır sonu / sekme normalizasyonu.
        if (text.contains("\r\n") || text.split("\n").any { it.startsWith("\t") }) {
            text = normalizeLineEndings(text)
            if (text.isEmpty() && input.isNotEmpty()) {
                log("satır_sonu_kırık")
                return RepairOutcome.Rejected("satır_sonu_kırık", RepairStage.LINE_ENDINGS)
            }
        }

        // Tam eşleşme: onarım gerekmiyor.
        if (original.contains(text)) {
            log("zaten_geçerli")
            return RepairOutcome.AlreadyValid
        }

        // Kademe 3: %92..%97 benzerlikte tek eşleşme.
        return nearMatch(text, original)
    }

    /** ---/+++ veya @@..@@ çift ayırıcılarını tek-ayırıcı SEARCH/REPLACE biçimine çevirir; olanak yoksa null. */
    private fun repairSeparators(input: String): String? {
        val lines = input.split("\n")
        val hasPair = lines.any { OLD_SEPARATOR.matches(it.trimStart()) || NEW_SEPARATOR.matches(it.trimStart()) } ||
            lines.any { HUNK_SEPARATOR.matches(it.trimStart()) }
        if (!hasPair) return null
        val out = ArrayList<String>(lines.size)
        for (l in lines) {
            val t = l.trimStart()
            when {
                OLD_SEPARATOR.matches(t) -> out += "<<<<<<< SEARCH"
                NEW_SEPARATOR.matches(t) || HUNK_SEPARATOR.matches(t) -> out += "======="
                else -> out += l
            }
        }
        log("ayırıcı_onarıldı")
        return out.joinToString("\n") + if (input.endsWith("\n")) "\n" else ""
    }

    /** CRLF -> LF ve yalnızca satır başındaki TAB -> 4 boşluk; satır içi boşluklara dokunmaz. */
    private fun normalizeLineEndings(input: String): String {
        val fixed = input.replace("\r\n", "\n").split("\n").joinToString("\n") { l ->
            LEADING_TABS.replace(l) { "    ".repeat(it.value.length) }
        }
        log("satır_sonu_normalleştirildi")
        return fixed
    }

    /** Yakın eşleşme: %92..%97 benzerlikte TEK satır-aralığı adayı; birden çoksa [RepairOutcome.Rejected]. */
    private fun nearMatch(needle: String, haystack: String): RepairOutcome {
        val nLines = needle.split("\n")
        if (nLines.isEmpty() || nLines.all { it.isBlank() }) {
            log("eşleşme_yok")
            return RepairOutcome.Rejected("eşleşme_yok", RepairStage.NEAR_MATCH)
        }
        val hLines = haystack.split("\n")
        val width = nLines.size
        if (width > hLines.size) {
            log("eşleşme_yok")
            return RepairOutcome.Rejected("eşleşme_yok", RepairStage.NEAR_MATCH)
        }
        var bestStart = -1
        var bestSim = 0.0
        var candidates = 0
        for (start in 0..hLines.size - width) {
            val window = hLines.subList(start, start + width).joinToString("\n")
            val sim = similarity(needle, window)
            if (sim in MIN_SIMILARITY..MAX_SIMILARITY) {
                candidates++
                if (bestStart < 0 || sim > bestSim) { bestStart = start; bestSim = sim }
            }
        }
        return when {
            bestStart < 0 -> {
                log("eşleşme_yok")
                RepairOutcome.Rejected("eşleşme_yok", RepairStage.NEAR_MATCH)
            }
            candidates > 1 -> {
                log("çoklu_aday")
                RepairOutcome.Rejected("çoklu_aday", RepairStage.NEAR_MATCH)
            }
            else -> {
                log("yakın_eşleşme")
                RepairOutcome.Repaired(hLines.subList(bestStart, bestStart + width).joinToString("\n"), RepairStage.NEAR_MATCH, 1)
            }
        }
    }

    /** Levenshtein tabanlı benzerlik oranı (0.0..1.0). */
    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 0.0
        var prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(
                    prev[j] + 1,
                    cur[j - 1] + 1,
                    prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1,
                )
            }
            System.arraycopy(cur, 0, prev, 0, cur.size)
        }
        return 1.0 - prev[b.length].toDouble() / maxLen
    }
}
