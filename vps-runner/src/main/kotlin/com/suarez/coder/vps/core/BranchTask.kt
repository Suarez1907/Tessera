package com.suarez.coder.vps.core

import com.suarez.coder.swarm.SwarmDagPlan
import com.suarez.coder.vps.VpsParallelSwarmRunner

/** What one branch of a split job gets to read, and what its work is checked against. */
internal object BranchTask {
    private const val MAX_FILE_LIST_CHARS = 4_000

    /** The whole task word for word, because the plan may have dropped a detail of it, and which part of it is the branch's own. */
    fun task(branch: VpsParallelSwarmRunner.SubWorkerContext): String =
        buildString {
            appendLine(branch.spec.prompt.trim())
            appendLine()
            appendLine("[harness] This job is split. Other workers write the other parts at the same time, each in a worktree of its own, and the parts are merged when they are done.")
            appendLine("Your part is \"${branch.subtask.title}\":")
            appendLine(branch.subtask.instructions.trim())
            appendLine()
            append("Change only ${branch.subtask.ownedPaths.joinToString(", ")}. Files of the other parts are missing here because others are writing them: do not write them, and no stand-in for them.")
        }

    /** What helps with [task] but is no part of it. */
    fun context(branch: VpsParallelSwarmRunner.SubWorkerContext): String =
        listOf(
            block("What the parts have agreed on", branch.sharedInterfaceContract),
            block("Files of the repository", branch.sharedContext.take(MAX_FILE_LIST_CHARS)),
            block("Your files as they are now", branch.ownedFileContents),
            if (branch.subtask.verifyCommand.isBlank()) "" else "Check your part with: ${branch.subtask.verifyCommand}",
        ).filter { it.isNotEmpty() }.joinToString("\n\n")

    fun contract(branch: VpsParallelSwarmRunner.SubWorkerContext): TaskContract =
        TaskContract.extract(branch.spec.prompt).within(TaskContract.extract(branch.subtask.instructions).assertions) { path ->
            SwarmDagPlan.ownedPathViolations(listOf(path), branch.subtask).isEmpty()
        }

    /** For the conversation that finishes the job. [branches] says what each of them did. */
    fun afterMerge(branches: String): String =
        "[harness] This job was split, and the parts are merged into your worktree. The worker that wrote a part has tested it. " +
            "Do not go through finished parts again: look only at what joins them and at what is left open below, run the tests of all parts in one command and call finish.\n\n$branches"

    private fun block(
        title: String,
        text: String,
    ): String = if (text.isBlank()) "" else "$title:\n${text.trim()}"
}
