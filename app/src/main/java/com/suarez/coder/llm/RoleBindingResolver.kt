package com.suarez.coder.llm

import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.WorkerModelPolicy
import com.suarez.coder.cost.Pricing
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.Settings
import com.suarez.coder.evolution.EvolutionModel

/**
 * Sert Kilit ve Çoklu Sağlayıcı Çözümleyicisi (`RoleBindingResolver`).
 *
 * - Bir rol veya bot için `locked = true` işaretliyse; `ConfidenceGatedRouter`, `SelfManager`,
 *   `SelfHealingLadder`, `EvolutionEngine` veya `CrossModelDiffVerifier` o rolün sağlayıcısını
 *   veya modelini **ASLA ezemez**.
 * - Her rol kendi sağlayıcısının kendi API anahtarı (`CredentialPoolManager`), kendi Base URL'si
 *   ve kendi istemcisi (`GeminiClient` / `AnthropicClient` / `OpenAiCompatClient`) ile çağrılır.
 */
object RoleBindingResolver {

    data class ResolvedEndpoint(
        val role: AgentRole,
        val ref: ModelRef,
        val baseUrl: String,
        val apiKey: String,
        val effortOverride: String? = null,
        val locked: Boolean = false,
        val fromBotBinding: Boolean = false,
        val freeOnlyWarning: String? = null,
    )

    const val BEDROCK_MANTLE_DEFAULT_URL = "https://bedrock-mantle.us-east-1.api.aws/v1"
    const val AZURE_AI_DEFAULT_URL = "https://<kaynak>.services.ai.azure.com/openai/v1"
    const val DEFAULT_PLANNER_MODEL = "gemini-4-neon"

    private val BEDROCK_REGION_REGEX = Regex("""bedrock-(?:mantle|runtime)\.([a-z]{2}-[a-z0-9-]+-\d+)\.""", RegexOption.IGNORE_CASE)

    fun isBedrockClaudeModel(modelId: String): Boolean {
        val m = modelId.trim().lowercase()
        return m.contains("claude") ||
            m.startsWith("anthropic.") ||
            m.startsWith("us.anthropic.") ||
            m.startsWith("eu.anthropic.") ||
            m.startsWith("ap.anthropic.") ||
            m.startsWith("global.anthropic.")
    }

    fun extractBedrockRegion(baseUrl: String, fallbackRegion: String = "us-east-1"): String {
        val matched = BEDROCK_REGION_REGEX.find(baseUrl)?.groupValues?.getOrNull(1)
        return matched?.takeIf { it.isNotBlank() } ?: fallbackRegion.trim().ifBlank { "us-east-1" }
    }

    /**
     * AWS Bedrock üzerinde Claude modelleri için `bedrock-runtime.{region}.amazonaws.com/anthropic`
     * uç noktasını (Anthropic Messages API + `Authorization: Bearer`) üretir.
     */
    fun bedrockAnthropicBaseUrl(baseUrl: String, fallbackRegion: String = "us-east-1"): String {
        val clean = baseUrl.trim().trimEnd('/')
        if (AnthropicClient.isBedrockEndpoint(clean)) {
            return clean
        }
        val region = extractBedrockRegion(clean, fallbackRegion)
        return "https://bedrock-runtime.$region.amazonaws.com/anthropic"
    }

    fun defaultBaseUrl(provider: Provider): String = when (provider) {
        Provider.GEMINI -> "https://generativelanguage.googleapis.com"
        Provider.DEEPSEEK -> "https://api.deepseek.com"
        Provider.OPENROUTER -> OpenRouterCatalog.BASE_URL
        Provider.ANTHROPIC -> "https://api.anthropic.com"
        Provider.QWEN -> "https://dashscope-intl.aliyuncs.com/compatible-mode/v1"
        Provider.NVIDIA_NIM -> NvidiaNimProvider.DEFAULT_BASE_URL
        Provider.AMD_TOKENLAB -> AmdTokenLabProvider.DEFAULT_BASE_URL
        Provider.AWS_BEDROCK -> BEDROCK_MANTLE_DEFAULT_URL
        Provider.AZURE_AI -> AZURE_AI_DEFAULT_URL
    }

    fun isFreeEndpoint(settings: Settings?, binding: RoleEndpointBinding): Boolean =
        isFreeEndpoint(settings, binding.provider, binding.modelId)

    fun isFreeEndpoint(settings: Settings?, provider: Provider, modelId: String): Boolean {
        val clean = modelId.trim()
        if (clean.endsWith(":free", ignoreCase = true)) return true
        val overrides = settings?.let { Pricing.parseOverrides(it.priceOverrides) }.orEmpty()
        if (provider == Provider.NVIDIA_NIM || provider == Provider.AMD_TOKENLAB) {
            val overriddenPaid = overrides.entries.any { (k, p) ->
                clean.lowercase().contains(k) && (p.input > 0.0 || p.output > 0.0)
            }
            return !overriddenPaid
        }
        if (settings != null && provider == Provider.OPENROUTER) {
            val orMeta = OpenRouterCatalog.fromMeta(settings.openrouterMeta)[clean]
            if (orMeta != null) return Pricing.isFreeModel(clean, orMeta.price)
        }
        val price = Pricing.priceFor(clean, overrides)
        return Pricing.isFreeModel(clean, price)
    }

    fun legacyDefaultRef(settings: Settings, role: AgentRole): ModelRef = when (role) {
        AgentRole.ARCHITECT -> ModelRef.parse(settings.architectModel) ?: ModelRef(settings.provider, settings.currentModel)
        AgentRole.IMPLEMENTER -> ModelRef.parse(settings.editorModel) ?: ModelRef(settings.provider, settings.currentModel)
        AgentRole.AGENT -> ModelRef(settings.provider, settings.currentModel)
        AgentRole.PLANNER -> if (settings.geminiKey.isNotBlank() ||
            settings.architectModel.isBlank() ||
            settings.architectModel.startsWith("gemini/", ignoreCase = true)
        ) {
            ModelRef(Provider.GEMINI, DEFAULT_PLANNER_MODEL)
        } else {
            ModelRef.parse(settings.architectModel) ?: ModelRef(Provider.GEMINI, DEFAULT_PLANNER_MODEL)
        }
        AgentRole.VERIFIER -> ModelRef.parse(settings.escalationModel.substringBefore(',').trim())
            ?: ModelRef.parse(settings.editorModel)
            ?: ModelRef(settings.provider, settings.currentModel)
        AgentRole.EVOLUTION -> EvolutionModel.refOf(settings)
    }

    fun isLocked(settings: Settings, role: AgentRole, botBinding: RoleEndpointBinding? = null): Boolean {
        if (botBinding != null && botBinding.modelId.isNotBlank() && botBinding.locked) return true
        return settings.isRoleLocked(role)
    }

    fun isRoleStringLocked(settings: Settings, roleStr: String?, botProfile: BotProfile? = null): Boolean {
        val botBinding = botProfile?.endpointBinding
        if (botBinding != null && botBinding.modelId.isNotBlank() && botBinding.locked) {
            val r = AgentRole.fromId(roleStr)
            if (r == null || r == AgentRole.IMPLEMENTER || r == AgentRole.AGENT) return true
        }
        val role = AgentRole.fromId(roleStr) ?: return false
        return settings.isRoleLocked(role)
    }

    /**
     * [role] için etkin uç noktayı çözer.
     * Rol `locked = true` ise [candidateOverride] tamamen yok sayılır ve kilitli seçim korunur.
     */
    fun resolve(
        settings: Settings,
        role: AgentRole,
        candidateOverride: ModelRef? = null,
        botBinding: RoleEndpointBinding? = null,
    ): ResolvedEndpoint {
        if (botBinding != null && botBinding.modelId.isNotBlank()) {
            val clean = botBinding.modelId.trim()
            val ref = if (botBinding.locked || candidateOverride == null) {
                ModelRef(botBinding.provider, clean)
            } else {
                candidateOverride
            }
            return ResolvedEndpoint(
                role = role,
                ref = ref,
                baseUrl = settings.baseUrlFor(ref.provider),
                apiKey = CredentialPoolManager.pickKey(ref.provider, settings.keyFor(ref.provider)),
                effortOverride = botBinding.effortOverride,
                locked = botBinding.locked,
                fromBotBinding = true,
            )
        }

        val matrixBinding = settings.roleBindingFor(role)
        if (matrixBinding != null) {
            val configuredModel = matrixBinding.modelId.trim().ifBlank { settings.modelFor(matrixBinding.provider) }
            val boundRef = ModelRef(matrixBinding.provider, configuredModel)
            val locked = matrixBinding.locked
            val effectiveRef = if (locked || candidateOverride == null) boundRef else candidateOverride
            return ResolvedEndpoint(
                role = role,
                ref = effectiveRef,
                baseUrl = settings.baseUrlFor(effectiveRef.provider),
                apiKey = CredentialPoolManager.pickKey(effectiveRef.provider, settings.keyFor(effectiveRef.provider)),
                effortOverride = matrixBinding.effortOverride,
                locked = locked,
                fromBotBinding = false,
            )
        }

        val baseRef = legacyDefaultRef(settings, role)
        val locked = role.defaultLocked
        val effectiveRef = if (locked || candidateOverride == null) baseRef else candidateOverride
        return ResolvedEndpoint(
            role = role,
            ref = effectiveRef,
            baseUrl = settings.baseUrlFor(effectiveRef.provider),
            apiKey = CredentialPoolManager.pickKey(effectiveRef.provider, settings.keyFor(effectiveRef.provider)),
            effortOverride = null,
            locked = locked,
            fromBotBinding = false,
        )
    }

    /** [ref] in this [role], past what the settings say about the role. */
    fun endpointOf(
        settings: Settings,
        role: AgentRole,
        ref: ModelRef,
    ): ResolvedEndpoint =
        ResolvedEndpoint(
            role = role,
            ref = ref,
            baseUrl = settings.baseUrlFor(ref.provider),
            apiKey = CredentialPoolManager.pickKey(ref.provider, settings.keyFor(ref.provider)),
        )

    fun resolveByRoleString(
        settings: Settings,
        roleStr: String?,
        botProfile: BotProfile? = null,
        candidateOverride: ModelRef? = null,
    ): ResolvedEndpoint {
        val role = AgentRole.fromId(roleStr) ?: AgentRole.AGENT
        val botBinding = if (role == AgentRole.AGENT || role == AgentRole.IMPLEMENTER) {
            botProfile?.endpointBinding
        } else null
        return resolve(settings, role, candidateOverride = candidateOverride, botBinding = botBinding)
    }

    /**
     * Bot slotu için bağımsız `endpointBinding` çözümler; atanmamışsa rol varsayılanına düşer.
     * `FREE_ONLY` modunda yalnızca ücretsiz modellere/sağlayıcılara izin verir; kullanıcı bilinçli olarak
     * paralı bir API'yi kilitlediyse (`locked = true`, global `freeOnlyMode = false`) uyarı mesajıyla korur.
     */
    fun resolveForBot(
        settings: Settings?,
        profile: BotProfile,
        freeCandidates: List<ModelRef> = emptyList(),
    ): ResolvedEndpoint? {
        val safe = profile.sanitized()
        val binding = safe.endpointBinding
        val botFreeOnly = safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY
        val globalFreeOnly = settings?.freeOnlyMode == true

        if (binding != null && binding.modelId.isNotBlank()) {
            val cleanModel = binding.modelId.trim()
            val ref = ModelRef(binding.provider, cleanModel)
            val isFree = isFreeEndpoint(settings, binding)
            val baseUrl = settings?.baseUrlFor(ref.provider) ?: defaultBaseUrl(ref.provider)
            val key = settings?.let { CredentialPoolManager.pickKey(ref.provider, it.keyFor(ref.provider)) } ?: ""
            if (!isFree && (botFreeOnly || globalFreeOnly)) {
                if (globalFreeOnly || !binding.locked) {
                    val freePick = freeCandidates.firstOrNull() ?: return null
                    val fUrl = settings?.baseUrlFor(freePick.provider) ?: defaultBaseUrl(freePick.provider)
                    val fKey = settings?.let { CredentialPoolManager.pickKey(freePick.provider, it.keyFor(freePick.provider)) } ?: ""
                    return ResolvedEndpoint(
                        role = AgentRole.IMPLEMENTER,
                        ref = freePick,
                        baseUrl = fUrl,
                        apiKey = fKey,
                        effortOverride = null,
                        locked = false,
                        fromBotBinding = false,
                        freeOnlyWarning = "FREE_ONLY koruması kilitli olmayan paralı atamayı (${ref.key}) ücretsiz adayla değiştirdi.",
                    )
                }
                return ResolvedEndpoint(
                    role = AgentRole.IMPLEMENTER,
                    ref = ref,
                    baseUrl = baseUrl,
                    apiKey = key,
                    effortOverride = binding.effortOverride,
                    locked = true,
                    fromBotBinding = true,
                    freeOnlyWarning = "⚠️ ${safe.handle} FREE_ONLY modunda ancak bilinçli olarak paralı API (${ref.key}) kilitlendi.",
                )
            }
            return ResolvedEndpoint(
                role = AgentRole.IMPLEMENTER,
                ref = ref,
                baseUrl = baseUrl,
                apiKey = key,
                effortOverride = binding.effortOverride,
                locked = binding.locked,
                fromBotBinding = true,
            )
        }

        if (settings == null) return null
        if (botFreeOnly || globalFreeOnly) {
            val freePick = freeCandidates.firstOrNull() ?: return null
            return ResolvedEndpoint(
                role = AgentRole.IMPLEMENTER,
                ref = freePick,
                baseUrl = settings.baseUrlFor(freePick.provider),
                apiKey = CredentialPoolManager.pickKey(freePick.provider, settings.keyFor(freePick.provider)),
                effortOverride = null,
                locked = false,
                fromBotBinding = false,
            )
        }
        return resolve(settings, AgentRole.IMPLEMENTER)
    }

    /**
     * Çözümlenen rol uç noktasının kendi sağlayıcı istemcisini (`GeminiClient`, `AnthropicClient`,
     * `OpenAiCompatClient`) kendi API anahtarı ve Base URL'si ile doğrudan kurar.
     */
    fun buildClient(
        settings: Settings,
        ref: ModelRef,
        openRouterModels: Map<String, OpenRouterModel> = emptyMap(),
        explicitKey: String? = null,
    ): LlmClient {
        val preset = if (settings.modelPresetsEnabled) {
            ModelPresetRegistry.resolve(ref.model, settings.modelPresetOverrides)
        } else null
        val rawPool = settings.keyFor(ref.provider)
        val key = explicitKey ?: CredentialPoolManager.pickKey(ref.provider, rawPool)
        return when (ref.provider) {
            Provider.GEMINI -> GeminiClient(key, ref.model)
            Provider.DEEPSEEK -> OpenAiCompatClient(
                name = "DeepSeek",
                baseUrl = settings.deepseekBaseUrl,
                apiKey = key,
                model = ref.model,
                vision = VisionModels.canSee(ref.model),
                reasoning = preset?.let { it.thinkingMode != ThinkingMode.NONE } ?: false,
                json = preset?.supportsStrictJson ?: true,
                provider = Provider.DEEPSEEK,
                keyPoolRaw = rawPool,
            )
            Provider.OPENROUTER -> {
                val meta = openRouterModels[ref.model]
                OpenAiCompatClient(
                    name = "OpenRouter",
                    baseUrl = OpenRouterCatalog.BASE_URL,
                    apiKey = key,
                    model = ref.model,
                    vision = meta?.vision ?: VisionModels.canSee(ref.model),
                    reasoning = meta?.reasoning ?: (preset != null && preset.thinkingMode != ThinkingMode.NONE),
                    json = meta?.json ?: (preset?.supportsStrictJson == true),
                    openRouter = true,
                    cacheControl = (preset?.needsExplicitCacheBreakpoints() == true) || OpenRouterCatalog.needsCacheControl(ref.model),
                    extraHeaders = mapOf("X-Title" to "Coder"),
                    provider = Provider.OPENROUTER,
                    keyPoolRaw = rawPool,
                )
            }
            Provider.ANTHROPIC -> AnthropicClient(
                apiKey = key,
                model = ref.model,
                baseUrl = settings.anthropicBaseUrl,
            )
            Provider.QWEN -> OpenAiCompatClient(
                name = "Qwen",
                baseUrl = settings.qwenBaseUrl,
                apiKey = key,
                model = ref.model,
                vision = VisionModels.canSee(ref.model),
                reasoning = preset?.let { it.thinkingMode != ThinkingMode.NONE } ?: false,
                json = preset?.supportsStrictJson ?: true,
                provider = Provider.QWEN,
                keyPoolRaw = rawPool,
            )
            Provider.NVIDIA_NIM -> NvidiaNimProvider.buildClient(
                settings = settings,
                modelId = ref.model,
                explicitKey = key,
            )
            Provider.AMD_TOKENLAB -> AmdTokenLabProvider.buildClient(
                settings = settings,
                modelId = ref.model,
                explicitKey = key,
            )
            Provider.AWS_BEDROCK -> {
                if (isBedrockClaudeModel(ref.model)) {
                    AnthropicClient(
                        apiKey = key,
                        model = ref.model,
                        baseUrl = bedrockAnthropicBaseUrl(settings.awsBedrockBaseUrl, settings.awsBedrockRegion),
                    )
                } else {
                    OpenAiCompatClient(
                        name = "AWS Bedrock",
                        baseUrl = settings.awsBedrockBaseUrl.ifBlank { BEDROCK_MANTLE_DEFAULT_URL },
                        apiKey = key,
                        model = ref.model,
                        vision = VisionModels.canSee(ref.model),
                        reasoning = preset?.let { it.thinkingMode != ThinkingMode.NONE } ?: false,
                        json = preset?.supportsStrictJson ?: true,
                        provider = Provider.AWS_BEDROCK,
                        keyPoolRaw = rawPool,
                    )
                }
            }
            Provider.AZURE_AI -> OpenAiCompatClient(
                name = "Azure AI",
                baseUrl = settings.azureAiBaseUrl.ifBlank { AZURE_AI_DEFAULT_URL },
                apiKey = key,
                model = ref.model,
                vision = VisionModels.canSee(ref.model),
                reasoning = preset?.let { it.thinkingMode != ThinkingMode.NONE } ?: false,
                json = preset?.supportsStrictJson ?: true,
                provider = Provider.AZURE_AI,
                keyPoolRaw = rawPool,
            )
        }
    }
}
