package com.suarez.coder.llm

import org.json.JSONArray
import org.json.JSONObject

/** Twelve major LLM families supported across Gemini, DeepSeek, Bedrock and OpenRouter. */
enum class ModelFamily(val label: String) {
    ANTHROPIC("Anthropic Claude"),
    OPENAI("OpenAI GPT / o-Serisi"),
    GEMINI("Google Gemini"),
    DEEPSEEK("DeepSeek"),
    QWEN("Alibaba Qwen"),
    ZHIPU_GLM("Z.AI / Zhipu GLM"),
    MINIMAX("MiniMax"),
    XAI_GROK("xAI Grok"),
    MOONSHOT_KIMI("Moonshot Kimi"),
    MISTRAL("Mistral Devstral / Codestral"),
    META_LLAMA_NEMOTRON("Meta Llama & NVIDIA Nemotron"),
    AMAZON("Amazon Ergo"),
}

/** Provider-specific reasoning control contract. */
enum class ThinkingMode {
    NONE,
    EFFORT,
    BUDGET_TOKENS,
    GEMINI_LEVEL,
    GEMINI_BUDGET,
}

/** Prompt prefix caching mechanism supported by the model/provider. */
enum class CacheStrategy {
    NONE,
    IMPLICIT,
    EXPLICIT_BREAKPOINTS,
    GEMINI_EXPLICIT,
}

/** Preferred code-editing format for the executor/agent role. */
enum class EditFormatPreference {
    SEARCH_REPLACE,
    UNIFIED_DIFF,
    CODEMOD_FIRST,
}

/**
 * 22-parameter optimal runtime preset for a specific LLM.
 * Prevents HTTP 400 parameter rejections (e.g. MiniMax temp=0, Anthropic temp+top_p conflict,
 * OpenAI/DeepSeek reasoning temperature lock, Gemini 3+ sub-1.0 temperature degradation) and tunes
 * token caps, caching, tool calling and watchdog thresholds per model.
 */
data class ModelPreset(
    val id: String,
    val displayName: String,
    val family: ModelFamily,
    val aliases: List<String> = emptyList(),
    val contextWindow: Int,
    val maxOutputTokens: Int,
    val defaultArchitectMaxOut: Int,
    val defaultEditorMaxOut: Int,
    val editorTemperature: Double?,
    val architectTemperature: Double?,
    val topP: Double?,
    val supportsTemperature: Boolean,
    val supportsTopP: Boolean,
    val thinkingMode: ThinkingMode,
    val defaultArchitectThinking: String?,
    val defaultEditorThinking: String?,
    val reasoningMaxTokens: Int?,
    val cacheStrategy: CacheStrategy,
    val supportsParallelToolCalls: Boolean,
    val supportsStrictJson: Boolean,
    val editFormat: EditFormatPreference,
    val watchdogProseLimit: Int,
) {
    /** Resolves safe temperature for [role], respecting explicit candidate sampling when supported. */
    fun effectiveTemperature(role: String, explicit: Double? = null): Double? {
        if (!supportsTemperature) return null
        val chosen = explicit ?: when (role) {
            "architect", "planner", "critic" -> architectTemperature
            "editor", "agent", "escalation", "review" -> editorTemperature
            else -> editorTemperature
        } ?: return null
        return if (family == ModelFamily.MINIMAX) chosen.coerceIn(0.01, 1.0) else chosen.coerceIn(0.0, 2.0)
    }

    /** Resolves safe top_p; never sent when the model forbids top_p or conflicts with temperature. */
    fun effectiveTopP(explicit: Double? = null): Double? {
        if (!supportsTopP) return null
        return (explicit ?: topP)?.coerceIn(0.01, 1.0)
    }

    /** Clamps [configured] output limit to the model's hard output ceiling while honoring role defaults. */
    fun effectiveMaxOut(role: String, configured: Int?): Int {
        val base = configured ?: when (role) {
            "architect", "planner" -> defaultArchitectMaxOut
            else -> defaultEditorMaxOut
        }
        return base.coerceIn(64, maxOutputTokens)
    }

    /** Resolves thinking level for [role] when supported by [thinkingMode]. */
    fun effectiveThinking(role: String, requested: String?): String? {
        if (thinkingMode == ThinkingMode.NONE) return null
        val raw = requested?.takeIf { it.isNotBlank() } ?: when (role) {
            "architect", "planner" -> defaultArchitectThinking
            "editor", "agent", "escalation" -> defaultEditorThinking
            else -> requested
        }
        return raw?.takeIf { it.isNotBlank() }
    }

    fun needsExplicitCacheBreakpoints(): Boolean = cacheStrategy == CacheStrategy.EXPLICIT_BREAKPOINTS

    /** Applies partial JSON overrides (user or adaptive harness tuner) onto this preset. */
    fun withOverride(o: JSONObject): ModelPreset = copy(
        contextWindow = o.optInt("contextWindow", contextWindow).coerceAtLeast(4_096),
        maxOutputTokens = o.optInt("maxOutputTokens", maxOutputTokens).coerceAtLeast(256),
        defaultArchitectMaxOut = o.optInt("defaultArchitectMaxOut", defaultArchitectMaxOut).coerceAtLeast(256),
        defaultEditorMaxOut = o.optInt("defaultEditorMaxOut", defaultEditorMaxOut).coerceAtLeast(256),
        editorTemperature = if (o.has("editorTemperature")) (if (o.isNull("editorTemperature")) null else o.optDouble("editorTemperature")) else editorTemperature,
        architectTemperature = if (o.has("architectTemperature")) (if (o.isNull("architectTemperature")) null else o.optDouble("architectTemperature")) else architectTemperature,
        topP = if (o.has("topP")) (if (o.isNull("topP")) null else o.optDouble("topP")) else topP,
        supportsTemperature = o.optBoolean("supportsTemperature", supportsTemperature),
        supportsTopP = o.optBoolean("supportsTopP", supportsTopP),
        thinkingMode = o.optString("thinkingMode").let { s -> ThinkingMode.entries.firstOrNull { it.name == s } ?: thinkingMode },
        defaultArchitectThinking = if (o.has("defaultArchitectThinking")) o.optString("defaultArchitectThinking").ifBlank { null } else defaultArchitectThinking,
        defaultEditorThinking = if (o.has("defaultEditorThinking")) o.optString("defaultEditorThinking").ifBlank { null } else defaultEditorThinking,
        reasoningMaxTokens = if (o.has("reasoningMaxTokens")) (if (o.isNull("reasoningMaxTokens")) null else o.optInt("reasoningMaxTokens")) else reasoningMaxTokens,
        cacheStrategy = o.optString("cacheStrategy").let { s -> CacheStrategy.entries.firstOrNull { it.name == s } ?: cacheStrategy },
        supportsParallelToolCalls = o.optBoolean("supportsParallelToolCalls", supportsParallelToolCalls),
        supportsStrictJson = o.optBoolean("supportsStrictJson", supportsStrictJson),
        editFormat = o.optString("editFormat").let { s -> EditFormatPreference.entries.firstOrNull { it.name == s } ?: editFormat },
        watchdogProseLimit = o.optInt("watchdogProseLimit", watchdogProseLimit).coerceIn(400, 8_000),
    )

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("displayName", displayName)
        .put("family", family.name)
        .put("aliases", JSONArray(aliases))
        .put("contextWindow", contextWindow)
        .put("maxOutputTokens", maxOutputTokens)
        .put("defaultArchitectMaxOut", defaultArchitectMaxOut)
        .put("defaultEditorMaxOut", defaultEditorMaxOut)
        .put("editorTemperature", editorTemperature ?: JSONObject.NULL)
        .put("architectTemperature", architectTemperature ?: JSONObject.NULL)
        .put("topP", topP ?: JSONObject.NULL)
        .put("supportsTemperature", supportsTemperature)
        .put("supportsTopP", supportsTopP)
        .put("thinkingMode", thinkingMode.name)
        .put("defaultArchitectThinking", defaultArchitectThinking ?: JSONObject.NULL)
        .put("defaultEditorThinking", defaultEditorThinking ?: JSONObject.NULL)
        .put("reasoningMaxTokens", reasoningMaxTokens ?: JSONObject.NULL)
        .put("cacheStrategy", cacheStrategy.name)
        .put("supportsParallelToolCalls", supportsParallelToolCalls)
        .put("supportsStrictJson", supportsStrictJson)
        .put("editFormat", editFormat.name)
        .put("watchdogProseLimit", watchdogProseLimit)
}

/**
 * Central registry of curated model presets across 11 LLM families, with alias/prefix resolution,
 * family-level fallback synthesis for unseen model versions, and JSON override merging.
 */
object ModelPresetRegistry {

    /** Claude from 4.6 on: it reads a million tokens, writes up to 128,000 and takes an effort, but no sampling settings. */
    private fun claude(line: String, version: String): ModelPreset {
        val slug = "claude-$line-${version.replace('.', '-')}"
        return ModelPreset(
            id = "anthropic/claude-$line-$version",
            displayName = "Claude ${line.replaceFirstChar { it.uppercase() }} $version",
            family = ModelFamily.ANTHROPIC,
            aliases = listOf(slug, "anthropic/$slug", "claude-$line-$version").distinct(),
            contextWindow = 1_000_000,
            maxOutputTokens = 128_000,
            defaultArchitectMaxOut = 32_000,
            defaultEditorMaxOut = 32_000,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = ClaudeModel.DEFAULT_EFFORT,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.EXPLICIT_BREAKPOINTS,
            supportsParallelToolCalls = true,
            supportsStrictJson = false,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        )
    }

    val PRESETS: List<ModelPreset> = listOf(
        // ---- 1. ANTHROPIC CLAUDE (17) ----
        claude("fable", "5.2"),
        claude("fable", "5.1"),
        claude("fable", "5"),
        claude("opus", "5.6"),
        claude("opus", "5.5"),
        claude("opus", "5"),
        claude("opus", "4.8"),
        claude("opus", "4.7"),
        claude("opus", "4.6"),
        claude("sonnet", "5.6"),
        claude("sonnet", "5.5"),
        claude("sonnet", "5"),
        claude("sonnet", "4.6"),
        claude("haiku", "5.5"),
        ModelPreset(
            id = "anthropic/claude-opus-4.5",
            displayName = "Claude Opus 4.5",
            family = ModelFamily.ANTHROPIC,
            aliases = listOf("claude-opus-4-5", "anthropic/claude-opus-4", "claude-opus-4"),
            contextWindow = 200_000,
            maxOutputTokens = 64_000,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.0,
            architectTemperature = 0.2,
            topP = null,
            supportsTemperature = true,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = 8_192,
            cacheStrategy = CacheStrategy.EXPLICIT_BREAKPOINTS,
            supportsParallelToolCalls = true,
            supportsStrictJson = false,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),
        ModelPreset(
            id = "anthropic/claude-sonnet-4.5",
            displayName = "Claude Sonnet 4.5",
            family = ModelFamily.ANTHROPIC,
            aliases = listOf("claude-sonnet-4-5", "anthropic/claude-sonnet-4", "claude-sonnet-4", "anthropic/claude-3.7-sonnet", "anthropic/claude-3.5-sonnet"),
            contextWindow = 200_000,
            maxOutputTokens = 64_000,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.0,
            architectTemperature = 0.2,
            topP = null,
            supportsTemperature = true,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = 4_096,
            cacheStrategy = CacheStrategy.EXPLICIT_BREAKPOINTS,
            supportsParallelToolCalls = true,
            supportsStrictJson = false,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_300,
        ),
        ModelPreset(
            id = "anthropic/claude-haiku-4.5",
            displayName = "Claude Haiku 4.5",
            family = ModelFamily.ANTHROPIC,
            aliases = listOf("claude-haiku-4-5", "anthropic/claude-3.5-haiku", "claude-3-5-haiku"),
            contextWindow = 200_000,
            maxOutputTokens = 64_000,
            defaultArchitectMaxOut = 8_192,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.0,
            architectTemperature = 0.1,
            topP = null,
            supportsTemperature = true,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "low",
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.EXPLICIT_BREAKPOINTS,
            supportsParallelToolCalls = true,
            supportsStrictJson = false,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),

        // ---- 2. OPENAI GPT / o-SERIES (6) ----
        ModelPreset(
            id = "openai/gpt-5.4-pro",
            displayName = "GPT-5.4 Pro",
            family = ModelFamily.OPENAI,
            aliases = listOf("gpt-5.4-pro", "openai/gpt-5-pro", "gpt-5-pro"),
            contextWindow = 400_000,
            maxOutputTokens = 128_000,
            defaultArchitectMaxOut = 24_576,
            defaultEditorMaxOut = 16_384,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "medium",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_800,
        ),
        ModelPreset(
            id = "openai/gpt-5.4",
            displayName = "GPT-5.4",
            family = ModelFamily.OPENAI,
            aliases = listOf("gpt-5.4", "openai/gpt-5.2", "gpt-5.2", "openai/gpt-5", "gpt-5"),
            contextWindow = 400_000,
            maxOutputTokens = 128_000,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_600,
        ),
        ModelPreset(
            id = "openai/gpt-5.3-codex",
            displayName = "GPT-5.3 Codex",
            family = ModelFamily.OPENAI,
            aliases = listOf("gpt-5.3-codex", "openai/gpt-5.2-codex", "gpt-5.2-codex", "openai/codex-mini"),
            contextWindow = 400_000,
            maxOutputTokens = 128_000,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 24_576,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),
        ModelPreset(
            id = "openai/gpt-5-mini",
            displayName = "GPT-5 Mini",
            family = ModelFamily.OPENAI,
            aliases = listOf("gpt-5-mini", "openai/gpt-5-nano", "gpt-5-nano"),
            contextWindow = 400_000,
            maxOutputTokens = 64_000,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_300,
        ),
        ModelPreset(
            id = "openai/o3",
            displayName = "OpenAI o3 / o4-mini",
            family = ModelFamily.OPENAI,
            aliases = listOf("o3", "openai/o3-pro", "openai/o4-mini", "o4-mini", "openai/o3-mini"),
            contextWindow = 200_000,
            maxOutputTokens = 100_000,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_600,
        ),
        ModelPreset(
            id = "openai/gpt-4.1",
            displayName = "GPT-4.1",
            family = ModelFamily.OPENAI,
            aliases = listOf("gpt-4.1", "openai/gpt-4.1-mini", "gpt-4.1-mini", "openai/gpt-4o", "gpt-4o"),
            contextWindow = 1_047_576,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.0,
            architectTemperature = 0.2,
            topP = 1.0,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),

        // ---- 3. GOOGLE GEMINI (8) ----
        ModelPreset(
            id = "gemini-4-neon",
            displayName = "Gemini 4 Neon",
            family = ModelFamily.GEMINI,
            aliases = listOf("google/gemini-4-neon"),
            contextWindow = 2_097_152,
            maxOutputTokens = 131_072,
            defaultArchitectMaxOut = 24_576,
            defaultEditorMaxOut = 24_576,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.GEMINI_LEVEL,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_800,
        ),
        ModelPreset(
            id = "gemini-4-carbon",
            displayName = "Gemini 4 Carbon / Argon",
            family = ModelFamily.GEMINI,
            aliases = listOf("google/gemini-4-carbon", "gemini-4-argon", "google/gemini-4-argon"),
            contextWindow = 1_048_576,
            maxOutputTokens = 131_072,
            defaultArchitectMaxOut = 20_480,
            defaultEditorMaxOut = 20_480,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.GEMINI_LEVEL,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_600,
        ),
        ModelPreset(
            id = "gemini-4-hydrogen",
            displayName = "Gemini 4 Hydrogen",
            family = ModelFamily.GEMINI,
            aliases = listOf("google/gemini-4-hydrogen"),
            contextWindow = 1_048_576,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.GEMINI_LEVEL,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),
        ModelPreset(
            id = "gemini-3.8-flash",
            displayName = "Gemini 3.8 / 3.6 Flash",
            family = ModelFamily.GEMINI,
            aliases = listOf("google/gemini-3.8-flash", "gemini-3.6-flash", "google/gemini-3.6-flash"),
            contextWindow = 1_048_576,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.GEMINI_LEVEL,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "minimal",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.GEMINI_EXPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),
        ModelPreset(
            id = "gemini-3.1-pro-preview",
            displayName = "Gemini 3.1 Pro",
            family = ModelFamily.GEMINI,
            aliases = listOf("google/gemini-3.1-pro-preview", "gemini-3-pro", "google/gemini-3-pro-preview"),
            contextWindow = 1_048_576,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 20_480,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.GEMINI_LEVEL,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.GEMINI_EXPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_600,
        ),
        ModelPreset(
            id = "gemini-3-flash-preview",
            displayName = "Gemini 3 Flash / Flash-Lite",
            family = ModelFamily.GEMINI,
            aliases = listOf("google/gemini-3-flash-preview", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite"),
            contextWindow = 1_048_576,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.GEMINI_LEVEL,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "minimal",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.GEMINI_EXPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_300,
        ),
        ModelPreset(
            id = "gemini-2.5-pro",
            displayName = "Gemini 2.5 Pro",
            family = ModelFamily.GEMINI,
            aliases = listOf("google/gemini-2.5-pro", "gemini-2.5-pro-preview"),
            contextWindow = 1_048_576,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.1,
            architectTemperature = 0.2,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.GEMINI_BUDGET,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = 8_192,
            cacheStrategy = CacheStrategy.GEMINI_EXPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_600,
        ),
        ModelPreset(
            id = "gemini-2.5-flash",
            displayName = "Gemini 2.5 Flash / Lite",
            family = ModelFamily.GEMINI,
            aliases = listOf("google/gemini-2.5-flash", "gemini-2.5-flash-lite", "google/gemini-2.5-flash-lite"),
            contextWindow = 1_048_576,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.1,
            architectTemperature = 0.2,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.GEMINI_BUDGET,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "minimal",
            reasoningMaxTokens = 2_048,
            cacheStrategy = CacheStrategy.GEMINI_EXPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_300,
        ),

        // ---- 4. DEEPSEEK (5) ----
        ModelPreset(
            id = "deepseek/deepseek-v4-pro",
            displayName = "DeepSeek V4 Pro / R2",
            family = ModelFamily.DEEPSEEK,
            aliases = listOf("deepseek-v4-pro", "deepseek/deepseek-r2", "deepseek-r2"),
            contextWindow = 1_000_000,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_500,
        ),
        ModelPreset(
            id = "deepseek/deepseek-v4.1-flash",
            displayName = "DeepSeek V4.1 Flash",
            family = ModelFamily.DEEPSEEK,
            aliases = listOf("deepseek-v4.1-flash-1017", "deepseek-v4.1-flash", "deepseek-v4-flash", "deepseek/deepseek-v4", "deepseek-flash"),
            contextWindow = 1_000_000,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.0,
            architectTemperature = 0.2,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_300,
        ),
        ModelPreset(
            id = "deepseek/deepseek-reasoner",
            displayName = "DeepSeek R1 / Reasoner",
            family = ModelFamily.DEEPSEEK,
            aliases = listOf("deepseek-reasoner", "deepseek/deepseek-r1", "deepseek-r1", "deepseek/deepseek-r1-0528"),
            contextWindow = 128_000,
            maxOutputTokens = 64_000,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = false,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_600,
        ),
        ModelPreset(
            id = "deepseek/deepseek-chat",
            displayName = "DeepSeek V3 / V3.2 Chat",
            family = ModelFamily.DEEPSEEK,
            aliases = listOf("deepseek-chat", "deepseek/deepseek-v3.2", "deepseek/deepseek-v3", "deepseek-v3", "deepseek/deepseek-chat-v3-0324"),
            contextWindow = 128_000,
            maxOutputTokens = 16_384,
            defaultArchitectMaxOut = 8_192,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.0,
            architectTemperature = 0.2,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),
        ModelPreset(
            id = "deepseek/deepseek-v3.2-speciale",
            displayName = "DeepSeek V3.2 Speciale",
            family = ModelFamily.DEEPSEEK,
            aliases = listOf("deepseek-v3.2-speciale"),
            contextWindow = 128_000,
            maxOutputTokens = 64_000,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.0,
            architectTemperature = 0.2,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),

        // ---- 5. ALIBABA QWEN (5) ----
        ModelPreset(
            id = "qwen/qwen3.8-coder",
            displayName = "Qwen 3.8 Coder / Flash",
            family = ModelFamily.QWEN,
            aliases = listOf("qwen/qwen3.8-flash", "qwen3.8-flash", "qwen3.8-coder", "qwen/qwen3-coder-plus", "qwen3-coder-plus", "qwen3-coder-flash", "qwen4-max", "qwen/qwen4-max", "qwen-4-max", "qwen/qwen-4-max", "qwen3-max"),
            contextWindow = 262_144,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.2,
            architectTemperature = 0.6,
            topP = 0.80,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_300,
        ),
        ModelPreset(
            id = "qwen/qwen3-coder",
            displayName = "Qwen3 Coder 480B",
            family = ModelFamily.QWEN,
            aliases = listOf("qwen/qwen3-coder-480b-a35b-instruct", "qwen3-coder", "qwen/qwen3-coder-30b-a3b-instruct"),
            contextWindow = 262_144,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.2,
            architectTemperature = 0.6,
            topP = 0.80,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_300,
        ),
        ModelPreset(
            id = "qwen/qwen3-235b-a22b-thinking",
            displayName = "Qwen3 235B Thinking / QwQ",
            family = ModelFamily.QWEN,
            aliases = listOf("qwen/qwen3-235b-a22b", "qwen/qwq-32b", "qwq-32b"),
            contextWindow = 131_072,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.6,
            architectTemperature = 0.6,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_500,
        ),
        ModelPreset(
            id = "qwen/qwen3-next-80b-a3b",
            displayName = "Qwen3 Next 80B / 32B",
            family = ModelFamily.QWEN,
            aliases = listOf("qwen/qwen3-32b", "qwen/qwen3-30b-a3b", "qwen3-next-80b"),
            contextWindow = 131_072,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.2,
            architectTemperature = 0.6,
            topP = 0.85,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),
        ModelPreset(
            id = "qwen/qwen2.5-coder-32b-instruct",
            displayName = "Qwen 2.5 Coder 32B",
            family = ModelFamily.QWEN,
            aliases = listOf("qwen2.5-coder-32b-instruct"),
            contextWindow = 131_072,
            maxOutputTokens = 16_384,
            defaultArchitectMaxOut = 8_192,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.1,
            architectTemperature = 0.3,
            topP = 0.85,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_100,
        ),

        // ---- 6. Z.AI / ZHIPU GLM (3) ----
        ModelPreset(
            id = "z-ai/glm-5",
            displayName = "GLM-5",
            family = ModelFamily.ZHIPU_GLM,
            aliases = listOf("glm-5", "thudm/glm-5"),
            contextWindow = 200_000,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.2,
            architectTemperature = 0.6,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),
        ModelPreset(
            id = "z-ai/glm-4.7",
            displayName = "GLM-4.7 / 4.6",
            family = ModelFamily.ZHIPU_GLM,
            aliases = listOf("glm-4.7", "z-ai/glm-4.6", "glm-4.6", "z-ai/glm-4.5", "glm-4.5"),
            contextWindow = 200_000,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.2,
            architectTemperature = 0.6,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),
        ModelPreset(
            id = "z-ai/glm-4.7-flash",
            displayName = "GLM-4.7 Flash / Air",
            family = ModelFamily.ZHIPU_GLM,
            aliases = listOf("glm-4.7-flash", "z-ai/glm-4.5-air", "glm-4.5-air"),
            contextWindow = 128_000,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 8_192,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.1,
            architectTemperature = 0.4,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "low",
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),

        // ---- 7. MINIMAX (3) — Note: MiniMax rejects temperature <= 0.0; requires (0.0, 1.0]! ----
        ModelPreset(
            id = "minimax/minimax-m2.5",
            displayName = "MiniMax M2.5",
            family = ModelFamily.MINIMAX,
            aliases = listOf("minimax-m2.5", "minimax/minimax-m2.5-highspeed"),
            contextWindow = 204_800,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.EXPLICIT_BREAKPOINTS,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),
        ModelPreset(
            id = "minimax/minimax-m2.1",
            displayName = "MiniMax M2.1 / M2",
            family = ModelFamily.MINIMAX,
            aliases = listOf("minimax-m2.1", "minimax/minimax-m2", "minimax-m2"),
            contextWindow = 204_800,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.EXPLICIT_BREAKPOINTS,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),
        ModelPreset(
            id = "minimax/minimax-m1",
            displayName = "MiniMax M1",
            family = ModelFamily.MINIMAX,
            aliases = listOf("minimax-m1"),
            contextWindow = 1_000_000,
            maxOutputTokens = 40_000,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = false,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),

        // ---- 8. xAI GROK (3) ----
        ModelPreset(
            id = "x-ai/grok-4",
            displayName = "Grok 4",
            family = ModelFamily.XAI_GROK,
            aliases = listOf("grok-4", "x-ai/grok-4.20", "grok-4.20"),
            contextWindow = 256_000,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_500,
        ),
        ModelPreset(
            id = "x-ai/grok-code-fast-1",
            displayName = "Grok Code Fast 1",
            family = ModelFamily.XAI_GROK,
            aliases = listOf("grok-code-fast-1"),
            contextWindow = 256_000,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.1,
            architectTemperature = 0.3,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "low",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_100,
        ),
        ModelPreset(
            id = "x-ai/grok-3-mini",
            displayName = "Grok 3 / 3 Mini",
            family = ModelFamily.XAI_GROK,
            aliases = listOf("grok-3-mini", "x-ai/grok-3", "grok-3"),
            contextWindow = 131_072,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.1,
            architectTemperature = 0.3,
            topP = null,
            supportsTemperature = true,
            supportsTopP = false,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_300,
        ),

        // ---- 9. MOONSHOT KIMI & AZURE FOUNDRY (4) ----
        ModelPreset(
            id = "moonshotai/kimi-k3.1-pro",
            displayName = "Kimi K3.1 Pro",
            family = ModelFamily.MOONSHOT_KIMI,
            aliases = listOf("Kimi-K3.1-Pro", "kimi-k3.1-pro", "kimi-k3-1-pro", "moonshotai/kimi-k3-1-pro"),
            contextWindow = 262_144,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.6,
            architectTemperature = 0.6,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_500,
        ),
        ModelPreset(
            id = "moonshotai/kimi-k2.5",
            displayName = "Kimi K2.5",
            family = ModelFamily.MOONSHOT_KIMI,
            aliases = listOf("kimi-k2.5", "moonshotai/kimi-k2-thinking", "kimi-k2-thinking"),
            contextWindow = 262_144,
            maxOutputTokens = 65_536,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 1.0,
            architectTemperature = 1.0,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "high",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),
        ModelPreset(
            id = "moonshotai/kimi-k2",
            displayName = "Kimi K2 (0905 / Instruct)",
            family = ModelFamily.MOONSHOT_KIMI,
            aliases = listOf("kimi-k2", "moonshotai/kimi-k2-0905", "moonshotai/kimi-k2-instruct"),
            contextWindow = 262_144,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.6,
            architectTemperature = 0.6,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_300,
        ),
        ModelPreset(
            id = "moonshotai/kimi-dev-72b",
            displayName = "Kimi Dev 72B",
            family = ModelFamily.MOONSHOT_KIMI,
            aliases = listOf("kimi-dev-72b"),
            contextWindow = 131_072,
            maxOutputTokens = 16_384,
            defaultArchitectMaxOut = 8_192,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.2,
            architectTemperature = 0.4,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = false,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),

        // ---- 10. MISTRAL DEVSTRAL / CODESTRAL (3) ----
        ModelPreset(
            id = "mistralai/devstral-medium",
            displayName = "Devstral Medium",
            family = ModelFamily.MISTRAL,
            aliases = listOf("devstral-medium", "mistralai/devstral-2512", "devstral-2"),
            contextWindow = 262_144,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.0,
            architectTemperature = 0.2,
            topP = 1.0,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.NONE,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),
        ModelPreset(
            id = "mistralai/devstral-small",
            displayName = "Devstral Small",
            family = ModelFamily.MISTRAL,
            aliases = listOf("devstral-small", "mistralai/devstral-small-2507"),
            contextWindow = 131_072,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 8_192,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.0,
            architectTemperature = 0.2,
            topP = 1.0,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.NONE,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_100,
        ),
        ModelPreset(
            id = "mistralai/codestral-2508",
            displayName = "Codestral 2508 / Mistral Large",
            family = ModelFamily.MISTRAL,
            aliases = listOf("codestral-2508", "mistralai/codestral-latest", "mistralai/mistral-large", "codestral"),
            contextWindow = 256_000,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 16_384,
            editorTemperature = 0.0,
            architectTemperature = 0.2,
            topP = 1.0,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.NONE,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),

        // ---- 11. META LLAMA & NVIDIA NEMOTRON (3) ----
        ModelPreset(
            id = "nvidia/nemotron-3-ultra",
            displayName = "NVIDIA Nemotron 3 Ultra",
            family = ModelFamily.META_LLAMA_NEMOTRON,
            aliases = listOf("nemotron-3-ultra", "nvidia/llama-3.3-nemotron-super-49b-v1.5", "nvidia/llama-3.1-nemotron-ultra-253b-v1"),
            contextWindow = 131_072,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.6,
            architectTemperature = 0.6,
            topP = 0.95,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.EFFORT,
            defaultArchitectThinking = "medium",
            defaultEditorThinking = "low",
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.NONE,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_400,
        ),
        ModelPreset(
            id = "meta-llama/llama-4-maverick",
            displayName = "Llama 4 Maverick / Scout",
            family = ModelFamily.META_LLAMA_NEMOTRON,
            aliases = listOf("llama-4-maverick", "meta-llama/llama-4-scout", "llama-4-scout"),
            contextWindow = 1_048_576,
            maxOutputTokens = 32_768,
            defaultArchitectMaxOut = 12_288,
            defaultEditorMaxOut = 12_288,
            editorTemperature = 0.1,
            architectTemperature = 0.3,
            topP = 0.9,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.NONE,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),
        ModelPreset(
            id = "meta-llama/llama-3.3-70b-instruct",
            displayName = "Llama 3.3 70B Instruct",
            family = ModelFamily.META_LLAMA_NEMOTRON,
            aliases = listOf("llama-3.3-70b-instruct"),
            contextWindow = 131_072,
            maxOutputTokens = 16_384,
            defaultArchitectMaxOut = 8_192,
            defaultEditorMaxOut = 8_192,
            editorTemperature = 0.1,
            architectTemperature = 0.3,
            topP = 0.9,
            supportsTemperature = true,
            supportsTopP = true,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.NONE,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_100,
        ),
        // AWS model card, read on 2026-12-22. Ergo always reasons at one fixed effort and part of the output limit goes to
        // that, so AWS asks for a limit of at least 8,192 tokens; below it answers come back empty.
        ModelPreset(
            id = "amazon.ergo-1.0",
            displayName = "Amazon Ergo 1.0",
            family = ModelFamily.AMAZON,
            aliases = listOf("ergo-1.0"),
            contextWindow = 1_048_568,
            maxOutputTokens = 131_072,
            defaultArchitectMaxOut = 16_384,
            defaultEditorMaxOut = 16_384,
            editorTemperature = null,
            architectTemperature = null,
            topP = null,
            supportsTemperature = false,
            supportsTopP = false,
            thinkingMode = ThinkingMode.NONE,
            defaultArchitectThinking = null,
            defaultEditorThinking = null,
            reasoningMaxTokens = null,
            cacheStrategy = CacheStrategy.IMPLICIT,
            supportsParallelToolCalls = true,
            supportsStrictJson = true,
            editFormat = EditFormatPreference.SEARCH_REPLACE,
            watchdogProseLimit = 1_200,
        ),
    )

    private val byExact: Map<String, ModelPreset> by lazy {
        val map = LinkedHashMap<String, ModelPreset>()
        for (p in PRESETS) {
            map[normalize(p.id)] = p
            for (alias in p.aliases) map[normalize(alias)] = p
        }
        map
    }

    /** Claude on Anthropic's own API, the current models first. */
    val ANTHROPIC_CURATED_MODELS: List<String> = listOf(
        "claude-opus-5-6",
        "claude-sonnet-5-6",
        "claude-haiku-5-5",
        "claude-fable-5-2",
        "claude-opus-5-5",
        "claude-sonnet-5-5",
        "claude-opus-4-6",
        "claude-sonnet-4-6",
        "claude-haiku-4-5",
    )

    /** The efforts a person can choose for [modelId], lowest first. Those above "high" show only where the model has them. */
    fun effortChoices(modelId: String): List<String> = ClaudeModel(modelId).efforts.ifEmpty { listOf("low", "medium", "high") }

    val BEDROCK_CURATED_MODELS: List<String> = listOf(
        "us.anthropic.claude-opus-5-6",
        "us.anthropic.claude-sonnet-5-6",
        "us.anthropic.claude-haiku-5-5",
        "anthropic.claude-sonnet-4-6",
        "anthropic.claude-opus-4-6",
        "anthropic.claude-haiku-4-5",
        "us.anthropic.claude-sonnet-4-6-v1:0",
        "us.anthropic.claude-opus-4-6-v1:0",
        "us.anthropic.claude-sonnet-4-5-20250929-v1:0",
        "us.anthropic.claude-opus-4-5-20251101-v1:0",
        "deepseek.r1-v1:0",
        "qwen.qwen3-coder-480b-a35b-v1:0",
        "meta.llama3-3-70b-instruct-v1:0",
        "mistral.mistral-large-2407-v1:0",
        "openai.gpt-oss-120b-1:0",
        "amazon.nova-pro-v1:0",
        "amazon.nova-2-lite-v1:0",
        "global.amazon.ergo-1.0",
        "us.amazon.ergo-1.0",
    )

    val AZURE_AI_CURATED_MODELS: List<String> = listOf(
        "gpt-5.4",
        "gpt-5.4-pro",
        "gpt-5.3-codex",
        "gpt-5-mini",
        "gpt-4.1",
        "o3",
        "o4-mini",
        "Kimi-K3.1-Pro",
        "MAI-Thinking-1",
        "DeepSeek-R1",
        "DeepSeek-V3-0324",
        "Llama-3.3-70B-Instruct",
        "grok-3",
        "Mistral-Large-2411",
    )

    /** Normalizes provider prefixes (`openrouter/`, `nvidia_nim/`, `amd_tokenlab/`, `aws_bedrock/`, `azure_ai/`, `models/`, `:free`, `:thinking` tags) for lookup. */
    fun normalize(modelId: String): String =
        modelId.trim().lowercase()
            .removePrefix("openrouter/")
            .removePrefix("nvidia_nim/")
            .removePrefix("nvidia-nim/")
            .removePrefix("nim/")
            .removePrefix("amd_tokenlab/")
            .removePrefix("amd-tokenlab/")
            .removePrefix("tokenlab/")
            .removePrefix("aws_bedrock/")
            .removePrefix("aws-bedrock/")
            .removePrefix("bedrock/")
            .removePrefix("azure_ai/")
            .removePrefix("azure-ai/")
            .removePrefix("azure/")
            .removePrefix("models/")
            .removePrefix("~")
            .substringBefore(':')
            .trim()

    /** NVIDIA NIM model kimliklerini (`nvidia_nim/`, `nim/`, `nvidia/`, `meta/`, `deepseek-ai/`) normalleştirir. */
    fun normalizeNvidiaNimId(modelId: String): String =
        normalize(modelId)
            .replace("meta/llama-", "meta-llama/llama-")
            .replace("deepseek-ai/", "deepseek/")

    /**
     * Request field that caps output tokens for [modelId]. OpenAI reasoning models (o1, o3, o4 and gpt-5 families) reject
     * `max_tokens` with HTTP 400 and accept only `max_completion_tokens`. Every other model keeps `max_tokens`.
     * The provider prefix (`openai/`, `azure_ai/`, ...) is ignored.
     */
    fun maxOutputParamName(modelId: String): String {
        val bare = modelId.trim().lowercase().substringAfterLast('/').removePrefix("openai.")
        return if (OPENAI_COMPLETION_TOKEN_REGEX.containsMatchIn(bare)) MAX_COMPLETION_TOKENS else MAX_TOKENS
    }

    const val MAX_TOKENS = "max_tokens"
    const val MAX_COMPLETION_TOKENS = "max_completion_tokens"
    private val OPENAI_COMPLETION_TOKEN_REGEX = Regex("""^(?:o[134](?:[-.:]|$)|gpt-5(?:[-.:]|$))""")

    /** AWS Bedrock ve Azure AI model kimliklerini (`us.anthropic.claude-...`, `deepseek.r1-v1:0`, `azure_ai/gpt-5.4`) normalleştirir. */
    fun normalizeCloudId(modelId: String): String {
        var id = normalizeNvidiaNimId(modelId)
        for (regionPrefix in listOf("us.", "eu.", "ap.", "global.")) {
            if (id.startsWith(regionPrefix)) {
                id = id.removePrefix(regionPrefix)
                break
            }
        }
        id = id
            .replace(Regex("^anthropic\\."), "anthropic/")
            .replace(Regex("^deepseek\\."), "deepseek/")
            .replace(Regex("^qwen\\."), "qwen/")
            .replace(Regex("^meta\\.llama3-3-"), "meta-llama/llama-3.3-")
            .replace(Regex("^meta\\."), "meta-llama/")
            .replace(Regex("^mistral\\."), "mistralai/")
            .replace(Regex("^openai\\."), "openai/")
            .replace(Regex("-v\\d+$"), "")
        if (id == "deepseek/r1") id = "deepseek/deepseek-reasoner"
        return id
    }

    /** Bilinmeyen bir NVIDIA NIM modeli için güvenli varsayılan 22-parametreli önayar üretir. */
    fun defaultNvidiaNimPreset(modelId: String): ModelPreset {
        val norm = normalizeNvidiaNimId(modelId)
        val base = PRESETS.first { it.id == "nvidia/nemotron-3-ultra" }
        return base.copy(
            id = norm.ifBlank { "nvidia/nemotron-3-ultra" },
            displayName = modelId.trim().ifBlank { "NVIDIA NIM" },
        )
    }

    /** AMD Token Lab model kimliklerini (`amd_tokenlab/`, `amd-tokenlab/`, `tokenlab/`) normalleştirir. */
    fun normalizeAmdTokenLabId(modelId: String): String = normalize(modelId)

    /** Bilinmeyen bir AMD Token Lab modeli için güvenli varsayılan önayar üretir. */
    fun defaultAmdTokenLabPreset(modelId: String): ModelPreset {
        val norm = normalizeAmdTokenLabId(modelId)
        val base = PRESETS.first { it.id == "deepseek/deepseek-v4.1-flash" }
        return base.copy(
            id = norm.ifBlank { "deepseek/deepseek-v4.1-flash" },
            displayName = modelId.trim().ifBlank { "AMD Token Lab" },
            contextWindow = if (norm.contains("deepseek") && norm.contains("v4")) base.contextWindow else 163_840,
            editorTemperature = 0.1,
            architectTemperature = 0.2,
            thinkingMode = if (norm.contains("deepseek") && norm.contains("v4")) base.thinkingMode else ThinkingMode.NONE,
            defaultArchitectThinking = if (norm.contains("deepseek") && norm.contains("v4")) base.defaultArchitectThinking else null,
            defaultEditorThinking = if (norm.contains("deepseek") && norm.contains("v4")) base.defaultEditorThinking else null,
        )
    }

    fun families(): List<ModelFamily> = ModelFamily.entries

    fun presetsByFamily(family: ModelFamily): List<ModelPreset> = PRESETS.filter { it.family == family }

    /**
     * Resolves the optimal [ModelPreset] for [modelId], applying optional JSON overrides
     * (`{ "modelId": { "editorTemperature": 0.1, ... } }`).
     */
    fun resolve(modelId: String, overridesJson: String? = null): ModelPreset {
        val norm = normalize(modelId)
        val nimNorm = normalizeNvidiaNimId(modelId)
        val cloudNorm = normalizeCloudId(modelId)
        val bare = cloudNorm.substringAfterLast('/')
        val base = byExact[norm]
            ?: byExact[nimNorm]
            ?: byExact[cloudNorm]
            ?: byExact[bare]
            ?: PRESETS.flatMap { p -> (listOf(p.id) + p.aliases).map { normalize(it) to p } }
                .filter { (k, _) ->
                    norm.startsWith(k) || nimNorm.startsWith(k) || cloudNorm.startsWith(k) ||
                        bare.startsWith(k.substringAfterLast('/'))
                }
                .maxByOrNull { it.first.length }?.second
            ?: synthesizeFallback(cloudNorm)

        if (overridesJson.isNullOrBlank()) return base
        val root = runCatching { JSONObject(overridesJson) }.getOrNull() ?: return base
        val ov = root.optJSONObject(modelId)
            ?: root.optJSONObject(norm)
            ?: root.optJSONObject(bare)
            ?: root.optJSONObject(base.id)
            ?: return base
        return base.withOverride(ov)
    }

    /** True when [modelId] supports thinking/reasoning tokens (Gemini 4/3/2.5, DeepSeek V4/R1/R2, Qwen 4 Max, Opus/Sonnet, etc.). */
    fun supportsThinking(modelId: String): Boolean {
        val m = modelId.lowercase().trim()
        if (m.isBlank()) return false
        if (m.contains("tts") || m.contains("image") || m.contains("embedding")) return false
        if (resolve(modelId).thinkingMode != ThinkingMode.NONE) return true
        return m.contains("gemini-4") ||
            m.contains("gemini-3") ||
            m.contains("gemini-2.5") ||
            (m.contains("deepseek") && (m.contains("v4") || m.contains("r1") || m.contains("r2") || m.contains("reason") || m.contains("think"))) ||
            (m.contains("qwen") && (m.contains("qwen4") || m.contains("qwen-4") || m.contains("qwen3-max") || m.contains("thinking") || m.contains("qwq"))) ||
            (m.contains("claude") && (m.contains("opus") || m.contains("sonnet"))) ||
            m.contains("thinking") ||
            m.contains("reason")
    }

    /** Synthesizes a family-aware safe preset for unseen future model versions. */
    private fun synthesizeFallback(norm: String): ModelPreset = when {
        norm.contains("claude") || norm.startsWith("anthropic/") ->
            PRESETS.first { it.id == "anthropic/claude-opus-5.6" }.copy(id = norm, displayName = norm)
        norm.startsWith("openai/o") || Regex("^o[1345](-|$)").containsMatchIn(norm.substringAfterLast('/')) || norm.contains("gpt-5") ->
            PRESETS.first { it.id == "openai/gpt-5.4" }.copy(id = norm, displayName = norm)
        norm.contains("gpt-") || norm.startsWith("openai/") ->
            PRESETS.first { it.id == "openai/gpt-4.1" }.copy(id = norm, displayName = norm)
        norm.contains("gemini-4") ->
            PRESETS.first { it.id == "gemini-4-carbon" }.copy(id = norm, displayName = norm)
        norm.contains("gemini-3") ->
            PRESETS.first { it.id == "gemini-3.8-flash" }.copy(id = norm, displayName = norm)
        norm.contains("gemini") ->
            PRESETS.first { it.id == "gemini-2.5-flash" }.copy(id = norm, displayName = norm)
        norm.contains("deepseek") && (norm.contains("v4") || norm.contains("r1") || norm.contains("r2") || norm.contains("reason")) ->
            PRESETS.first { it.id == "deepseek/deepseek-v4-pro" }.let { v4 ->
                // Only V4 is known to read a million tokens.
                v4.copy(id = norm, displayName = norm, contextWindow = if (norm.contains("v4")) v4.contextWindow else 163_840)
            }
        norm.contains("deepseek") ->
            PRESETS.first { it.id == "deepseek/deepseek-chat" }.copy(id = norm, displayName = norm)
        norm.contains("qwen4") || norm.contains("qwen-4") || norm.contains("qwen3-max") || norm.contains("thinking") || norm.contains("qwq") ->
            PRESETS.first { it.id == "qwen/qwen3.8-coder" }.copy(id = norm, displayName = norm)
        norm.contains("qwen") ->
            PRESETS.first { it.id == "qwen/qwen3-coder" }.copy(id = norm, displayName = norm)
        norm.contains("glm") || norm.startsWith("z-ai/") || norm.startsWith("thudm/") ->
            PRESETS.first { it.id == "z-ai/glm-4.7" }.copy(id = norm, displayName = norm)
        norm.contains("minimax") ->
            PRESETS.first { it.id == "minimax/minimax-m2.5" }.copy(id = norm, displayName = norm)
        norm.contains("grok") || norm.startsWith("x-ai/") ->
            PRESETS.first { it.id == "x-ai/grok-code-fast-1" }.copy(id = norm, displayName = norm)
        norm.contains("kimi") || norm.startsWith("moonshot") ->
            PRESETS.first { it.id == "moonshotai/kimi-k2" }.copy(id = norm, displayName = norm)
        norm.contains("mistral") || norm.contains("codestral") || norm.contains("devstral") ->
            PRESETS.first { it.id == "mistralai/devstral-medium" }.copy(id = norm, displayName = norm)
        norm.contains("nemotron") || norm.startsWith("nvidia/") ->
            defaultNvidiaNimPreset(norm)
        norm.contains("gemma") ->
            defaultAmdTokenLabPreset(norm)
        norm.contains("llama") || norm.startsWith("meta-llama/") || norm.startsWith("meta/") ->
            PRESETS.first { it.id == "meta-llama/llama-3.3-70b-instruct" }.copy(id = norm, displayName = norm)
        else ->
            PRESETS.first { it.id == "nvidia/nemotron-3-ultra" }.copy(
                id = norm,
                displayName = norm,
                editorTemperature = 0.1,
                architectTemperature = 0.2,
                thinkingMode = ThinkingMode.NONE,
                defaultArchitectThinking = null,
                defaultEditorThinking = null,
            )
    }

    /** Updates or clears a single model's JSON override entry inside [existingJson]. */
    fun putOverride(existingJson: String, modelId: String, patch: JSONObject?): String {
        val root = runCatching { JSONObject(existingJson) }.getOrDefault(JSONObject())
        val key = normalize(modelId)
        if (patch == null || patch.length() == 0) {
            root.remove(modelId)
            root.remove(key)
        } else {
            val cur = root.optJSONObject(key) ?: JSONObject()
            patch.keys().forEach { k -> cur.put(k, patch.get(k)) }
            root.put(key, cur)
        }
        return root.toString()
    }
}
