package com.suarez.coder.llm

/**
 * Watches an in-flight answer and stops it when the output is clearly wasted.
 * The check is local: no model call. A cut never changes which architect model is locked.
 *
 * Each character is read once and nothing rescans the accumulated text. Line checks (identical lines, fenced
 * blocks and full-file matches) run when a line completes. The same-block check runs per character against a
 * small history ring, because a repeated block can be cut mid-line.
 */
class MidStreamWatchdog(
    /** Prose overflow applies only to a non-question write turn. */
    val proseGuard: Boolean,
    /** Full-file rewrite applies only when a diff tool is in the tool list. */
    val diffToolAvailable: Boolean,
    /** Files already in context that are longer than [LARGE_FILE_LINES]. */
    val largeFiles: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
    val proseLimit: Int = PROSE_LIMIT,
) {
    enum class Reason(val label: String) {
        REPEAT("tekrar"),
        PROSE("duzyazi"),
        REWRITE("tam dosya"),
    }

    data class Verdict(val cut: Boolean, val reason: Reason?, val consumedChars: Int)

    /** Text for [captured]. Trimmed in bulk, so trimming costs amortized O(1) per character. */
    private val full = StringBuilder()
    private var charCount = 0
    private var prose = 0
    private var codeStarted = false
    private var toolSeen = false

    /** Characters read by the scanner. Each character is read once, so this equals the characters received. */
    var scannedChars: Long = 0L
        private set

    private val history = CharArray(HISTORY_SIZE)
    private val periodRun = IntArray(MAX_PERIOD + 1)
    private val line = StringBuilder()
    private var prevLine: String? = null
    private var sameLineRun = 1
    /** Last [REWRITE_LINES] completed lines of the whole answer. */
    private val textLines = ArrayDeque<String>()
    /** Last [REWRITE_LINES] completed lines inside the open code fence. */
    private val fenceLines = ArrayDeque<String>()
    private var inFence = false
    private var fenceSeen = false
    /** Last two characters seen, so a fence marker split across deltas is still found. */
    private var fenceCarry = ""
    private var rewriteHit = false

    private class IndexedSource(val lines: List<String>, val windows: Map<Int, List<Int>>)

    /** Precompute line lists and 80-line hash windows once per watchdog instance (never per delta). */
    private val indexedSources: List<IndexedSource> by lazy {
        largeFiles.values.mapNotNull { src ->
            val lines = src.lines()
            if (lines.size <= LARGE_FILE_LINES) null
            else IndexedSource(lines, indexWindows(lines, REWRITE_LINES))
        }
    }

    fun captured(): String = full.substring(maxOf(0, full.length - MAX_KEEP))

    fun observe(delta: String, sawToolCall: Boolean = false): Verdict {
        if (!enabled) return Verdict(false, null, consumed())
        if (sawToolCall) toolSeen = true
        if (delta.isEmpty()) return Verdict(false, null, consumed())
        full.append(delta)
        if (full.length > 2 * MAX_KEEP) full.delete(0, full.length - MAX_KEEP)
        val probe = fenceCarry + delta
        if (probe.contains("```")) fenceSeen = true
        fenceCarry = probe.takeLast(2)
        rewriteHit = false
        val repeat = scan(delta)
        val reason = when {
            repeat -> Reason.REPEAT
            proseOverflow(delta) -> Reason.PROSE
            rewriteHit -> Reason.REWRITE
            else -> null
        }
        return Verdict(reason != null, reason, consumed())
    }

    private fun consumed(): Int = minOf(charCount, MAX_KEEP)

    private fun proseOverflow(delta: String): Boolean {
        if (!proseGuard || toolSeen || codeStarted) return false
        if (fenceSeen) {
            codeStarted = true
            return false
        }
        prose += delta.length
        return prose > proseLimit
    }

    /** Reads [delta] once, character by character. Returns true when a repeat is found. */
    private fun scan(delta: String): Boolean {
        for (c in delta) {
            scannedChars++
            if (sameBlockCompleted(c)) return true
            if (c == '\n') {
                if (lineCompleted()) return true
            } else if (line.length < MAX_KEEP) {
                line.append(c)
            }
        }
        return false
    }

    /**
     * True when the last [REPEAT_TIMES] copies of a block of [REPEAT_CHARS]..[MAX_PERIOD] characters are identical.
     * periodRun[len] counts consecutive characters that equal the character [len] earlier. Reaching
     * (REPEAT_TIMES - 1) * len means the last REPEAT_TIMES * len characters repeat with period len.
     */
    private fun sameBlockCompleted(c: Char): Boolean {
        val p = charCount
        charCount = p + 1
        history[p and HISTORY_MASK] = c
        var hit = false
        for (len in REPEAT_CHARS..MAX_PERIOD) {
            if (p >= len && history[(p - len) and HISTORY_MASK] == c) {
                periodRun[len]++
                if (periodRun[len] >= (REPEAT_TIMES - 1) * len) hit = true
            } else {
                periodRun[len] = 0
            }
        }
        return hit
    }

    /** Runs the line checks on one finished line. Returns true when the same long line repeats [REPEAT_TIMES] times in a row. */
    private fun lineCompleted(): Boolean {
        val text = line.toString()
        line.setLength(0)
        sameLineRun = if (text.length >= REPEAT_CHARS && text == prevLine) sameLineRun + 1 else 1
        prevLine = text
        pushLine(textLines, text)
        if (text.contains("```")) {
            if (inFence) {
                inFence = false
            } else {
                inFence = true
                fenceLines.clear()
            }
        } else if (inFence) {
            pushLine(fenceLines, text)
            if (rewriteMatches(fenceLines)) rewriteHit = true
        }
        if (rewriteMatches(textLines)) rewriteHit = true
        return sameLineRun >= REPEAT_TIMES
    }

    private fun pushLine(lines: ArrayDeque<String>, text: String) {
        lines.addLast(text)
        if (lines.size > REWRITE_LINES) lines.removeFirst()
    }

    private fun rewriteMatches(lines: ArrayDeque<String>): Boolean {
        if (!diffToolAvailable || largeFiles.isEmpty() || charCount < 400) return false
        if (lines.size < REWRITE_LINES) return false
        val sources = indexedSources
        for (src in sources) {
            if (unchangedRunIndexed(src.lines, src.windows, lines, REWRITE_LINES)) return true
        }
        return false
    }

    companion object {
        const val WINDOW = 1_500
        const val REPEAT_CHARS = 60
        const val REPEAT_TIMES = 3
        const val PROSE_LIMIT = 1_600
        const val REWRITE_LINES = 80
        const val LARGE_FILE_LINES = 200
        const val MAX_KEEP = 80_000
        /** Longest block the same-block check looks for. Must be below [HISTORY_SIZE]. */
        const val MAX_PERIOD = 500
        const val HISTORY_SIZE = 512
        const val HISTORY_MASK = HISTORY_SIZE - 1
        const val CONSTRAINT =
            "[WATCHDOG]: Tekrarlayan/aşırı çıktı kesildi. Doğrudan ilgili araçla minimal diff uygula."

        /** Same line, or the same block of at least [REPEAT_CHARS], three times in a row. */
        fun repeated(window: String): Boolean {
            if (window.length < REPEAT_CHARS * REPEAT_TIMES) return false
            val lines = window.lines()
            var run = 1
            for (i in 1 until lines.size) {
                val line = lines[i]
                if (line.length >= REPEAT_CHARS && line == lines[i - 1]) {
                    run++
                    if (run >= REPEAT_TIMES) return true
                } else run = 1
            }
            val n = window.length
            val maxL = minOf(n / REPEAT_TIMES, MAX_PERIOD)
            var len = REPEAT_CHARS
            while (len <= maxL) {
                val start = n - REPEAT_TIMES * len
                if (start >= 0 &&
                    window.regionMatches(start, window, start + len, len) &&
                    window.regionMatches(start + len, window, start + 2 * len, len)
                ) {
                    return true
                }
                len++
            }
            return false
        }

        private fun indexWindows(source: List<String>, minLines: Int): Map<Int, List<Int>> {
            val want = HashMap<Int, MutableList<Int>>()
            for (i in 0..source.size - minLines) {
                want.getOrPut(hashLines(source, i, minLines)) { ArrayList() }.add(i)
            }
            return want
        }

        fun unchangedRun(source: List<String>, emitted: List<String>, minLines: Int): Boolean {
            if (source.size <= LARGE_FILE_LINES || emitted.size < minLines) return false
            return unchangedRunIndexed(source, indexWindows(source, minLines), emitted, minLines)
        }

        private fun unchangedRunIndexed(
            source: List<String>,
            want: Map<Int, List<Int>>,
            emitted: List<String>,
            minLines: Int,
        ): Boolean {
            if (source.size <= LARGE_FILE_LINES || emitted.size < minLines) return false
            for (i in 0..emitted.size - minLines) {
                val hits = want[hashLines(emitted, i, minLines)] ?: continue
                for (at in hits) {
                    var same = true
                    for (k in 0 until minLines) {
                        if (source[at + k] != emitted[i + k]) { same = false; break }
                    }
                    if (same) return true
                }
            }
            return false
        }

        private fun hashLines(lines: List<String>, at: Int, n: Int): Int {
            var h = 1
            for (i in at until at + n) h = 31 * h + lines[i].hashCode()
            return h
        }
    }
}

/** The stream was cancelled. [usage] is whatever the provider had already reported, which may be empty. */
class WatchdogCut(
    val reason: MidStreamWatchdog.Reason,
    val consumedChars: Int,
    val partialText: String,
    val usage: Usage = Usage(),
) : Exception("Akış kesildi: ${reason.label}")
