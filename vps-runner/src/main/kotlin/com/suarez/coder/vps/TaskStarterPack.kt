package com.suarez.coder.vps

import java.io.File

/**
 * The code a task names, handed to the worker before its first turn.
 *
 * Field report: a three-file task took 51 `read_file` calls; the prompt itself named the files and functions.
 * This reads them once: a small file whole, a large one as an outline of its declarations plus the regions around
 * the functions the task mentions. The worker is told these are already read, so its first turn can edit.
 */
object TaskStarterPack {
    const val MAX_FILES = 6
    const val WHOLE_FILE_LINES = 400
    const val REGION_RADIUS = 40
    const val DEFAULT_BUDGET_CHARS = 14_000

    private val PATH = Regex("""(?<![\w/.-])((?:[\w.-]+/)*[\w.-]+\.(?:kt|kts|java|xml|gradle|gd|tscn|py|ts|tsx|js|go|rs|swift|md|yml|yaml|json|toml))(?![\w/])""")
    private val SYMBOL = Regex("""`([A-Za-z_][A-Za-z0-9_]{2,})\(?\)?`|\b([a-z][A-Za-z0-9]{3,})\(\)""")
    private val DECL = Regex("""^\s*(?:(?:private|internal|public|protected|override|suspend|inline|data|sealed|abstract|open|enum|static|final|async|export)\s+)*(?:fun|class|object|interface|func|def|function|struct|impl|enum class)\s+[`\w<>.,\s]+""")

    /**
     * [fullFiles] are the files shown whole (every line, nothing cut by the budget). Lines left out because the
     * auto-prefetch block already shows them still count as shown, since both blocks go into the same prompt.
     */
    data class Pack(val files: List<String>, val text: String, val fullFiles: List<String> = emptyList())

    fun build(
        root: File,
        prompt: String,
        extraPaths: List<String> = emptyList(),
        budgetChars: Int = DEFAULT_BUDGET_CHARS,
        prefetchedFiles: List<PrefetchedFile> = emptyList(),
    ): Pack {
        val named = PATH.findAll(prompt).map { it.groupValues[1].removePrefix("./") }.toList()
        val symbols = SYMBOL.findAll(prompt).map { it.groupValues[1].ifBlank { it.groupValues[2] } }.toSet()
        val candidates = (named + extraPaths).distinct().mapNotNull { resolve(root, it) }.distinct().take(MAX_FILES)
        if (candidates.isEmpty()) return Pack(emptyList(), "")
        val header = "## Başlangıç bağlamı (görevin andığı dosyalar; ön-getirilen satırlar çıkarıldı)\n"
        val out = StringBuilder()
        val used = ArrayList<String>()
        val whole = ArrayList<String>()
        for (f in candidates) {
            val rel = f.relativeTo(root).invariantSeparatorsPath
            val lines = runCatching { f.readLines() }.getOrNull() ?: continue
            val excluded = prefetchedFiles.filter { it.relativePath == rel }.flatMap { it.lineNumbers }.toSet()
            val body = if (lines.size <= WHOLE_FILE_LINES) number(lines, 0, lines.size, excluded) else partial(lines, symbols, excluded)
            if (body.isBlank()) continue
            val blockHeader = "### $rel (${lines.size} satır)\n```\n"
            val available = budgetChars - header.length - out.length - blockHeader.length - 5
            if (available <= 0) break
            val boundedBody = if (body.length <= available) body else body.take(available).substringBeforeLast('\n', "")
            if (boundedBody.isEmpty()) continue
            out.append(blockHeader).append(boundedBody)
            if (!boundedBody.endsWith('\n')) out.append('\n')
            out.append("```\n")
            used += rel
            if (lines.size <= WHOLE_FILE_LINES && boundedBody.length == body.length) whole += rel
        }
        if (used.isEmpty()) return Pack(emptyList(), "")
        return Pack(used, header + out, whole)
    }

    /** A path as written in the prompt, or the single file in the repo ending with it. */
    private fun resolve(root: File, raw: String): File? {
        val direct = File(root, raw)
        if (direct.isFile && direct.canonicalPath.startsWith(root.canonicalPath)) return direct
        if (raw.contains("..")) return null
        val name = raw.substringAfterLast('/')
        val hits = root.walkTopDown()
            .onEnter { it.name !in setOf(".git", "build", "node_modules", ".gradle", ".godot") }
            .filter { it.isFile && it.name == name && it.invariantSeparatorsPath.endsWith(raw) }
            .take(2).toList()
        return hits.singleOrNull()
    }

    private fun number(lines: List<String>, from: Int, to: Int, excluded: Set<Int>): String = buildString {
        for (i in from until to) if (i + 1 !in excluded) append(i + 1).append(": ").append(lines[i]).append('\n')
    }

    private fun partial(lines: List<String>, symbols: Set<String>, excluded: Set<Int>): String {
        val keep = sortedSetOf<Int>()
        lines.forEachIndexed { i, l ->
            if (symbols.any { s -> l.contains(s) && DECL.containsMatchIn(l) }) {
                for (j in (i - 3).coerceAtLeast(0)..(i + REGION_RADIUS).coerceAtMost(lines.size - 1)) keep += j
            }
        }
        val outline = lines.withIndex().filter { (i, l) -> i + 1 !in excluded && DECL.containsMatchIn(l) }.joinToString("\n") { (i, l) -> "${i + 1}: ${l.trim().take(140)}" }
        return buildString {
            append("-- bildirim özeti --\n").append(outline.take(6_000)).append('\n')
            if (keep.isNotEmpty()) {
                append("-- görevin andığı bölgeler --\n")
                var prev = -2
                for (i in keep) {
                    if (i + 1 in excluded) continue
                    if (i != prev + 1) append("...\n")
                    append(i + 1).append(": ").append(lines[i]).append('\n')
                    prev = i
                }
            }
        }
    }
}
