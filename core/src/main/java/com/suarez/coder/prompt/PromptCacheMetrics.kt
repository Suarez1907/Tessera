package com.suarez.coder.prompt

/**
 * Cached-token oranı raporlaması için saf/deterministik yardımcı.
 *
 * Sunucu tarafı KV-cache isabet oranı = `cached_tokens / prompt_tokens`. Girdi 0 veya negatifse
 * oran 0 sayılır (sıfıra bölme yok); oran her zaman `[0, 100]` aralığına kenetlenir. Negatif
 * cached değeri 0'a çekilir. Böylece telemetri altbilgisi ve tamamlanma özeti temiz raporlanır.
 */
object PromptCacheMetrics {
    fun cachedTokenRatioPct(cachedTokens: Long, inputTokens: Long): Long {
        if (inputTokens <= 0L) return 0L
        val cached = cachedTokens.coerceAtLeast(0L)
        return ((cached * 100L) / inputTokens).coerceIn(0L, 100L)
    }
}
