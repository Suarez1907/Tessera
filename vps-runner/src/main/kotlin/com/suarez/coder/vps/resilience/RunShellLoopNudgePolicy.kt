package com.suarez.coder.vps.resilience

/**
 * P27b — RunShellLoopNudgePolicy.
 *
 * Stateful tracker that nudges cheap models away from the 24-call `run_shell`
 * loop-breaker HARD_STOP by escalating soft nudges before the hard stop.
 *
 * Strictly fail-open: never throws on blank/weird tool names.
 */
class RunShellLoopNudgePolicy(
    val softNudgeThreshold: Int = 10,
    val urgentNudgeThreshold: Int = 18,
    val hardStopThreshold: Int = 24,
) {
    /** Action returned by [onToolCall] for the caller to surface or enforce. */
    sealed class Action {
        object CONTINUE : Action()

        data class SOFT_NUDGE(
            val message: String,
        ) : Action()

        data class URGENT_NUDGE(
            val message: String,
        ) : Action()

        data class HARD_STOP(
            val message: String,
        ) : Action()
    }

    private var streak: Int = 0

    /** Current consecutive `run_shell` streak without a file mutation. */
    fun currentStreak(): Int = streak

    /** Reset the consecutive `run_shell` streak to zero. */
    fun reset() {
        streak = 0
    }

    /**
     * Observe a tool call and return the escalation [Action].
     *
     * - Any file mutation (`write_file`, `patch_file`, `edit_file`, `apply_patch`,
     *   or `isFileMutation = true`) resets the streak to 0 and returns CONTINUE.
     * - Consecutive `run_shell` calls without mutation escalate:
     *   SOFT_NUDGE at [softNudgeThreshold], URGENT_NUDGE at [urgentNudgeThreshold],
     *   HARD_STOP at [hardStopThreshold].
     * - Non-shell, non-mutation tools leave the streak untouched and return CONTINUE.
     */
    fun onToolCall(
        toolName: String,
        isFileMutation: Boolean = false,
    ): Action {
        val name =
            try {
                toolName?.trim()?.lowercase().orEmpty()
            } catch (_: Throwable) {
                ""
            }

        if (isFileMutation || name in MUTATION_TOOLS) {
            reset()
            return Action.CONTINUE
        }

        if (name != SHELL_TOOL) {
            return Action.CONTINUE
        }

        streak += 1
        return when {
            streak >= hardStopThreshold -> {
                Action.HARD_STOP(
                    "HARD_STOP: $streak consecutive run_shell calls without any file mutation " +
                        "(limit $hardStopThreshold). Stop exploring and write the code now with " +
                        "write_file/patch_file, then verify with a single targeted test run.",
                )
            }

            streak >= urgentNudgeThreshold -> {
                Action.URGENT_NUDGE(
                    "URGENT NUDGE: $streak consecutive run_shell calls without any file mutation. " +
                        "Hard stop is imminent at $hardStopThreshold calls. Immediately write your " +
                        "code with write_file/patch_file instead of running more shell commands.",
                )
            }

            streak >= softNudgeThreshold -> {
                Action.SOFT_NUDGE(
                    "SOFT NUDGE: $streak consecutive run_shell calls without any file mutation. " +
                        "Consider using read_file/write_file/patch_file directly instead of shell " +
                        "exploration; you have $urgentNudgeThreshold calls before an urgent warning " +
                        "and $hardStopThreshold before a hard stop.",
                )
            }

            else -> {
                Action.CONTINUE
            }
        }
    }

    companion object {
        private const val SHELL_TOOL = "run_shell"
        private val MUTATION_TOOLS = setOf("write_file", "patch_file", "edit_file", "apply_patch")
    }
}
