package com.suarez.coder.vps.harness

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CheapTierGateTest {
    @Test fun frontier_models_are_never_cheap_even_at_zero_cost() {
        val frontier = listOf(
            "claude-opus-4-1",
            "claude-sonnet-4-5",
            "anthropic/claude-3-opus",
            "gpt-5.4",
            "openai/gpt-5.4-pro",
            "gpt-5",
            "gemini-4-pro",
            "gemini-2.5-pro",
        )
        for (model in frontier) {
            assertTrue("$model must be Frontier", CheapTierGate.isFrontier(model))
            assertFalse("$model must not be cheap (no zero cost)", CheapTierGate.isCheapTier(model, zeroMarginalCost = false))
            assertFalse("$model must not be cheap even at zero cost", CheapTierGate.isCheapTier(model, zeroMarginalCost = true))
        }
    }

    @Test fun cheap_markers_pass_without_zero_cost() {
        val cheap = listOf(
            "amd-qwen4-35b",
            "amd-gemma-4-31b",
            "qwen4-max",
            "qwen/qwen3-coder:free",
            "Gemma-4-31B-IT",
            "DeepSeek-V4.1-Flash",
            "deepseek-v4.1-flash",
            "claude-3-5-haiku-latest",
            "gpt-5-mini",
            "gemini-2.5-flash",
            "us.amazon.ergo-1.0",
            "us.amazon.nova-lite-v2:0",
        )
        for (model in cheap) {
            assertTrue("$model must be cheap", CheapTierGate.isCheapTier(model, zeroMarginalCost = false))
            assertFalse("$model must not be Frontier", CheapTierGate.isFrontier(model))
        }
    }

    @Test fun unknown_models_are_refused_unless_zero_cost() {
        assertFalse(CheapTierGate.isCheapTier("gemini-4-carbon", zeroMarginalCost = false))
        assertFalse(CheapTierGate.isCheapTier("", zeroMarginalCost = false))
        assertFalse(CheapTierGate.isCheapTier("bilinmeyen-model", zeroMarginalCost = false))
        assertTrue(CheapTierGate.isCheapTier("some-free-endpoint", zeroMarginalCost = true))
    }
}
