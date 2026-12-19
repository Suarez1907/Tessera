package com.suarez.coder.vps.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * P23 wiring: AtomicMicroPlanBuilder and BestOfNVerificationSelector run only behind their env flags (default OFF),
 * only for cheap-tier workers, and never fail a job. Call counters are used instead of asserting inside the injected
 * lambdas, because the wiring catches Throwable and would hide an assertion failure.
 */
class CheapTierHarnessWiringTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val cheapModel = "amd-qwen4-35b"
    private val frontierModel = "claude-sonnet-4-5"
    private val prompt = "Fix UserRepository.findUser in src/UserRepository.kt"

    private val allOff: (String) -> String? = { null }

    private fun flags(vararg names: String): (String) -> String? {
        val on = names.toSet()
        return { name -> if (name in on) "on" else null }
    }

    private val microOn = flags(AtomicMicroPlanBuilder.ENV_FLAG)
    private val bestOn = flags(BestOfNVerificationSelector.ENV_FLAG)
    private val bothOn = flags(AtomicMicroPlanBuilder.ENV_FLAG, BestOfNVerificationSelector.ENV_FLAG)

    // ---- (a) flags OFF = no-op ---------------------------------------------------------------------------

    @Test
    fun flags_off_micro_plan_is_empty_and_builder_is_never_called() {
        var builderCalls = 0
        val wiring = HarnessWiring(
            envProvider = allOff,
            microPlanBuilder = { _, _, _ ->
                builderCalls++
                null
            },
        )
        assertEquals("", wiring.atomicMicroPlanBlock(prompt, tmp.root, cheapModel, zeroMarginalCost = false))
        assertEquals("", wiring.atomicMicroPlanBlock(prompt, tmp.root, cheapModel, zeroMarginalCost = true))
        assertEquals(0, builderCalls)
    }

    @Test
    fun flags_off_best_of_n_returns_null_and_decider_is_never_called() {
        var deciderCalls = 0
        val wiring = HarnessWiring(
            envProvider = allOff,
            bestOfNDecider = { _, _, _ ->
                deciderCalls++
                true
            },
        )
        assertNull(wiring.bestOfNShadowDecision(cheapModel, true, false, 3, 0.0, Double.POSITIVE_INFINITY))
        assertEquals(0, deciderCalls)
    }

    // ---- (b) Frontier model skipped even when the flag is ON ----------------------------------------------

    @Test
    fun frontier_worker_skips_micro_plan_even_with_flag_on() {
        var builderCalls = 0
        val wiring = HarnessWiring(
            envProvider = microOn,
            microPlanBuilder = { _, _, _ ->
                builderCalls++
                null
            },
        )
        assertEquals("", wiring.atomicMicroPlanBlock(prompt, tmp.root, frontierModel, zeroMarginalCost = false))
        assertEquals("", wiring.atomicMicroPlanBlock(prompt, tmp.root, "openai/gpt-5.4", zeroMarginalCost = false))
        assertEquals(0, builderCalls)
    }

    @Test
    fun frontier_worker_skips_best_of_n_even_with_flag_on() {
        var deciderCalls = 0
        val wiring = HarnessWiring(
            envProvider = bestOn,
            bestOfNDecider = { _, _, _ ->
                deciderCalls++
                true
            },
        )
        assertNull(wiring.bestOfNShadowDecision(frontierModel, false, false, 3, 0.5, 10.0))
        assertNull(wiring.bestOfNShadowDecision("gemini-4-pro", false, false, 1, 0.5, 10.0))
        assertEquals(0, deciderCalls)
    }

    // ---- (c) cheap model + flag ON = invoked cleanly -----------------------------------------------------

    @Test
    fun cheap_worker_with_flag_on_invokes_micro_plan_with_prompt_and_root() {
        var seenPrompt: String? = null
        var seenRoot: File? = null
        var seenEnv: Map<String, String>? = null
        val wiring = HarnessWiring(
            envProvider = microOn,
            microPlanBuilder = { p, root, env ->
                seenPrompt = p
                seenRoot = root
                seenEnv = env
                AtomicMicroPlanBuilder.Plan("SLICE", listOf(AtomicMicroPlanBuilder.MicroStep(1, "a.kt", "do it", "./gradlew compileKotlin")))
            },
        )
        val block = wiring.atomicMicroPlanBlock(prompt, tmp.root, cheapModel, zeroMarginalCost = false)
        assertTrue(block.contains("SLICE"))
        assertTrue(block.contains("verify: ./gradlew compileKotlin"))
        assertEquals(prompt, seenPrompt)
        assertEquals(tmp.root, seenRoot)
        assertEquals("on", seenEnv?.get(AtomicMicroPlanBuilder.ENV_FLAG))
    }

    @Test
    fun cheap_worker_with_flag_on_reports_warranted_second_attempt_and_passes_attempt_fields() {
        var seenAttempt: CandidateAttempt? = null
        var seenBudget = Double.NaN
        val wiring = HarnessWiring(
            envProvider = bestOn,
            bestOfNDecider = { attempt, budget, _ ->
                seenAttempt = attempt
                seenBudget = budget
                true
            },
        )
        val warranted = wiring.bestOfNShadowDecision(cheapModel, false, false, 3, 0.02, 0.5)
        assertEquals(true, warranted)
        val attempt = seenAttempt!!
        assertEquals(false, attempt.passedVerification)
        assertEquals(3, attempt.failedTestCount)
        assertEquals(0.02, attempt.costUsd, 0.0)
        assertEquals(false, attempt.isZeroCostModel)
        assertEquals(0.5, seenBudget, 0.0)
    }

    @Test
    fun cheap_worker_with_flag_on_reports_real_selector_decision() {
        // The default decider: a failed attempt on a paid cheap model with a budget under the threshold is not warranted.
        val wiring = HarnessWiring(envProvider = bestOn)
        assertEquals(false, wiring.bestOfNShadowDecision(cheapModel, false, false, 3, 0.02, 0.01))
        assertEquals(true, wiring.bestOfNShadowDecision(cheapModel, false, false, 3, 0.02, 1.0))
        // A zero-cost worker needs no budget check.
        assertEquals(true, wiring.bestOfNShadowDecision("unknown-free", true, false, 3, 0.0, 0.0))
    }

    @Test
    fun cheap_worker_with_flag_on_and_passing_verification_is_not_warranted() {
        val wiring = HarnessWiring(envProvider = bestOn)
        assertEquals(false, wiring.bestOfNShadowDecision(cheapModel, true, true, 0, 0.0, 0.0))
    }

    @Test
    fun real_micro_plan_builder_emits_symbol_slice_for_cheap_worker() {
        File(tmp.root, "src").mkdirs()
        File(tmp.root, "src/UserRepository.kt").writeText(
            """
            class UserRepository(private val db: Db) {
                fun findUser(id: Long): User? {
                    return null
                }
            }
            """.trimIndent(),
        )
        val wiring = HarnessWiring(envProvider = microOn)
        val block = wiring.atomicMicroPlanBlock(prompt, tmp.root, cheapModel, zeroMarginalCost = false)
        assertTrue(block, block.contains("Symbol Signature Slice"))
        assertTrue(block, block.contains("findUser"))
        assertEquals("", wiring.atomicMicroPlanBlock(prompt, tmp.root, frontierModel, zeroMarginalCost = false))
    }

    // ---- (d) injected exception = silent fail-open fallback -----------------------------------------------

    @Test
    fun micro_plan_builder_exception_falls_back_to_empty_block() {
        val wiring = HarnessWiring(
            envProvider = microOn,
            microPlanBuilder = { _, _, _ -> throw IllegalStateException("boom") },
        )
        assertEquals("", wiring.atomicMicroPlanBlock(prompt, tmp.root, cheapModel, zeroMarginalCost = false))
    }

    @Test
    fun micro_plan_builder_error_falls_back_to_empty_block() {
        val wiring = HarnessWiring(
            envProvider = microOn,
            microPlanBuilder = { _, _, _ -> throw StackOverflowError("deep") },
        )
        assertEquals("", wiring.atomicMicroPlanBlock(prompt, tmp.root, cheapModel, zeroMarginalCost = false))
    }

    @Test
    fun best_of_n_decider_exception_falls_back_to_null() {
        val wiring = HarnessWiring(
            envProvider = bestOn,
            bestOfNDecider = { _, _, _ -> throw IllegalStateException("boom") },
        )
        assertNull(wiring.bestOfNShadowDecision(cheapModel, false, false, 3, 0.02, 1.0))
    }

    @Test
    fun throwing_env_provider_disables_both_helpers_silently() {
        val throwing: (String) -> String? = { throw RuntimeException("env unavailable") }
        var builderCalls = 0
        var deciderCalls = 0
        val wiring = HarnessWiring(
            envProvider = throwing,
            microPlanBuilder = { _, _, _ ->
                builderCalls++
                null
            },
            bestOfNDecider = { _, _, _ ->
                deciderCalls++
                true
            },
        )
        assertEquals("", wiring.atomicMicroPlanBlock(prompt, tmp.root, cheapModel, zeroMarginalCost = false))
        assertNull(wiring.bestOfNShadowDecision(cheapModel, false, false, 3, 0.02, 1.0))
        assertEquals(0, builderCalls)
        assertEquals(0, deciderCalls)
    }

    @Test
    fun both_flags_on_keep_each_helper_independent() {
        // The prompt names no file or symbol, so the micro-plan stays empty while the BestOfN decision still runs.
        val wiring = HarnessWiring(envProvider = bothOn)
        assertEquals("", wiring.atomicMicroPlanBlock("nothing here", tmp.root, cheapModel, zeroMarginalCost = false))
        assertEquals(true, wiring.bestOfNShadowDecision("unknown-free", true, false, 1, 0.0, 0.0))
    }
}
