package com.suarez.coder.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ShortModelTest {
    @Test
    fun aNameSaysWhichModelItIs() {
        val names =
            mapOf(
                "gemini-4-hydrogen" to "H4",
                "gemini-3.8-flash" to "3.8F",
                "us.amazon.ergo-1.0" to "ergo-1.0",
                "us.amazon.nova-2-lite-v1:0" to "nova-2-lite",
                "claude-opus-5-6" to "Opus 5.6",
                "global.anthropic.claude-sonnet-5-6" to "Sonnet 5.6",
                "anthropic/claude-haiku-4-5-20251001" to "Haiku 4.5",
                "claude-opus-5" to "Opus 5",
                "deepseek-chat" to "DS-chat",
                "Qwen4-35B-A3B" to "qwen4-35b-a3b",
                "grok-4-1-fast-reasoning" to "grok-4-1-fast",
                "gpt-5.5" to "gpt-5.5",
            )
        assertEquals(names, names.mapValues { shortModel(it.key) })
    }
}
