package com.suarez.coder.vps.core

import java.io.File

/**
 * Where the names of a task stand in the code. One pass over the repository's files finds the lines that declare them
 * and the files that use them, so the model opens the right lines at once instead of spending its first replies on a
 * search per name. Texts in quotes, such as the label of a button, are looked up too. It only repeats what the code
 * says, and it costs no model call.
 */
internal class TaskMap(
    private val root: File,
    /** Paths relative to [root], without the files git ignores. */
    private val files: () -> List<String>,
) {
    private class Name(
        val text: String,
        /** True when the task spells the name out like this, not only as a part of a longer one. */
        val spelledOut: Boolean,
    ) {
        /** Line numbers by file. */
        val declared = LinkedHashMap<String, MutableList<Int>>()
        val used = LinkedHashMap<String, MutableList<Int>>()
    }

    /** The map as text for the first message; blank when the code has nothing of what [task] names. */
    fun describe(task: String): String {
        val contract = TaskContract.extract(task)
        val asked = contract.declarations.mapTo(LinkedHashSet()) { it.name }
        val names = namesIn(task, asked)
        val texts = textsIn(task).filter { it !in names }.associateWith { LinkedHashMap<String, MutableList<Int>>() }
        val listed = if (names.isEmpty() && texts.isEmpty()) emptyList() else files()
        if (listed.size <= MAX_SCANNED_FILES) Scan(names, texts).let { scan -> listed.forEach { path -> runCatching { scan.read(path) } } }

        val places = LinkedHashMap<String, MutableList<Pair<Name, Int>>>()
        contract.files.filter { File(root, it).isFile }.forEach { places[it] = ArrayList() }
        // `Main` can be a file that declares no `Main`.
        val byFileName = listed.filter(SourceOutline::isCode).groupBy { it.substringAfterLast('/').substringBeforeLast('.') }
        names.values.filter { it.declared.isEmpty() }.mapNotNull { byFileName[it.text]?.singleOrNull() }.forEach { places.getOrPut(it) { ArrayList() } }
        val certain = names.values.filter { it.declared.size == 1 }.flatMapTo(HashSet()) { it.declared.keys } + places.keys
        for (name in names.values) {
            for (path in homesOf(name, certain)) name.declared.getValue(path).mapTo(places.getOrPut(path) { ArrayList() }) { name to it }
        }
        val order = compareBy<Map.Entry<String, List<Pair<Name, Int>>>>({ it.key !in contract.files }, { AffectedTests.isTestPath(it.key) }, { -it.value.size })
        val blocks = places.entries.sortedWith(order).take(MAX_FILES).map { (path, found) -> render(path, found) }

        val newFiles = contract.files.filterNot { File(root, it).exists() }
        val unknown =
            names.values
                .filter { it.spelledOut && it.declared.isEmpty() && it.used.isEmpty() && it.text !in byFileName && (it.text in asked || it.text[0].isUpperCase()) && !it.text.endsWith("Test") }
                .map { it.text }
        // A text that stands everywhere points nowhere.
        val quoted = texts.filterValues { it.size in 1..MAX_USERS }.map { (text, places) -> "\"$text\" ${usedIn(places).replaceFirst("used in", "stands in")}" }
        if (blocks.isEmpty() && newFiles.isEmpty() && quoted.isEmpty()) return ""
        return buildString {
            append(HEADER)
            for (block in blocks) if (length + block.length <= MAX_CHARS) append("\n\n").append(block)
            if (quoted.isNotEmpty()) append("\n\n").append(quoted.joinToString("\n"))
            append('\n')
            if (newFiles.isNotEmpty()) append("\nFiles the task names that do not exist yet: ${newFiles.joinToString(", ")}")
            if (unknown.isNotEmpty() && listed.size <= MAX_SCANNED_FILES) append("\nNames of the task that are nowhere in the code yet: ${unknown.take(MAX_UNKNOWN).joinToString(", ")}")
        }.trimEnd()
    }

    /** The names of [task] that look like code, those of the declarations it asks for first. */
    private fun namesIn(
        task: String,
        asked: Set<String>,
    ): Map<String, Name> {
        val quoted = QUOTED.findAll(task).flatMap { WORD.findAll(it.groupValues[1]) }.mapTo(HashSet()) { it.value }
        val spelled = (asked + WORD.findAll(task).map { it.value }.filter { it in quoted || CODE_LIKE.containsMatchIn(it) }).filter { it.length in NAME_LENGTH }
        // Tests are named after what they test: `PriceTest`, `parsePrice_rejectsText`.
        val parts = spelled.flatMap { listOf(it.removeSuffix("Test"), it.substringBefore('_')) }.filter { it.length in NAME_LENGTH && CODE_LIKE.containsMatchIn(it) }
        return (spelled.map { Name(it, true) } + parts.map { Name(it, false) }).distinctBy { it.text }.take(MAX_NAMES).associateBy { it.text }
    }

    /** What the prose of [task] puts into quotes. */
    private fun textsIn(task: String): List<String> =
        QUOTED_TEXT.findAll(task.replace(CODE_BLOCK, "")).map { it.groupValues[1].trim() }.filter { it.length in TEXT_LENGTH }.distinct().take(MAX_TEXTS).toList()

    /** Finds the lines with one of [names] or [texts]. */
    private inner class Scan(
        private val names: Map<String, Name>,
        /** The places of each text, line numbers by file. */
        private val texts: Map<String, MutableMap<String, MutableList<Int>>>,
    ) {
        /** For a first letter the lengths of the names that start with it, one bit each. Most words are ruled out by that. */
        private val lengths = LongArray(ASCII).also { bits -> names.keys.forEach { bits[it[0].code] = bits[it[0].code] or (1L shl it.length) } }

        fun read(path: String) {
            val isCode = SourceOutline.isCode(path)
            if (!isCode && (texts.isEmpty() || path.substringAfterLast('.') !in TEXT_FILES)) return
            val file = File(root, path)
            if (file.length() > MAX_FILE_BYTES) return
            val text = file.readText()
            texts.forEach { (quoted, places) -> linesWith(quoted, text).takeIf { it.isNotEmpty() }?.let { places[path] = it } }
            if (isCode) readNames(path, text)
        }

        private fun linesWith(
            quoted: String,
            text: String,
        ): MutableList<Int> {
            val lines = ArrayList<Int>()
            var line = 1
            var counted = 0
            var at = text.indexOf(quoted)
            while (at >= 0 && lines.size < MAX_LINES_PER_FILE) {
                for (i in counted until at) if (text[i] == '\n') line++
                counted = at
                if (lines.lastOrNull() != line) lines += line
                at = text.indexOf(quoted, at + quoted.length)
            }
            return lines
        }

        private fun readNames(
            path: String,
            text: String,
        ) {
            var line = 1
            var i = 0
            while (i < text.length) {
                if (!isWordChar(text[i])) {
                    if (text[i] == '\n') line++
                    i++
                    continue
                }
                val from = i
                while (i < text.length && isWordChar(text[i])) i++
                if (i - from !in NAME_LENGTH || lengths[text[from].code] and (1L shl (i - from)) == 0L) continue
                val name = names[text.substring(from, i)] ?: continue
                val end = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                note(name, path, line, text.substring(text.lastIndexOf('\n', from) + 1, end))
            }
        }

        private fun isWordChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'
    }

    private fun note(
        name: Name,
        path: String,
        line: Int,
        text: String,
    ) {
        val code = text.trimStart()
        if (NOT_CODE.any { code.startsWith(it) }) return
        val lines = (if (declares(path, text, name.text)) name.declared else name.used).getOrPut(path) { ArrayList() }
        if (lines.size < MAX_LINES_PER_FILE && line !in lines) lines += line
    }

    private fun declares(
        path: String,
        text: String,
        name: String,
    ): Boolean {
        if (OVERRIDE.containsMatchIn(text)) return false
        if (SourceOutline.nameIn(path, text) == name) return true
        val property = PROPERTY.find(text) ?: return false
        // Without a modifier and further in it is a local variable.
        return property.groupValues[3] == name && (property.groupValues[1].length <= MEMBER_INDENT || property.groupValues[2].isNotEmpty())
    }

    /** The files to show for [name]. A name that many files declare says nothing, unless one of them is certain anyway. */
    private fun homesOf(
        name: Name,
        certain: Set<String>,
    ): List<String> {
        val main = name.declared.keys.filterNot { AffectedTests.isTestPath(it) }.ifEmpty { name.declared.keys.toList() }
        if (main.size <= 1) return main
        return main.filter { it in certain }.ifEmpty { main }.takeIf { it.size <= MAX_HOMES }.orEmpty()
    }

    private fun render(
        path: String,
        found: List<Pair<Name, Int>>,
    ): String {
        val lines = File(root, path).readLines()
        val out = StringBuilder("$path (${lines.size} lines)")
        for ((name, line) in found.sortedBy { it.second }.take(MAX_PER_FILE)) {
            val end = SourceOutline.find(path, lines, name.text).firstOrNull { line in it.start..it.end }?.end ?: line
            out.append("\n  ").append(if (end > line) "$line-$end" else "$line").append("| ").append(lines[line - 1].trim().removeSuffix("{").trim().take(MAX_TEXT))
            // With two declarations of one name nobody can tell from the text which of them a line means.
            val users = if (name.declared.size == 1) name.used.filterKeys { it != path } else emptyMap()
            if (users.isNotEmpty()) out.append("\n    ").append(usedIn(users))
        }
        if (found.size > MAX_PER_FILE) out.append("\n  … and ${found.size - MAX_PER_FILE} more names of the task")
        return out.toString()
    }

    private fun usedIn(users: Map<String, List<Int>>): String {
        if (users.size > MAX_USERS) return "used in ${users.size} files"
        val (tests, main) = users.entries.partition { AffectedTests.isTestPath(it.key) }
        val shown = main.take(MAX_SHOWN_USERS) + tests.take(1)
        val more = if (users.size > shown.size) " and ${users.size - shown.size} more files" else ""
        return "used in " + shown.joinToString(", ") { (path, lines) -> "$path:${lines.joinToString(",")}" } + more
    }

    companion object {
        const val HEADER =
            "# Where the names of the task are in the code\n" +
                "Found by a search when the job started. Open the lines you need directly; searching for these names again finds nothing more."
        private const val MAX_CHARS = 6_000
        private const val MAX_NAMES = 120
        private const val MAX_FILES = 10
        private const val MAX_PER_FILE = 8
        private const val MAX_HOMES = 2
        private const val MAX_LINES_PER_FILE = 4
        private const val MAX_USERS = 12
        private const val MAX_SHOWN_USERS = 3
        private const val MAX_UNKNOWN = 25
        private const val MAX_TEXT = 130
        private const val MEMBER_INDENT = 4
        private const val MAX_SCANNED_FILES = 20_000
        private const val MAX_FILE_BYTES = 2_000_000L
        private const val ASCII = 128
        private const val MAX_TEXTS = 12
        private val TEXT_LENGTH = 4..80
        private val TEXT_FILES = setOf("xml", "json", "yml", "yaml", "md", "html", "properties", "toml", "txt")
        private val CODE_BLOCK = Regex("""(?s)```.*?```""")
        private val QUOTED_TEXT = Regex("""["“„«]([^"“”„«»\n]+)["”“»]""")
        private val NAME_LENGTH = 4..60
        private val WORD = Regex("""[A-Za-z_]\w*""")
        private val QUOTED = Regex("""`([^`\n]+)`""")

        /** `camelCase`, `TwoWords`, `snake_case`, `CONSTANT_NAME`. */
        private val CODE_LIKE = Regex("""[a-z0-9][A-Z]|[A-Za-z0-9]_[A-Za-z0-9]|[A-Z]{2}[a-z]""")

        private val CALL = Regex("""\w\(\)""")

        /** Written like a name in the code, but people mean the product. */
        private val PRODUCTS = setOf("GitHub", "GitLab", "YouTube", "JavaScript", "TypeScript", "WhatsApp", "OpenAI", "DeepSeek", "ChatGPT", "MacOS", "macOS", "iPhone")

        /** True when [task] spells out a file or a name of the code, so that nobody has to guess its places. */
        fun namesCode(task: String): Boolean =
            TaskContract.extract(task).files.isNotEmpty() || QUOTED.containsMatchIn(task) || CALL.containsMatchIn(task) ||
                WORD.findAll(task).any { it.value.length in NAME_LENGTH && it.value !in PRODUCTS && CODE_LIKE.containsMatchIn(it.value) }

        private val NOT_CODE = listOf("//", "*", "/*", "#", "import ", "package ")
        private val OVERRIDE = Regex("""\boverride\b""")
        private val PROPERTY = Regex("""^(\s*)((?:(?:public|private|protected|internal|lateinit|const|static|final|abstract|open|export|pub|readonly)\s+)*)(?:val|var|const|let|static)\s+(?:<[^>]*>\s*)?(?:[\w.<>?]+\.)?(\w+)""")
    }
}
