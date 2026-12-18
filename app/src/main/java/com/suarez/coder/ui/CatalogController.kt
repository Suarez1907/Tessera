package com.suarez.coder.ui

import com.suarez.coder.agent.ping
import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.agent.Agent
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.OpenRouterCatalog
import com.suarez.coder.cost.Pricing
import com.suarez.coder.cost.PricingCatalogSync
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Model lists from every provider with a key, role defaults by price, and connection tests. */
class CatalogController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val settings: Settings,
    private val agent: () -> Agent,
    private val refreshSettings: () -> Unit,
    private val checkPrices: () -> Unit,
) {
    suspend fun fetchModels(provider: Provider): List<String> {
        if (provider == Provider.NVIDIA_NIM) {
            return com.suarez.coder.llm.NvidiaNimProvider
                .fetchModels(settings, forceRefresh = true)
        }
        if (provider == Provider.AMD_TOKENLAB) {
            return com.suarez.coder.llm.AmdTokenLabProvider
                .fetchModels(settings, forceRefresh = true)
        }
        if (provider == Provider.AWS_BEDROCK) {
            val baseUrl = settings.awsBedrockBaseUrl.ifBlank { com.suarez.coder.llm.RoleBindingResolver.BEDROCK_MANTLE_DEFAULT_URL }
            val mantleClient =
                OpenAiCompatClient(
                    name = "AWS Bedrock",
                    baseUrl = baseUrl,
                    apiKey =
                        com.suarez.coder.llm.CredentialPoolManager
                            .pickKey(Provider.AWS_BEDROCK, settings.awsBedrockKey),
                    model = settings.awsBedrockModel,
                    provider = Provider.AWS_BEDROCK,
                    keyPoolRaw = settings.awsBedrockKey,
                )
            val mantle =
                runCatching { mantleClient.listModels() }.getOrElse {
                    runCatching { agent().client(agent().singleRef(Provider.AWS_BEDROCK)).listModels() }.getOrDefault(emptyList())
                }
            val region =
                com.suarez.coder.llm.BedrockModelCatalog
                    .resolveRegion(settings.awsBedrockBaseUrl)
            val discovered =
                runCatching {
                    com.suarez.coder.llm.BedrockModelCatalog.fetch(
                        region = region,
                        apiKey = settings.awsBedrockKey,
                    )
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    com.suarez.coder.llm.BedrockModelCatalog
                        .Discovery(emptyList(), emptyList())
                }
            return com.suarez.coder.llm.BedrockModelCatalog.merge(
                mantle,
                discovered.foundationModelIds,
                discovered.inferenceProfileIds,
                com.suarez.coder.llm.ModelPresetRegistry.BEDROCK_CURATED_MODELS,
            )
        }
        val client = agent().client(agent().singleRef(provider))
        if (provider != Provider.OPENROUTER || client !is OpenAiCompatClient) return client.listModels()
        // OpenRouter lists hundreds of models with prices: keep those that can call tools and remember their prices.
        val allModels = withContext(Dispatchers.IO) { OpenRouterCatalog.parse(client.modelsBody()) }
        if (allModels.isNotEmpty()) {
            Pricing.registerDynamicPrices(allModels.associate { it.id to it.price })
        }
        val models = allModels.filter { it.tools }
        settings.openrouterMeta = OpenRouterCatalog.toMeta(models)
        return models.map { it.id }.sorted()
    }

    /** Stores fetched models; picks architect/editor defaults by price when the current ones are not available. */
    fun merge(
        p: Provider,
        models: List<String>,
    ) {
        val prefix = p.name.lowercase() + "/"
        settings.modelCatalog = settings.modelCatalog.filter { !it.startsWith(prefix) } + models.map { prefix + it }
        settings.catalogAt = System.currentTimeMillis()
        when (p) {
            Provider.AWS_BEDROCK -> settings.awsBedrockCatalog = models
            Provider.AZURE_AI -> settings.azureAiCatalog = models
            else -> Unit
        }
        // The user's choices are never replaced by a list refresh; only empty roles get a sensible default.
        if (p == Provider.GEMINI && models.isNotEmpty()) {
            if (settings.architectModel.isBlank()) {
                (models.firstOrNull { it == "gemini-4-neon" } ?: models.firstOrNull { it.contains("pro") })?.let {
                    settings.architectModel =
                        prefix + it
                }
            }
            if (settings.editorModel.isBlank()) {
                models
                    .filter { it.contains("flash") && !it.contains("tts") && !it.contains("image") && !it.contains("live") }
                    .minByOrNull { Pricing.blended(agent().price(it)) }
                    ?.let { settings.editorModel = prefix + it }
            }
        }
        refreshSettings()
    }

    var status by mutableStateOf<String?>(null)
        private set

    private fun isRobolectricRuntime(): Boolean = "robolectric".equals(android.os.Build.FINGERPRINT, ignoreCase = true)

    /** Fetches model lists from every provider that has a key, so both dropdowns can mix providers. */
    fun refresh(quiet: Boolean = false) {
        scope.launch {
            if (!isRobolectricRuntime()) {
                PricingCatalogSync.launchBackgroundSync(
                    scope = scope,
                    cacheFile = File(app.filesDir, "pricing_catalog_cache.json"),
                    forceRefresh = !quiet,
                )
            }
            if (quiet && Provider.entries.none { settings.keyFor(it).isNotBlank() }) return@launch
            val parts = ArrayList<String>()
            for (p in Provider.entries) {
                val hasKey = settings.keyFor(p).isNotBlank()
                if (!hasKey) continue
                parts +=
                    runCatching { fetchModels(p).also { merge(p, it) }.size.let { "${p.label}: $it" } }
                        .getOrElse { "${p.label}: hata" }
            }
            if (!quiet) status = if (parts.isEmpty()) "Önce API anahtarı girin" else parts.joinToString(", ")
            checkPrices()
        }
    }

    /** Pings a single configured provider using its current default model. */
    suspend fun testProvider(provider: Provider): String {
        if (provider == Provider.NVIDIA_NIM) {
            return com.suarez.coder.llm.NvidiaNimProvider
                .testConnection(settings)
        }
        if (provider == Provider.AMD_TOKENLAB) {
            return com.suarez.coder.llm.AmdTokenLabProvider
                .testConnection(settings)
        }
        return agent().ping(agent().singleRef(provider))
    }

    /** Pings the single, architect, editor and any configured role/NVIDIA NIM models. */
    suspend fun testAll(): String {
        val roleRefs =
            com.suarez.coder.data.AgentRole.entries.mapNotNull { role ->
                val r =
                    com.suarez.coder.llm.RoleBindingResolver
                        .resolve(settings, role)
                        .ref
                if (settings.keyFor(r.provider).isNotBlank()) r else null
            }
        val nimRef = if (settings.nvidiaNimKey.isNotBlank()) listOf(agent().singleRef(Provider.NVIDIA_NIM)) else emptyList()
        val amdRef = if (settings.amdTokenLabKey.isNotBlank()) listOf(agent().singleRef(Provider.AMD_TOKENLAB)) else emptyList()
        val bedrockRef = if (settings.awsBedrockKey.isNotBlank()) listOf(agent().singleRef(Provider.AWS_BEDROCK)) else emptyList()
        val azureRef = if (settings.azureAiKey.isNotBlank()) listOf(agent().singleRef(Provider.AZURE_AI)) else emptyList()
        val refs =
            (
                listOf(
                    agent().singleRef(),
                    agent().architectRef(),
                    agent().editorRef(),
                ) + roleRefs + nimRef + amdRef + bedrockRef + azureRef
            ).distinctBy {
                it.key
            }
        return refs.map { agent().ping(it) }.joinToString("\n")
    }
}
