package com.suarez.coder.vps.edit

/**
 * Finds the single place a search/replace `old_block` refers to, tolerating the small formatting drift models
 * routinely introduce (CRLF vs LF, trailing spaces, a different indentation level), and applies the replacement.
 *
 * Strategies run from strict to loose. A looser strategy is tried only when every stricter one found no match,
 * and a replacement is applied only when the strategy that matched found exactly one place: a block that matches
 * twice is reported as ambiguous, never guessed. With [Strategy.INDENTATION] the replacement is re-indented by the
 * same offset as the matched lines, so the relative indentation the model wrote is kept.
 */
object TolerantBlockMatcher {
    enum class Strategy(val label: String) {
        EXACT("birebir"),
        LINE_ENDINGS("satır sonu farkı yok sayıldı"),
        TRAILING_WHITESPACE("satır sonu boşlukları yok sayıldı"),
        INDENTATION("girinti farkı yok sayıldı"),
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
            // A single-line old_block can match inside a CRLF line, so the replacement must follow the file's line endings too.
            val replacement = withFileLineEndings(newBlock, content)
            return Result.Applied(content.substring(0, at) + replacement + content.substring(at + oldBlock.length), Strategy.EXACT)
        }
        if (exact > 1) return Result.Ambiguous(exact, Strategy.EXACT)

        val block = toLines(oldBlock.replace("\r\n", "\n"))
        if (block.lines.none { it.isNotBlank() }) return Result.NotFound("old_block yalnızca boşluk içeriyor")
        val fileLines = splitKeepingTerminators(content)

        for (strategy in listOf(Strategy.LINE_ENDINGS, Strategy.TRAILING_WHITESPACE, Strategy.INDENTATION)) {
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
            Strategy.INDENTATION -> line.trim()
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
        if (strategy != Strategy.INDENTATION) return true
        return indentShift(fileLines.subList(start, start + block.size), block) != null
    }

    /**
     * How the matched file lines are indented relative to the model's block: `added` is the prefix the file has on
     * top of every block line, `removed` the prefix the block has on top of every file line. Null when the lines do
     * not share one consistent shift (e.g. tabs in the file, spaces in the block, or a reshaped nesting).
     */
    private class IndentShift(
        val added: String,
        val removed: String,
    )

    private fun indentShift(
        matched: List<String>,
        block: List<String>,
    ): IndentShift? {
        var shift: IndentShift? = null
        for (j in block.indices) {
            if (block[j].isBlank()) continue
            val fileIndent = indentOf(bare(matched[j]))
            val blockIndent = indentOf(block[j])
            val here =
                when {
                    fileIndent.endsWith(blockIndent) -> IndentShift(fileIndent.dropLast(blockIndent.length), "")
                    blockIndent.endsWith(fileIndent) -> IndentShift("", blockIndent.dropLast(fileIndent.length))
                    else -> return null
                }
            if (shift == null) {
                shift = here
            } else if (shift.added != here.added || shift.removed != here.removed) {
                return null
            }
        }
        return shift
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
        if (strategy == Strategy.INDENTATION) replacement = reindent(replacement, indentShift(matched, block.lines)!!)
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

    private fun reindent(
        replacement: String,
        shift: IndentShift,
    ): String =
        replacement
            .split("\n")
            .joinToString("\n") { line ->
                when {
                    line.isBlank() -> line
                    shift.removed.isNotEmpty() && line.startsWith(shift.removed) -> line.removePrefix(shift.removed)
                    shift.removed.isNotEmpty() -> line.trimStart(' ', '\t')
                    else -> shift.added + line
                }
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
