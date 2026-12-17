package com.suarez.coder.cost

import com.suarez.coder.data.Provider
import com.suarez.coder.llm.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * API Anahtarı Canlı Kredi & Bakiye Takibi.
 *
 * OpenRouter (`GET /api/v1/key`) ve DeepSeek (`GET /user/balance`) uçlarından kalan bakiyeyi okur;
 * bakiye ucu sunmayan sağlayıcılarda (Anthropic, Gemini, Qwen) hata fırlatmadan yerel defterden
 * bu oturum/toplam tahmini harcamayı özetler. 5 dakikalık bellek içi TTL önbellek kullanır.
 */
object ProviderBalanceClient {

    const val TTL_MS = 5 * 60_000L

    data class BalanceInfo(
        val provider: Provider,
        val live: Boolean,
        val remainingUsd: Double?,
        val usedUsd: Double?,
        val label: String,
        val lowBalance: Boolean = false,
        val fetchedAtMs: Long = System.currentTimeMillis(),
    )

    private val cache = ConcurrentHashMap<Provider, BalanceInfo>()

    fun clearCache() = cache.clear()

    /**
     * Sağlayıcı bakiyesini (önbellek geçerliyse bellekten, yoksa canlı HTTP ile) döndürür.
     * Asla istisna fırlatmaz; erişim/uç yoksa yerel kullanım özetine düşer.
     */
    suspend fun fetchBalance(
        provider: Provider,
        apiKey: String,
        localSpentUsd: Double = 0.0,
        lowThresholdUsd: Double = 1.0,
        forceRefresh: Boolean = false,
        openRouterUrl: String = "https://openrouter.ai/api/v1/key",
        deepSeekBalanceUrl: String = "https://api.deepseek.com/user/balance",
    ): BalanceInfo {
        val firstKey = apiKey.split(',', '\n', ';').map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
        if (firstKey.isBlank()) {
            return BalanceInfo(provider, live = false, null, localSpentUsd, "Anahtar girilmedi")
        }
        if (!forceRefresh) {
            cache[provider]?.let { c ->
                if (System.currentTimeMillis() - c.fetchedAtMs < TTL_MS) return c
            }
        }
        val fresh = withContext(Dispatchers.IO) {
            when (provider) {
                Provider.OPENROUTER -> fetchOpenRouter(firstKey, openRouterUrl, lowThresholdUsd, localSpentUsd)
                Provider.DEEPSEEK -> fetchDeepSeek(firstKey, deepSeekBalanceUrl, lowThresholdUsd, localSpentUsd)
                Provider.GEMINI, Provider.ANTHROPIC, Provider.QWEN, Provider.NVIDIA_NIM, Provider.AMD_TOKENLAB, Provider.AWS_BEDROCK, Provider.AZURE_AI -> localFallback(provider, localSpentUsd)
            }
        }
        cache[provider] = fresh
        return fresh
    }

    private suspend fun fetchOpenRouter(key: String, url: String, threshold: Double, localSpent: Double): BalanceInfo =
        runCatching {
            val req = Request.Builder().url(url).header("Authorization", "Bearer $key").get().build()
            val res = Http.execute(req)
            if (res.code !in 200..299) return localFallback(Provider.OPENROUTER, localSpent, "HTTP ${res.code}")
            parseOpenRouterJson(res.body, threshold)
        }.getOrElse { localFallback(Provider.OPENROUTER, localSpent) }

    internal fun parseOpenRouterJson(raw: String, threshold: Double = 1.0): BalanceInfo {
        val data = JSONObject(raw).optJSONObject("data") ?: JSONObject(raw)
        val free = data.optBoolean("is_free_tier", false)
        val usage = if (data.has("usage") && !data.isNull("usage")) data.optDouble("usage", 0.0) else null
        val remaining = if (data.has("limit_remaining") && !data.isNull("limit_remaining")) data.optDouble("limit_remaining") else null
        val low = remaining != null && remaining < threshold
        val label = buildString {
            if (free) append("Ücretsiz katman · ")
            if (remaining != null) append("Kalan: $${fmt(remaining)}")
            else append("Sınırsız / limitsiz anahtar")
            if (usage != null) append(" · Kullanım: $${fmt(usage)}")
        }
        return BalanceInfo(Provider.OPENROUTER, live = true, remainingUsd = remaining, usedUsd = usage, label = label, lowBalance = low)
    }

    private suspend fun fetchDeepSeek(key: String, url: String, threshold: Double, localSpent: Double): BalanceInfo =
        runCatching {
            val req = Request.Builder().url(url).header("Authorization", "Bearer $key").get().build()
            val res = Http.execute(req)
            if (res.code !in 200..299) return localFallback(Provider.DEEPSEEK, localSpent, "HTTP ${res.code}")
            parseDeepSeekJson(res.body, threshold)
        }.getOrElse { localFallback(Provider.DEEPSEEK, localSpent) }

    internal fun parseDeepSeekJson(raw: String, threshold: Double = 1.0): BalanceInfo {
        val root = JSONObject(raw)
        val available = root.optBoolean("is_available", false)
        val infos = root.optJSONArray("balance_infos")
        var usd: Double? = null
        val parts = ArrayList<String>()
        if (infos != null) {
            for (i in 0 until infos.length()) {
                val b = infos.optJSONObject(i) ?: continue
                val cur = b.optString("currency", "USD")
                val total = b.optString("total_balance", "0").toDoubleOrNull() ?: 0.0
                if (cur.equals("USD", ignoreCase = true)) usd = total
                parts += "$total $cur"
            }
        }
        val low = !available || (usd != null && usd < threshold)
        val label = (if (available) "Bakiye: " else "Bakiye tükendi: ") + parts.joinToString(" / ").ifBlank { "-" }
        return BalanceInfo(Provider.DEEPSEEK, live = true, remainingUsd = usd, usedUsd = null, label = label, lowBalance = low)
    }

    private fun localFallback(provider: Provider, localSpent: Double, note: String? = null): BalanceInfo {
        val prefix = if (note != null) "Yerel takip ($note)" else "Yerel kullanım"
        return BalanceInfo(
            provider = provider,
            live = false,
            remainingUsd = null,
            usedUsd = localSpent,
            label = "$prefix: $${fmt(localSpent)}",
        )
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.2f", v)
}
