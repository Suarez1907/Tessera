package com.suarez.coder.vps.resilience

import com.suarez.coder.vps.harness.HarnessFlagOverrides

/**
 * P27c: feeds worker tool calls to [RunShellLoopNudgePolicy] and injects its soft and urgent nudges into the tool
 * output the Worker model reads. Only enabled when `TESSERA_RUN_SHELL_LOOP_NUDGE` is on; see [createIfEnabled].
 *
 * The policy's HARD_STOP is deliberately ignored here. The existing `RunShellLoopGuard` keeps enforcing the 24-call
 * hard stop, so this class never aborts a job. Fail-open: an exception from the policy leaves the output unchanged.
 */
class RunShellLoopNudgeInjector internal constructor(
    private val policy: RunShellLoopNudgePolicy,
) {
    /** A nudge injected into a tool result. [streak] is the consecutive `run_shell` count at injection time. */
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
     * Observes one executed tool call. [isFileMutation] is true when the call wrote a file. Returns [output]
     * unchanged unless a soft or urgent nudge fires, in which case the nudge is appended after a blank line.
     */
    fun onToolResult(
        toolName: String,
        isFileMutation: Boolean,
        output: String,
    ): Outcome =
        runCatching {
            when (val action = policy.onToolCall(toolName, isFileMutation)) {
                is RunShellLoopNudgePolicy.Action.SOFT_NUDGE -> nudged(output, Nudge.Level.SOFT, action.message)
                is RunShellLoopNudgePolicy.Action.URGENT_NUDGE -> nudged(output, Nudge.Level.URGENT, action.message)
                is RunShellLoopNudgePolicy.Action.CONTINUE,
                is RunShellLoopNudgePolicy.Action.HARD_STOP,
                -> Outcome(output, null)
            }
        }.getOrElse { Outcome(output, null) }

    private fun nudged(
        output: String,
        level: Nudge.Level,
        message: String,
    ): Outcome =
        Outcome(
            modelOutput = "$output\n\n$message",
            nudge = Nudge(level, policy.currentStreak(), message),
        )

    companion object {
        const val ENV_FLAG = "TESSERA_RUN_SHELL_LOOP_NUDGE"

        /**
         * A fresh injector when the flag is on, null when it is off. Null means the caller takes no nudge code path at
         * all. Flag resolution goes through [overrides] first, then [envProvider], then defaults to off. Fail-open:
         * a failing lookup counts as off.
         */
        fun createIfEnabled(
            overrides: HarnessFlagOverrides = HarnessFlagOverrides.EMPTY,
            envProvider: (String) -> String? = System::getenv,
        ): RunShellLoopNudgeInjector? =
            if (isEnabled(overrides, envProvider)) {
                RunShellLoopNudgeInjector(RunShellLoopNudgePolicy())
            } else {
                null
            }

        /** True when [ENV_FLAG] is on. Defaults to off, and any lookup failure reads as off. */
        fun isEnabled(
            overrides: HarnessFlagOverrides = HarnessFlagOverrides.EMPTY,
            envProvider: (String) -> String? = System::getenv,
        ): Boolean = runCatching { overrides.isEnabled(ENV_FLAG, envProvider, defaultValue = false) }.getOrDefault(false)
    }
}
