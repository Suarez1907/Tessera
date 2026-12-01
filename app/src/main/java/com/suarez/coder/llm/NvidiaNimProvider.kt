package com.suarez.coder.llm

import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Birinci sınıf NVIDIA NIM API sağlayıcısı (`https://integrate.api.nvidia.com/v1`).
 *
 * - `nvapi-` ön ekli çoklu API anahtarı havuzu + `CredentialPoolManager` 429 `Retry-After` rotasyonu.
 * - `GET /models` canlı kataloğunun `Dispatchers.IO` üzerinde önbellekli çekimi.
 * - `OpenAiCompatClient` üzerinden SSE streaming, tool-calling ve `onProgress` desteği.
 */
object NvidiaNimProvider {

    const val DEFAULT_BASE_URL = "https://integrate.api.nvidia.com/v1"
    const val DEFAULT_MODEL = "nvidia/llama-3.3-nemotron-super-49b-v1.5"
    const val KEY_PREFIX = "nvapi-"
    const val CACHE_TTL_MS = 15 * 60_000L

    val CURATED_MODELS: List<String> = listOf(
        "nvidia/llama-3.3-nemotron-super-49b-v1.5",
        "nvidia/llama-3.1-nemotron-ultra-253b-v1",
        "qwen/qwen3-coder-480b-a35b-instruct",
        "deepseek-ai/deepseek-r1",
        "deepseek-ai/deepseek-v3.2",
        "meta/llama-3.3-70b-instruct",
        "mistralai/devstral-2-123b-instruct-2512",
    )

    private data class CatalogCacheEntry(val models: List<String>, val fetchedAtMs: Long)

    private val memoryCatalogCache = ConcurrentHashMap<String, CatalogCacheEntry>()

    fun clearCache() {
        memoryCatalogCache.clear()
    }

    fun normalizeBaseUrl(raw: String?): String =
        raw?.trim()?.trimEnd('/')?.ifBlank { DEFAULT_BASE_URL } ?: DEFAULT_BASE_URL

    fun isNvapiKey(key: String): Boolean = key.trim().startsWith(KEY_PREFIX)

    fun hasValidNvapiKey(rawKeys: String): Boolean =
        CredentialPoolManager.parseKeys(rawKeys).any { isNvapiKey(it) }

    fun pickKey(settings: Settings, nowMs: Long = System.currentTimeMillis()): String =
        CredentialPoolManager.pickKey(Provider.NVIDIA_NIM, settings.nvidiaNimKey, nowMs)

    /**
     * HTTP `429` veya `402` alındığında başarısız `nvapi-` anahtarını `Retry-After` süresince
     * soğumaya alır ve havuzdaki bir sonraki sağlıklı anahtarı döndürür.
     */
    fun reportRateLimitAndRotate(
        settings: Settings,
        failedKey: String,
        httpCode: Int,
        retryAfterHeader: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        CredentialPoolManager.reportQuotaOrRateLimit(
            provider = Provider.NVIDIA_NIM,
            apiKey = failedKey,
            httpCode = httpCode,
            retryAfterHeader = retryAfterHeader,
            nowMs = nowMs,
        )
        return CredentialPoolManager.pickKey(Provider.NVIDIA_NIM, settings.nvidiaNimKey, nowMs)
    }

    fun buildClient(
        settings: Settings,
        modelId: String = settings.nvidiaNimModel.ifBlank { DEFAULT_MODEL },
        explicitKey: String? = null,
        backoffMs: List<Long> = OpenAiCompatClient.BACKOFF_MS,
    ): OpenAiCompatClient {
        val cleanModel = modelId.trim().ifBlank { DEFAULT_MODEL }
        val preset = if (settings.modelPresetsEnabled) {
            ModelPresetRegistry.resolve(cleanModel, settings.modelPresetOverrides)
        } else null
        val key = explicitKey ?: pickKey(settings)
        return OpenAiCompatClient(
            name = "NVIDIA NIM",
            baseUrl = normalizeBaseUrl(settings.nvidiaNimBaseUrl),
            apiKey = key,
            model = cleanModel,
            vision = cleanModel.contains("vision", ignoreCase = true) || cleanModel.contains("-vl", ignoreCase = true),
            reasoning = preset?.let { it.thinkingMode != ThinkingMode.NONE } ?: false,
            json = preset?.supportsStrictJson ?: true,
            backoffMs = backoffMs,
            provider = Provider.NVIDIA_NIM,
            keyPoolRaw = settings.nvidiaNimKey,
        )
    }

    fun parseModelsJson(body: String): List<String> {
        val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val id = arr.optJSONObject(i)?.optString("id")?.trim().orEmpty()
                if (id.isNotBlank()) add(id)
            }
        }.distinct().sorted()
    }

    /**
     * `GET {baseUrl}/models` ile canlı NVIDIA NIM model kataloğunu `Dispatchers.IO` üzerinde çeker ve önbelleğe alır.
     */
    suspend fun fetchModels(
        settings: Settings,
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        backoffMs: List<Long> = OpenAiCompatClient.BACKOFF_MS,
    ): List<String> = withContext(Dispatchers.IO) {
        val baseUrl = normalizeBaseUrl(settings.nvidiaNimBaseUrl)
        if (!forceRefresh) {
            memoryCatalogCache[baseUrl]?.let { cached ->
                if (nowMs - cached.fetchedAtMs < CACHE_TTL_MS && cached.models.isNotEmpty()) {
                    return@withContext cached.models
                }
            }
            val persisted = settings.nvidiaNimCatalog
            val persistedAt = settings.nvidiaNimCatalogAt
            if (persisted.isNotEmpty() && persistedAt > 0L && nowMs - persistedAt < CACHE_TTL_MS) {
                memoryCatalogCache[baseUrl] = CatalogCacheEntry(persisted, persistedAt)
                return@withContext persisted
            }
        }
        val key = pickKey(settings, nowMs)
        if (key.isBlank()) throw LlmException("Önce NVIDIA NIM API anahtarını (nvapi-...) girin.")
        val client = buildClient(settings, explicitKey = key, backoffMs = backoffMs)
        val parsed = parseModelsJson(client.modelsBody())
        val finalList = parsed.ifEmpty { CURATED_MODELS }
        memoryCatalogCache[baseUrl] = CatalogCacheEntry(finalList, nowMs)
        settings.nvidiaNimCatalog = finalList
        settings.nvidiaNimCatalogAt = nowMs
        finalList
    }

    /**
     * NVIDIA NIM API bağlantısını küçük bir tamamlama isteğiyle doğrular.
     */
    suspend fun testConnection(settings: Settings): String = withContext(Dispatchers.IO) {
        val key = pickKey(settings)
        if (key.isBlank()) return@withContext "✗ NVIDIA NIM: nvapi- anahtarı girilmemiş"
        val model = settings.nvidiaNimModel.ifBlank { DEFAULT_MODEL }
        val started = System.currentTimeMillis()
        runCatching {
            val res = buildClient(settings, modelId = model, explicitKey = key).complete(
                system = "Reply with OK.",
                history = listOf(ChatMessage.User("ping")),
                tools = emptyList(),
                options = CallOptions(maxOutputTokens = 32, minimalThinking = true),
            )
            val ms = System.currentTimeMillis() - started
            val keyHint = if (isNvapiKey(key)) "" else " (uyarı: nvapi- ön eki yok)"
            "✓ NVIDIA NIM ($model): $ms ms$keyHint" + if (res.message.text.isBlank()) " (boş yanıt)" else ""
        }.getOrElse { e ->
            "✗ NVIDIA NIM ($model): ${e.message?.take(160) ?: "Bağlantı hatası"}"
        }
    }
}
