package com.suarez.coder.ui

import androidx.lifecycle.viewModelScope
import com.suarez.coder.data.Provider
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import kotlinx.coroutines.launch

// ---- Model choices ----

fun ChatViewModel.modelOptions(): List<ModelRef> {
    val keys = LinkedHashSet<String>()
    keys += settings.modelCatalog
    keys +=
        listOf(
            "gemini/gemini-4-neon",
            "gemini/gemini-2.5-pro",
            "gemini/gemini-2.5-flash",
            "gemini/gemini-2.5-flash-lite",
            "deepseek/deepseek-chat",
            "deepseek/deepseek-reasoner",
        )
    if (settings.openrouterKey.isNotBlank()) keys += "openrouter/" + settings.openrouterModel
    if (settings.anthropicKey.isNotBlank()) keys += com.suarez.coder.llm.ModelPresetRegistry.ANTHROPIC_CURATED_MODELS.map { "anthropic/$it" }
    if (settings.qwenKey.isNotBlank()) {
        keys +=
            listOf(
                "qwen/qwen3-coder-plus",
                "qwen/qwen3-coder-flash",
                "qwen/qwen3-max",
            )
    }
    if (settings.nvidiaNimKey.isNotBlank() || settings.nvidiaNimCatalog.isNotEmpty()) {
        keys +=
            (settings.nvidiaNimCatalog + com.suarez.coder.llm.NvidiaNimProvider.CURATED_MODELS)
                .distinct()
                .map { "nvidia_nim/$it" }
    }
    if (settings.amdTokenLabKey.isNotBlank() || settings.amdTokenLabCatalog.isNotEmpty()) {
        keys +=
            (settings.amdTokenLabCatalog + com.suarez.coder.llm.AmdTokenLabProvider.CURATED_MODELS)
                .distinct()
                .map { "amd_tokenlab/$it" }
    }
    if (settings.awsBedrockKey.isNotBlank() || settings.awsBedrockCatalog.isNotEmpty()) {
        keys +=
            (settings.awsBedrockCatalog + com.suarez.coder.llm.ModelPresetRegistry.BEDROCK_CURATED_MODELS)
                .distinct()
                .map { "aws_bedrock/$it" }
    }
    if (settings.azureAiKey.isNotBlank() || settings.azureAiCatalog.isNotEmpty()) {
        keys +=
            (settings.azureAiCatalog + com.suarez.coder.llm.ModelPresetRegistry.AZURE_AI_CURATED_MODELS)
                .distinct()
                .map { "azure_ai/$it" }
    }
    settings.roleRoutingMatrix.bindings.values.forEach { b ->
        b.toModelRef()?.let { keys += it.key }
    }
    keys +=
        listOf(
            agent.singleRef(Provider.GEMINI).key,
            agent.singleRef(Provider.DEEPSEEK).key,
            agent.singleRef(Provider.ANTHROPIC).key,
            agent.singleRef(Provider.QWEN).key,
            agent.singleRef(Provider.NVIDIA_NIM).key,
            agent.singleRef(Provider.AMD_TOKENLAB).key,
            agent.singleRef(Provider.AWS_BEDROCK).key,
            agent.singleRef(Provider.AZURE_AI).key,
            settings.architectModel,
            settings.editorModel,
        )
    return keys.mapNotNull { ModelRef.parse(it) }.sortedWith(compareBy({ it.provider.ordinal }, { it.model }))
}

fun ChatViewModel.modelOptionsFor(provider: Provider): List<String> {
    val fromOptions = modelOptions().filter { it.provider == provider }.map { it.model }
    val extra =
        when (provider) {
            Provider.NVIDIA_NIM -> settings.nvidiaNimCatalog + com.suarez.coder.llm.NvidiaNimProvider.CURATED_MODELS
            Provider.AMD_TOKENLAB -> settings.amdTokenLabCatalog + com.suarez.coder.llm.AmdTokenLabProvider.CURATED_MODELS
            Provider.ANTHROPIC -> com.suarez.coder.llm.ModelPresetRegistry.ANTHROPIC_CURATED_MODELS
            Provider.QWEN -> listOf("qwen3-coder-plus", "qwen3-coder-flash", "qwen3-max")
            Provider.DEEPSEEK -> listOf("deepseek-chat", "deepseek-reasoner")
            Provider.GEMINI -> listOf("gemini-4-neon", "gemini-2.5-pro", "gemini-2.5-flash", "gemini-2.5-flash-lite")
            Provider.OPENROUTER -> listOf(settings.openrouterModel)
            Provider.AWS_BEDROCK -> settings.awsBedrockCatalog + com.suarez.coder.llm.ModelPresetRegistry.BEDROCK_CURATED_MODELS
            Provider.AZURE_AI -> settings.azureAiCatalog + com.suarez.coder.llm.ModelPresetRegistry.AZURE_AI_CURATED_MODELS
        }
    return (listOf(settings.modelFor(provider)) + fromOptions + extra)
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()
}

fun ChatViewModel.selectSingle(ref: ModelRef) {
    settings.provider = ref.provider
    settings.setModelFor(ref.provider, ref.model)
    settings.roleBindingFor(com.suarez.coder.data.AgentRole.AGENT)?.let { existing ->
        settings.setRoleBinding(
            com.suarez.coder.data.AgentRole.AGENT,
            existing.copy(provider = ref.provider, modelId = ref.model),
        )
    }
    refreshSettings()
}

fun ChatViewModel.priceLabel(ref: ModelRef): String {
    val p = if (ref.provider == Provider.AMD_TOKENLAB && agent.isFreeModel(ref)) {
        com.suarez.coder.cost.Price(0.0, 0.0, 0.0)
    } else {
        agent.price(ref.model)
    }
    return String.format(java.util.Locale.US, "$%.2f / $%.2f 1M", p.input, p.output) + if (agent.supportsVision(ref)) " · 🖼" else ""
}

fun ChatViewModel.selectArchitect(ref: ModelRef) {
    settings.architectModel = ref.key
    settings.roleBindingFor(com.suarez.coder.data.AgentRole.ARCHITECT)?.let { existing ->
        settings.setRoleBinding(
            com.suarez.coder.data.AgentRole.ARCHITECT,
            existing.copy(provider = ref.provider, modelId = ref.model),
        )
    }
    refreshSettings()
}

fun ChatViewModel.selectEditor(ref: ModelRef) {
    settings.editorModel = ref.key
    settings.roleBindingFor(com.suarez.coder.data.AgentRole.IMPLEMENTER)?.let { existing ->
        settings.setRoleBinding(
            com.suarez.coder.data.AgentRole.IMPLEMENTER,
            existing.copy(provider = ref.provider, modelId = ref.model),
        )
    }
    refreshSettings()
}

fun ChatViewModel.setArchitectMode(on: Boolean) {
    settings.architectMode = on
    refreshSettings()
}

/** The model that does the work of the next message. */
fun ChatViewModel.workerModel(): String = com.suarez.coder.llm.RoleBindingResolver.resolve(settings, com.suarez.coder.data.AgentRole.IMPLEMENTER).ref.model

/** The same for a job on the runner, where the choice on the chat screen comes before the role's unless that is locked. */
internal fun ChatViewModel.modelOfNextJob(): ModelRef =
    com.suarez.coder.llm.RoleBindingResolver.resolve(settings, com.suarez.coder.data.AgentRole.IMPLEMENTER, candidateOverride = activeSingleModelOverride()).ref

fun ChatViewModel.setThinking(level: String) {
    settings.thinkingLevel = level
    refreshSettings()
}

fun ChatViewModel.setSmartRouting(on: Boolean) {
    settings.smartRouting = on
    refreshSettings()
}

fun ChatViewModel.setEconomy(on: Boolean) {
    settings.economyMode = on
    refreshSettings()
}

/** Deletes the active Gemini cache; the result is shown as a notice. */
fun ChatViewModel.clearCache() {
    if (running) return
    viewModelScope.launch {
        val msg = runCatching { agent.clearCache() }.getOrElse { "Önbellek silinemedi: ${it.message}" }
        messages += ChatMessage.Notice("🧹 $msg")
        save()
    }
}
