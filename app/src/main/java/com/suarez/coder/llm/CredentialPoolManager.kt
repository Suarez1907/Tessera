package com.suarez.coder.llm

import com.suarez.coder.data.Provider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Çoklu API Anahtarı Rotasyon Havuzu (`CredentialPoolManager`).
 *
 * `Settings` içinde virgül veya yeni satırla girilen birden fazla anahtarı şifreli depolamadan
 * okur; HTTP `429` / `402` / kota hatasında `Retry-After` süresince anahtarı soğumaya alır
 * ve havuzdaki bir sonraki sağlıklı anahtara anında geçer.
 */
object CredentialPoolManager {

    private data class CooldownEntry(val untilMs: Long, val reason: String)

    private val cooldowns = ConcurrentHashMap<String, CooldownEntry>()
    private val rrCounter = ConcurrentHashMap<Provider, AtomicInteger>()

    fun parseKeys(raw: String): List<String> =
        raw.split(',', '\n', '\r', ';')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

    fun clear() {
        cooldowns.clear()
        rrCounter.clear()
    }

    /**
     * Sağlayıcı için soğumada olmayan bir sonraki anahtarı seçer (hepsi soğumadaysa en erken açılacak olanı döndürür).
     */
    fun pickKey(provider: Provider, rawKeys: String, nowMs: Long = System.currentTimeMillis()): String {
        val keys = parseKeys(rawKeys)
        if (keys.isEmpty()) return ""
        if (keys.size == 1) return keys.first()

        val healthy = keys.filter { k ->
            val cd = cooldowns[poolKey(provider, k)]
            cd == null || nowMs >= cd.untilMs
        }
        if (healthy.isNotEmpty()) {
            val idx = rrCounter.computeIfAbsent(provider) { AtomicInteger(0) }.getAndIncrement()
            return healthy[(idx and Int.MAX_VALUE) % healthy.size]
        }
        return keys.minByOrNull { k -> cooldowns[poolKey(provider, k)]?.untilMs ?: 0L } ?: keys.first()
    }

    /**
     * HTTP `429` / `402` veya kota hatası alındığında [apiKey]'i soğumaya alır.
     * Havuzda başka anahtar varsa bir sonraki denemede o anahtarın seçilmesini sağlar.
     */
    fun reportQuotaOrRateLimit(
        provider: Provider,
        apiKey: String,
        httpCode: Int,
        retryAfterHeader: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val clean = apiKey.trim()
        if (clean.isBlank() || httpCode !in setOf(402, 429)) return false
        val defaultSec = if (httpCode == 402) 300L else 60L
        val retrySec = retryAfterHeader?.trim()?.toLongOrNull()?.coerceIn(5L, 3600L) ?: defaultSec
        cooldowns[poolKey(provider, clean)] = CooldownEntry(
            untilMs = nowMs + retrySec * 1_000L,
            reason = "HTTP $httpCode",
        )
        return true
    }

    fun healthyCount(provider: Provider, rawKeys: String, nowMs: Long = System.currentTimeMillis()): Int =
        parseKeys(rawKeys).count { k ->
            val cd = cooldowns[poolKey(provider, k)]
            cd == null || nowMs >= cd.untilMs
        }

    private fun poolKey(provider: Provider, key: String): String =
        "${provider.name}:${key.hashCode()}"
}
