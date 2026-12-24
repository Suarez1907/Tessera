package com.suarez.coder.vps

import java.io.File

/**
 * The path rule for Python, JavaScript, Ruby, Perl and PHP that stands in a command. Read as shell words, such code is full of
 * paths that are none: `total / count`, `</a>`, `"/".join(parts)`. In 311 recorded jobs that cost every seventh one a turn.
 * Here a path is what names something that exists on this machine, or the root folder where a program walks through it.
 */
internal object ScriptPaths {
    private const val INTERPRETER = """(?<![\w./-])(?:python[\d.]*|node|ruby|perl|php)(?![\w-])"""
    private val SHELL = Regex("""(?<![\w./-])(?:sh|bash|zsh|dash|ksh|ssh|eval|source)(?![\w.-])""")
    private val HEREDOC = Regex("""(?<!<)<<(?!<)-?\s*(['"]?)([A-Za-z_][A-Za-z0-9_]*)\1""")
    private val FEEDS_CODE = Regex(INTERPRETER)
    private val INTERPRETER_NAME = Regex("""(?:.*/)?(?:python[\d.]*|node|ruby|perl|php)""")
    private val CODE_OPTIONS = setOf("-c", "-e", "-p", "-r", "--eval", "--print")
    private val ABSOLUTE = Regex("""(?<![A-Za-z0-9_+.-]:)(?<![A-Za-z0-9_.:/*?<\])}-])/[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*""")
    private val WITH_PARENT = Regex("""["'`]((?:[\w.-]+/)*\.\.(?:/[\w./-]*)?)["'`]""")

    /** Calls that make files. A folder that does not exist yet is no reason to let them. */
    private val MAKES = Regex("""(?:open|Path|makedirs|mkdir\w*|rename|copy\w*|move|writeFile\w*|createWriteStream)\s*\(\s*[rbf]?["'`](/[A-Za-z0-9._/-]+)""")
    private val HOME = Regex("""["'`]~(?:/|["'`])|\$\{?HOME\b""")
    private val ROOT = Regex("""(?:listdir|walk|scandir|Path|glob|rglob|chdir|rmtree|opendir|readdir\w*|Dir\.\w+|cwd\s*=|open)\s*\(?\s*[rbf]?["'`]/["'`]|["'`]/[*?\[{]""")

    /** `os.system('rm -rf /')` and `run(['ls', '/'])`: the root folder as a word of a shell command. */
    private val ROOT_IN_SHELL =
        Regex("""["'`][^"'`\n]*\b(?:rm|ls|du|find|cat|cp|mv|cd|tree|tar|grep|rg|chmod|chown|ln|rsync|touch|mkdir)\s[^"'`\n]*(?<=\s)/(?=[\s*;|&"'`])|\[[^\]()\n]*,\s*["'`]/["'`]\s*[\],]""")

    /** What [command] is for the shell, and the code it hands to an interpreter as a heredoc. */
    fun split(command: String): Pair<String, List<String>> {
        if ("<<" !in command) return command to emptyList()
        val shell = StringBuilder()
        val code = ArrayList<String>()
        val lines = command.split('\n')
        var at = 0
        while (at < lines.size) {
            val line = lines[at++]
            shell.append(line).append('\n')
            val start = HEREDOC.find(line) ?: continue
            val before = line.substring(0, start.range.first)
            val end = (at until lines.size).firstOrNull { lines[it].trim() == start.groupValues[2] } ?: continue
            val body = lines.subList(at, end).joinToString("\n")
            // Without quotes around the word the shell still runs what stands in the text.
            val isOnlyCode = start.groupValues[1].isNotEmpty() || ("$(" !in body && '`' !in body)
            if (FEEDS_CODE.containsMatchIn(before) && !SHELL.containsMatchIn(before) && isOnlyCode) {
                code += body
            } else {
                lines.subList(at, end).forEach { shell.append(it).append('\n') }
            }
            shell.append(lines[end]).append('\n')
            at = end + 1
        }
        return shell.toString() to code
    }

    /** True when the word at [index] is a program for the interpreter that the command starts, as in `python3 -c "…"`. */
    fun isCode(
        words: List<String>,
        exeIndex: Int,
        index: Int,
    ): Boolean = index > exeIndex + 1 && words[index - 1] in CODE_OPTIONS && words.subList(exeIndex, index - 1).any(INTERPRETER_NAME::matches)

    /** Why [code] may not run, or null. [isInside] tells whether a file belongs to the job. */
    fun blockReason(
        code: String,
        root: File,
        isInside: (File) -> Boolean,
    ): String? {
        fun real(path: String): File? = runCatching { (if (path.startsWith("/")) File(path) else File(root, path)).canonicalFile }.getOrNull()
        if (HOME.containsMatchIn(code)) return "Worktree dışındaki home dizinine erişim yasak"
        if (WITH_PARENT.findAll(code).any { real(it.groupValues[1])?.let(isInside) != true }) return "Worktree dışına path traversal yasak"
        if (ROOT.containsMatchIn(code) || ROOT_IN_SHELL.containsMatchIn(code)) return "Worktree dışındaki / yoluna erişim yasak"
        val made = MAKES.findAll(code).map { it.groupValues[1] }
        val named = ABSOLUTE.findAll(code).map { it.value.trimEnd('.', '-') }.filter { File("/" + it.split('/')[1]).exists() }
        for (path in made + named) {
            if (path in WorktreeShellAllowlist.STREAMS) continue
            if (real(path)?.let(isInside) == false) return "Worktree dışındaki yola erişim yasak: $path${VpsLocalTools.sharedTmpHint(path)}"
        }
        return null
    }
}
