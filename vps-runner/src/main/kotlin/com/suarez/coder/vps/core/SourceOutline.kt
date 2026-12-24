package com.suarez.coder.vps.core

/**
 * A map of a source file: its declarations with their line numbers. It lets a model read the one function it needs
 * from a file of thousands of lines, instead of paging through it. Works on text only, so it needs no parser and
 * no compiled project; code that is formatted in the usual way is enough.
 */
internal object SourceOutline {
    /** Lines are 1-based and inclusive. */
    data class Block(
        val start: Int,
        val end: Int,
    )

    private const val KT_MODIFIERS =
        "public|private|protected|internal|abstract|final|open|override|suspend|inline|data|sealed|enum|annotation|companion|" +
            "operator|infix|tailrec|external|static|value|inner|actual|expect|default|synchronized|native|fun"

    /** Group 1 is the declared name; it can be missing for a companion object or an `impl` block. */
    private val KOTLIN =
        Regex("""^\s*(?:@[\w.]+(?:\([^)]*\))?\s+)*(?:(?:$KT_MODIFIERS)\s+)*(?:fun|class|interface|object|typealias)\b\s*(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?(`[^`]+`|\w+)?""")
    private val JAVA_METHOD =
        Regex("""^\s*(?:(?:public|private|protected|static|final|abstract|synchronized|native|default)\s+)+[\w<>\[\],.? ]+\s+(\w+)\s*\([^;]*$""")
    private val JAVA_TYPE = Regex("""^\s*(?:(?:public|private|protected|static|final|abstract|sealed)\s+)*(?:class|interface|enum|record|@interface)\s+(\w+)""")
    private val RUST =
        Regex("""^\s*(?:pub(?:\([^)]*\))?\s+)?(?:default\s+|const\s+|async\s+|unsafe\s+|extern\s+"[^"]*"\s+)*(?:fn|struct|enum|trait|mod|type|union|macro_rules!|impl(?:<[^>]*>)?)\s+(\w+)""")
    private val PYTHON = Regex("""^\s*(?:async\s+)?(?:def|class)\s+(\w+)""")
    private val SCRIPT =
        Regex(
            """^\s*(?:export\s+)?(?:default\s+)?(?:declare\s+)?(?:abstract\s+)?(?:async\s+)?(?:function\*?|class|interface|type|enum|namespace)\s+(\w+)""" +
                """|^\s*(?:export\s+)?(?:const|let)\s+(\w+)\s*(?::[^=]+)?=\s*(?:async\s*)?(?:\([^)]*\)|\w+)\s*(?::[^=]+)?=>""",
        )
    private val GO = Regex("""^(?:func\s+(?:\([^)]*\)\s*)?|type\s+)(\w+)""")
    private val GDSCRIPT = Regex("""^\s*(?:static\s+)?(?:func|class|class_name|signal|enum)\s+(\w+)""")
    private const val MAX_HEAD_LINES = 40
    private val PROPERTY = Regex("""^\s*(?:@[\w.]+(?:\([^)]*\))?\s+)*(?:\w+\s+)*va[lr]\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?(\w+)""")
    private val PRIVATE = Regex("""\bprivate\b""")
    private val TYPE = Regex("""\b(?:class|interface|object|enum|record|typealias)\b""")
    private val SPACES = Regex("""\s+""")
    private val MARKDOWN = Regex("""^#{1,4}\s+(.+)$""")

    private fun patternsFor(path: String): List<Regex> =
        when (path.substringAfterLast('.', "").lowercase()) {
            "kt", "kts" -> listOf(KOTLIN)
            "java" -> listOf(JAVA_TYPE, JAVA_METHOD)
            "rs" -> listOf(RUST)
            "py" -> listOf(PYTHON)
            "ts", "tsx", "js", "jsx", "mjs" -> listOf(SCRIPT)
            "go" -> listOf(GO)
            "gd" -> listOf(GDSCRIPT)
            "md" -> listOf(MARKDOWN)
            else -> emptyList()
        }

    private fun indentOf(line: String): Int = line.takeWhile { it == ' ' || it == '\t' }.length

    private fun declaredName(
        line: String,
        patterns: List<Regex>,
    ): String? {
        val trimmed = line.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return null
        for (p in patterns) {
            val m = p.find(line) ?: continue
            return m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim('`').orEmpty()
        }
        return null
    }

    /**
     * Declarations as `line|text`, one per line. When the list passes [maxChars], the most deeply nested declarations are
     * left out first. Empty when the file type is unknown or nothing is declared.
     */
    fun render(
        path: String,
        lines: List<String>,
        maxChars: Int,
    ): String {
        val patterns = patternsFor(path)
        if (patterns.isEmpty()) return ""
        data class Entry(val line: Int, val indent: Int, val text: String)
        val entries =
            lines.mapIndexedNotNull { i, line ->
                declaredName(line, patterns)?.let {
                    Entry(i + 1, indentOf(line), "${i + 1}|${line.trimEnd().removeSuffix("{").trimEnd().take(150)}")
                }
            }
        if (entries.isEmpty()) return ""
        var shown = entries
        for (depth in entries.map { it.indent }.distinct().sortedDescending()) {
            if (shown.sumOf { it.text.length + 1 } <= maxChars) break
            val shallower = shown.filter { it.indent < depth }
            if (shallower.isEmpty()) break
            shown = shallower
        }
        val out = StringBuilder()
        var printed = 0
        for (e in shown) {
            if (out.length + e.text.length + 1 > maxChars) break
            out.append(e.text).append('\n')
            printed++
        }
        val hidden = entries.size - printed
        if (hidden > 0) out.append("... [$hidden more declarations not listed; search for a name or read it with symbol]\n")
        return out.toString()
    }

    /** The indexes of the lines that declare something, [withProperties] those of values too. */
    fun declarations(
        path: String,
        lines: List<String>,
        withProperties: Boolean = false,
    ): List<Int> {
        val patterns = patternsFor(path).ifEmpty { return emptyList() }
        return lines.indices.filter { declaredName(lines[it], patterns) != null || withProperties && PROPERTY.containsMatchIn(lines[it]) }
    }

    /** Every declaration of [name] with its whole body, plus the comment and annotations right above it. */
    fun find(
        path: String,
        lines: List<String>,
        name: String,
    ): List<Block> {
        val patterns = patternsFor(path)
        val wanted = name.trim().trim('`').removeSuffix("()").substringAfterLast('.')
        if (patterns.isEmpty() || wanted.isEmpty()) return emptyList()
        return lines.indices.filter { declaredName(lines[it], patterns) == wanted }.map { Block(headStart(lines, it) + 1, bodyEnd(path, lines, it) + 1) }
    }

    private fun headStart(
        lines: List<String>,
        decl: Int,
    ): Int {
        var i = decl
        while (i > 0) {
            val above = lines[i - 1].trim()
            val attached =
                above.startsWith("@") || above.startsWith("*") || above.startsWith("/*") || above.startsWith("//") ||
                    above.startsWith("#[") || above.startsWith("# ")
            if (!attached) break
            i--
        }
        return i
    }

    private fun bodyEnd(
        path: String,
        lines: List<String>,
        decl: Int,
    ): Int {
        val indent = indentOf(lines[decl])
        if (path.endsWith(".md")) {
            val level = lines[decl].takeWhile { it == '#' }.length
            val next = (decl + 1 until lines.size).firstOrNull { i -> lines[i].startsWith("#") && lines[i].takeWhile { it == '#' }.length <= level }
            return (next ?: lines.size) - 1
        }
        var last = decl
        for (i in decl + 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            if (indentOf(line) > indent) {
                last = i
                continue
            }
            val text = line.trimStart()
            // `)` closes a parameter list that was split over lines: the body still follows, or the declaration ends here.
            if (text.startsWith(")") || text.startsWith("{") || text.startsWith("where ")) {
                last = i
                continue
            }
            return if (text.startsWith("}") || text.startsWith("]")) i else last
        }
        return last
    }

    /** True for a programming language whose declarations are known here. */
    fun isCode(path: String): Boolean = !path.endsWith(".md") && patternsFor(path).isNotEmpty()

    /** The name [line] declares in a file called [path], or null. */
    fun nameIn(
        path: String,
        line: String,
    ): String? = declaredName(line, patternsFor(path))?.ifBlank { null }

    /** The name of the innermost declaration around line [line] (1-based), or null outside of any. */
    fun around(
        path: String,
        lines: List<String>,
        line: Int,
    ): String? {
        val patterns = patternsFor(path)
        var indent = Int.MAX_VALUE
        for (i in minOf(line, lines.size) - 1 downTo 0) {
            val text = lines[i]
            if (text.isBlank() || indentOf(text) >= indent) continue
            declaredName(text, patterns)?.ifBlank { null }?.let { return it }
            indent = indentOf(text)
        }
        return null
    }

    /** What other files can see of a declaration: its name, and its head without the body or the value. */
    data class Signature(
        val name: String,
        val head: String,
    )

    /**
     * The declarations of a Kotlin or Java file that code outside of it can use. Local ones and private ones are left out,
     * with everything inside them.
     */
    fun visibleSignatures(
        path: String,
        lines: List<String>,
    ): List<Signature> {
        if (path.substringAfterLast('.') !in setOf("kt", "java")) return emptyList()
        val patterns = patternsFor(path)
        val out = ArrayList<Signature>()
        var closed = Int.MAX_VALUE // Nothing indented deeper than this can be seen from outside.
        for ((i, line) in lines.withIndex()) {
            val text = line.trimStart()
            // `)` and `{` go on with the declaration above them.
            if (text.isEmpty() || text[0] in ")}{") continue
            val indent = indentOf(line)
            if (indent > closed) continue
            closed = Int.MAX_VALUE
            val declared = declaredName(line, patterns)
            val name = declared ?: PROPERTY.find(line)?.groupValues?.get(1) ?: continue
            val head = head(lines, i)
            val hidden = PRIVATE.containsMatchIn(head.substringBefore(name, head))
            if (hidden || (declared != null && !TYPE.containsMatchIn(head))) closed = indent
            if (!hidden && name.isNotEmpty()) out += Signature(name, head)
        }
        return out
    }

    /** The text of a declaration from line [from] (0-based) up to its body or value, on one line. */
    private fun head(
        lines: List<String>,
        from: Int,
    ): String {
        val out = StringBuilder()
        var depth = 0
        for (line in lines.subList(from, minOf(lines.size, from + MAX_HEAD_LINES))) {
            for (c in line) {
                if (c == '(') depth++
                if (c == ')') depth--
                if (depth <= 0 && (c == '{' || c == '=')) return oneLine(out)
                out.append(c)
            }
            if (depth <= 0) break
            out.append(' ')
        }
        return oneLine(out)
    }

    private fun oneLine(text: CharSequence): String = text.trim().replace(SPACES, " ").removeSuffix(",")

    /** Names a file declares at its top level, without generated or anonymous ones. */
    fun topLevelNames(
        path: String,
        lines: List<String>,
    ): List<String> {
        val patterns = patternsFor(path)
        return lines.filter { it.isNotEmpty() && !it[0].isWhitespace() }.mapNotNull { declaredName(it, patterns)?.ifBlank { null } }.distinct()
    }
}
