package com.suarez.coder.vps.core

import java.io.File

/**
 * Reads and restores the worktree through git without touching the repository's own index. Runner and build leftovers
 * (`.tessera/`, `.gradle/`, `.kotlin/`, build output) never count as a change.
 */
internal class TreeState(
    private val root: File,
    /** The commit that a change is measured against. */
    private val base: () -> String = { HEAD },
    private val git: (List<String>) -> Result,
) {
    data class Result(
        val exitCode: Int,
        val output: String,
    )

    /** Files that differ from [base], new and deleted ones included, sorted. */
    fun changedFiles(): List<String> = changedSince(base())

    /** Files that differ from those of [commit], new and deleted ones included, sorted. */
    fun changedSince(commit: String): List<String> =
        (listed("git", "diff", "--name-only", "-z", "--no-renames", commit, "--") + listed("git", "ls-files", "--others", "--exclude-standard", "-z"))
            .filterNot(::isLeftover)
            .distinct()
            .sorted()

    /** Files that got git's marks of a conflict since [base] and still have them. */
    fun conflicted(): List<String> = ConflictMarks.filesIn(root, listOf(base()), git)

    /** True while a `git rebase` waits to go on. */
    fun isRebasing(): Boolean = gitFile("rebase-merge").isDirectory || gitFile("rebase-apply").isDirectory

    /** Where git keeps [name] for this worktree. */
    fun gitFile(name: String): File = File(git(listOf("git", "rev-parse", "--git-path", name)).output.trim()).let { if (it.isAbsolute) it else File(root, it.path) }

    /** Every file of the worktree that git does not ignore, sorted. */
    fun files(): List<String> = listed("git", "ls-files", "-z", "--cached", "--others", "--exclude-standard").filter { File(root, it).isFile }.distinct().sorted()

    /** A value that changes whenever a file of the worktree changes. */
    fun fingerprint(): String {
        val paths = changedFiles()
        val sb = StringBuilder()
        for (path in paths) {
            val f = File(root, path)
            sb.append(path).append(':').append(f.length()).append(':').append(f.lastModified()).append('|')
        }
        return "${paths.size}:${sb.toString().hashCode()}"
    }

    private fun listed(vararg command: String): List<String> =
        git(command.toList()).let { found -> if (found.exitCode == 0) found.output.split('\u0000').filter { it.isNotEmpty() } else emptyList() }

    /** Stores the current files as a git tree and returns its id, or null when git cannot. */
    fun snapshot(): String? {
        val index = temporaryIndex() ?: return null
        val env = listOf("env", "GIT_INDEX_FILE=${index.path}")
        val add = git(env + listOf("git", "add", "-A", "--", ".") + LEFTOVERS.map { ":(exclude,glob)**/$it/**" })
        if (add.exitCode != 0) return null
        val tree = git(env + listOf("git", "write-tree"))
        return tree.output.trim().takeIf { tree.exitCode == 0 && TREE_ID.matches(it) }
    }

    /** Puts the files of [tree] back and removes files that were added after it. Returns the paths it changed. */
    fun restore(tree: String): List<String>? {
        require(TREE_ID.matches(tree)) { "not a tree id" }
        val now = snapshot() ?: return null
        val diff = git(listOf("git", "diff", "--name-status", "-z", "--no-renames", now, tree))
        if (diff.exitCode != 0) return null
        val fields = diff.output.split('\u0000').filter { it.isNotEmpty() }
        val deleted = ArrayList<String>()
        val written = ArrayList<String>()
        for (k in 0 until fields.size - 1 step 2) if (fields[k] == "D") deleted += fields[k + 1] else written += fields[k + 1]
        if (written.isNotEmpty()) {
            val index = temporaryIndex() ?: return null
            val checkout = git(listOf("env", "GIT_INDEX_FILE=${index.path}", "git", "checkout", tree, "--") + written)
            if (checkout.exitCode != 0) return null
        }
        deleted.forEach { File(root, it).delete() }
        return written + deleted
    }

    /** A copy of the repository's index, so git only has to hash the files that changed. */
    private fun temporaryIndex(): File? {
        val path = git(listOf("git", "rev-parse", "--git-path", "index"))
        if (path.exitCode != 0) return null
        val source = File(path.output.trim()).let { if (it.isAbsolute) it else File(root, it.path) }
        val target = File(root.canonicalFile, "$LOG_DIR/snapshot.index")
        target.parentFile.mkdirs()
        if (source.isFile) source.copyTo(target, overwrite = true) else target.delete()
        // Git reads a file again when it may have changed in the second in which the index was written. A younger copy would hide such a change.
        target.setLastModified(source.lastModified())
        return target
    }

    companion object {
        const val HEAD = "HEAD"

        /** Per-worktree scratch directory of the runner; never committed. */
        const val LOG_DIR = ".tessera/tmp"
        private val TREE_ID = Regex("""[0-9a-f]{40,64}""")
        private val LEFTOVERS = listOf(".tessera", ".gradle", ".kotlin")
        private val OUTPUT_DIRS = setOf("build", "node_modules", "target")

        /** Build output counts as a leftover only outside `src/`, because a source package may be called `build` too. */
        fun isLeftover(path: String): Boolean {
            val folders = path.split('/').dropLast(1)
            return folders.any { it in LEFTOVERS } || folders.takeWhile { it != "src" }.any { it in OUTPUT_DIRS }
        }
    }
}
