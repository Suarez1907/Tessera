package com.suarez.coder.ui.vps

import org.json.JSONObject
import java.util.Locale

/**
 * VPS işi hatasının kullanıcıya gösterilecek hali.
 *
 * [summary] tek satırlık Türkçe açıklamadır. [technical] ham hata izidir; ekranda yalnızca
 * katlanabilir "Teknik Detay" bölümünde gösterilir.
 */
data class VpsFormattedError(
    val summary: String,
    val technical: String,
) {
    /** Ham iz, kısa açıklamadan farklıysa ve doluysa "Teknik Detay" gösterilir. */
    val hasTechnicalDetail: Boolean
        get() = technical.isNotBlank() && technical != summary
}

/**
 * Ham LLM / VPS hata metnini (ör. `LLM HTTP 400 (planner): {"error":{"message":"Messages with role 'tool'..."}}`)
 * kısa Türkçe bir satıra çevirir. Saf Kotlin: Android bağımlılığı yoktur, JVM testleriyle doğrulanır.
 *
 * Kurallar, sırayla ilk eşleşen kazanır:
 * 1. Mesaj geçmişi hatası (`role 'tool'`, `tool_calls`, `tool_call_id`) → "Model mesaj geçmişi hatası".
 * 2. Zaman aşımı / watchdog / ilerleme yok → "Zaman aşımı".
 * 3. HTTP durum kodu: 401/403, 404, 429, 5xx ve genel 4xx için sabit Türkçe metin.
 * 4. Diğer metinler: JSON içindeki `message` alanı veya ilk satır, kısaltılmış.
 */
object VpsErrorFormatter {
    /** Kısa açıklama için üst sınır (karakter). */
    const val MAX_SUMMARY_CHARS = 160

    /** Teknik detay için üst sınır (karakter); daha uzun izler kesilir. */
    const val MAX_TECHNICAL_CHARS = 2_000

    private val httpStatusRegex = Regex("""HTTP\s*(\d{3})""", RegexOption.IGNORE_CASE)
    private val messageHistoryMarkers = listOf("role 'tool'", "role \"tool\"", "tool_calls", "tool_call_id")
    private val timeoutMarkers =
        listOf("watchdog", "ilerlemesiz", "zaman aşımı", "zaman asimi", "timed out", "timeout", "deadline exceeded")

    /**
     * Ham hata metnini biçimler. Boş veya yalnızca boşluk içeren girdi için `null` döner
     * (çağıran taraf hata satırını hiç göstermez).
     */
    fun format(raw: String?): VpsFormattedError? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        val technical = trimmed.take(MAX_TECHNICAL_CHARS)
        val lower = trimmed.lowercase(Locale.ROOT)
        val status = httpStatusRegex.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
        val providerMessage = extractProviderMessage(trimmed)

        val summary =
            when {
                messageHistoryMarkers.any { lower.contains(it) } ->
                    "Model mesaj geçmişi hatası" + statusSuffix(status) + " — yeniden denenebilir."
                timeoutMarkers.any { lower.contains(it) } ->
                    "Zaman aşımı: işlem bir süre ilerleme göstermedi ve durduruldu."
                status == 404 -> "Model veya uç nokta bulunamadı (HTTP 404)."
                status == 401 || status == 403 ->
                    "Kimlik doğrulama reddedildi (HTTP $status). API anahtarını veya izinleri kontrol edin."
                status == 429 -> "İstek sınırına ulaşıldı (HTTP 429). Biraz sonra yeniden denenebilir."
                status != null && status in 500..599 ->
                    "Sağlayıcı sunucu hatası (HTTP $status). Yeniden denenebilir."
                status != null && status in 400..499 && providerMessage == null ->
                    "İstek reddedildi (HTTP $status)."
                else -> compact(providerMessage ?: trimmed)
            }
        return VpsFormattedError(summary = summary.ifBlank { "Bilinmeyen hata." }, technical = technical)
    }

    private fun statusSuffix(status: Int?): String = if (status != null) " (HTTP $status)" else ""

    /** `{...}` gövdesinden `error.message`, `error` (metin) veya üst düzey `message` alanını okur. */
    private fun extractProviderMessage(text: String): String? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val obj = runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull() ?: return null
        val nested = obj.optJSONObject("error")
        val message =
            nested?.optString("message")?.takeIf { it.isNotBlank() }
                ?: obj.optString("error").takeIf { it.isNotBlank() && nested == null }
                ?: obj.optString("message").takeIf { it.isNotBlank() }
        return message?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun compact(text: String): String {
        val oneLine = text.replace(Regex("\\s+"), " ").trim()
        return if (oneLine.length <= MAX_SUMMARY_CHARS) oneLine else oneLine.take(MAX_SUMMARY_CHARS - 1) + "…"
    }
}
