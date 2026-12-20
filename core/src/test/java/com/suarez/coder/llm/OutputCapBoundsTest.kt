package com.suarez.coder.llm

import org.junit.Assert.assertEquals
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
}
