package com.suarez.coder.vps

import java.io.File

/**
 * Adds patterns to a repository's `info/exclude`: the ignore file that is never committed and that all worktrees of a
 * repository share. Works on the files directly, so it costs no git process and can run before every command.
 */
internal object GitExclude {
    /** What build and test tools leave in a repository that has no `.gitignore` for it. No name here is ever a source file. */
    val GENERATED =
        listOf(
            "__pycache__/", "*.pyc", ".pytest_cache/", ".mypy_cache/", ".ruff_cache/", ".tox/", ".venv/", "*.egg-info/", ".coverage",
            "node_modules/", ".next/", ".turbo/", ".parcel-cache/", ".nyc_output/", ".gradle/", ".gradle-home/", ".kotlin/", ".DS_Store",
            // What a browser tool and programs with HOME in the worktree write.
            ".playwright-mcp/", ".local/state/", ".local/share/",
        )

    /** Returns false when [worktree] is not a git worktree or the file cannot be written. */
    fun add(
        worktree: File,
        patterns: List<String>,
    ): Boolean =
        runCatching {
            val file = File(commonGitDir(worktree) ?: return false, "info/exclude")
            val text = if (file.isFile) file.readText() else ""
            val missing = patterns - text.lineSequence().map { it.trim() }.toSet()
            if (missing.isNotEmpty()) {
                file.parentFile.mkdirs()
                file.appendText((if (text.isEmpty() || text.endsWith("\n")) "" else "\n") + missing.joinToString("") { "$it\n" })
            }
            true
        }.getOrDefault(false)

    /** `.git` is a directory in a clone, and a file that points to the clone's directory in a linked worktree. */
    private fun commonGitDir(worktree: File): File? {
        val dot = File(worktree, ".git")
        if (dot.isDirectory) return dot
        if (!dot.isFile) return null
        val gitDir = under(worktree, dot.readText().trim().removePrefix("gitdir:").trim())
        val common = File(gitDir, "commondir")
        return if (common.isFile) under(gitDir, common.readText().trim()) else gitDir
    }

    private fun under(
        base: File,
        path: String,
    ): File = File(path).let { if (it.isAbsolute) it else File(base, path) }
}
