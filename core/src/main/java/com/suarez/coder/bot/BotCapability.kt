package com.suarez.coder.bot

/**
 * Yetenek hedefleri: Tek Birleşik Sohbet Botu'nun (Unified Conversational Bot) tüm yetenekleri
 * tek botta toplanır; kullanıcı ayrı uzman bot tipi seçmek zorunda kalmaz.
 *
 * Her yetenek mevcut uzman bot/çalıştırma modlarına temiz eşlenir; hiçbir uzman bot kaldırılmaz.
 */
enum class BotCapability(
    val displayLabel: String,
) {
    /** Kod yazma, hata düzeltme, refactor, derleme/test döngüsü. */
    Coding("Kod & Geliştirme"),

    /** Salt-okunur araştırma, dokümantasyon, analiz. */
    Research("Araştırma (Salt-Okunur)"),

    /** Repo bakımı: teknik borç, ölü kod, lint bulguları. */
    Gardener("Repo Bahçıvanı"),

    /** Uzun soluklu otonom görev hattı (planla → çalıştır → doğrula). */
    Autopilot("Otopilot"),

    /** Güvenlik denetimi: zafiyet, sır sızıntısı, red-team taraması. */
    SecurityAudit("Güvenlik Denetimi"),

    /** PR açma / merge talebi / sürüm yayınlama (her zaman kullanıcı onayı gerekir). */
    PrMergeRelease("PR · Merge · Release"),
    ;

    companion object {
        fun fromNameOrNull(raw: String?): BotCapability? {
            val clean = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
            return entries.firstOrNull { it.name.equals(clean, ignoreCase = true) }
        }
    }
}
