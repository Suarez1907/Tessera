package com.suarez.coder.vps.core

import com.suarez.coder.vps.harness.PromptContractChecker
import java.io.File

/**
 * The parts of a task that can be checked without a model: files it names, declarations it asks for and assertions it
 * lists in its code blocks.
 */
internal data class TaskContract(
    val files: List<String>,
    val declarations: List<Declaration>,
    val assertions: List<String>,
) {
    data class Declaration(
        /** The file named in the comment above the declaration, when there is one. */
        val file: String?,
        val name: String,
        /** The signature on one line. */
        val signature: String,
    )

    companion object {
        private const val MAX_ITEMS = 40
        private val CODE_BLOCK = Regex("""(?s)```(\w*)[^\n]*\n(.*?)```""")
        private val PATH_COMMENT = Regex("""^\s*(?://|#|--|/\*)\s*((?:[\w.\-]+/)+[\w.\-]+\.(\w+))\s*(?:\*/)?\s*$""")
        private val ASSERTION = Regex("""^\s*(?:self\.|Assert(?:ions)?\.)?(?:assert\w*|expect\w*)!?\s*[(\s].*[)\]};]?\s*$""")
        private val EXTENSIONS =
            mapOf("kotlin" to "kt", "kt" to "kt", "java" to "java", "rust" to "rs", "rs" to "rs", "python" to "py", "py" to "py", "typescript" to "ts", "ts" to "ts", "tsx" to "tsx", "javascript" to "js", "js" to "js", "go" to "go")

        fun extract(task: String): TaskContract {
            val declarations = ArrayList<Declaration>()
            val assertions = LinkedHashSet<String>()
            val files = LinkedHashSet(PromptContractChecker.extract(task).requiredPaths)
            for (block in CODE_BLOCK.findAll(task)) {
                val language = EXTENSIONS[block.groupValues[1].lowercase()]
                val lines = block.groupValues[2].lines()
                var file: String? = null
                for ((i, line) in lines.withIndex()) {
                    PATH_COMMENT.find(line)?.let {
                        file = it.groupValues[1]
                        files += it.groupValues[1]
                    }
                    if (ASSERTION.matches(line) && isBalanced(line)) {
                        assertions += line.trim()
                        continue
                    }
                    val name = SourceOutline.nameIn(file ?: "x.${language ?: continue}", line) ?: continue
                    declarations += Declaration(file, name, signatureAt(lines, i))
                }
            }
            // A block of assertions often calls `fun helper()` of its own; only blocks that name a file state an interface.
            return TaskContract(files.take(MAX_ITEMS), declarations.filter { it.file != null }.distinct().take(MAX_ITEMS), assertions.take(MAX_ITEMS))
        }

        private fun isBalanced(line: String): Boolean = line.count { it == '(' } == line.count { it == ')' }

        /** The declaration that starts at [at], with its parameter list joined to one line and without a body. */
        private fun signatureAt(
            lines: List<String>,
            at: Int,
        ): String {
            val out = StringBuilder()
            var depth = 0
            for (i in at until minOf(lines.size, at + 40)) {
                val line = lines[i].replace(COMMENT, "").trim()
                if (line.isEmpty()) continue
                out.append(if (out.isEmpty()) "" else " ").append(line)
                depth += line.count { it == '(' } - line.count { it == ')' }
                if (depth <= 0) break
            }
            return out.toString().removeSuffix("{").trim()
        }

        private val SKIPPED_FOLDERS = setOf(".git", ".tessera", ".gradle", ".gradle-home", ".venv", "node_modules", "build", "target", "__pycache__")
        private const val MAX_WALKED = 50_000

        private val TRAILING_COMMA = Regex(""",(?=[)\]};])""")

        /** A comment starts after a space or a bracket; `//` in a URL and the slash and star of a file pattern do not start one. */
        private val COMMENT = Regex("""(?<=^|[\s(,{])(?://[^\n]*|/\*(?s:.*?)\*/)""", RegexOption.MULTILINE)

        /** Source text without layout and comments, so a signature matches however it is written down. */
        fun squeeze(code: String): String = code.replace(COMMENT, "").replace(Regex("""\s+"""), "").replace(TRAILING_COMMA, "")

        /** True when the squeezed [code] has [signature]. After the entries of an enum its body may go on. */
        private fun has(
            code: String,
            signature: String,
        ): Boolean {
            val wanted = squeeze(signature)
            return code.contains(wanted) || (wanted.endsWith("}") && code.contains(wanted.dropLast(1) + ";"))
        }
    }

    /** The part that concerns the files [owns] accepts, for a worker that writes only those. An assertion names no file, so the caller says which ones belong to it. */
    fun within(
        assertions: List<String>,
        owns: (String) -> Boolean,
    ): TaskContract = TaskContract(files.filter(owns), declarations.filter { owns(it.file.orEmpty()) }, assertions)

    /**
     * Where the files stand, for those that are there. A task often leaves out the first folders of a path:
     * `data_hub/app.py` for `services/data-hub/data_hub/app.py`.
     */
    private fun places(root: File): Map<String, String> {
        val places = HashMap<String, String>()
        val absent = files.filter { path -> if (File(root, path).exists()) places.put(path, path).let { false } else true }
        if (absent.isEmpty()) return places
        root
            .walkTopDown()
            .onEnter { it == root || it.name !in SKIPPED_FOLDERS }
            .take(MAX_WALKED)
            .forEach { file -> absent.forEach { if (file.path.endsWith("/$it")) places.putIfAbsent(it, file.relativeTo(root).path) } }
        return places
    }

    /** Files and declarations the task spells out that are not in [root] yet. */
    fun notYetThere(root: File): List<String> {
        val places = places(root)
        val missing = files.filter { it !in places }
        val absent =
            declarations.filter { d -> d.file !in missing && File(root, places[d.file] ?: d.file.orEmpty()).let { it.isFile && SourceOutline.find(it.path, it.readLines(), d.name).isEmpty() } }
        return missing + absent.map { "${it.name} in ${it.file}" }
    }

    /** What is still missing in [root]. [changed] are the files the job touched. */
    fun gaps(
        root: File,
        changed: Collection<String>,
    ): List<String> {
        val gaps = ArrayList<String>()
        val standing = places(root)
        val missing = files.filter { it !in standing }
        if (missing.isNotEmpty()) gaps += "The task names ${plural(missing.size, "file")} that ${if (missing.size == 1) "does" else "do"} not exist: ${missing.joinToString(", ")}"
        val sources = HashMap<String, List<String>>()

        fun read(path: String): List<String> = sources.getOrPut(path) { File(root, path).takeIf { it.isFile }?.readLines().orEmpty() }
        val absent = ArrayList<String>()
        val different = ArrayList<String>()
        for (d in declarations) {
            if (d.file in missing) continue
            val places = (listOfNotNull(standing[d.file] ?: d.file) + changed).distinct().filter { SourceOutline.find(it, read(it), d.name).isNotEmpty() }
            when {
                places.isEmpty() -> absent += "${d.name} (${d.file})"
                places.none { has(squeeze(read(it).joinToString("\n")), d.signature) } -> different += "${d.signature} (${places.first()})"
            }
        }
        if (absent.isNotEmpty()) gaps += "The task asks for declarations that are not there: ${absent.joinToString(", ")}"
        if (different.isNotEmpty()) {
            gaps += "These signatures from the task are written differently in the code. Compare names, types, order and defaults, and keep a difference only if callers of the task's form still compile:\n" +
                different.take(8).joinToString("\n") { "  $it" }
        }
        return gaps
    }

    private fun plural(
        n: Int,
        noun: String,
    ): String = if (n == 1) "a $noun" else "$n ${noun}s"
}
