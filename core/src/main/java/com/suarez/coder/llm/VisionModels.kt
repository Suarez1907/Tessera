package com.suarez.coder.llm

import java.util.Locale

/**
 * Which models can look at a picture. A model that cannot answers a picture with HTTP 400, so one whose name says nothing
 * counts as blind. DeepSeek V4.1 Flash, Qwen4 35B, Qwen3.8 27B, Kimi K2.7 and K3.1, Nova 2 Lite and Grok 4.1 Fast were shown
 * one on 22 December 2026 and described it; Ergo and DeepSeek V4 Pro refused it.
 */
object VisionModels {
    private val SEES =
        listOf(
            """claude""",
            """gemini""",
            """gemma-?[34]""",
            """gpt-[4-9]""",
            """nova-(2-)?(lite|pro|premier|omni)""",
            """grok-[4-9]""",
            """kimi-k(2\.[5-9]|[3-9])""",
            """qwen-?(3\.[5-9]|[4-9])""",
            """deepseek-(v4\.1-)?flash""",
            """llama-?4""",
            """mistral-(medium|large)-[3-9]""",
            """pixtral""",
            """glm-\d(\.\d)?v""",
            """[-.\d]vl\b""",
            """vision""",
        ).map(::Regex)

    private val BLIND = listOf("coder", "embed", "gpt-4-turbo-preview", "gpt-oss")

    fun canSee(model: String): Boolean {
        val name = model.lowercase(Locale.ROOT)
        return BLIND.none { it in name } && SEES.any { it.containsMatchIn(name) }
    }
}
