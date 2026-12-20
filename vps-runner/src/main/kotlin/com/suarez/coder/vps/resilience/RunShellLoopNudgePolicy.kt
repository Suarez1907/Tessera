package com.suarez.coder.vps.resilience

/**
 * Soft and urgent nudges for the `run_shell` loop, keyed to the consecutive count kept by RunShellLoopGuard.
 *
 * The caller passes the guard's count after every tool call. Each level fires once per streak, on the call that
 * first reaches it. A count lower than the previous one means the guard reset (a file edit or other progress), so the
 * next streak starts fresh. The hard stop is enforced by the guard; this policy only names that limit in its text.
 *
 * Strictly fail-open: never throws.
 */
class RunShellLoopNudgePolicy(
    val softNudgeThreshold: Int = DEFAULT_SOFT_NUDGE_THRESHOLD,
    val hardStopThreshold: Int = DEFAULT_HARD_STOP_THRESHOLD,
) {
    /** Halfway between the soft nudge and the hard stop. */
    val urgentNudgeThreshold: Int = softNudgeThreshold + (hardStopThreshold - softNudgeThreshold) / 2

    /** Action returned by [onGuardCount] for the caller to surface. */
    sealed class Action {
        object CONTINUE : Action()

        data class SOFT_NUDGE(
            val message: String,
        ) : Action()

        data class URGENT_NUDGE(
            val message: String,
        ) : Action()
    }

    private var lastCount = 0
    private var highestLevelFired = NO_LEVEL

    /**
     * Observes the guard's consecutive `run_shell` count after a tool call and returns the nudge for it, if any.
     * SOFT_NUDGE is returned on the first call at [softNudgeThreshold], URGENT_NUDGE on the first call at
     * [urgentNudgeThreshold]. Every other call returns CONTINUE.
     */
    fun onGuardCount(count: Int): Action {
        if (count < lastCount) highestLevelFired = NO_LEVEL
        lastCount = count
        val level =
            when {
                count >= urgentNudgeThreshold -> URGENT_LEVEL
                count >= softNudgeThreshold -> SOFT_LEVEL
                else -> NO_LEVEL
            }
        if (level == NO_LEVEL || level <= highestLevelFired) return Action.CONTINUE
        highestLevelFired = level
        return if (level == URGENT_LEVEL) {
            Action.URGENT_NUDGE(
                "URGENT NUDGE: $count consecutive run_shell calls without a file edit. The run is stopped at " +
                    "$hardStopThreshold counted calls. Write the code now with write_file/patch_file instead of " +
                    "running more shell commands. Build and test commands are not counted.",
            )
        } else {
            Action.SOFT_NUDGE(
                "SOFT NUDGE: $count consecutive run_shell calls without a file edit. Prefer read_file/write_file/" +
                    "patch_file over shell exploration. An urgent warning comes at $urgentNudgeThreshold calls, and " +
                    "the run is stopped at $hardStopThreshold counted calls. Build and test commands are not counted.",
            )
        }
    }

    companion object {
        const val DEFAULT_SOFT_NUDGE_THRESHOLD = 12
        const val DEFAULT_HARD_STOP_THRESHOLD = 24
        private const val NO_LEVEL = 0
        private const val SOFT_LEVEL = 1
        private const val URGENT_LEVEL = 2
    }
}
