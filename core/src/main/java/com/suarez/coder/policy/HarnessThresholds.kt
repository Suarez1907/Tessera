package com.suarez.coder.policy

import org.json.JSONObject

/**
 * One policy for the harness's numeric thresholds (engel raporu D9).
 *
 * Every field defaults to the value the harness used before this policy existed, so `HarnessThresholds.DEFAULT`
 * changes no behaviour. Evolution tunes a run by sending a flat JSON object of the same field names through the
 * `TESSERA_HARNESS_THRESHOLDS` env var; [fromJson] is the only parser and it never throws.
 *
 * Field ranges (min..max) are enforced by [fromJson]; a value outside its range falls back to the default.
 */
data class HarnessThresholds(
    /** Consecutive local verifier failures before a defect is escalated to the architect (SemanticWheelBus). */
    val semanticChordThreshold: Int = 2,
    /** Worker self-repair rounds for a recoverable obstacle (AutoRecoveryPolicy). */
    val autoRecoveryWorkerRounds: Int = 2,
    /** Architect escalation rounds after the worker gives up (AutoRecoveryPolicy). */
    val autoRecoveryArchitectRounds: Int = 1,
    /** Worker rounds for a build (compile) obstacle, which gets more tries (AutoRecoveryPolicy). */
    val autoRecoveryBuildWorkerRounds: Int = 6,
    /** Consecutive non-editing `run_shell` calls before the steering nudge (RunShellLoopGuard). */
    val runShellSteerThreshold: Int = 12,
    /** Consecutive non-editing `run_shell` calls before the hard stop (RunShellLoopGuard). Never below the steer one. */
    val runShellHardStopThreshold: Int = 24,
    /** Identical read/search calls allowed before the loop breaker answers (VpsWheelJobRunner). */
    val readRepeatThreshold: Int = 2,
    /** Identical tool calls before the tool-call loop breaker fires (ToolCallLoopGuard). */
    val toolCallLoopThreshold: Int = 3,
    /** Consecutive read/list steps before the exploration steering warning (ExplorationBudgetGuard). */
    val explorationWarnSteps: Int = 20,
    /** Consecutive read/list steps before read_file and list_files are blocked (ExplorationBudgetGuard). Never below the warn one. */
    val explorationBlockSteps: Int = 40,
    /** Context size in estimated tokens above which old turns are compacted (TurnContextCompactor). */
    val compactorHighWatermarkTokens: Int = 32_000,
    /** Token budget the compacted history is cut down to (TurnContextCompactor). */
    val compactorTargetTokens: Int = 18_000,
    /** Minimum turns between two compactions outside an emergency (TurnContextCompactor). */
    val compactorCooldownTurns: Int = 3,
    /** Idle timeout for heavy tools such as Gradle or file writes (ExecutionWatchdog). */
    val watchdogHeavyToolIdleMs: Long = 180_000L,
    /** One-time grace after an architect handoff before the hard stop (ExecutionWatchdog). */
    val watchdogArchitectGraceMs: Long = 180_000L,
    /** Stagnation time with no progress that ends a VPS job (ExecutionWatchdog). */
    val watchdogHardStopMs: Long = 900_000L,
    /** Minimum time a 429 failover pins a model to its target (ModelRateBudgetScheduler). */
    val stickyRoutePinMs: Long = 60_000L,
    /** Characters of Gradle output kept in the PR body's Gradle section (VpsLocalTools). */
    val gradleOutputCapChars: Int = 2_000,
) {
    companion object {
        /** The defaults. Equal to the values the harness used before this policy existed. */
        val DEFAULT = HarnessThresholds()

        /**
         * Reads a flat JSON object of field names to numbers. Unknown keys are ignored. A missing key, a non-numeric
         * or fractional value, or a value outside its range falls back to the default. The two ordered pairs
         * (block ≥ warn, hard stop ≥ steer) are clamped up so the guards never see a reversed pair.
         * Returns [DEFAULT] for null, blank or malformed input. Never throws.
         */
        fun fromJson(json: String?): HarnessThresholds {
            if (json.isNullOrBlank()) return DEFAULT
            val obj = runCatching { JSONObject(json) }.getOrNull() ?: return DEFAULT
            val d = DEFAULT
            fun int(key: String, default: Int, min: Int, max: Int): Int =
                number(obj, key)?.takeIf { it in min.toDouble()..max.toDouble() }?.toInt() ?: default
            fun long(key: String, default: Long, min: Long, max: Long): Long =
                number(obj, key)?.takeIf { it in min.toDouble()..max.toDouble() }?.toLong() ?: default

            val warn = int("explorationWarnSteps", d.explorationWarnSteps, 1, 500)
            val steer = int("runShellSteerThreshold", d.runShellSteerThreshold, 2, 200)
            return HarnessThresholds(
                semanticChordThreshold = int("semanticChordThreshold", d.semanticChordThreshold, 1, 10),
                autoRecoveryWorkerRounds = int("autoRecoveryWorkerRounds", d.autoRecoveryWorkerRounds, 1, 10),
                autoRecoveryArchitectRounds = int("autoRecoveryArchitectRounds", d.autoRecoveryArchitectRounds, 1, 5),
                autoRecoveryBuildWorkerRounds = int("autoRecoveryBuildWorkerRounds", d.autoRecoveryBuildWorkerRounds, 1, 20),
                runShellSteerThreshold = steer,
                runShellHardStopThreshold = int("runShellHardStopThreshold", d.runShellHardStopThreshold, 2, 400)
                    .coerceAtLeast(steer),
                readRepeatThreshold = int("readRepeatThreshold", d.readRepeatThreshold, 2, 10),
                toolCallLoopThreshold = int("toolCallLoopThreshold", d.toolCallLoopThreshold, 2, 20),
                explorationWarnSteps = warn,
                explorationBlockSteps = int("explorationBlockSteps", d.explorationBlockSteps, 1, 1000).coerceAtLeast(warn),
                compactorHighWatermarkTokens = int("compactorHighWatermarkTokens", d.compactorHighWatermarkTokens, 4_000, 1_000_000),
                compactorTargetTokens = int("compactorTargetTokens", d.compactorTargetTokens, 1_000, 1_000_000),
                compactorCooldownTurns = int("compactorCooldownTurns", d.compactorCooldownTurns, 1, 50),
                watchdogHeavyToolIdleMs = long("watchdogHeavyToolIdleMs", d.watchdogHeavyToolIdleMs, 10_000L, 3_600_000L),
                watchdogArchitectGraceMs = long("watchdogArchitectGraceMs", d.watchdogArchitectGraceMs, 1_000L, 3_600_000L),
                watchdogHardStopMs = long("watchdogHardStopMs", d.watchdogHardStopMs, 60_000L, 7_200_000L),
                stickyRoutePinMs = long("stickyRoutePinMs", d.stickyRoutePinMs, 1_000L, 3_600_000L),
                gradleOutputCapChars = int("gradleOutputCapChars", d.gradleOutputCapChars, 200, 100_000),
            )
        }

        /** The value under [key] as a whole number, or null when it is missing, not a JSON number, or fractional. */
        private fun number(obj: JSONObject, key: String): Double? {
            if (!obj.has(key)) return null
            val n = obj.opt(key) as? Number ?: return null
            val v = n.toDouble()
            return if (v.isFinite() && v % 1.0 == 0.0) v else null
        }
    }
}
