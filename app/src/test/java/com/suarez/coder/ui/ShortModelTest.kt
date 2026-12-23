package com.suarez.coder.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ShortModelTest {
    @Test
    fun aNameSaysWhichModelItIs() {
        val names =
            mapOf(
                "gemini-4-hydrogen" to "Gemini 4 Hydrogen",
                "gemini-3.8-flash" to "Gemini 3.8 Flash",
                "us.amazon.ergo-1.0" to "Ergo 1.0",
                "us.amazon.nova-2-lite-v1:0" to "Nova 2 Lite",
                "claude-opus-5-6" to "Opus 5.6",
                "global.anthropic.claude-sonnet-5-6" to "Sonnet 5.6",
                "anthropic/claude-haiku-4-5-20251001" to "Haiku 4.5",
                "claude-opus-5" to "Opus 5",
                "deepseek/deepseek-r1:free" to "DeepSeek R1",
                "qwen3-coder-plus" to "Qwen3 Coder Plus",
                "nvidia/nemotron-3-ultra-preview-experimental" to "Nemotron 3 Ultra",
                "deepseek-chat" to "DeepSeek Chat",
                "Qwen4-35B-A3B" to "Qwen4 35B A3B",
                "grok-4-1-fast-reasoning" to "Grok 4.1 Fast",
                "gpt-5.5" to "GPT-5.5",
            )
        assertEquals(names, names.mapValues { shortModel(it.key) })
    }
}
