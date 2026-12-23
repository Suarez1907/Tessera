package com.suarez.coder.vps.core

/**
 * Text search over the files of the worktree that git does not ignore. ripgrep does the work. Where it is not installed,
 * `git grep` answers in the same form, so a job never depends on it.
 */
internal class SourceSearch(
    private val ripgrep: Boolean,
    /** Runs a read-only command in the worktree. */
    private val run: (List<String>) -> TreeState.Result,
) {
    data class Query(
        val pattern: String,
        /** A file or directory relative to the worktree. */
        val path: String = ".",
        val glob: String = "",
        val contextLines: Int = 0,
        val literal: Boolean = false,
    )

    /**
     * Matches as `line:text` under the name of their file, with a blank line between files. The exit code is 0 with
     * matches, 1 without any and higher for an error, such as a pattern that is no valid regex.
     */
    fun lines(query: Query): TreeState.Result {
        if (ripgrep) {
            val options =
                listOf("--line-number", "--heading", "--with-filename", "--max-columns", "$MAX_COLUMNS", "--max-columns-preview", "--max-count", "$MAX_PER_FILE") +
                    if (query.contextLines > 0) listOf("-C", "${query.contextLines}") else emptyList()
            val found = rg(query, options)
            return found.copy(output = found.output.replace(CURRENT_DIR, "").trim())
        }
        val options = listOf("--line-number", "--heading", "--break") + if (query.contextLines > 0) listOf("-C", "${query.contextLines}") else emptyList()
        val found = gitGrep(query, options)
        return found.copy(output = if (found.exitCode == 0) limited(found.output.trim()) else found.output.trim())
    }

    /** Files that match when upper and lower case count as the same. */
    fun filesIgnoringCase(query: Query): List<String> {
        val options = listOf("--ignore-case", "--files-with-matches")
        val found = if (ripgrep) rg(query, options) else gitGrep(query, options)
        return if (found.exitCode == 0) found.output.lines().map { it.removePrefix("./") }.filter { it.isNotBlank() }.sorted() else emptyList()
    }

    private fun rg(
        query: Query,
        options: List<String>,
    ): TreeState.Result {
        val filter = if (query.glob.isEmpty()) emptyList() else listOf("--glob", query.glob)
        val kind = if (query.literal) listOf("--fixed-strings") else emptyList()
        return run(listOf("rg", "--color=never", "--sort", "path") + options + kind + filter + listOf("-e", query.pattern, "--", query.path))
    }

    private fun gitGrep(
        query: Query,
        options: List<String>,
    ): TreeState.Result {
        fun search(syntax: String) = run(listOf("git", "grep", "--untracked", "--no-color", "-I", syntax) + options + listOf("-e", query.pattern, "--") + pathspecs(query))
        if (query.literal) return search("--fixed-strings")
        val found = search("--perl-regexp")
        // Some builds of git come without Perl's regex.
        return if (found.exitCode > 1 && found.output.contains("USE_LIBPCRE")) search("--extended-regexp") else found
    }

    /** ripgrep's `--glob` in git's words. */
    private fun pathspecs(query: Query): List<String> {
        if (query.glob.isEmpty()) return listOf(query.path)
        val excluded = query.glob.startsWith("!")
        val magic = if (excluded) ":(exclude,glob)" else ":(glob)"
        val base = if (query.path == ".") "" else "${query.path}/"
        val specs = expandBraces(query.glob.removePrefix("!").removePrefix("/")).map { magic + base + if ('/' in it) it else "**/$it" }
        return if (excluded) listOf(query.path) + specs else specs
    }

    private fun expandBraces(glob: String): List<String> {
        val braces = BRACES.find(glob) ?: return listOf(glob)
        return braces.groupValues[1].split(',').flatMap { expandBraces(glob.replaceRange(braces.range, it)) }
    }

    private fun limited(output: String): String =
        output.split("\n\n").joinToString("\n\n") { file ->
            file.lines().take(MAX_PER_FILE + 1).joinToString("\n") { if (it.length > MAX_COLUMNS) it.take(MAX_COLUMNS) + " [... omitted end of long line]" else it }
        }

    companion object {
        private const val MAX_PER_FILE = 60
        private const val MAX_COLUMNS = 300
        private val CURRENT_DIR = Regex("""(?m)^\./""")
        private val BRACES = Regex("""\{([^{}]*)}""")
    }
}
