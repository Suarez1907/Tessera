package com.suarez.coder.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class VisionModelsTest {
    @Test
    fun namesTellWhichModelsCanLookAtAPicture() {
        val seeing =
            listOf(
                "claude-opus-5-6", "us.anthropic.claude-haiku-5-5", "gemini-3.8-flash", "gpt-6-luna", "us.amazon.nova-2-lite-v1:0",
                "grok-4-1-fast-reasoning", "Kimi-K2.7-Code", "Kimi-K3.1-Pro", "Qwen4-35B-A3B", "Qwen3.8-27B", "qwen3-vl-235b",
                "DeepSeek-V4.1-Flash", "DeepSeek-V4.1-Flash-1017", "deepseek-flash", "gemma-4-31b-it", "meta-llama/llama-4-maverick", "mistral-large-4", "glm-4.6v",
            )
        val blind =
            listOf("us.amazon.ergo-1.0", "DeepSeek-V4-Pro", "deepseek-chat", "deepseek-reasoner", "gpt-oss-120b", "glm-4.7-flash", "qwen3-coder-next", "minimax-m2.5", "Kimi-K2-Thinking", "us.amazon.nova-micro-v1:0", "")

        assertEquals(emptyList<String>(), seeing.filterNot(VisionModels::canSee))
        assertEquals(emptyList<String>(), blind.filter(VisionModels::canSee))
    }
}
