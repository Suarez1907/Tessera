package com.suarez.coder.vps

/**
 * Models write `> /tmp/run.log` by habit, and the shared folder is closed to jobs. Refusing that costs a turn for nothing:
 * the file may as well lie in the job's own temporary folder, where the next command with `/tmp/run.log` finds it again.
 */
internal object SharedTmp {
    private val WORD = Regex("""(?:/var)?/tmp(?=[/\s;|&)]|$)""")
    private val HEREDOC = Regex("""(?<!<)<<(?!<)-?\s*(['"]?)([A-Za-z_][A-Za-z0-9_]*)\1""")

    /** [command] with [own] in place of the shared folder. Quoted text and heredocs stay as they are, because they may be meant for a file. */
    fun moved(
        command: String,
        own: String,
    ): String {
        val out = StringBuilder()
        var quote = ' '
        var terminator: String? = null
        for ((n, line) in command.split('\n').withIndex()) {
            if (n > 0) out.append('\n')
            if (terminator != null) {
                out.append(line)
                if (line.trim() == terminator) terminator = null
                continue
            }
            if (quote == ' ') terminator = HEREDOC.find(line)?.groupValues?.get(2)
            var at = 0
            while (at < line.length) {
                val c = line[at]
                val word = if (quote == ' ' && (at == 0 || line[at - 1] in BEFORE)) WORD.matchAt(line, at) else null
                if (word != null) {
                    out.append(own)
                    at = word.range.last + 1
                    continue
                }
                when {
                    c == '\\' && quote != '\'' && at + 1 < line.length -> out.append(line[at++])
                    quote == ' ' && (c == '"' || c == '\'') -> quote = c
                    c == quote -> quote = ' '
                }
                out.append(line[at++])
            }
        }
        return out.toString()
    }

    /** The same for a path that stands alone. */
    fun movedPath(
        path: String,
        own: String,
    ): String = WORD.matchAt(path, 0)?.let { own + path.substring(it.range.last + 1) } ?: path

    private const val BEFORE = " \t><=;(|&"
}
