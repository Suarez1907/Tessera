package com.suarez.coder.vps

import com.suarez.coder.vps.core.ConflictMarks
import com.suarez.coder.vps.core.Downloads
import com.suarez.coder.vps.core.TreeState
import java.io.File

/**
 * Merges the base branch into work that conflicts with it. The conflicts stay in the files, between git's own marks, so
 * the worker sees both sides and solves them like any other edit. The commits are made here.
 */
internal class BaseMerge(
    private val root: File,
    private val git: (List<String>) -> VpsLocalTools.CommandResult,
    /** See [TreeState.wanted]. */
    private val wanted: (String) -> Boolean = { false },
) {
    /** Without [conflicts] the merge is done, unless git [refused] it. */
    class Start(
        val conflicts: List<String>,
        val refused: Boolean,
        val output: String,
    )

    /** True while a merge waits for its commit. */
    fun isUnderWay(): Boolean = TreeState(root, git = ::ask).gitFile(MERGE_HEAD).isFile

    /** Files with a conflict that nobody has solved yet. */
    fun open(): List<String> = ConflictMarks.filesIn(root, listOf(TreeState.HEAD, MERGE_HEAD), ::ask)

    /** Files that both HEAD and [commit] changed in ways that do not fit together. Nothing is merged for it. */
    fun conflictsWith(commit: String): List<String> {
        val trial = run("merge-tree", "--write-tree", "--name-only", "--no-messages", "-z", TreeState.HEAD, commit)
        // The first entry is the merged tree. An older git does not know the command and ends with another code.
        return if (trial.exitCode == 1) trial.output.split('\u0000').drop(1).filter { it.isNotBlank() }.distinct() else emptyList()
    }

    fun start(
        commit: String,
        branch: String,
    ): Start {
        val merge = asTessera("-c", "merge.conflictStyle=diff3", "merge", "--no-ff", "--no-verify", "-m", "Merge branch '$branch'", commit)
        if (merge.exitCode == 0) return Start(emptyList(), refused = false, merge.output)
        val conflicts = run("diff", "--name-only", "--diff-filter=U", "-z").output.split('\u0000').filter { it.isNotBlank() }.distinct()
        if (conflicts.isEmpty()) abort()
        return Start(conflicts, refused = conflicts.isEmpty(), merge.output)
    }

    /** Ends the merge with its commit and everything that the worker changed meanwhile. */
    fun conclude(): Boolean {
        run("add", "-u")
        val added =
            run("ls-files", "--others", "--exclude-standard", "-z").output.split('\u0000').filter {
                it.isNotEmpty() && !VpsLocalTools.isExcludedToolOrCachePath(it) && !PrHygiene.shouldExcludeFromStaging(it)
            }.let { new -> Downloads.among(root, new, wanted).let { found -> new.filterNot { path -> found.any { it.holds(path) } } } }
        if (added.isNotEmpty()) git(listOf("git", "add", "--") + added)
        return asTessera("commit", "-q", "--no-verify", "--no-edit").exitCode == 0
    }

    /** Gives the merge up. The work stands as it was before it. */
    fun abort() {
        run("merge", "--abort")
    }

    private fun ask(command: List<String>): TreeState.Result = git(command).let { TreeState.Result(it.exitCode, it.output) }

    private fun run(vararg args: String): VpsLocalTools.CommandResult = git(listOf("git") + args)

    private fun asTessera(vararg args: String): VpsLocalTools.CommandResult = git(listOf("git") + VpsLocalTools.GIT_IDENTITY + args)

    private companion object {
        const val MERGE_HEAD = "MERGE_HEAD"
    }
}
