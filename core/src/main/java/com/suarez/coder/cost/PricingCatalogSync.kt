package com.suarez.coder.cost

import com.suarez.coder.llm.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight, unauthenticated, 24h-cached background sync for OpenRouter's public model pricing catalog.
 * Converts per-token USD strings into per-1M token [Price] entries and registers them into [Pricing].
 * Fails silently when offline or when the remote endpoint is unreachable.
 */
object PricingCatalogSync {
    const val DEFAULT_CATALOG_URL = "https://openrouter.ai/api/v1/models"
    const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L
    const val REQUEST_TIMEOUT_MS = 10_000L

    private const val ONE_MILLION = 1_000_000.0

    data class SyncResult(
        val ok: Boolean,
        val modelCount: Int,
        val fromCache: Boolean,
    )

    private val lastSyncedAtMs = AtomicLong(0L)
    private val inFlight = AtomicBoolean(false)

    fun isStale(nowMs: Long = System.currentTimeMillis()): Boolean {
        val syncedAt = lastSyncedAtMs.get()
        return syncedAt <= 0L || (nowMs - syncedAt) >= CACHE_TTL_MS || Pricing.dynamicPriceCount() == 0
    }

    fun parseOpenRouterModelsJson(body: String): Map<String, Price> {
        val arr = runCatching { JSONObject(body).optJSONArray("data") }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, Price>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id").trim().lowercase()
            if (id.isBlank()) continue
            val pricing = item.optJSONObject("pricing") ?: continue
            val input = perMillion(pricing, "prompt") ?: continue
            val output = perMillion(pricing, "completion") ?: continue
            val cachedInput = perMillion(pricing, "input_cache_read") ?: input
            out[id] = Price(input = input, output = output, cachedInput = cachedInput)
        }
        return out
    }

    private fun perMillion(
        pricing: JSONObject,
        key: String,
    ): Double? {
        if (!pricing.has(key) || pricing.isNull(key)) return null
        val perToken =
            when (val raw = pricing.opt(key)) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            } ?: return null
        if (!perToken.isFinite() || perToken < 0.0) return null
        return perToken * ONE_MILLION
    }

    suspend fun syncIfNeeded(
        catalogUrl: String = DEFAULT_CATALOG_URL,
        httpClient: OkHttpClient = Http.client,
        cacheFile: File? = null,
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): SyncResult =
        withContext(Dispatchers.IO) {
            if (!forceRefresh && !isStale(nowMs)) {
                return@withContext SyncResult(ok = true, modelCount = Pricing.dynamicPriceCount(), fromCache = true)
            }

            if (cacheFile != null && cacheFile.isFile) {
                val cached = runCatching { parseOpenRouterModelsJson(cacheFile.readText()) }.getOrDefault(emptyMap())
                if (cached.isNotEmpty()) {
                    Pricing.registerDynamicPrices(cached)
                    val modifiedAt = cacheFile.lastModified()
                    if (!forceRefresh && modifiedAt > 0L && (nowMs - modifiedAt) in 0L until CACHE_TTL_MS) {
                        lastSyncedAtMs.set(modifiedAt)
                        return@withContext SyncResult(ok = true, modelCount = cached.size, fromCache = true)
                    }
                }
            }

            if (!inFlight.compareAndSet(false, true)) {
                return@withContext SyncResult(ok = true, modelCount = Pricing.dynamicPriceCount(), fromCache = true)
            }
            try {
                val shortClient =
                    httpClient
                        .newBuilder()
                        .connectTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .readTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .callTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .build()
                val req =
                    Request
                        .Builder()
                        .url(catalogUrl)
                        .header("Accept", "application/json")
                        .get()
                        .build()
                val res = Http.execute(req, shortClient)
                if (res.code !in 200..299) {
                    return@withContext SyncResult(ok = false, modelCount = 0, fromCache = false)
                }
                val parsed = parseOpenRouterModelsJson(res.body)
                if (parsed.isEmpty()) {
                    return@withContext SyncResult(ok = false, modelCount = 0, fromCache = false)
                }
                Pricing.registerDynamicPrices(parsed)
                lastSyncedAtMs.set(nowMs)
                if (cacheFile != null) {
                    runCatching {
                        cacheFile.parentFile?.mkdirs()
                        cacheFile.writeText(res.body)
                        cacheFile.setLastModified(nowMs)
                    }
                }
                SyncResult(ok = true, modelCount = parsed.size, fromCache = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                SyncResult(ok = false, modelCount = 0, fromCache = false)
            } finally {
                inFlight.set(false)
            }
        }

    fun launchBackgroundSync(
        scope: CoroutineScope,
        catalogUrl: String = DEFAULT_CATALOG_URL,
        httpClient: OkHttpClient = Http.client,
        cacheFile: File? = null,
        forceRefresh: Boolean = false,
    ): Job =
        scope.launch(Dispatchers.IO) {
            syncIfNeeded(
                catalogUrl = catalogUrl,
                httpClient = httpClient,
                cacheFile = cacheFile,
                forceRefresh = forceRefresh,
            )
        }

    fun resetForTest() {
        lastSyncedAtMs.set(0L)
        inFlight.set(false)
    }
}
