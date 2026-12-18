package com.suarez.coder.repair

/**
 * Turns noisy build and test output into structured diagnostics, then into a compact repair context: a numbered
 * list of `file:line:column` errors plus only the source lines around each one.
 *
 * Recognized formats:
 * - Kotlin / Gradle: `e: file:///…/A.kt:12:5 Unresolved reference: x` (Kotlin 2), `e: /…/A.kt: (12, 5): …` (Kotlin 1),
 *   `A.kt:12:5: error: …`, and ktlint `A.kt:12:5: message (rule-id)`.
 * - Rust / Cargo: `error[E0425]: cannot find value` followed by `--> src/main.rs:10:5`.
 * - Pytest: traceback location `tests/test_x.py:12: AssertionError` with the preceding `E   …` detail line, and the
 *   `FAILED tests/test_x.py::name - msg` summary when no traceback location exists.
 * - TypeScript (tsc): `src/a.ts(12,5): error TS2304: …` and the pretty form `src/a.ts:12:5 - error TS2304: …`.
 * - Any other `path:line:col: error: message` (gcc / clang style).
 *
 * Lines that do not belong to a diagnostic (progress output, stack frames, `BUILD FAILED`) are dropped and only
 * counted.
 */
object CompilerDiagnosticExtractor {
    enum class Toolchain { KOTLIN, RUST, PYTEST, TYPESCRIPT, GENERIC }

    /** [line] is 1-based and 0 when the tool reported none. [column] is 0 when unknown. */
    data class Diagnostic(
        val toolchain: Toolchain,
        val file: String,
        val line: Int,
        val column: Int,
        val severity: String,
        val code: String?,
        val message: String,
    )

    /** Source lines `fromLine..toLine` (1-based, inclusive) of [path]. [errorLines] marks the lines that carry a diagnostic. */
    data class Slice(
        val path: String,
        val fromLine: Int,
        val toLine: Int,
        val lines: List<Pair<Int, String>>,
        val errorLines: Set<Int>,
        /** Messages of the diagnostics inside this slice, in source order. */
        val errorMessages: List<String>,
        /** Declaration enclosing the first error line, e.g. `fun computeValue(input: Int): Int`. Empty when none. */
        val symbol: String,
    )

    data class RepairContext(
        val diagnostics: List<Diagnostic>,
        val slices: List<Slice>,
        /** Prompt-ready text, or empty when no diagnostic was found. */
        val text: String,
        /** Non-blank log lines that were not part of any diagnostic and were left out of [text]. */
        val noiseLines: Int,
        val omittedDiagnostics: Int,
        val omittedSlices: Int,
    )

    const val HEADER_TAG = "[ErrorScopedContextSlicer"
    const val DEFAULT_RADIUS = 8
    const val MAX_DIAGNOSTICS = 20
    const val DEFAULT_MAX_CHARS = 6_000
    private const val MAX_SOURCE_LINE_CHARS = 240
    private const val MAX_PRELUDE_LINES = 40

    private val kotlinGradle2 = Regex("""^([ew]): (?:file://)?(.+?\.kts?):(\d+):(\d+) (.+)$""")
    private val kotlinGradle1 = Regex("""^([ew]): (.+?\.kts?): \((\d+), (\d+)\): (.+)$""")
    private val kotlinStyle = Regex("""^(?:[ew]: )?(?:file://)?(.+?\.kts?):(\d+):(\d+): (error|warning): (.+)$""")
    private val ktlint = Regex("""^(.+?\.kts?):(\d+):(\d+): (.+?) \(([\w:.\-]+)\)$""")
    private val rustHeader = Regex("""^(error|warning)(?:\[([A-Za-z0-9_\-]+)\])?: (.+)$""")
    private val rustLocation = Regex("""^\s*--> (.+?):(\d+):(\d+)\s*$""")
    private val pyLocation = Regex("""^(\S+?\.py):(\d+): (.+)$""")
    private val pyDetail = Regex("""^E\s{2,}(.+)$""")
    private val pyFailed = Regex("""^FAILED (\S+?\.py)(?:::\S+)?(?: - (.+))?$""")
    private val pyException = Regex("""\b\w+(?:Error|Exception|Failure)\b""")
    private val tsParen = Regex("""^(.+?\.[cm]?tsx?)\((\d+),(\d+)\): (error|warning) (TS\d+): (.+)$""")
    private val tsPretty = Regex("""^(.+?\.[cm]?tsx?):(\d+):(\d+) - (error|warning) (TS\d+): (.+)$""")
    private val generic = Regex("""^(.+?\.\w+):(\d+):(\d+): (error|fatal error|warning): (.+)$""")
    private val declaration =
        Regex(
            """^\s*(?:@\w+(?:\([^)]*\))?\s*)*(?:public |private |internal |open |abstract |override |suspend |inline |sealed |data )*(fun|class|object|interface|enum class)\s+([A-Za-z0-9_<>?, .]+?)[({]""",
        )
    private val importLine = Regex("""^\s*(import |use |from \S+ import |#include |package |require\()""")

    private class Parsed(
        val diagnostic: Diagnostic,
        val consumed: Set<Int>,
    )

    /** Extracts diagnostics in log order, deduplicated. Errors are returned before warnings. */
    fun extract(log: String): List<Diagnostic> = parseWithConsumed(log).first

    private fun parseWithConsumed(log: String): Pair<List<Diagnostic>, Set<Int>> {
        val lines = log.lines()
        val out = ArrayList<Diagnostic>()
        val seen = HashSet<Diagnostic>()
        val consumed = HashSet<Int>()
        var lastPyDetail: String? = null
        var lastPyDetailIdx = -1

        fun add(
            d: Diagnostic,
            idx: Int,
            extra: Set<Int> = emptySet(),
        ) {
            consumed += idx
            consumed += extra
            if (seen.add(d)) out += d
        }

        var i = 0
        while (i < lines.size) {
            val raw = lines[i]
            val line = raw.trimEnd()
            var handled = true
            kotlinGradle2.matchEntire(line)?.let { m ->
                add(
                    Diagnostic(
                        Toolchain.KOTLIN,
                        normPath(m.groupValues[2]),
                        m.groupValues[3].toInt(),
                        m.groupValues[4].toInt(),
                        sev(m.groupValues[1]),
                        null,
                        m.groupValues[5].trim(),
                    ),
                    i,
                )
            } ?: kotlinGradle1.matchEntire(line)?.let { m ->
                add(
                    Diagnostic(
                        Toolchain.KOTLIN,
                        normPath(m.groupValues[2]),
                        m.groupValues[3].toInt(),
                        m.groupValues[4].toInt(),
                        sev(m.groupValues[1]),
                        null,
                        m.groupValues[5].trim(),
                    ),
                    i,
                )
            } ?: kotlinStyle.matchEntire(line)?.let { m ->
                add(
                    Diagnostic(
                        Toolchain.KOTLIN,
                        normPath(m.groupValues[1]),
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt(),
                        m.groupValues[4],
                        null,
                        m.groupValues[5].trim(),
                    ),
                    i,
                )
            } ?: ktlint.matchEntire(line)?.let { m ->
                add(
                    Diagnostic(
                        Toolchain.KOTLIN,
                        normPath(m.groupValues[1]),
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt(),
                        "error",
                        m.groupValues[5],
                        m.groupValues[4].trim(),
                    ),
                    i,
                )
            } ?: tsParen.matchEntire(line)?.let { m ->
                add(
                    Diagnostic(
                        Toolchain.TYPESCRIPT,
                        normPath(m.groupValues[1]),
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt(),
                        m.groupValues[4],
                        m.groupValues[5],
                        m.groupValues[6].trim(),
                    ),
                    i,
                )
            } ?: tsPretty.matchEntire(line)?.let { m ->
                add(
                    Diagnostic(
                        Toolchain.TYPESCRIPT,
                        normPath(m.groupValues[1]),
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt(),
                        m.groupValues[4],
                        m.groupValues[5],
                        m.groupValues[6].trim(),
                    ),
                    i,
                )
            } ?: rustHeader.matchEntire(line)?.let { h ->
                // The location sits on one of the next lines. Skip "could not compile" style headers with none.
                val loc =
                    (i + 1..minOf(i + 4, lines.size - 1)).firstNotNullOfOrNull { j ->
                        rustLocation.matchEntire(lines[j].trimEnd())?.let { j to it }
                    }
                if (loc != null) {
                    val (j, m) = loc
                    add(
                        Diagnostic(
                            Toolchain.RUST,
                            normPath(
                                m.groupValues[1],
                            ),
                            m.groupValues[2].toInt(),
                            m.groupValues[3].toInt(),
                            h.groupValues[1],
                            h.groupValues[2].ifBlank {
                                null
                            },
                            h.groupValues[3].trim(),
                        ),
                        i,
                        setOf(j),
                    )
                } else {
                    handled = false
                }
            } ?: pyLocation.matchEntire(line)?.let { m ->
                val msg = m.groupValues[3].trim()
                // Frame lines such as `tests/a.py:5: in test_x` are context, not the failure.
                if (msg.startsWith("in ")) {
                    handled = false
                } else {
                    val detail = if (lastPyDetailIdx >= 0 && i - lastPyDetailIdx <= 40) lastPyDetail else null
                    val exc = pyException.find(msg)?.value
                    val text = if (detail != null && detail != msg) "$msg - $detail" else msg
                    val extra = if (detail != null) setOf(lastPyDetailIdx) else emptySet()
                    add(Diagnostic(Toolchain.PYTEST, normPath(m.groupValues[1]), m.groupValues[2].toInt(), 0, "error", exc, text), i, extra)
                }
            } ?: generic.matchEntire(line)?.let { m ->
                add(
                    Diagnostic(
                        Toolchain.GENERIC,
                        normPath(m.groupValues[1]),
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt(),
                        sev(m.groupValues[4]),
                        null,
                        m.groupValues[5].trim(),
                    ),
                    i,
                )
            } ?: run {
                handled = false
                null
            }
            if (!handled) {
                pyDetail.matchEntire(line.trim())?.let { m ->
                    lastPyDetail = m.groupValues[1].trim()
                    lastPyDetailIdx = i
                }
            }
            i++
        }

        // A FAILED summary is only a fallback: when a traceback location already names the file, it adds nothing.
        val locatedPy = out.filter { it.toolchain == Toolchain.PYTEST }.map { it.file }.toSet()
        for ((idx, line) in lines.withIndex()) {
            if (idx in consumed) continue
            val m = pyFailed.matchEntire(line.trimEnd()) ?: continue
            val file = normPath(m.groupValues[1])
            if (file in locatedPy) {
                consumed += idx
                continue
            }
            val msg = m.groupValues[2].ifBlank { "test failed" }.trim()
            add(Diagnostic(Toolchain.PYTEST, file, 0, 0, "error", "FAILED", msg), idx)
        }

        val ordered = out.filter { it.severity == "error" } + out.filter { it.severity != "error" }
        return ordered to consumed
    }

    /**
     * Builds the repair context for the Worker. [sourceByPath] maps repo paths to current file text. Diagnostics whose
     * file is not in the map still appear in the list but get no code slice.
     */
    fun buildRepairContext(
        log: String,
        sourceByPath: Map<String, String>,
        radius: Int = DEFAULT_RADIUS,
        maxChars: Int = DEFAULT_MAX_CHARS,
    ): RepairContext {
        val logLines = log.lines()
        val (all, consumed) = parseWithConsumed(log)
        val noiseLines = logLines.indices.count { idx -> idx !in consumed && logLines[idx].isNotBlank() }
        if (all.isEmpty()) return RepairContext(emptyList(), emptyList(), "", noiseLines, 0, 0)

        val diagnostics = all.take(MAX_DIAGNOSTICS)
        val omittedDiagnostics = all.size - diagnostics.size

        // Group the windows by file, then merge overlapping or touching ones.
        val windowsByKey = LinkedHashMap<String, MutableList<IntRange>>()
        val errorLinesByKey = HashMap<String, MutableSet<Int>>()
        for (d in diagnostics) {
            if (d.line <= 0) continue
            val key = resolve(d.file, sourceByPath.keys) ?: continue
            val src = sourceByPath[key] ?: continue
            val size = src.lines().size
            if (d.line > size) continue
            windowsByKey.getOrPut(key) { ArrayList() } += (d.line - radius).coerceAtLeast(1)..(d.line + radius).coerceAtMost(size)
            errorLinesByKey.getOrPut(key) { HashSet() } += d.line
        }

        val sliceCandidates = ArrayList<Slice>()
        for ((key, ranges) in windowsByKey) {
            val src = sourceByPath.getValue(key).lines()
            val merged = mergeRanges(ranges)
            // Import / header region, so the Worker can see where an added import belongs.
            val lastImport = src.take(MAX_PRELUDE_LINES * 4).indexOfLast { importLine.containsMatchIn(it) }
            val prelude = if (lastImport >= 0) listOf(1..minOf(lastImport + 1, MAX_PRELUDE_LINES)) else emptyList()
            for (r in mergeRanges(prelude + merged)) {
                val errs = errorLinesByKey[key].orEmpty().filter { it in r }.toSet()
                sliceCandidates +=
                    Slice(
                        key,
                        r.first,
                        r.last,
                        r.map { ln ->
                            ln to
                                src[ln - 1].let { s -> if (s.length > MAX_SOURCE_LINE_CHARS) s.take(MAX_SOURCE_LINE_CHARS) + "…" else s }
                        },
                        errs,
                        errorMessagesIn(all, key, sourceByPath, r),
                        enclosingDeclaration(src, errs.minOrNull()),
                    )
            }
        }
        // Keep slices in the order their first diagnostic appeared.
        val firstSeen = HashMap<String, Int>()
        diagnostics.forEachIndexed { i, d -> resolve(d.file, sourceByPath.keys)?.let { firstSeen.putIfAbsent(it, i) } }
        val slices = sliceCandidates.sortedBy { firstSeen[it.path] ?: Int.MAX_VALUE }

        val text = StringBuilder()
        val header = "$HEADER_TAG · ${diagnostics.size} tanı · ${slices.size} kod dilimi · $noiseLines gürültü satırı temizlendi]"
        text.append(header).append('\n')
        text.append("Tanılar (dosya:satır:sütun):\n")
        for (d in diagnostics) {
            val loc =
                buildString {
                    append(d.file)
                    if (d.line > 0) append(':').append(d.line)
                    if (d.column > 0) append(':').append(d.column)
                }
            val code = d.code?.let { "[$it]" }.orEmpty()
            text
                .append("- ")
                .append(loc)
                .append(' ')
                .append(d.severity)
                .append(code)
                .append(": ")
                .append(d.message)
                .append('\n')
        }
        if (omittedDiagnostics > 0) text.append("(+$omittedDiagnostics tanı daha sığmadı)\n")

        val kept = ArrayList<Slice>()
        var omittedSlices = 0
        for (s in slices) {
            val rendered = renderSlice(s)
            if (text.length + rendered.length > maxChars) {
                omittedSlices++
                continue
            }
            text.append(rendered)
            kept += s
        }
        if (omittedSlices > 0) text.append("(+$omittedSlices kod dilimi bütçeye sığmadı)\n")

        return RepairContext(diagnostics, kept, text.toString().trimEnd(), noiseLines, omittedDiagnostics, omittedSlices)
    }

    private fun renderSlice(s: Slice): String =
        buildString {
            append('\n')
                .append(s.path)
                .append(" satır ")
                .append(s.fromLine)
                .append('-')
                .append(s.toLine)
                .append(":\n")
            for (m in s.errorMessages) append("Hata: ").append(m).append('\n')
            if (s.symbol.isNotBlank()) append("Sembol: ").append(s.symbol).append('\n')
            append("```").append(fenceLanguage(s.path)).append('\n')
            for ((ln, src) in s.lines) {
                append(ln).append(": ").append(src)
                if (ln in s.errorLines) append("  <-- hata")
                append('\n')
            }
            append("```\n")
        }

    /** Messages of the diagnostics that point into [range] of [key]. */
    private fun errorMessagesIn(
        all: List<Diagnostic>,
        key: String,
        sourceByPath: Map<String, String>,
        range: IntRange,
    ): List<String> =
        all
            .filter { d -> d.line in range && resolve(d.file, sourceByPath.keys) == key }
            .map { d -> (d.code?.let { "[$it] " } ?: "") + d.message }
            .distinct()

    /** Nearest enclosing fun/class declaration above [errorLine] (1-based). Stops at imports or package lines. */
    private fun enclosingDeclaration(
        lines: List<String>,
        errorLine: Int?,
    ): String {
        if (errorLine == null) return ""
        for (i in minOf(errorLine, lines.size) downTo 1) {
            val line = lines[i - 1]
            if (Regex("""\b(package|import)\b""").containsMatchIn(line)) return ""
            if (declaration.containsMatchIn(line)) return line.trim().trimEnd('{').trim()
        }
        return ""
    }

    private fun fenceLanguage(path: String): String =
        when (path.substringAfterLast('.', "")) {
            "kt", "kts" -> "kotlin"
            "rs" -> "rust"
            "py" -> "python"
            "ts", "tsx" -> "typescript"
            else -> ""
        }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedBy { it.first }
        val out = ArrayList<IntRange>()
        var cur = sorted.first()
        for (r in sorted.drop(1)) {
            if (r.first <= cur.last + 1) {
                cur = cur.first..maxOf(cur.last, r.last)
            } else {
                out += cur
                cur = r
            }
        }
        out += cur
        return out
    }

    /** Maps a tool path to a source key: exact, or suffix match on a path boundary. Ambiguous matches resolve to null. */
    internal fun resolve(
        file: String,
        keys: Collection<String>,
    ): String? {
        val f = file.trimStart('/')
        if (keys.contains(file)) return file
        val exact = keys.filter { it.trimStart('/') == f }
        if (exact.size == 1) return exact.single()
        val suffix =
            keys.filter { k ->
                val kk = k.trimStart('/')
                f.endsWith("/$kk") || kk.endsWith("/$f")
            }
        return suffix.singleOrNull()
    }

    private fun normPath(p: String): String = p.replace('\\', '/').removePrefix("file://").removePrefix("./")

    private fun sev(word: String): String =
        if (word.startsWith("e") ||
            word.startsWith("E") ||
            word == "error" ||
            word == "fatal error"
        ) {
            "error"
        } else {
            "warning"
        }
}
