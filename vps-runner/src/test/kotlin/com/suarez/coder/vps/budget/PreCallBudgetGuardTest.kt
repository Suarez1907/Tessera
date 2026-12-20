package com.suarez.coder.vps.budget

import com.suarez.coder.vps.VpsWheelJobRunner
import com.suarez.coder.vps.budget.PreCallBudgetGuard.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreCallBudgetGuardTest {
    private fun check(
        spentUsd: Double,
        maxBudgetUsd: Double,
        inputTokens: Int = 0,
        outputTokens: Int = 0,
        inputPer1M: Double = 1.0,
        outputPer1M: Double = 1.0,
        safetyMarginPct: Double = PreCallBudgetGuard.DEFAULT_SAFETY_MARGIN_PCT,
    ): Decision = PreCallBudgetGuard.checkBeforeCall(
        spentUsd = spentUsd,
        maxBudgetUsd = maxBudgetUsd,
        estimatedInputTokens = inputTokens,
        estimatedOutputTokens = outputTokens,
        inputUsdPer1M = inputPer1M,
        outputUsdPer1M = outputPer1M,
        safetyMarginPct = safetyMarginPct,
    )

    @Test
    fun uncappedBudgetAlwaysAllowsEvenWhenSpendIsHuge() {
        for (cap in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val decision = check(spentUsd = 1_000.0, maxBudgetUsd = cap, inputTokens = 1_000_000, inputPer1M = 15.0)
            assertTrue("cap=$cap should be uncapped", decision.allow)
            assertEquals(Double.POSITIVE_INFINITY, decision.remainingUsd, 0.0)
            assertTrue(decision.reason.startsWith("uncapped"))
        }
    }

    @Test
    fun safeCallWellUnderCapIsAllowed() {
        // 10k input at $3/M = $0.03, 2k output at $15/M = $0.03, so the next call costs $0.06.
        val decision = check(
            spentUsd = 0.10,
            maxBudgetUsd = 0.50,
            inputTokens = 10_000,
            outputTokens = 2_000,
            inputPer1M = 3.0,
            outputPer1M = 15.0,
        )
        assertTrue(decision.allow)
        assertEquals(0.06, decision.estimatedNextCallUsd, 1e-12)
        assertEquals(0.16, decision.projectedTotalUsd, 1e-12)
        assertEquals(0.40, decision.remainingUsd, 1e-12)
    }

    @Test
    fun preCallCheckBlocksCallThatWouldOvershootFiftyCentCap() {
        // Spent $0.40 of a $0.50 cap. A 100k-token prompt at $3/M costs $0.30, so the projection is $0.70.
        val decision = check(spentUsd = 0.40, maxBudgetUsd = 0.50, inputTokens = 100_000, inputPer1M = 3.0)
        assertFalse(decision.allow)
        assertEquals(0.30, decision.estimatedNextCallUsd, 1e-12)
        assertEquals(0.70, decision.projectedTotalUsd, 1e-12)
        assertTrue(decision.reason.startsWith("blocked"))
    }

    @Test
    fun repeatedCallsStayUnderFiftyCentCapInsteadOfOvershooting() {
        // Each call costs $0.12. Without the guard, five calls spend $0.60 against a $0.50 cap.
        val cap = 0.50
        val costPerCall = 40_000 * 3.0 / 1_000_000.0
        var spent = 0.0
        var calls = 0
        while (true) {
            val decision = check(spentUsd = spent, maxBudgetUsd = cap, inputTokens = 40_000, inputPer1M = 3.0)
            if (!decision.allow) break
            spent += costPerCall
            calls++
        }
        assertEquals(3, calls)
        assertTrue("spent $spent must not exceed the $cap cap", spent <= cap)
        assertTrue(spent > 0.0)
    }

    @Test
    fun spentAtOrAboveCapBlocksEvenWithZeroNextCost() {
        val decision = check(spentUsd = 0.50, maxBudgetUsd = 0.50, safetyMarginPct = 0.0)
        assertFalse(decision.allow)
        assertEquals(0.0, decision.remainingUsd, 0.0)
        assertTrue(decision.reason.contains("at or above"))
    }

    @Test
    fun projectionExactlyAtLimitIsAllowedAndOneMicroDollarOverIsBlocked() {
        // Cap $1.00, margin 25%, so the limit is exactly $0.75. All values below are exact in binary floating point.
        val atLimit = check(
            spentUsd = 0.25,
            maxBudgetUsd = 1.0,
            inputTokens = 500_000,
            inputPer1M = 1.0,
            safetyMarginPct = 0.25,
        )
        assertEquals(0.75, atLimit.projectedTotalUsd, 0.0)
        assertTrue(atLimit.allow)

        val oneMicroOver = check(
            spentUsd = 0.25,
            maxBudgetUsd = 1.0,
            inputTokens = 500_000,
            outputTokens = 1,
            inputPer1M = 1.0,
            outputPer1M = 1.0,
            safetyMarginPct = 0.25,
        )
        assertFalse(oneMicroOver.allow)
        assertTrue(oneMicroOver.projectedTotalUsd > 0.75)
    }

    @Test
    fun defaultSafetyMarginKeepsFivePercentOfCapFree() {
        // Cap $1.00 with the default 5% margin: $0.94 projected passes, $0.96 projected is blocked.
        assertTrue(check(spentUsd = 0.0, maxBudgetUsd = 1.0, inputTokens = 940_000, inputPer1M = 1.0).allow)
        assertFalse(check(spentUsd = 0.0, maxBudgetUsd = 1.0, inputTokens = 960_000, inputPer1M = 1.0).allow)
    }

    @Test
    fun nonFiniteMarginFallsBackToDefaultAndOutOfRangeMarginIsClamped() {
        // NaN margin uses the 5% default, so a $0.96 projection on a $1.00 cap is blocked.
        assertFalse(
            check(spentUsd = 0.0, maxBudgetUsd = 1.0, inputTokens = 960_000, inputPer1M = 1.0, safetyMarginPct = Double.NaN)
                .allow,
        )
        // A margin above 1.0 clamps to 1.0, which leaves no room, so any positive projection is blocked.
        assertFalse(
            check(spentUsd = 0.0, maxBudgetUsd = 1.0, inputTokens = 1, inputPer1M = 1.0, safetyMarginPct = 2.0).allow,
        )
    }

    @Test
    fun invalidSpendAndPriceAreTreatedAsZero() {
        val decision = check(
            spentUsd = Double.NaN,
            maxBudgetUsd = 0.50,
            inputTokens = -5,
            outputTokens = 100,
            inputPer1M = -3.0,
            outputPer1M = 1_000.0,
        )
        assertTrue(decision.allow)
        assertEquals(0.0, decision.projectedTotalUsd - decision.estimatedNextCallUsd, 0.0)
        assertEquals(0.10, decision.estimatedNextCallUsd, 1e-12)
    }

    @Test
    fun decisionIsDeterministicForSameInputs() {
        val first = check(spentUsd = 0.2, maxBudgetUsd = 0.5, inputTokens = 30_000, inputPer1M = 3.0)
        val second = check(spentUsd = 0.2, maxBudgetUsd = 0.5, inputTokens = 30_000, inputPer1M = 3.0)
        assertEquals(first, second)
    }

    @Test
    fun estimateTokensFromCharsUsesCeilingOfCharsOverThreePointFive() {
        assertEquals(0, PreCallBudgetGuard.estimateTokensFromChars(0))
        assertEquals(0, PreCallBudgetGuard.estimateTokensFromChars(-10))
        assertEquals(1, PreCallBudgetGuard.estimateTokensFromChars(1))
        assertEquals(1, PreCallBudgetGuard.estimateTokensFromChars(3))
        assertEquals(2, PreCallBudgetGuard.estimateTokensFromChars(4))
        assertEquals(2, PreCallBudgetGuard.estimateTokensFromChars(7))
        assertEquals(3, PreCallBudgetGuard.estimateTokensFromChars(8))
        assertEquals(10, PreCallBudgetGuard.estimateTokensFromChars(35))
        assertEquals(11, PreCallBudgetGuard.estimateTokensFromChars(36))
        assertEquals(1000, PreCallBudgetGuard.estimateTokensFromChars(3500))
        // ceil(2147483647 / 3.5) = 613566757
        assertEquals(613_566_757, PreCallBudgetGuard.estimateTokensFromChars(Int.MAX_VALUE))
    }


    @Test
    fun inputEstimateIncludesToolSchemaBytes() {
        val messagesOnly = PreCallBudgetGuard.estimateInputTokens(messageChars = 700, toolSchemaChars = 0)
        val withTools = PreCallBudgetGuard.estimateInputTokens(messageChars = 700, toolSchemaChars = 3_500)

        assertEquals(PreCallBudgetGuard.estimateTokensFromChars(700), messagesOnly)
        assertEquals(PreCallBudgetGuard.estimateTokensFromChars(4_200), withTools)
        assertTrue(withTools > messagesOnly)
    }

    @Test
    fun inputEstimateClampsNegativeAndOverflowingInputs() {
        assertEquals(0, PreCallBudgetGuard.estimateInputTokens(messageChars = -5, toolSchemaChars = -9))
        assertEquals(
            PreCallBudgetGuard.estimateTokensFromChars(Int.MAX_VALUE),
            PreCallBudgetGuard.estimateInputTokens(messageChars = Long.MAX_VALUE, toolSchemaChars = Long.MAX_VALUE),
        )
    }

    @Test
    fun toolSchemaBytesCanBlockACallThatMessagesAloneWouldAllow() {
        // Messages alone project under the limit. Adding the tool schema pushes the projection over the cap.
        val cap = 0.01
        val messagesOnly =
            PreCallBudgetGuard.checkBeforeCall(
                spentUsd = 0.0,
                maxBudgetUsd = cap,
                estimatedInputTokens = PreCallBudgetGuard.estimateInputTokens(messageChars = 3_000, toolSchemaChars = 0),
                estimatedOutputTokens = 0,
                inputUsdPer1M = 1.0,
                outputUsdPer1M = 0.0,
                safetyMarginPct = 0.0,
            )
        val withTools =
            PreCallBudgetGuard.checkBeforeCall(
                spentUsd = 0.0,
                maxBudgetUsd = cap,
                estimatedInputTokens = PreCallBudgetGuard.estimateInputTokens(messageChars = 3_000, toolSchemaChars = 80_000),
                estimatedOutputTokens = 0,
                inputUsdPer1M = 1.0,
                outputUsdPer1M = 0.0,
                safetyMarginPct = 0.0,
            )
        assertTrue(messagesOnly.allow)
        assertFalse(withTools.allow)
    }

    @Test
    fun failoverToZeroCostEndpointDoesNotStopButPaidServedEndpointDoes() {
        // The post-call check receives the endpoint that answered. A paid fallback at the cap stops the job,
        // and a zero-marginal-cost endpoint that answered does not.
        val paid = "https://api.openai.com/v1"
        val free = "https://dashscope.aliyuncs.com/compatible-mode/v1"
        assertTrue(VpsWheelJobRunner.shouldStopForBudget(paid, spentUsd = 2.0, maxBudgetUsd = 2.0))
        assertFalse(VpsWheelJobRunner.shouldStopForBudget(free, spentUsd = 9.0, maxBudgetUsd = 1.0))
    }
}
