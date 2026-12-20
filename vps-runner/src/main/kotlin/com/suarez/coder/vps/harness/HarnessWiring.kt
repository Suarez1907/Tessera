package com.suarez.coder.vps.harness

import com.suarez.coder.cost.Pricing
import com.suarez.coder.prompt.CanonicalJson
import com.suarez.coder.vps.PrefixPinningSession
import com.suarez.coder.vps.PromptPrefixPinningGuard
import com.suarez.coder.vps.budget.PreCallBudgetGuard
import com.suarez.coder.vps.resilience.HypothesisResetTracker
import java.io.File
import java.io.IOException
import org.json.JSONObject

/**
 * Per-job glue between `VpsWheelJobRunner` and the four fail-open harness helpers:
 *
 * - [SurgicalCompileErrorCard] (`TESSERA_SURGICAL_COMPILE_CARD`): appends a repair card to failing build output.
 * - [FuzzyPatchMatcher] (`TESSERA_FUZZY_PATCH`): fallback for `patch_file` when the exact block is not found.
 * - [HypothesisResetTracker] (`TESSERA_HYPOTHESIS_RESET`): appends a steering note on the second identical failure.
 * - [PromptPrefixPinningGuard] (`TESSERA_PREFIX_PINNING`): pins the Turn-1 static prefix and reports drift.
 * - [AtomicMicroPlanBuilder] (`TESSERA_ATOMIC_MICRO_PLAN`, P23a): symbol slice and micro-steps for the first worker
 *   message. Cheap-tier workers only, see [CheapTierGate].
 * - [BestOfNVerificationSelector] (`TESSERA_BEST_OF_N`, P23b): shadow decision on a failed verification. It reports
 *   whether a second attempt would be warranted and never launches one. Cheap-tier workers only.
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
    private val microPlanBuilder: (String, File?, Map<String, String>) -> AtomicMicroPlanBuilder.Plan? =
        { prompt, root, env -> AtomicMicroPlanBuilder.build(prompt, root, env) },
    private val bestOfNDecider: (CandidateAttempt, Double, Map<String, String>) -> Boolean =
        { attempt, remainingBudgetUsd, env -> BestOfNVerificationSelector.shouldLaunchSecondAttempt(attempt, remainingBudgetUsd, env = env) },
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
     * [staticPrefix] is the first worker message of the turn. It and [toolDefinitions] are serialized with
     * [CanonicalJson], so the same content always produces the same bytes and the same fingerprint.
     */
    fun observePrefix(
        turn: Int,
        staticPrefix: JSONObject?,
        toolDefinitions: List<JSONObject> = emptyList(),
    ): PromptPrefixPinningGuard.PrefixDriftReport? =
        try {
            if (!prefixSession.enabled) {
                null
            } else {
                val serializedPrefix = staticPrefix?.let { CanonicalJson.write(it) }.orEmpty()
                val canonicalTools = toolDefinitions.map { CanonicalJson.write(it) }
                prefixSession.observe(turn, serializedPrefix, canonicalTools)
            }
        } catch (e: Exception) {
            null
        }

    /**
     * Symbol slice and micro-steps for the first worker message. Returns "" when the flag is off, the worker is not
     * cheap-tier (see [CheapTierGate]), nothing matched, or anything threw. A Frontier worker never reaches the builder.
     */
    fun atomicMicroPlanBlock(
        taskPrompt: String,
        repoRoot: File?,
        workerModel: String,
        zeroMarginalCost: Boolean,
    ): String =
        try {
            val env = flagEnvironment(envProvider)
            if (!AtomicMicroPlanBuilder.isEnabled(env) || !CheapTierGate.isCheapTier(workerModel, zeroMarginalCost)) {
                ""
            } else {
                microPlanBuilder(taskPrompt, repoRoot, env)?.render().orEmpty()
            }
        } catch (e: Throwable) {
            ""
        }

    /**
     * Shadow decision after a verification attempt: true when a best-of-2 second attempt would be warranted. Returns
     * null when the flag is off, the worker is not cheap-tier, or anything threw. Nothing is launched here.
     *
     * The launch rule reads only the pass or fail result, the cost, the model's cost class, and the remaining budget.
     * Diff size and lint counts are not passed, so they stay at 0 in the attempt.
     */
    fun bestOfNShadowDecision(
        workerModel: String,
        zeroMarginalCost: Boolean,
        verificationPassed: Boolean,
        failedTestCount: Int,
        costUsd: Double,
        remainingBudgetUsd: Double,
    ): Boolean? =
        try {
            val env = flagEnvironment(envProvider)
            if (!BestOfNVerificationSelector.isEnabled(env) || !CheapTierGate.isCheapTier(workerModel, zeroMarginalCost)) {
                null
            } else {
                val attempt =
                    CandidateAttempt(
                        attemptId = "attempt-1",
                        compilePassed = verificationPassed,
                        testsPassed = verificationPassed,
                        failedTestCount = failedTestCount,
                        diffLinesChanged = 0,
                        lintWarnings = 0,
                        costUsd = costUsd,
                        isZeroCostModel = zeroMarginalCost,
                    )
                bestOfNDecider(attempt, remainingBudgetUsd, env)
            }
        } catch (e: Throwable) {
            null
        }

    /**
     * P30a: checks the next LLM call against the job cap before it is sent, behind `TESSERA_PRE_CALL_BUDGET_GUARD`.
     *
     * Returns the guard decision when the flag is on. Returns null when the flag is off or anything throws, so the
     * caller sends the call as it did before. [estimateInputTokens] runs only when the flag is on. The price comes
     * from [Pricing.defaultFor] for [model]. The caller decides whether the job is capped and whether the endpoint
     * is paid.
     */
    fun preCallBudgetDecision(
        spentUsd: Double,
        maxBudgetUsd: Double,
        model: String,
        estimateInputTokens: () -> Int,
        estimatedOutputTokens: Int = PreCallBudgetGuard.DEFAULT_OUTPUT_TOKEN_ESTIMATE,
        /** B14: fraction of the input served from the prompt cache on the previous turn. 0.0 gives no discount. */
        cacheHitRatio: Double = 0.0,
        /**
         * B14/B16: the models the call may run on. One entry prices that model. More than one (an unpriced model in a
         * capped job) prices the highest tier among them.
         */
        pricedModels: List<String> = listOf(model),
    ): PreCallBudgetGuard.Decision? =
        try {
            if (!PreCallBudgetGuard.isEnabled(envProvider(PreCallBudgetGuard.ENV_FLAG))) {
                null
            } else {
                val price =
                    if (pricedModels.size <= 1) {
                        Pricing.defaultFor(pricedModels.firstOrNull() ?: model)
                    } else {
                        Pricing.highestTier(pricedModels)
                    }
                PreCallBudgetGuard.checkBeforeCall(
                    spentUsd = spentUsd,
                    maxBudgetUsd = maxBudgetUsd,
                    estimatedInputTokens = estimateInputTokens(),
                    estimatedOutputTokens = estimatedOutputTokens,
                    inputUsdPer1M = Pricing.effectiveInputPrice(price, cacheHitRatio),
                    outputUsdPer1M = price.output,
                )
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
                AtomicMicroPlanBuilder.ENV_FLAG,
                BestOfNVerificationSelector.ENV_FLAG,
            )

        private val BUILD_OR_TEST_COMMAND =
            Regex("""(^|[\s;&|(])(\./gradlew|gradlew|gradle|kotlinc|javac|mvn|cargo|pytest|go test|npm (run )?test)(\s|$)""")

        /** True when a shell command runs a compiler, build or test tool; only those outcomes reach the harness. */
        fun isBuildOrTestCommand(command: String): Boolean = BUILD_OR_TEST_COMMAND.containsMatchIn(command)

        /** Copies only the harness flags from [provider]. A throwing provider yields an empty map (all OFF). */
        internal fun flagEnvironment(provider: (String) -> String?): Map<String, String> =
            try {
                FLAG_NAMES.mapNotNull { name -> provider(name)?.let { name to it } }.toMap()
            } catch (e: Exception) {
                emptyMap()
            }
    }
}
