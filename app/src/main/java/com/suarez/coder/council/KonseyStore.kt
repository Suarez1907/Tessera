package com.suarez.coder.council

import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.AmdTokenLabProvider
import com.suarez.coder.llm.NvidiaNimProvider
import com.suarez.coder.llm.OpenRouterCatalog
import java.io.File

/**
 * Atomic JSON persistence for the pinned Konsey group chat session.
 */
class KonseyStore(private val file: File) {

    @Synchronized
    fun load(): KonseyState {
        if (!file.exists() || file.length() == 0L) return KonseyState()
        val parsed = runCatching { KonseyState.fromJson(file.readText()) }.getOrElse { KonseyState() }
        // If app terminated mid-debate, normalize active speaker/phase so the saved thread remains readable.
        return if (parsed.isDebateActive) {
            val settledPhase = if (parsed.latestVerdict != null) KonseyPhase.COMPLETE else KonseyPhase.IDLE
            parsed.copy(
                phase = settledPhase,
                activeSpeakerName = null,
                activeSpeakerModel = null,
                activeSpeakerPreview = "",
                paused = false,
            )
        } else {
            parsed
        }
    }

    @Synchronized
    fun save(state: KonseyState) {
        file.parentFile?.mkdirs()
        val json = state.toJson().toString()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(file)) {
            file.writeText(json)
            tmp.delete()
        }
    }

    @Synchronized
    fun clear() {
        save(KonseyState())
    }
}

/**
 * Seeds the 5–6 member Konsey roster & Chairman from configured providers without ever reading
 * or mutating locked RoleRoutingMatrix bindings.
 */
object KonseyConfigSeeder {

    fun resolveOrSeed(settings: Settings): KonseyConfig {
        KonseyConfig.fromJson(settings.konseyConfigJson)?.let { return it.sanitized() }
        return autoSeedFromSettings(settings)
    }

    fun autoSeedFromSettings(settings: Settings): KonseyConfig {
        val configured = LinkedHashMap<Provider, List<String>>()
        for (provider in Provider.entries) {
            if (settings.keyFor(provider).isBlank()) continue
            val candidates = curatedModelsFor(settings, provider)
            if (candidates.isNotEmpty()) {
                configured[provider] = candidates
            }
        }
        return KonseyConfig.autoSeed(configured)
    }

    fun curatedModelsFor(settings: Settings, provider: Provider): List<String> = when (provider) {
        Provider.AWS_BEDROCK -> (
            listOf("global.amazon.ergo-1.0", "amazon.nova-pro-v1:0") +
                settings.awsBedrockCatalog +
                listOf(settings.awsBedrockModel) +
                ModelPresetRegistry.BEDROCK_CURATED_MODELS
            )
        Provider.QWEN -> (
            listOf("qwen4-max", "qwen3-coder-plus", "qwen3-max", settings.qwenModel)
            )
        Provider.NVIDIA_NIM -> (
            listOf("nemotron-3-ultra-550b") +
                settings.nvidiaNimCatalog +
                listOf(settings.nvidiaNimModel) +
                NvidiaNimProvider.CURATED_MODELS
            )
        Provider.AMD_TOKENLAB -> (
            settings.amdTokenLabCatalog +
                listOf(settings.amdTokenLabModel) +
                AmdTokenLabProvider.CURATED_MODELS
            )
        Provider.GEMINI -> (
            listOf("gemini-4-hydrogen", "gemini-4-neon", "gemini-3.8-flash", "gemini-2.5-pro", settings.geminiModel)
            )
        Provider.AZURE_AI -> (
            settings.azureAiCatalog +
                listOf(settings.azureAiModel) +
                ModelPresetRegistry.AZURE_AI_CURATED_MODELS
            )
        Provider.OPENROUTER -> {
            val metaKeys = OpenRouterCatalog.fromMeta(settings.openrouterMeta).keys.take(12).toList()
            listOf(settings.openrouterModel) + metaKeys + listOf(
                "anthropic/claude-sonnet-4.6",
                "openai/gpt-5.4",
                "deepseek/deepseek-v4-pro",
                "qwen/qwen3.8-coder",
            )
        }
        Provider.ANTHROPIC -> listOf(
            settings.anthropicModel,
            "claude-sonnet-4-6",
            "claude-opus-4-6",
            "claude-haiku-4-5",
        )
        Provider.DEEPSEEK -> listOf(
            settings.deepseekModel,
            "deepseek-reasoner",
            "deepseek-chat",
        )
    }.map { it.trim() }.filter { it.isNotBlank() }.distinct()

    fun allSelectableModels(settings: Settings, baseOptions: List<ModelRef>): List<ModelRef> {
        val keys = LinkedHashSet<String>()
        baseOptions.forEach { keys += it.key }
        Provider.entries.forEach { p ->
            curatedModelsFor(settings, p).forEach { m ->
                keys += "${p.name.lowercase()}/$m"
            }
        }
        return keys.mapNotNull { ModelRef.parse(it) }
            .sortedWith(compareBy({ it.provider.ordinal }, { it.model }))
    }

    fun buildKodcuMissionPrompt(verdict: ChairmanVerdict): String = buildString {
        appendLine("Konsey Onaylı Karar Uygulama Görevi (allowAutoMerge = false — PR aç, asla otomatik merge etme):")
        appendLine()
        appendLine("## Gündem / Konu")
        appendLine(verdict.topic)
        appendLine()
        appendLine("## Konsey Başkanı Nihai Önerisi (${verdict.chairmanDisplayName})")
        appendLine(verdict.recommendation)
        if (verdict.consensusSummary.isNotBlank()) {
            appendLine()
            appendLine("## Üye Uzlaşma / Anonim Oylama Özeti")
            appendLine(verdict.consensusSummary)
        }
        if (verdict.openRisks.isNotEmpty()) {
            appendLine()
            appendLine("## Dikkat Edilecek Riskler & Açık Sorular")
            verdict.openRisks.forEach { r -> appendLine("- $r") }
        }
    }.trim()
}
