package com.suarez.coder.vps.resilience

/**
 * Appends the soft and urgent `run_shell` nudges from [RunShellLoopNudgePolicy] to the tool output the Worker reads.
 *
 * The counts come from RunShellLoopGuard, which does not count build and test runs, so the nudge follows the same
 * rule. The guard enforces the hard stop; this class never aborts a job. Fail-open: an exception from the policy
 * leaves the output unchanged.
 */
class RunShellLoopNudgeInjector internal constructor(
    private val policy: RunShellLoopNudgePolicy,
) {
    /** A nudge injected into a tool result. [streak] is the guard's consecutive `run_shell` count at injection time. */
    data class Nudge(
        val level: Level,
        val streak: Int,
        val message: String,
    ) {
        enum class Level { SOFT, URGENT }
    }

    /** [modelOutput] is the text the Worker receives; [nudge] is non-null only when a nudge was appended to it. */
    data class Outcome(
        val modelOutput: String,
        val nudge: Nudge?,
    )

    /**
     * [guardCount] is RunShellLoopGuard.consecutiveShellCalls after this tool call. Returns [output] unchanged unless a
     * level is reached for the first time in the current streak; then the nudge is appended after a blank line.
     */
    fun onToolResult(
        guardCount: Int,
        output: String,
    ): Outcome =
        runCatching {
            when (val action = policy.onGuardCount(guardCount)) {
                is RunShellLoopNudgePolicy.Action.SOFT_NUDGE -> nudged(output, Nudge.Level.SOFT, guardCount, action.message)
                is RunShellLoopNudgePolicy.Action.URGENT_NUDGE -> nudged(output, Nudge.Level.URGENT, guardCount, action.message)
                is RunShellLoopNudgePolicy.Action.CONTINUE -> Outcome(output, null)
            }
        }.getOrElse { Outcome(output, null) }

    private fun nudged(
        output: String,
        level: Nudge.Level,
        streak: Int,
        message: String,
    ): Outcome = Outcome(modelOutput = "$output\n\n$message", nudge = Nudge(level, streak, message))
}
