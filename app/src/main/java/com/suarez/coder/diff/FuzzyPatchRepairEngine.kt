package com.suarez.coder.diff

/** Bozuk yama sözdizimi onarım aşamaları. */
enum class RepairStage { SEPARATOR, LINE_ENDINGS, NEAR_MATCH }

/** Sözdizimi/yakın-eşleşme yama onarım sonucu. */
sealed class RepairOutcome {
    data class Repaired(val fixed: String, val stage: RepairStage, val candidates: Int) : RepairOutcome()
    data class Rejected(val reason: String, val stage: RepairStage) : RepairOutcome()
    object AlreadyValid : RepairOutcome()
}

/**
 * Tek kanonik deterministik (\$0) yama onarım motoru:
 * - Statik Kademe-4 SEARCH/REPLACE onarımı ([repair], [repairAndApply], [repairSyntax])
 * - Tam çok-bloklu SEARCH/REPLACE onarımı ve `replace_lines` doğrulaması ([repair(raw, fileText)], [replaceLines])
 */
class FuzzyPatchRepairEngine(
    private val similarityThreshold: Double = 0.92,
    private val wholeFileRewriteMaxLines: Int = 400,
) {
    enum class Strategy { NONE, MARKER_REPAIR, LINE_NORMALIZE, NEAR_MATCH, WHOLE_FILE, REJECT }

    data class Block(val path: String, val search: List<String>, val replace: List<String>)

    data class Result(val ok: Boolean, val strategy: Strategy, val diff: String, val message: String = "")

    data class LineResult(val ok: Boolean, val newText: String?, val error: String? = null)

    data class Repair(val search: String, val score: Int, val startLine: Int, val matched: Int, val total: Int)

    private val openMarker = Regex("^\\s*<{3,8}\\s*(SEARCH)?\\s*$", RegexOption.IGNORE_CASE)
    private val separator = Regex("^\\s*(={1,20}|-{3,20})\\s*$")
    private val closeMarker = Regex("^\\s*>{3,8}\\s*(REPLACE)?\\s*$", RegexOption.IGNORE_CASE)

    fun normalizeNewlines(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

    /** Ham diff metnini ayırıcı işaretlerini düzelterek kanonik biçime çevirir. */
    fun canonicalizeMarkers(raw: String): String {
        val out = ArrayList<String>()
        val original = normalizeNewlines(raw).split('\n')
        for (line in original) {
            val t = line.trim()
            when {
                openMarker.matches(t) -> out.add("<<<<<<< SEARCH")
                closeMarker.matches(t) -> out.add(">>>>>>> REPLACE")
                separator.matches(t) -> out.add("=======")
                else -> out.add(line.trimEnd())
            }
        }
        return out.joinToString("\n")
    }

    /** path / SEARCH-açılış / eski / ayırıcı / yeni / REPLACE-kapanış bloklarını okur. */
    fun parse(raw: String): List<Block> {
        val lines = normalizeNewlines(raw).split('\n')
        val blocks = ArrayList<Block>()
        var i = 0
        var path = ""
        while (i < lines.size) {
            val line = lines[i]
            if (!openMarker.matches(line.trim())) {
                if (line.isNotBlank() && !separator.matches(line.trim())) path = line.trim()
                i++
                continue
            }
            val old = ArrayList<String>()
            val fresh = ArrayList<String>()
            var inReplace = false
            var closed = false
            var j = i + 1
            while (j < lines.size) {
                val cur = lines[j]
                if (closeMarker.matches(cur.trim())) {
                    closed = true
                    j++
                    break
                }
                if (!inReplace && separator.matches(cur.trim())) {
                    inReplace = true
                    j++
                    continue
                }
                if (inReplace) fresh.add(cur) else old.add(cur)
                j++
            }
            if (closed) blocks.add(Block(path, old, fresh))
            path = ""
            i = j
        }
        return blocks
    }

    fun render(blocks: List<Block>): String = buildString {
        for (b in blocks) {
            if (b.path.isNotBlank()) append(b.path).append('\n')
            append("<<<<<<< SEARCH\n")
            b.search.forEach { append(it).append('\n') }
            append("=======\n")
            b.replace.forEach { append(it).append('\n') }
            append(">>>>>>> REPLACE\n")
        }
    }

    /** 3 kademeli tam SEARCH/REPLACE onarımı. */
    fun repair(raw: String, fileText: String? = null): Result = repairDiff(raw, fileText)

    /** 3 kademeli tam SEARCH/REPLACE onarımı. */
    fun repairDiff(raw: String, fileText: String? = null): Result {
        if (raw.isBlank()) return Result(false, Strategy.REJECT, raw, "Diff boş.")
        val canonical = canonicalizeMarkers(raw)
        val markerChanged = canonical != normalizeNewlines(raw).split('\n').joinToString("\n") { it.trimEnd() }
        val blocks = parse(canonical)
        if (blocks.isEmpty()) {
            return Result(
                false, Strategy.REJECT, canonical,
                "Geçerli SEARCH/REPLACE bloğu yok. Beklenen biçim: path, SEARCH açılışı, eski satırlar, ayırıcı, yeni satırlar, REPLACE kapanışı",
            )
        }
        if (fileText == null) {
            return if (markerChanged) Result(true, Strategy.MARKER_REPAIR, render(blocks), "Ayırıcı işaretleri onarıldı.")
            else Result(true, Strategy.NONE, canonical)
        }
        val fileLines = normalizeNewlines(fileText).split('\n')
        for (b in blocks) {
            val dups = exactWindowStarts(fileLines, b.search)
            if (dups.size > 1) {
                val positions = dups.joinToString(", ") { start -> (start + 1).toString() }
                return Result(
                    false, Strategy.REJECT, canonical,
                    b.path + ": SEARCH bloğu dosyada " + dups.size + " yerde birebir eşleşiyor (satır " + positions + "); " +
                        "deterministik seçim yapılamaz. Bloğa daha fazla bağlam satırı ekleyin.",
                )
            }
        }
        val unresolved = blocks.filter { !containsWindow(fileLines, it.search) }
        if (unresolved.isEmpty()) {
            return if (markerChanged) Result(true, Strategy.MARKER_REPAIR, render(blocks), "Ayırıcı işaretleri onarıldı.")
            else Result(true, Strategy.NONE, canonical)
        }
        val repaired = ArrayList<Block>()
        val notes = ArrayList<String>()
        for (b in blocks) {
            val exactStart = windowStart(fileLines, b.search)
            if (exactStart != null) {
                repaired.add(
                    if (b.search.isEmpty()) b
                    else b.copy(search = fileLines.subList(exactStart, exactStart + b.search.size)),
                )
                continue
            }
            val hits = candidates(fileLines, b.search)
            if (hits.size > 1) {
                val positions = hits.joinToString(", ") { start -> (start + 1).toString() }
                return Result(
                    false, Strategy.REJECT, canonical,
                    b.path + ": SEARCH bloğu için " + hits.size + " aday var (satır " + positions + "); " +
                        "deterministik seçim yapılamaz. Bloğa daha fazla bağlam satırı ekleyin.",
                )
            }
            if (hits.size == 1) {
                val start = hits[0]
                val window = fileLines.subList(start, start + b.search.size)
                repaired.add(b.copy(search = window))
                notes.add(b.path + ": SEARCH bloğu " + (start + 1) + ". satıra yakın eşleşme ile taşındı.")
                continue
            }
            if (b.replace.size <= wholeFileRewriteMaxLines) {
                return Result(
                    true, Strategy.WHOLE_FILE, b.replace.joinToString("\n"),
                    b.path + ": SEARCH eşleşmedi; dosyanın tamamı yeniden yazılmalı (" + b.replace.size + " satır).",
                )
            }
            return Result(
                false, Strategy.REJECT, canonical,
                b.path + ": SEARCH bloğu dosyada bulunamadı ve tam yeniden yazım sınırı (" + wholeFileRewriteMaxLines + " satır) aşıldı.",
            )
        }
        val strategy = if (notes.isEmpty()) Strategy.LINE_NORMALIZE else Strategy.NEAR_MATCH
        return Result(true, strategy, render(repaired), notes.joinToString(" "))
    }

    /** Satır aralığını değiştirir; parantez/truncation dengesi bozuksa reddeder. */
    fun replaceLines(fileText: String, startLine: Int, endLine: Int?, newContent: String): LineResult {
        val lines = normalizeNewlines(fileText).split('\n')
        if (startLine < 1) return LineResult(false, null, "start_line 1'den küçük olamaz (1 tabanlı).")
        if (startLine > lines.size) return LineResult(false, null, "start_line (" + startLine + ") dosya satır sayısını (" + lines.size + ") aşıyor.")
        val end = endLine ?: startLine
        if (end < startLine) return LineResult(false, null, "end_line (" + end + ") start_line (" + startLine + ") değerinden küçük olamaz.")
        if (end > lines.size) return LineResult(false, null, "end_line (" + end + ") dosya satır sayısını (" + lines.size + ") aşıyor.")

        val oldRegion = lines.subList(startLine - 1, end).joinToString("\n")
        val insertion = normalizeNewlines(newContent).split('\n')
        val deltaOld = braceDelta(oldRegion)
        val deltaNew = braceDelta(insertion.joinToString("\n"))
        if (deltaOld != deltaNew) {
            return LineResult(
                false, null,
                "Parantez dengesi bozuldu (eski bölge delta=" + deltaOld + ", yeni içerik delta=" + deltaNew + "). " +
                    "İçerik kesilmiş (truncation) olabilir; commit öncesi derleme kapısı bunu reddetti.",
            )
        }
        val after = (lines.subList(0, startLine - 1) + insertion + lines.subList(end, lines.size)).joinToString("\n")
        return LineResult(true, after)
    }

    fun braceDelta(text: String): Int {
        var delta = 0
        val stringLiteral = Regex("\"[^\"\\\\]*(?:\\\\.[^\"\\\\]*)*\"")
        for (line in text.lines()) {
            var clean = line.substringBefore("//")
            clean = clean.replace(stringLiteral, "")
            delta += clean.count { it == '{' } - clean.count { it == '}' }
            delta += clean.count { it == '(' } - clean.count { it == ')' }
        }
        return delta
    }

    fun containsWindow(fileLines: List<String>, search: List<String>): Boolean = windowStart(fileLines, search) != null

    fun exactWindowStarts(fileLines: List<String>, search: List<String>): List<Int> {
        if (search.isEmpty() || search.size > fileLines.size) return emptyList()
        val out = ArrayList<Int>()
        for (start in 0..(fileLines.size - search.size)) {
            var all = true
            for (k in search.indices) {
                if (norm(fileLines[start + k]) != norm(search[k])) { all = false; break }
            }
            if (all) out.add(start)
        }
        return out
    }

    fun windowStart(fileLines: List<String>, search: List<String>): Int? {
        if (search.isEmpty()) return 0
        if (search.size > fileLines.size) return null
        for (start in 0..(fileLines.size - search.size)) {
            var all = true
            for (k in search.indices) {
                if (norm(fileLines[start + k]) != norm(search[k])) { all = false; break }
            }
            if (all) return start
        }
        return null
    }

    fun candidates(fileLines: List<String>, search: List<String>): List<Int> {
        if (search.isEmpty() || search.size > fileLines.size) return emptyList()
        val target = search.joinToString("\n") { norm(it) }
        val raw = ArrayList<Int>()
        for (start in 0..(fileLines.size - search.size)) {
            val window = (0 until search.size).joinToString("\n") { norm(fileLines[start + it]) }
            if (similarity(target, window) >= similarityThreshold) raw.add(start)
        }
        val merged = ArrayList<Int>()
        for (s in raw) if (merged.isEmpty() || s - merged.last() >= search.size) merged.add(s)
        return merged
    }

    fun similarity(a: String, b: String): Double = companionSimilarity(a, b)

    private fun norm(line: String): String = line.replace("\t", "    ").trim()

    companion object {
        private const val MIN_RATIO = 0.6
        private const val MAX_LOG = 100
        private const val MIN_SIMILARITY = 0.92
        private const val MAX_SIMILARITY = 0.999

        private val BAD_MARKERS = listOf("=======", "<<<<<<<", ">>>>>>>")
        private val OLD_SEPARATOR = Regex("^-{3} .*$")
        private val NEW_SEPARATOR = Regex("^\\+{3}.*$")
        private val HUNK_SEPARATOR = Regex("^@@.*@@.*$")
        private val LEADING_TABS = Regex("^\t+")

        val repairLog = LinkedHashMap<String, Int>()

        private fun log(key: String) {
            repairLog[key] = (repairLog[key] ?: 0) + 1
            while (repairLog.size > MAX_LOG) repairLog.remove(repairLog.keys.first())
        }

        /** En iyi aday: skor = 2* eşleşen − uyuşmayan; yalnızca benzersiz ve yeterliyse döner. */
        fun repair(fileContent: String, search: String): Repair? {
            val want = search.split("\n").let { trimBlank(it) }
            if (want.isEmpty()) return null
            val have = fileContent.replace("\r\n", "\n").split("\n")
            if (have.isEmpty()) return null
            val first = want.firstOrNull { it.isNotBlank() }?.trim() ?: return null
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
                if (matched < Math.ceil(want.size * MIN_RATIO).toInt()) continue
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

        /** Sözdizimi/ayırıcı/girinti ve yakın eşleşme onarımı (`SandboxPreflightCompileGate` uyumu). */
        fun repairSyntax(input: String, original: String): RepairOutcome {
            var text = input
            if (BAD_MARKERS.any { text.contains(it) }) {
                text = repairSeparators(text) ?: run {
                    log("bozuk_ayırıcı")
                    return RepairOutcome.Rejected("bozuk_ayırıcı", RepairStage.SEPARATOR)
                }
            }
            if (text.contains("\r\n") || text.split("\n").any { it.startsWith("\t") }) {
                text = normalizeLineEndings(text)
                if (text.isEmpty() && input.isNotEmpty()) {
                    log("satır_sonu_kırık")
                    return RepairOutcome.Rejected("satır_sonu_kırık", RepairStage.LINE_ENDINGS)
                }
            }
            if (original.contains(text)) {
                log("zaten_geçerli")
                return RepairOutcome.AlreadyValid
            }
            return nearMatch(text, original)
        }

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

        private fun normalizeLineEndings(input: String): String {
            val fixed = input.replace("\r\n", "\n").split("\n").joinToString("\n") { l ->
                LEADING_TABS.replace(l) { "    ".repeat(it.value.length) }
            }
            log("satır_sonu_normalleştirildi")
            return fixed
        }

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
                val sim = companionSimilarity(needle, window)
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

        private fun trimBlank(lines: List<String>): List<String> {
            var a = 0; var b = lines.size
            while (a < b && lines[a].isBlank()) a++
            while (b > a && lines[b - 1].isBlank()) b--
            return lines.subList(a, b)
        }

        private fun companionSimilarity(a: String, b: String): Double {
            if (a == b) return 1.0
            val x = a.take(4_000)
            val y = b.take(4_000)
            val longest = maxOf(x.length, y.length)
            if (longest == 0) return 1.0
            return 1.0 - levenshtein(x, y).toDouble() / longest
        }

        private fun levenshtein(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            var cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                cur[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                }
                val tmp = prev; prev = cur; cur = tmp
            }
            return prev[b.length]
        }
    }
}
