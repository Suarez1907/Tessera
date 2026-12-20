package com.suarez.coder.prompt

import org.json.JSONObject

/**
 * Önek değişmezliği ve cached-token oranı için saf/deterministik yardımcılar.
 * Üretimde çökme yerine telemetri uyarısı üretmek üzere [Report] döndürür.
 */
object PrefixInvariants {
    data class Report(
        val ok: Boolean,
        val violations: List<String>,
    ) {
        companion object {
            val OK = Report(true, emptyList())
        }
    }

    /**
     * [prefixBytes] iş başında dondurulmuş önek mesajlarının bayt dizilimidir. [current] mesaj
     * listesinin ilk `prefixBytes.size` elemanı bayt bazında aynı kalmalı ve liste asla küçülmemelidir
     * (append-only). İhlaller çökme yerine rapor olarak döner.
     */
    fun verify(
        prefixBytes: List<String>,
        current: List<JSONObject>,
    ): Report {
        val violations = ArrayList<String>()
        if (current.size < prefixBytes.size) {
            violations += "append-only ihlali: mesaj sayısı azaldı (${current.size} < ${prefixBytes.size})"
        }
        for (i in prefixBytes.indices) {
            // Canonical text on both sides, so the comparison matches how the frozen prefix was recorded.
            val now = current.getOrNull(i)?.let { CanonicalJson.write(it) }
            if (now != prefixBytes[i]) {
                violations += "önek mesajı[$i] bayt değişimi (KV-cache öneki bozuldu)"
            }
        }
        return Report(violations.isEmpty(), violations)
    }

    /**
     * Cached-token oranı: `cached / input`. `input <= 0` ise sıfıra bölme/NaN olmadan `0.0` döner;
     * negatif cached değeri 0'a sabitlenir ve oran `[0, 1]` aralığına kelepçelenir.
     */
    fun cacheRatio(
        cachedTokens: Long,
        inputTokens: Long,
    ): Double {
        if (inputTokens <= 0L) return 0.0
        val cached = cachedTokens.coerceAtLeast(0L)
        return (cached.toDouble() / inputTokens.toDouble()).coerceIn(0.0, 1.0)
    }

    /** Yüzde olarak cached-token oranı (0..100). `input <= 0` ise 0. */
    fun cachePercent(
        cachedTokens: Long,
        inputTokens: Long,
    ): Long = Math.round(cacheRatio(cachedTokens, inputTokens) * 100.0).coerceIn(0L, 100L)
}
