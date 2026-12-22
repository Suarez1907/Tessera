package com.suarez.coder.vps

import java.io.File

/**
 * Adds patterns to a repository's `info/exclude`: the ignore file that is never committed and that all worktrees of a
 * repository share. Works on the files directly, so it costs no git process and can run before every command.
 */
internal object GitExclude {
    /** Returns false when [worktree] is not a git worktree or the file cannot be written. */
    fun add(
        worktree: File,
        pattern: String,
    ): Boolean =
        runCatching {
            val file = File(commonGitDir(worktree) ?: return false, "info/exclude")
            val text = if (file.isFile) file.readText() else ""
            if (text.lineSequence().none { it.trim() == pattern }) {
                file.parentFile.mkdirs()
                file.appendText((if (text.isEmpty() || text.endsWith("\n")) "" else "\n") + pattern + "\n")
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
