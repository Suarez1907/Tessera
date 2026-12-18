package com.suarez.coder.llm

import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Birinci sınıf AMD Token Lab API sağlayıcısı (`https://api.tokenlab.amd.com/v1`).
 *
 * - Çoklu API anahtarı havuzu + `CredentialPoolManager` 429 `Retry-After` rotasyonu.
 * - `GET /models` canlı kataloğunun `Dispatchers.IO` üzerinde 15 dakikalık önbellekli çekimi.
 * - `OpenAiCompatClient` üzerinden SSE streaming, tool-calling ve `onProgress` desteği.
 */
object AmdTokenLabProvider {

    const val DEFAULT_BASE_URL = "https://api.tokenlab.amd.com/v1"
    const val DEFAULT_MODEL = "DeepSeek-V4.1-Flash"
    const val CACHE_TTL_MS = 15 * 60_000L

    val CURATED_MODELS: List<String> = listOf(
        "DeepSeek-V4.1-Flash",
        "Gemma-4-31B-IT",
    )

    private data class CatalogCacheEntry(val models: List<String>, val fetchedAtMs: Long)

    private val memoryCatalogCache = ConcurrentHashMap<String, CatalogCacheEntry>()

    fun clearCache() {
        memoryCatalogCache.clear()
    }

    fun normalizeBaseUrl(raw: String?): String =
        raw?.trim()?.trimEnd('/')?.ifBlank { DEFAULT_BASE_URL } ?: DEFAULT_BASE_URL

    fun pickKey(settings: Settings, nowMs: Long = System.currentTimeMillis()): String =
        CredentialPoolManager.pickKey(Provider.AMD_TOKENLAB, settings.amdTokenLabKey, nowMs)

    /**
     * HTTP `429` veya `402` alındığında başarısız anahtarı `Retry-After` süresince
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
            provider = Provider.AMD_TOKENLAB,
            apiKey = failedKey,
            httpCode = httpCode,
            retryAfterHeader = retryAfterHeader,
            nowMs = nowMs,
        )
        return CredentialPoolManager.pickKey(Provider.AMD_TOKENLAB, settings.amdTokenLabKey, nowMs)
    }

    fun buildClient(
        settings: Settings,
        modelId: String = settings.amdTokenLabModel.ifBlank { DEFAULT_MODEL },
        explicitKey: String? = null,
        backoffMs: List<Long> = OpenAiCompatClient.BACKOFF_MS,
    ): OpenAiCompatClient {
        val cleanModel = modelId.trim().ifBlank { DEFAULT_MODEL }
        val preset = if (settings.modelPresetsEnabled) {
            ModelPresetRegistry.resolve(cleanModel, settings.modelPresetOverrides)
        } else null
        val key = explicitKey ?: pickKey(settings)
        return OpenAiCompatClient(
            name = "AMD Token Lab",
            baseUrl = normalizeBaseUrl(settings.amdTokenLabBaseUrl),
            apiKey = key,
            model = cleanModel,
            vision = cleanModel.contains("vision", ignoreCase = true) ||
                cleanModel.contains("-vl", ignoreCase = true) ||
                cleanModel.contains("gemma-4", ignoreCase = true),
            reasoning = preset?.let { it.thinkingMode != ThinkingMode.NONE } ?: false,
            json = preset?.supportsStrictJson ?: true,
            backoffMs = backoffMs,
            provider = Provider.AMD_TOKENLAB,
            keyPoolRaw = settings.amdTokenLabKey,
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
     * `GET {baseUrl}/models` ile canlı AMD Token Lab model kataloğunu `Dispatchers.IO` üzerinde çeker ve önbelleğe alır.
     */
    suspend fun fetchModels(
        settings: Settings,
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        backoffMs: List<Long> = OpenAiCompatClient.BACKOFF_MS,
    ): List<String> = withContext(Dispatchers.IO) {
        val baseUrl = normalizeBaseUrl(settings.amdTokenLabBaseUrl)
        if (!forceRefresh) {
            memoryCatalogCache[baseUrl]?.let { cached ->
                if (nowMs - cached.fetchedAtMs < CACHE_TTL_MS && cached.models.isNotEmpty()) {
                    return@withContext cached.models
                }
            }
            val persisted = settings.amdTokenLabCatalog
            val persistedAt = settings.amdTokenLabCatalogAt
            if (persisted.isNotEmpty() && persistedAt > 0L && nowMs - persistedAt < CACHE_TTL_MS) {
                memoryCatalogCache[baseUrl] = CatalogCacheEntry(persisted, persistedAt)
                return@withContext persisted
            }
        }
        val key = pickKey(settings, nowMs)
        if (key.isBlank()) throw LlmException("Önce AMD Token Lab API anahtarını girin.")
        val client = buildClient(settings, explicitKey = key, backoffMs = backoffMs)
        val parsed = parseModelsJson(client.modelsBody())
        val finalList = parsed.ifEmpty { CURATED_MODELS }
        memoryCatalogCache[baseUrl] = CatalogCacheEntry(finalList, nowMs)
        settings.amdTokenLabCatalog = finalList
        settings.amdTokenLabCatalogAt = nowMs
        finalList
    }

    /**
     * AMD Token Lab API bağlantısını küçük bir tamamlama isteğiyle doğrular.
     */
    suspend fun testConnection(settings: Settings): String = withContext(Dispatchers.IO) {
        val key = pickKey(settings)
        if (key.isBlank()) return@withContext "✗ AMD Token Lab: API anahtarı girilmemiş"
        val model = settings.amdTokenLabModel.ifBlank { DEFAULT_MODEL }
        val started = System.currentTimeMillis()
        runCatching {
            val res = buildClient(settings, modelId = model, explicitKey = key).complete(
                system = "Reply with OK.",
                history = listOf(ChatMessage.User("ping")),
                tools = emptyList(),
                options = CallOptions(maxOutputTokens = 32, minimalThinking = true),
            )
            val ms = System.currentTimeMillis() - started
            "✓ AMD Token Lab ($model): $ms ms" + if (res.message.text.isBlank()) " (boş yanıt)" else ""
        }.getOrElse { e ->
            "✗ AMD Token Lab ($model): ${e.message?.take(160) ?: "Bağlantı hatası"}"
        }
    }
}
