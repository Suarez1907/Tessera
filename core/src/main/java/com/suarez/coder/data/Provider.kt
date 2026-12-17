package com.suarez.coder.data

/** API sağlayıcıları (saf JVM; Settings.kt'den birebir taşındı, Android bağımlılığı yok). */
enum class Provider(val label: String) {
    GEMINI("Gemini"),
    DEEPSEEK("DeepSeek"),
    OPENROUTER("OpenRouter"),
    ANTHROPIC("Claude"),
    QWEN("Qwen"),
    NVIDIA_NIM("NVIDIA NIM"),
    AMD_TOKENLAB("AMD Token Lab"),
    AWS_BEDROCK("AWS Bedrock"),
    AZURE_AI("Azure AI"),
}
