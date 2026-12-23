package com.suarez.coder.diff

/** The change of one file as a unified diff that is small enough to show in a chat: the runner writes it, the app reads it. */
object UnifiedDiff {
    /** [added] and [removed] count the whole change, also what [text] leaves out. */
    data class Change(
        val text: String,
        val added: Int,
        val removed: Int,
    )

    /** One line: [kind] is `+`, `-` or a space. The numbers are the real ones of the old and the new file. */
    data class Line(
        val kind: Char,
        val oldNo: Int?,
        val newNo: Int?,
        val text: String,
    )

    data class FileChange(
        val path: String,
        val hunks: List<List<Line>>,
    )

    /** Above this many comparisons the changed part is shown as all removed, then all added. */
    private const val MAX_CELLS = 400_000
    private const val CONTEXT = 2
    private const val CUT = '\\'
    private const val MORE = " more lines"
    private val HUNK = Regex("""@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@.*""")

    /** Null when nothing changed. */
    fun of(
        path: String,
        before: String,
        after: String,
        maxChars: Int = 4_000,
    ): Change? {
        val old = linesOf(before)
        val new = linesOf(after)
        if (old == new) return null
        val head = old.zip(new).takeWhile { (a, b) -> a == b }.size
        val tail = old.drop(head).asReversed().zip(new.drop(head).asReversed()).takeWhile { (a, b) -> a == b }.size
        val lines = ArrayList<Line>()
        for (i in maxOf(0, head - CONTEXT) until head) lines += Line(' ', i + 1, i + 1, old[i])
        lines += changed(old.subList(head, old.size - tail), new.subList(head, new.size - tail), head)
        for (i in 0 until minOf(CONTEXT, tail)) lines += Line(' ', old.size - tail + i + 1, new.size - tail + i + 1, old[old.size - tail + i])
        return Change(render(path, hunksOf(lines), maxChars), lines.count { it.kind == '+' }, lines.count { it.kind == '-' })
    }

    /** Reads what [of] and git write. */
    fun parse(text: String): List<FileChange> {
        val files = ArrayList<FileChange>()
        var hunks = ArrayList<List<Line>>()
        var lines = ArrayList<Line>()
        var path = ""
        var oldNo = 0
        var newNo = 0
        // How much of the hunk is still to come. A removed line may look like a file header, so only the numbers tell them apart.
        var oldLeft = 0
        var newLeft = 0
        for (line in text.split("\n")) {
            if (oldLeft > 0 || newLeft > 0) {
                when (line.firstOrNull()) {
                    '+' -> lines += Line('+', null, newNo++, line.drop(1)).also { newLeft-- }
                    '-' -> lines += Line('-', oldNo++, null, line.drop(1)).also { oldLeft-- }
                    CUT -> if (line.endsWith(MORE)) oldLeft = 0.also { newLeft = 0 }
                    // Some tools drop the space of an empty line.
                    else -> {
                        lines += Line(' ', oldNo++, newNo++, line.drop(1))
                        oldLeft--
                        newLeft--
                    }
                }
                continue
            }
            val hunk = HUNK.matchEntire(line)
            when {
                hunk != null -> {
                    if (hunks.isEmpty()) files += FileChange(path, hunks)
                    lines = ArrayList<Line>().also { hunks.add(it) }
                    val (oldFrom, oldCount, newFrom, newCount) = hunk.destructured
                    oldNo = oldFrom.toInt()
                    newNo = newFrom.toInt()
                    oldLeft = oldCount.toIntOrNull() ?: 1
                    newLeft = newCount.toIntOrNull() ?: 1
                }
                line.startsWith("--- ") -> {
                    path = line.removePrefix("--- ").removePrefix("a/")
                    hunks = ArrayList()
                }
                line.startsWith("+++ ") && line != "+++ /dev/null" -> path = line.removePrefix("+++ ").removePrefix("b/")
            }
        }
        return files
    }

    private fun linesOf(text: String): List<String> = if (text.isEmpty()) emptyList() else text.removeSuffix("\n").split("\n")

    /** The lines between the common start and end of both files; [skipped] lines come before them. */
    private fun changed(
        old: List<String>,
        new: List<String>,
        skipped: Int,
    ): List<Line> {
        if (old.size.toLong() * new.size > MAX_CELLS) {
            return old.mapIndexed { i, t -> Line('-', skipped + i + 1, null, t) } + new.mapIndexed { i, t -> Line('+', null, skipped + i + 1, t) }
        }
        val common = Array(old.size + 1) { IntArray(new.size + 1) }
        for (i in old.indices.reversed()) {
            for (j in new.indices.reversed()) common[i][j] = if (old[i] == new[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
        }
        val out = ArrayList<Line>()
        var i = 0
        var j = 0
        while (i < old.size || j < new.size) {
            when {
                i < old.size && j < new.size && old[i] == new[j] -> out += Line(' ', skipped + i + 1, skipped + j + 1, old[i++]).also { j++ }
                i < old.size && (j >= new.size || common[i + 1][j] >= common[i][j + 1]) -> out += Line('-', skipped + i + 1, null, old[i++])
                else -> out += Line('+', null, skipped + j + 1, new[j++])
            }
        }
        return out
    }

    /** Leaves out unchanged lines that are far from every change. */
    private fun hunksOf(lines: List<Line>): List<List<Line>> {
        val near = BooleanArray(lines.size)
        lines.forEachIndexed { i, line -> if (line.kind != ' ') for (k in maxOf(0, i - CONTEXT)..minOf(lines.lastIndex, i + CONTEXT)) near[k] = true }
        val hunks = ArrayList<ArrayList<Line>>()
        lines.forEachIndexed { i, line ->
            if (!near[i]) return@forEachIndexed
            if (i == 0 || !near[i - 1]) hunks += ArrayList<Line>()
            hunks.last() += line
        }
        return hunks
    }

    private fun render(
        path: String,
        hunks: List<List<Line>>,
        maxChars: Int,
    ): String {
        val out = StringBuilder("--- a/$path\n+++ b/$path")
        var left = hunks.sumOf { it.size }
        for (hunk in hunks) {
            val oldNo = hunk.firstNotNullOfOrNull { it.oldNo } ?: 0
            val newNo = hunk.firstNotNullOfOrNull { it.newNo } ?: 0
            out.append("\n@@ -$oldNo,${hunk.count { it.kind != '+' }} +$newNo,${hunk.count { it.kind != '-' }} @@")
            for (line in hunk) {
                if (out.length + line.text.length > maxChars) return out.append("\n$CUT $left$MORE").toString()
                out.append('\n').append(line.kind).append(line.text)
                left--
            }
        }
        return out.toString()
    }
}
