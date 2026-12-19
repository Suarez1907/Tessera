package com.suarez.coder.vps.harness

import com.suarez.coder.vps.PrefixPinningSession
import com.suarez.coder.vps.PromptPrefixPinningGuard
import com.suarez.coder.vps.resilience.HypothesisResetTracker
import java.io.File
import java.io.IOException

/**
 * Per-job glue between `VpsWheelJobRunner` and the four fail-open harness helpers:
 *
 * - [SurgicalCompileErrorCard] (`TESSERA_SURGICAL_COMPILE_CARD`): appends a repair card to failing build output.
 * - [FuzzyPatchMatcher] (`TESSERA_FUZZY_PATCH`): fallback for `patch_file` when the exact block is not found.
 * - [HypothesisResetTracker] (`TESSERA_HYPOTHESIS_RESET`): appends a steering note on the second identical failure.
 * - [PromptPrefixPinningGuard] (`TESSERA_PREFIX_PINNING`): pins the Turn-1 static prefix and reports drift.
 *
 * Every flag defaults to OFF. With all flags off each method returns its input unchanged and calls no helper. Every
 * method catches exceptions and falls back to the original value, so no harness failure can fail a job.
 *
 * One instance belongs to one job, because the reset tracker and the prefix pin hold per-job state.
 */
class HarnessWiring(
    private val envProvider: (String) -> String? = System::getenv,
    private val surgicalCard: (String, File?, Map<String, String>) -> String? =
        { output, sourceDir, env -> SurgicalCompileErrorCard.build(output, sourceDir, env) },
    private val fuzzyMatch: (String, String, String, Map<String, String>) -> FuzzyPatchMatcher.Result =
        { original, search, replace, env -> FuzzyPatchMatcher.apply(original, search, replace, env) },
    private val hypothesisTracker: HypothesisResetTracker =
        HypothesisResetTracker(envProvider = { envProvider(HypothesisResetTracker.ENV_FLAG) }),
    private val prefixSession: PrefixPinningSession =
        PrefixPinningSession(envProvider = { flagEnvironment(envProvider) }),
) {
    /**
     * Appends the compile-error card and/or the hypothesis-reset note to the output of a finished build or test run.
     *
     * [exitCode] null means the exit code is unknown, and the output is returned unchanged. A passing run (exit 0)
     * clears the hypothesis streak. [failureText] is evaluated only when the reset tracker is on.
     */
    fun afterBuildOutcome(
        output: String,
        command: String,
        exitCode: Int?,
        rawBuildOutput: String,
        sourceDir: File?,
        failureText: () -> String,
    ): String =
        try {
            buildOutcome(output, command, exitCode, rawBuildOutput, sourceDir, failureText)
        } catch (e: Exception) {
            output
        }

    private fun buildOutcome(
        output: String,
        command: String,
        exitCode: Int?,
        rawBuildOutput: String,
        sourceDir: File?,
        failureText: () -> String,
    ): String {
        if (exitCode == null) return output
        val env = flagEnvironment(envProvider)
        val cardOn = SurgicalCompileErrorCard.isEnabled(env)
        val hypothesisOn = hypothesisTracker.enabled()
        if (!cardOn && !hypothesisOn) return output
        if (exitCode == 0) {
            if (hypothesisOn) hypothesisTracker.recordPass()
            return output
        }
        val sections = mutableListOf(output)
        if (cardOn) surgicalCard(rawBuildOutput, sourceDir, env)?.let { sections += it }
        if (hypothesisOn) {
            val text = failureText().ifBlank { rawBuildOutput.take(MAX_FAILURE_TEXT_CHARS) }
            hypothesisTracker.recordFailure(command, text)?.let { sections += it.steeringPrompt }
        }
        return sections.joinToString("\n\n")
    }

    /**
     * Fallback for a `patch_file` whose `old_block` was not found. Applies the fuzzy match only when the matcher is
     * on, the failure is the not-found error (never the ambiguous one), and the match is unique. Returns the success
     * message, or null so the caller rethrows the original failure.
     */
    fun fuzzyPatchFallback(
        path: String,
        oldBlock: String,
        newBlock: String,
        failure: IOException,
        read: (String) -> String?,
        write: (String, String) -> Unit,
    ): String? =
        try {
            val env = flagEnvironment(envProvider)
            if (!FuzzyPatchMatcher.isEnabled(env) || failure.message?.contains(NOT_FOUND_MARK) != true) {
                null
            } else {
                val current = read(path)
                if (current == null) {
                    null
                } else {
                    when (val result = fuzzyMatch(current, oldBlock, newBlock, env)) {
                        is FuzzyPatchMatcher.Result.Applied -> {
                            write(path, result.content)
                            "patch_file OK: $path (fuzzy tier ${result.tier})"
                        }

                        else -> null
                    }
                }
            }
        } catch (e: Exception) {
            null
        }

    /**
     * Records the Turn-1 static prefix and reports later drift. Returns null when the flag is off or on any error.
     * [staticPrefix] is the first worker message of the turn.
     */
    fun observePrefix(
        turn: Int,
        staticPrefix: String,
    ): PromptPrefixPinningGuard.PrefixDriftReport? =
        try {
            if (!prefixSession.enabled) {
                null
            } else {
                prefixSession.observe(turn, staticPrefix, emptyList())
            }
        } catch (e: Exception) {
            null
        }

    companion object {
        /** Message fragment of the `patch_file` not-found error raised by `VpsLocalTools.patchFile`. */
        const val NOT_FOUND_MARK = "old_block bulunamadı"

        private const val MAX_FAILURE_TEXT_CHARS = 2_000

        private val FLAG_NAMES =
            listOf(
                SurgicalCompileErrorCard.ENV_FLAG,
                FuzzyPatchMatcher.ENV_FLAG,
                HypothesisResetTracker.ENV_FLAG,
                PromptPrefixPinningGuard.ENV_FLAG,
            )

        private val BUILD_OR_TEST_COMMAND =
            Regex("""(^|[\s;&|(])(\./gradlew|gradlew|gradle|kotlinc|javac|mvn|cargo|pytest|go test|npm (run )?test)(\s|$)""")

        /** True when a shell command runs a compiler, build or test tool; only those outcomes reach the harness. */
        fun isBuildOrTestCommand(command: String): Boolean = BUILD_OR_TEST_COMMAND.containsMatchIn(command)

        /** Copies only the four harness flags from [provider]. A throwing provider yields an empty map (all OFF). */
        internal fun flagEnvironment(provider: (String) -> String?): Map<String, String> =
            try {
                FLAG_NAMES.mapNotNull { name -> provider(name)?.let { name to it } }.toMap()
            } catch (e: Exception) {
                emptyMap()
            }
    }
}
