package com.suarez.coder.vps.conversation

import com.suarez.coder.vps.VpsLocalTools
import com.suarez.coder.vps.core.TreeState

/** Finds the code of a chat as it was at an earlier point, and puts the branch of its pull request back to it. */
internal class EarlierCode(
    private val git: (List<String>) -> TreeState.Result,
) {
    sealed interface Result {
        /** The files are those of that point already. */
        data object Unchanged : Result

        /** HEAD is a new commit that takes back what the ones with these [titles] did. */
        class TakenBack(
            val titles: List<String>,
        ) : Result

        class Impossible(
            val reason: Reason,
        ) : Result
    }

    enum class Reason { OTHERS_WORK, CONFLICT, LOST }

    /** A change that is not on GitHub: the files as a [tree], and the commit they were changed [from]. */
    class Work(
        val from: String,
        val tree: String,
    )

    private class Commit(
        val sha: String,
        val authoredAt: String,
        val author: String,
        val committer: String,
        val title: String,
    ) {
        /** A rebase gives a commit another id, but it keeps these. */
        val lasting = authoredAt to title
        val isOurs = author == VpsLocalTools.COMMITTER_EMAIL && committer == VpsLocalTools.COMMITTER_EMAIL
    }

    fun has(commit: String): Boolean = run("git", "cat-file", "-e", "$commit^{commit}") != null

    /**
     * Adds a commit to the branch in the worktree that puts its files back to those of [then]. History stays as it is, so
     * nothing is lost and nobody's copy of the branch breaks. What the branch got from the base branch since stays too:
     * [fork] is the newest commit of that in it. The worktree must have no uncommitted change.
     */
    fun takeBackTo(
        then: String,
        fork: String,
    ): Result {
        val before = commitsIn(then, fork) ?: return Result.Impossible(Reason.LOST)
        val known = before.mapTo(HashSet()) { it.lasting }
        val later = commitsIn(TreeState.HEAD, fork).orEmpty().filter { it.lasting !in known }
        // Only what this chat did is taken back without asking.
        if (later.any { !it.isOurs }) return Result.Impossible(Reason.OTHERS_WORK)
        val merged = git(listOf("git", "merge-tree", "--write-tree", then, fork))
        val tree = merged.output.lineSequence().first().trim()
        if (merged.exitCode != 0) return Result.Impossible(if (merged.exitCode == 1) Reason.CONFLICT else Reason.LOST)
        if (tree == treeOf(TreeState.HEAD)) return Result.Unchanged
        val changes = later.filter { it.title != TITLE }
        val message = (listOf(TITLE, "") + changes.map { "- ${it.sha.take(SHORT_SHA)} ${it.title}" }).joinToString("\n").trim()
        val commit = commit(tree, parent = TreeState.HEAD, message)
        if (commit == null || run("git", "reset", "-q", "--hard", commit) == null) return Result.Impossible(Reason.LOST)
        return Result.TakenBack(changes.map { it.title })
    }

    /** All that the chat had changed by [then], delivered or not. Null when that was nothing. */
    fun workBy(then: Standing): Work? {
        val from = run("git", "merge-base", TreeState.HEAD, then.head)?.trim() ?: return null
        val tree = then.unfinished.ifBlank { treeOf(then.head) }
        return if (tree.isEmpty() || tree == treeOf(from)) null else Work(from, tree)
    }

    /** Stores a commit without moving any branch to it. */
    fun commit(
        tree: String,
        parent: String,
        message: String,
    ): String? = run(*(listOf("git") + VpsLocalTools.GIT_IDENTITY + listOf("commit-tree", tree, "-p", parent, "-m", message)).toTypedArray())?.trim()

    /** The commits in [ref] that the base branch does not have, newest first. Null when git does not know [ref]. */
    private fun commitsIn(
        ref: String,
        fork: String,
    ): List<Commit>? =
        run("git", "log", "--no-merges", "--format=%H%x09%at%x09%ae%x09%ce%x09%s", ref, "^$fork")
            ?.lines()
            ?.map { it.split('\t', limit = 5) }
            ?.filter { it.size == 5 }
            ?.map { (sha, authoredAt, author, committer, title) -> Commit(sha, authoredAt, author, committer, title) }

    private fun treeOf(commit: String): String = run("git", "rev-parse", "-q", "--verify", "$commit^{tree}")?.trim().orEmpty()

    private fun run(vararg args: String): String? = git(args.toList()).takeIf { it.exitCode == 0 }?.output

    private companion object {
        const val TITLE = "Sohbet geri sarıldı: sonraki değişiklikler geri alındı"
        const val SHORT_SHA = 9
    }
}
