package com.suarez.coder.bot

import org.json.JSONObject

/**
 * LLM destekli niyet önerisi. Yalnızca deterministik güven eşik altındayken veya
 * iki yetenek çakıştığında istenir; çıktı her zaman [LlmIntentSchema] ile doğrulanır.
 */
data class IntentSuggestion(
    val capability: BotCapability?,
    val modeHint: ExecutionMode?,
    val confidence: Double,
    val rationaleCode: String,
)

/**
 * LLM'den niyet sınıflandırma yardımı arayüzü. Uygulama katmanı gerçek istemciyi bağlar;
 * [NoopLlmIntentAssist] varsayılandır (saf deterministik davranış, ağ yok).
 */
interface LlmIntentAssist {
    /**
     * @param userText ham kullanıcı metni (sır/prompt loglanmaz; yalnızca sınıflandırma için iletilir).
     * @param deterministic mevcut deterministik karar (bağlam olarak).
     * @return doğrulanabilir bir öneri ya da null (belirsiz/geçersiz → deterministik karara düşülür).
     */
    suspend fun suggest(
        userText: String,
        deterministic: RoutingDecision,
    ): IntentSuggestion?
}

/** Varsayılan: asla ağ çağırmaz, her zaman null döner → deterministik karar korunur. */
object NoopLlmIntentAssist : LlmIntentAssist {
    override suspend fun suggest(
        userText: String,
        deterministic: RoutingDecision,
    ): IntentSuggestion? = null
}

/**
 * LLM assist çıktısının JSON şema doğrulaması. Geçersiz/eksik/çelişkili her çıktı null'a düşer;
 * böylece bozuk model yanıtı asla yürütme kararına dönüşmez.
 *
 * Beklenen şema: `{"capability":"CODING","mode":"gear_4","confidence":0.82,"rationaleCode":"llm"}`
 * (tüm alanlar opsiyonel; confidence 0..1 aralığında ve sonlu olmalıdır).
 */
object LlmIntentSchema {
    const val MAX_RATIONALE_CODE_LENGTH = 64

    fun parse(raw: String?): IntentSuggestion? {
        val text = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (json.isNull("confidence") && !json.has("capability")) return null

        val confidence = json.optDouble("confidence", Double.NaN)
        if (!confidence.isFinite() || confidence < 0.0 || confidence > 1.0) return null

        val capability = BotCapability.fromNameOrNull(json.optString("capability", ""))
        val mode = ExecutionMode.fromCodeOrNull(json.optString("mode", ""))
        if (capability == null && mode == null) return null

        val rationale =
            json
                .optString("rationaleCode", "")
                .take(MAX_RATIONALE_CODE_LENGTH)
                .ifBlank { "llm" }
                .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == ':' }
                .ifBlank { "llm" }

        return IntentSuggestion(
            capability = capability,
            modeHint = mode,
            confidence = confidence,
            rationaleCode = rationale,
        )
    }
}
