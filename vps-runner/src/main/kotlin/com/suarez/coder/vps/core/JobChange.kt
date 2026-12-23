package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsLocalTools
import java.io.File

/**
 * Tells what a job changed from what was there before it, whatever the worker did with git. The harness makes the
 * commits, but a worker that is asked to take something back or to solve a conflict may well commit, revert, reset, merge
 * or rebase by itself.
 */
internal class JobChange(
    root: File,
    private val baseBranch: String,
    /** The newest commit of the base branch that the harness fetched, blank when it did not. */
    private val fetchedBase: () -> String = { "" },
    private val git: (List<String>) -> TreeState.Result,
) {
    private val files = TreeState(root, git = git)

    /** HEAD as the harness left it. */
    private var head = ""

    /** Older than [head] when some of the job's work is in commits already, such as merged swarm branches. */
    private var from = ""

    /** The newest commit of the base branch that [head] has in it. */
    private var base: String? = null

    /** Where the repository's own base branch stood. A worker that checks that branch out moves it with every commit. */
    private var branchTip: String? = null

    /** What [start] said for the commits it saw last. */
    private var known: Pair<String, String>? = null

    /** The newest commit of the open pull request that the work goes into; blank when there is none. */
    var delivered = ""
        private set

    /**
     * What HEAD is now was there before the job, or was made by the harness. [earlier] names an older commit when some of the
     * job's work is in commits already, and [delivered] the newest commit of the open pull request.
     */
    fun begin(
        earlier: String = "",
        delivered: String = this.delivered,
    ) {
        head = commit(TreeState.HEAD).orEmpty()
        from = earlier.ifEmpty { head }
        branchTip = if (VpsLocalTools.isSafeBranch(baseBranch)) commit(baseBranch) else null
        base = baseIn(TreeState.HEAD)
        known = null
        this.delivered = delivered
    }

    /** The harness put the work on a newer base branch, or merged that branch into it. */
    fun moved() = begin(fork().orEmpty())

    /**
     * The commit that the worktree is compared with. Once the worker brings in a newer base branch, that is the newest commit
     * of that branch, so the work of others does not count as part of the change.
     */
    fun start(): String {
        val now = git(listOf("git", "rev-parse", "--revs-only", TreeState.HEAD, MERGE_HEAD))
        val commits = now.output.trim()
        if (now.exitCode != 0 || from.isEmpty()) return TreeState.HEAD
        if (commits == head) return from
        known?.let { (seen, start) -> if (seen == commits) return start }
        return (newerBase() ?: from).also { known = commits to it }
    }

    /**
     * Turns the commits that the worker made itself into an uncommitted change again, also when it moved back to an older
     * commit. So every check before the delivery sees all of the change. Commits that brought in a newer base branch stay.
     */
    fun takeIn() {
        val now = commit(TreeState.HEAD) ?: return
        val newer = newerBase()
        val stays = head.isEmpty() || now == head || newer != null || commit(MERGE_HEAD) != null
        val onBase = isOnBaseBranch()
        if (stays && !onBase) return
        // Written to HEAD itself, so no branch moves along.
        git(listOf("git", "update-ref", "--no-deref", TreeState.HEAD, if (stays) now else head))
        if (onBase) (newer ?: branchTip)?.let { git(listOf("git", "update-ref", "refs/heads/$baseBranch", it)) }
    }

    /** Takes back a merge or rebase that is only half done. The work stands as it was before it. */
    fun leaveNothingHalfDone() {
        if (commit(MERGE_HEAD) != null) git(listOf("git", "merge", "--abort"))
        if (files.isRebasing()) git(listOf("git", "rebase", "--abort"))
    }

    /** Puts HEAD back to where the harness left it, whatever the worker did since. */
    fun backToStart() {
        leaveNothingHalfDone()
        if (head.isNotEmpty()) git(listOf("git", "reset", "-q", head))
    }

    /** True when the open pull request does not have all of the work yet. */
    fun isUndelivered(): Boolean = commit(TreeState.HEAD) != delivered || files.changedFiles().isNotEmpty()

    /** True when all that the open pull request brings was taken back: with the files as they are it would change nothing any more. */
    fun isTakenBack(): Boolean {
        if (delivered.isEmpty() || files.changedSince(delivered).isEmpty()) return false
        val fork = fork() ?: return false
        val left = files.changedSince(fork)
        if (left.isEmpty()) return true
        // Files fetched from a base branch that has moved on differ from the old one, but bring nothing new to it.
        val newest = newest(baseTips()) ?: return false
        return newest != fork && files.changedSince(newest).none(left.toSet()::contains)
    }

    /** The commit where the work leaves the base branch, or null when git does not know that branch. */
    fun fork(): String? = baseIn(MERGE_HEAD) ?: baseIn(TreeState.HEAD)

    /** The newest commit of the base branch in the work, when the worker brought one in. */
    private fun newerBase(): String? {
        val before = base ?: return null
        val now = fork() ?: return null
        return now.takeIf { it != before && git(listOf("git", "merge-base", "--is-ancestor", before, it)).exitCode == 0 }
    }

    private fun baseIn(ref: String): String? {
        val target = commit(ref) ?: return null
        return newest(baseTips().mapNotNull { sha(git(listOf("git", "merge-base", it, target))) }.distinct())
    }

    /** The base branch as far as this repository knows it. Which name is the freshest depends on who fetched last, and how. */
    private fun baseTips(): List<String> {
        if (!VpsLocalTools.isSafeBranch(baseBranch)) return emptyList()
        val own = if (isOnBaseBranch()) branchTip.orEmpty() else baseBranch
        return listOf(fetchedBase(), fetchedInWorktree(), "origin/$baseBranch", own).filter { it.isNotEmpty() }.mapNotNull(::commit).distinct()
    }

    private fun isOnBaseBranch(): Boolean = git(listOf("git", "symbolic-ref", "-q", TreeState.HEAD)).output.trim() == "refs/heads/$baseBranch"

    private fun fetchedInWorktree(): String {
        val fetched = files.gitFile("FETCH_HEAD").takeIf { it.isFile } ?: return ""
        return fetched.useLines { lines -> lines.firstOrNull { "\tbranch '$baseBranch' of " in it } }?.substringBefore('\t').orEmpty()
    }

    /** The one of [commits] that the others lead to. */
    private fun newest(commits: List<String>): String? =
        if (commits.size < 2) commits.firstOrNull() else sha(git(listOf("git", "merge-base", "--independent") + commits))

    private fun commit(ref: String): String? = sha(git(listOf("git", "rev-parse", "-q", "--verify", "$ref^{commit}")))

    private fun sha(answer: TreeState.Result): String? = answer.output.lineSequence().firstOrNull()?.trim()?.takeIf { answer.exitCode == 0 && COMMIT.matches(it) }

    private companion object {
        /** Names the other side while a merge waits for its commit. */
        const val MERGE_HEAD = "MERGE_HEAD"
        val COMMIT = Regex("""[0-9a-f]{40,64}""")
    }
}
