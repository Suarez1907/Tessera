package com.suarez.coder.cost

import com.suarez.coder.llm.Usage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class PricingGrokDeepSeekLookupTest {
    @Before
    fun setUp() {
        Pricing.clearDynamicPrices()
    }

    @After
    fun tearDown() {
        Pricing.clearDynamicPrices()
    }

    private fun assertPrice(model: String, input: Double, output: Double, cached: Double) {
        val p = Pricing.defaultFor(model)
        assertEquals("input mismatch for $model", input, p.input, 1e-9)
        assertEquals("output mismatch for $model", output, p.output, 1e-9)
        assertEquals("cached mismatch for $model", cached, p.cachedInput, 1e-9)
    }

    @Test
    fun grok41FastReasoningAndNonReasoningUseGrok41FastPrices() {
        assertPrice("grok-4-1-fast-reasoning", 0.20, 0.50, 0.05)
        assertPrice("grok-4-1-fast-non-reasoning", 0.20, 0.50, 0.05)
        assertPrice("x-ai/grok-4-1-fast-reasoning", 0.20, 0.50, 0.05)
        assertPrice("x-ai/grok-4.1-fast", 0.20, 0.50, 0.05)
        assertPrice("grok-4.1-fast", 0.20, 0.50, 0.05)
    }

    @Test
    fun deepSeekV41FlashDatedIdUsesFlashPrices() {
        assertPrice("deepseek-v4.1-flash-1017", 0.20, 0.60, 0.02)
        assertPrice("deepseek-v4.1-flash", 0.20, 0.60, 0.02)
    }

    @Test
    fun plainGrok4KeepsItsOwnPrices() {
        assertPrice("x-ai/grok-4", 3.00, 15.00, 0.75)
    }

    @Test
    fun longestPrefixWinsOverGenericGrok4Prefix() {
        // Unlisted 4.1 Fast variants must resolve to the 4.1 Fast entry, not the shorter "x-ai/grok-4" key.
        assertPrice("x-ai/grok-4.1-fast-future", 0.20, 0.50, 0.05)
        assertPrice("x-ai/grok-4-1-fast-future", 0.20, 0.50, 0.05)
        // Unlisted plain Grok 4 variants still fall back to the grok-4 prices.
        assertPrice("x-ai/grok-4-0709", 3.00, 15.00, 0.75)
    }

    @Test
    fun grok41FastCostEstimateIsNotInflatedByGrok4Fallback() {
        // 1M fresh input + 1M output at grok-4-1-fast rates: $0.20 + $0.50 = $0.70.
        // At x-ai/grok-4 rates the same usage would be $18.00.
        val usage = Usage(input = 1_000_000L, output = 1_000_000L, cached = 0L)
        assertEquals(0.70, Pricing.cost(usage, Pricing.defaultFor("grok-4-1-fast-reasoning")), 1e-9)
        assertEquals(0.70, Pricing.cost(usage, Pricing.defaultFor("x-ai/grok-4-1-fast-non-reasoning")), 1e-9)
        assertEquals(18.00, Pricing.cost(usage, Pricing.defaultFor("x-ai/grok-4")), 1e-9)
    }

    @Test
    fun deepSeekV41FlashCostEstimateUsesFlashRates() {
        // 1M fresh input + 1M output at deepseek-v4.1-flash rates: $0.20 + $0.60 = $0.80.
        val usage = Usage(input = 1_000_000L, output = 1_000_000L, cached = 0L)
        assertEquals(0.80, Pricing.cost(usage, Pricing.defaultFor("deepseek-v4.1-flash-1017")), 1e-9)
    }
}
