package com.suarez.coder.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputCapBoundsTest {
    private val preset = ModelPresetRegistry.resolve("gpt-4o")

    @Test
    fun missingConfiguredCapUsesTheRoleDefault() {
        assertEquals(preset.defaultArchitectMaxOut.coerceIn(64, preset.maxOutputTokens), preset.effectiveMaxOut("planner", null))
        assertEquals(preset.defaultEditorMaxOut.coerceIn(64, preset.maxOutputTokens), preset.effectiveMaxOut("editor", null))
    }

    @Test
    fun oversizedCapIsClampedToTheModelCeiling() {
        assertEquals(preset.maxOutputTokens, preset.effectiveMaxOut("editor", Int.MAX_VALUE))
        assertEquals(preset.maxOutputTokens, preset.effectiveMaxOut("editor", preset.maxOutputTokens * 4))
    }

    @Test
    fun tinyOrNegativeCapIsRaisedToTheFloor() {
        assertEquals(64, preset.effectiveMaxOut("editor", 0))
        assertEquals(64, preset.effectiveMaxOut("editor", -5))
    }

    @Test
    fun ergoHasItsOwnLimitsUnderEveryBedrockId() {
        for (id in listOf("us.amazon.ergo-1.0", "global.amazon.ergo-1.0", "bedrock/us.amazon.ergo-1.0", "amazon.ergo-1.0")) {
            val ergo = ModelPresetRegistry.resolve(id)
            assertEquals(id, ModelFamily.AMAZON, ergo.family)
            assertTrue(id, ergo.contextWindow > 1_000_000)
            assertTrue("$id: reasoning uses part of the limit", ergo.effectiveMaxOut("editor", null) >= 8_192)
            assertNull("$id rejects a temperature", ergo.effectiveTemperature("editor", 0.2))
        }
    }

    /** https://api-docs.deepseek.com/quick_start/pricing: "CONTEXT LENGTH 1M". Too small a number makes a job shorten its history for nothing. */
    @Test
    fun deepSeekV4ReadsAMillionTokens() {
        for (id in listOf("DeepSeek-V4.1-Flash", "DeepSeek-V4.1-Flash-1017", "amd_tokenlab/DeepSeek-V4.1-Flash", "deepseek-flash", "deepseek/deepseek-v4-pro")) {
            assertEquals(id, 1_000_000, ModelPresetRegistry.resolve(id).contextWindow)
        }
        assertEquals(1_000_000, ModelPresetRegistry.resolve("custom/my-deepseek-v4-pro").contextWindow)
        assertEquals("an unknown model gets a careful guess", 163_840, ModelPresetRegistry.defaultAmdTokenLabPreset("custom-model").contextWindow)
        assertEquals("an unknown model gets a careful guess", 163_840, ModelPresetRegistry.resolve("custom/my-deepseek-r1").contextWindow)
    }
}
