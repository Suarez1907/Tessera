package com.suarez.coder.vps.core

/** One build or test run, judged by the exit code of the build itself and not of the pipe behind it. */
internal data class CheckRun(
    val command: String,
    val kind: BuildCommands.Kind,
    val passed: Boolean,
    /** [WorkState.editSeq] at the time of the run: a later edit makes the result stale. */
    val editSeq: Int,
    /** Failing test names or compiler error lines; empty when the check passed. */
    val failures: List<String> = emptyList(),
    /** Test classes without a failure in this run, as `:core:test PriceTest`. A run that failed has them too. */
    val passedClasses: Set<String> = emptySet(),
)

/** What the job has changed and checked so far. Layers read it; the toolbox writes it. */
internal class WorkState {
    /** Grows with every change of the worktree. */
    var editSeq = 0
        private set

    /** Grows with every look at something outside the repository: a search, a page, what a command got from a site. */
    var siteLooks = 0
    val editedFiles: MutableSet<String> = linkedSetOf()
    private val runs = ArrayList<CheckRun>()
    private var treeFingerprint: String? = null

    val checks: List<CheckRun> get() = runs
    val lastCheck: CheckRun? get() = runs.lastOrNull()

    /** True when the newest check passed and no file changed after it. */
    val green: Boolean get() = lastCheck?.let { it.passed && it.editSeq == editSeq } == true

    /** Checks that passed on exactly the current files. */
    val passedNow: List<CheckRun> get() = runs.filter { it.passed && it.editSeq == editSeq }

    /** Test classes that passed on exactly the current files, see [CheckRun.passedClasses]. */
    val passedClassesNow: Set<String> get() = runs.filter { it.editSeq == editSeq }.flatMapTo(HashSet()) { it.passedClasses }

    fun recordEdit(
        path: String,
        fingerprint: String,
    ) {
        editedFiles += path
        editSeq++
        treeFingerprint = fingerprint
    }

    /** Notes a change made through the shell. Returns true when the worktree differs from the last known state. */
    fun syncTree(fingerprint: String): Boolean {
        val before = treeFingerprint
        treeFingerprint = fingerprint
        if (before == null || before == fingerprint) return false
        editSeq++
        return true
    }

    fun recordCheck(run: CheckRun) {
        runs += run
    }

    /** How many of the newest checks in a row failed with the same failures as the newest one. */
    fun sameFailureStreak(): Int {
        val last = lastCheck ?: return 0
        if (last.passed || last.failures.isEmpty()) return 0
        return runs.reversed().takeWhile { !it.passed && it.failures == last.failures }.map { it.editSeq }.distinct().size
    }
}
