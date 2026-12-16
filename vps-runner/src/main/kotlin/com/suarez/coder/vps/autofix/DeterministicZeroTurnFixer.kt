package com.suarez.coder.vps.autofix

import com.suarez.coder.vps.autofix.model.ZeroTurnFixReport
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Deterministic, zero-LLM text normalizers for changed source files.
 */
object DeterministicZeroTurnFixer {
    const val RULE_STRIP_TRAILING_SPACES = "strip_trailing_spaces"
    const val RULE_COLLAPSE_BLANK_LINES = "collapse_blank_lines"
    const val RULE_SINGLE_TRAILING_NEWLINE = "single_trailing_newline"
    const val RULE_DEDUP_IMPORTS = "deduplicate_imports"

    private val RULE_ORDER =
        listOf(
            RULE_STRIP_TRAILING_SPACES,
            RULE_COLLAPSE_BLANK_LINES,
            RULE_SINGLE_TRAILING_NEWLINE,
            RULE_DEDUP_IMPORTS,
        )

    fun fixFiles(files: List<Path>): ZeroTurnFixReport {
        var filesModified = 0
        val applied = linkedSetOf<String>()
        for (path in files) {
            if (!Files.isRegularFile(path)) continue
            val original = Files.readString(path, StandardCharsets.UTF_8)
            val (normalized, rules) = normalize(original)
            if (normalized != original) {
                Files.writeString(path, normalized, StandardCharsets.UTF_8)
                filesModified++
                applied.addAll(rules)
            }
        }
        return ZeroTurnFixReport(
            filesModified = filesModified,
            rulesApplied = RULE_ORDER.filter { it in applied },
        )
    }

    fun normalize(source: String): Pair<String, List<String>> {
        val applied = mutableListOf<String>()
        var text = source

        val stripped = stripTrailingSpaces(text)
        if (stripped != text) applied.add(RULE_STRIP_TRAILING_SPACES)
        text = stripped

        val collapsed = collapseBlankLines(text)
        if (collapsed != text) applied.add(RULE_COLLAPSE_BLANK_LINES)
        text = collapsed

        val newline = ensureSingleTrailingNewline(text)
        if (newline != text) applied.add(RULE_SINGLE_TRAILING_NEWLINE)
        text = newline

        val deduped = deduplicateImports(text)
        if (deduped != text) applied.add(RULE_DEDUP_IMPORTS)
        text = deduped

        // Re-apply trailing newline after import edits (dedup may drop last line).
        val finalText = ensureSingleTrailingNewline(text)
        if (finalText != text && RULE_SINGLE_TRAILING_NEWLINE !in applied) {
            applied.add(RULE_SINGLE_TRAILING_NEWLINE)
        }
        return finalText to applied
    }

    private fun stripTrailingSpaces(source: String): String {
        val endsWithNl = source.endsWith("\n")
        val lines = source.split('\n')
        val mapped = lines.map { it.trimEnd(' ', '\t') }
        val joined = mapped.joinToString("\n")
        return if (endsWithNl && !joined.endsWith("\n")) joined + "\n" else joined
    }

    private fun collapseBlankLines(source: String): String {
        val endsWithNl = source.endsWith("\n")
        val lines = source.split('\n')
        val out = ArrayList<String>(lines.size)
        var blankRun = 0
        for (line in lines) {
            val blank = line.isEmpty()
            if (blank) {
                blankRun++
                if (blankRun <= 2) out.add(line)
            } else {
                blankRun = 0
                out.add(line)
            }
        }
        val joined = out.joinToString("\n")
        return if (endsWithNl && !joined.endsWith("\n")) joined + "\n" else joined
    }

    private fun ensureSingleTrailingNewline(source: String): String {
        if (source.isEmpty()) return "\n"
        var end = source.length
        while (end > 0 && source[end - 1] == '\n') {
            end--
        }
        return source.substring(0, end) + "\n"
    }

    private fun deduplicateImports(source: String): String {
        val endsWithNl = source.endsWith("\n")
        val lines = source.split('\n')
        val seenImports = HashSet<String>()
        val out = ArrayList<String>(lines.size)
        for (line in lines) {
            val trimmed = line.trimStart()
            if (trimmed.startsWith("import ") || trimmed == "import") {
                if (!seenImports.add(line)) continue
            }
            out.add(line)
        }
        val joined = out.joinToString("\n")
        return if (endsWithNl && !joined.endsWith("\n")) joined + "\n" else joined
    }
}
