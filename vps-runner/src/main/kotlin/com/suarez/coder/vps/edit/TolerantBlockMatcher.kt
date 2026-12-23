package com.suarez.coder.vps.edit

/**
 * Finds the single place a search/replace `old_block` refers to, tolerating the small formatting drift models
 * routinely introduce (CRLF vs LF, trailing spaces, a different indentation level), and applies the replacement.
 *
 * Strategies run from strict to loose. A looser strategy is tried only when every stricter one found no match,
 * and a replacement is applied only when the strategy that matched found exactly one place: a block that matches
 * twice is reported as ambiguous, never guessed. With [Strategy.INDENTATION] the replacement is re-indented by the
 * same offset as the matched lines, so the relative indentation the model wrote is kept. With
 * [Strategy.UNEVEN_INDENTATION] that holds for the indented lines only.
 */
object TolerantBlockMatcher {
    enum class Strategy(val label: String) {
        EXACT("birebir"),
        LINE_ENDINGS("satır sonu farkı yok sayıldı"),
        TRAILING_WHITESPACE("satır sonu boşlukları yok sayıldı"),
        INDENTATION("girinti farkı yok sayıldı"),

        /** Some models write every indented line one space short (3 for 4, 7 for 8) and the lines at the margin right. */
        UNEVEN_INDENTATION("girinti farkı yok sayıldı"),
    }

    sealed class Result {
        data class Applied(val text: String, val strategy: Strategy) : Result()

        data class NotFound(val reason: String = "") : Result()

        data class Ambiguous(val count: Int, val strategy: Strategy) : Result()
    }

    fun replaceOnce(
        content: String,
        oldBlock: String,
        newBlock: String,
    ): Result {
        require(oldBlock.isNotEmpty()) { "old_block boş olamaz" }
        val exact = countOccurrences(content, oldBlock)
        if (exact == 1) {
            val at = content.indexOf(oldBlock)
            val indented = afterMissingIndent(content, at, oldBlock, newBlock)
            // A single-line old_block can match inside a CRLF line, so the replacement must follow the file's line endings too.
            val replacement = withFileLineEndings(indented ?: newBlock, content)
            return Result.Applied(content.substring(0, at) + replacement + content.substring(at + oldBlock.length), if (indented == null) Strategy.EXACT else Strategy.INDENTATION)
        }
        if (exact > 1) return Result.Ambiguous(exact, Strategy.EXACT)

        val block = toLines(oldBlock.replace("\r\n", "\n"))
        if (block.lines.none { it.isNotBlank() }) return Result.NotFound("old_block yalnızca boşluk içeriyor")
        val fileLines = splitKeepingTerminators(content)

        for (strategy in listOf(Strategy.LINE_ENDINGS, Strategy.TRAILING_WHITESPACE, Strategy.INDENTATION, Strategy.UNEVEN_INDENTATION)) {
            val starts = (0..fileLines.size - block.lines.size).filter { matchesAt(fileLines, it, block.lines, strategy) }
            if (starts.size > 1) return Result.Ambiguous(starts.size, strategy)
            if (starts.size == 1) return Result.Applied(apply(content, fileLines, starts[0], block, newBlock, strategy), strategy)
        }
        return Result.NotFound()
    }

    private class Block(
        val lines: List<String>,
        val endsWithNewline: Boolean,
    )

    private fun toLines(text: String): Block {
        val ends = text.endsWith("\n")
        val body = if (ends) text.dropLast(1) else text
        return Block(body.split("\n"), ends)
    }

    /** Each element keeps its own terminator ("\n" or "\r\n"); the last element may have none. */
    private fun splitKeepingTerminators(text: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            val nl = text.indexOf('\n', start)
            if (nl < 0) {
                out += text.substring(start)
                break
            }
            out += text.substring(start, nl + 1)
            start = nl + 1
        }
        return out
    }

    private fun bare(line: String): String = line.removeSuffix("\n").removeSuffix("\r")

    private fun key(
        line: String,
        strategy: Strategy,
    ): String =
        when (strategy) {
            Strategy.EXACT, Strategy.LINE_ENDINGS -> line
            Strategy.TRAILING_WHITESPACE -> line.trimEnd()
            Strategy.INDENTATION, Strategy.UNEVEN_INDENTATION -> line.trim()
        }

    private fun indentOf(line: String): String = line.takeWhile { it == ' ' || it == '\t' }

    private fun matchesAt(
        fileLines: List<String>,
        start: Int,
        block: List<String>,
        strategy: Strategy,
    ): Boolean {
        for (j in block.indices) {
            if (key(bare(fileLines[start + j]), strategy) != key(block[j], strategy)) return false
        }
        return when (strategy) {
            Strategy.INDENTATION, Strategy.UNEVEN_INDENTATION -> indents(fileLines.subList(start, start + block.size), block, strategy) != null
            else -> true
        }
    }

    /** What a line of the file has on top of the model's indentation ([added]), or the model on top of the file's ([removed]). */
    private data class IndentShift(
        val added: String,
        val removed: String,
    ) {
        val isOneSpace: Boolean get() = added == " " || removed == " "

        fun applyTo(line: String): String =
            when {
                removed.isEmpty() -> added + line
                line.startsWith(removed) -> line.removePrefix(removed)
                else -> line.trimStart(' ', '\t')
            }
    }

    /** Turns the model's indentation into the file's. */
    private class Indents(
        private val shift: IndentShift,
        /** Only indented lines are off: whoever miscounts spaces still knows the margin. */
        private val marginStays: Boolean,
        /** The file's indentation of the first line when the model left it out, as many do. */
        private val first: String? = null,
    ) {
        fun applyTo(text: String): String =
            text
                .split("\n")
                .mapIndexed { i, line ->
                    when {
                        line.isBlank() -> line
                        indentOf(line).isNotEmpty() -> shift.applyTo(line)
                        i == 0 && first != null -> first + line
                        marginStays -> line
                        else -> shift.applyTo(line)
                    }
                }.joinToString("\n")
    }

    /** How the matched file lines are indented relative to the model's block. Null when that does not follow the rule of [strategy]. */
    private fun indents(
        matched: List<String>,
        block: List<String>,
        strategy: Strategy,
    ): Indents? {
        val pairs = block.indices.filter { block[it].isNotBlank() }.map { indentOf(block[it]) to indentOf(bare(matched[it])) }
        val shifts = pairs.map { (written, there) -> shiftOf(written, there) ?: return null }
        if (strategy == Strategy.INDENTATION) {
            val shift = shifts.distinct().singleOrNull() ?: return null
            return Indents(shift, marginStays = shift.isOneSpace && pairs.none { it.first.isEmpty() })
        }
        val first = pairs.first().takeIf { (written, there) -> written.isEmpty() && there.isNotEmpty() }?.second
        val (margin, indented) = pairs.indices.drop(if (first == null) 0 else 1).partition { pairs[it].first.isEmpty() }
        val shift = indented.map { shifts[it] }.distinct().singleOrNull()?.takeIf { it.isOneSpace } ?: return null
        return if (margin.all { pairs[it].second.isEmpty() }) Indents(shift, marginStays = true, first) else null
    }

    /** Null when neither indentation ends with the other, as with tabs in one and spaces in the other. */
    private fun shiftOf(
        written: String,
        there: String,
    ): IndentShift? =
        when {
            there.endsWith(written) -> IndentShift(there.dropLast(written.length), "")
            written.endsWith(there) -> IndentShift("", written.dropLast(there.length))
            else -> null
        }

    /**
     * One indented line, found inside a deeper indentation: the model dropped spaces, so the lines it adds need them too. Null
     * when nothing is missing, or so much that the model hardly meant to write the indentation.
     */
    private fun afterMissingIndent(
        content: String,
        at: Int,
        oldBlock: String,
        newBlock: String,
    ): String? {
        val written = indentOf(oldBlock)
        val missing = content.substring(content.lastIndexOf('\n', at - 1) + 1, at)
        if (missing.isEmpty() || missing.isNotBlank() || written.length < missing.length) return null
        if ('\n' in oldBlock.trimEnd('\n', '\r') || '\n' !in newBlock.trimEnd('\n', '\r')) return null
        val lines = newBlock.replace("\r\n", "\n").split("\n")
        val shift = IndentShift(missing, "")
        return lines.first() + "\n" + Indents(shift, marginStays = shift.isOneSpace).applyTo(lines.drop(1).joinToString("\n"))
    }

    private fun apply(
        content: String,
        fileLines: List<String>,
        start: Int,
        block: Block,
        newBlock: String,
        strategy: Strategy,
    ): String {
        val offset = fileLines.take(start).sumOf { it.length }
        val matched = fileLines.subList(start, start + block.lines.size)
        val lastLine = matched.last()
        val lastTerminator = lastLine.substring(bare(lastLine).length)
        // Keep the matched region's final line break only when the model's old_block ended with one.
        val regionLength = matched.sumOf { it.length } - if (block.endsWithNewline) 0 else lastTerminator.length
        var replacement = newBlock.replace("\r\n", "\n")
        if (strategy == Strategy.INDENTATION || strategy == Strategy.UNEVEN_INDENTATION) replacement = indents(matched, block.lines, strategy)!!.applyTo(replacement)
        replacement = withFileLineEndings(replacement, content)
        return content.substring(0, offset) + replacement + content.substring(offset + regionLength)
    }

    /**
     * Rewrites the line breaks of [text] to the file's convention. A file counts as CRLF when it contains any CRLF,
     * so a model's LF-only replacement does not leave mixed endings behind.
     */
    private fun withFileLineEndings(
        text: String,
        content: String,
    ): String {
        val normalized = text.replace("\r\n", "\n")
        return if (content.contains("\r\n")) normalized.replace("\n", "\r\n") else normalized
    }

    private fun countOccurrences(
        text: String,
        needle: String,
    ): Int {
        var idx = 0
        var n = 0
        while (true) {
            val found = text.indexOf(needle, idx)
            if (found < 0) return n
            n++
            idx = found + needle.length
        }
    }
}
