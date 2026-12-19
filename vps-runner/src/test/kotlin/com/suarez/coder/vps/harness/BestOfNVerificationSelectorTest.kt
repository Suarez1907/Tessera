package com.suarez.coder.vps.harness

import com.suarez.coder.vps.harness.BestOfNVerificationSelector.DEFAULT_MIN_BUDGET_THRESHOLD_USD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BestOfNVerificationSelectorTest {
    private val on = mapOf(BestOfNVerificationSelector.ENV_FLAG to "on")

    private fun attempt(
        id: String,
        compile: Boolean = true,
        tests: Boolean = true,
        failed: Int = 0,
        diff: Int = 10,
        lint: Int = 0,
        cost: Double = 0.0,
        zeroCost: Boolean = false,
    ) = CandidateAttempt(
        attemptId = id,
        compilePassed = compile,
        testsPassed = tests,
        failedTestCount = failed,
        diffLinesChanged = diff,
        lintWarnings = lint,
        costUsd = cost,
        isZeroCostModel = zeroCost,
    )

    // ---- flag gating ----

    @Test fun flagDisabledByDefault() {
        assertFalse(BestOfNVerificationSelector.isEnabled(emptyMap()))
        assertFalse(BestOfNVerificationSelector.isEnabled(mapOf(BestOfNVerificationSelector.ENV_FLAG to "off")))
        assertFalse(BestOfNVerificationSelector.isEnabled(mapOf(BestOfNVerificationSelector.ENV_FLAG to "1")))
    }

    @Test fun flagAcceptsOnCaseInsensitiveWithWhitespace() {
        assertTrue(BestOfNVerificationSelector.isEnabled(mapOf(BestOfNVerificationSelector.ENV_FLAG to " ON ")))
    }

    @Test fun flagOffSelectIsNoOpReturnsFirstCandidate() {
        val worseFirst = attempt("a", tests = false, failed = 5)
        val betterSecond = attempt("b", tests = true)
        val result = BestOfNVerificationSelector.select(listOf(worseFirst, betterSecond), emptyMap())
        assertEquals(worseFirst, result)
    }

    @Test fun flagOffShouldLaunchIsAlwaysFalse() {
        val failedZeroCost = attempt("a", tests = false, zeroCost = true)
        assertFalse(BestOfNVerificationSelector.shouldLaunchSecondAttempt(failedZeroCost, 100.0, env = emptyMap()))
    }

    @Test fun flagOnSelectRanksCandidates() {
        val worse = attempt("a", tests = false, failed = 1)
        val best = attempt("b", tests = true)
        assertEquals(best, BestOfNVerificationSelector.select(listOf(worse, best), on))
    }

    // ---- candidate ranking ----

    @Test fun emptyListSelectsNull() {
        assertNull(BestOfNVerificationSelector.select(emptyList(), on))
        assertNull(BestOfNVerificationSelector.select(emptyList(), emptyMap()))
    }

    @Test fun passingTestsBeatCleanCompileWithFailures() {
        val compileOnly = attempt("a", compile = true, tests = false, failed = 0, diff = 1)
        val allPass = attempt("b", compile = true, tests = true, failed = 0, diff = 999)
        assertEquals("b", BestOfNVerificationSelector.select(listOf(compileOnly, allPass), on)?.attemptId)
    }

    @Test fun cleanCompileBeatsBrokenCompileWhenTestsBothFail() {
        val broken = attempt("a", compile = false, tests = false, failed = 0, diff = 1)
        val clean = attempt("b", compile = true, tests = false, failed = 9, diff = 500)
        assertEquals("b", BestOfNVerificationSelector.select(listOf(broken, clean), on)?.attemptId)
    }

    @Test fun fewerFailedTestsWinsWhenBothFailTests() {
        val many = attempt("a", tests = false, failed = 4, diff = 1)
        val few = attempt("b", tests = false, failed = 1, diff = 500)
        assertEquals("b", BestOfNVerificationSelector.select(listOf(many, few), on)?.attemptId)
    }

    @Test fun smallestSurgicalDiffWinsOnEqualVerification() {
        val big = attempt("a", diff = 120)
        val small = attempt("b", diff = 7)
        assertEquals("b", BestOfNVerificationSelector.select(listOf(big, small), on)?.attemptId)
    }

    @Test fun lintWarningsBreakTiesAfterDiff() {
        val noisy = attempt("a", diff = 10, lint = 4)
        val quiet = attempt("b", diff = 10, lint = 0)
        assertEquals("b", BestOfNVerificationSelector.select(listOf(noisy, quiet), on)?.attemptId)
    }

    @Test fun costBreaksTiesAfterLint() {
        val pricey = attempt("a", cost = 0.50)
        val cheap = attempt("b", cost = 0.01)
        assertEquals("b", BestOfNVerificationSelector.select(listOf(pricey, cheap), on)?.attemptId)
    }

    @Test fun attemptIdIsFinalTiebreakSoResultIsDeterministic() {
        val x = attempt("zeta")
        val y = attempt("alpha")
        assertEquals("alpha", BestOfNVerificationSelector.select(listOf(x, y), on)?.attemptId)
        assertEquals("alpha", BestOfNVerificationSelector.select(listOf(y, x), on)?.attemptId)
    }

    @Test fun rankOrdersFullListBestFirst() {
        val a = attempt("a", tests = false, failed = 2)
        val b = attempt("b", compile = false, tests = false)
        val c = attempt("c")
        val d = attempt("d", diff = 1)
        val ranked = BestOfNVerificationSelector.rank(listOf(a, b, c, d)).map { it.attemptId }
        // c and d both pass everything; d has the smaller diff (1 vs 10). a compiles but fails tests, b does not compile.
        assertEquals(listOf("d", "c", "a", "b"), ranked)
    }

    @Test fun passedVerificationRequiresCompileAndTests() {
        assertTrue(attempt("a", compile = true, tests = true).passedVerification)
        assertFalse(attempt("b", compile = false, tests = true).passedVerification)
        assertFalse(attempt("c", compile = true, tests = false).passedVerification)
    }

    // ---- second-attempt triggering ----

    @Test fun zeroCostFailedFirstAttemptTriggersSecondWithNoBudget() {
        val first = attempt("a", tests = false, zeroCost = true)
        assertTrue(BestOfNVerificationSelector.shouldLaunchSecondAttempt(first, 0.0, env = on))
    }

    @Test fun paidFailedFirstAttemptTriggersWhenBudgetAtOrAboveThreshold() {
        val first = attempt("a", tests = false, cost = 0.4)
        assertTrue(
            BestOfNVerificationSelector.shouldLaunchSecondAttempt(
                first,
                DEFAULT_MIN_BUDGET_THRESHOLD_USD,
                env = on,
            ),
        )
        assertTrue(BestOfNVerificationSelector.shouldLaunchSecondAttempt(first, 5.0, env = on))
    }

    @Test fun paidFailedFirstAttemptSkipsWhenBudgetBelowThreshold() {
        val first = attempt("a", tests = false, cost = 0.4)
        assertFalse(
            BestOfNVerificationSelector.shouldLaunchSecondAttempt(
                first,
                DEFAULT_MIN_BUDGET_THRESHOLD_USD - 0.001,
                env = on,
            ),
        )
    }

    @Test fun customThresholdIsRespected() {
        val first = attempt("a", compile = false, cost = 1.0)
        assertFalse(BestOfNVerificationSelector.shouldLaunchSecondAttempt(first, 0.5, 1.0, on))
        assertTrue(BestOfNVerificationSelector.shouldLaunchSecondAttempt(first, 1.0, 1.0, on))
    }

    @Test fun skipWhenFirstAttemptPasses() {
        val passingZeroCost = attempt("a", zeroCost = true)
        val passingPaid = attempt("b", cost = 0.2)
        assertFalse(BestOfNVerificationSelector.shouldLaunchSecondAttempt(passingZeroCost, 10.0, env = on))
        assertFalse(BestOfNVerificationSelector.shouldLaunchSecondAttempt(passingPaid, 10.0, env = on))
    }

    @Test fun nanBudgetDoesNotLaunchPaidSecondAttempt() {
        val first = attempt("a", tests = false, cost = 0.4)
        assertFalse(BestOfNVerificationSelector.shouldLaunchSecondAttempt(first, Double.NaN, env = on))
    }

    // ---- fail-open safety ----

    @Test fun selectFallsBackToFirstWhenRankingThrows() {
        val first = attempt("a", tests = false)
        val broken =
            object : AbstractList<CandidateAttempt>() {
                override val size: Int get() = 2

                override fun get(index: Int): CandidateAttempt =
                    if (index == 0) first else throw IllegalStateException("boom")
            }
        assertEquals(first, BestOfNVerificationSelector.select(broken, on))
    }

    @Test fun rankReturnsInputUnchangedWhenRankingThrows() {
        val broken =
            object : AbstractList<CandidateAttempt>() {
                override val size: Int get() = 2

                override fun get(index: Int): CandidateAttempt = throw IllegalStateException("boom")
            }
        assertSame(broken, BestOfNVerificationSelector.rank(broken))
    }

    @Test fun flagReadThrowingFallsBackToFirstCandidate() {
        val throwingEnv =
            object : Map<String, String> by emptyMap() {
                override fun get(key: String): String? = throw IllegalStateException("env boom")
            }
        val first = attempt("a", tests = false)
        val second = attempt("b")
        assertEquals(first, BestOfNVerificationSelector.select(listOf(first, second), throwingEnv))
        assertFalse(BestOfNVerificationSelector.shouldLaunchSecondAttempt(first, 10.0, env = throwingEnv))
    }

    @Test fun shouldLaunchReturnsFalseWhenEnvThrows() {
        val throwingEnv =
            object : Map<String, String> by emptyMap() {
                override fun get(key: String): String? = throw IllegalStateException("env boom")
            }
        val first = attempt("a", tests = false, zeroCost = true)
        assertFalse(BestOfNVerificationSelector.shouldLaunchSecondAttempt(first, 10.0, env = throwingEnv))
    }
}
