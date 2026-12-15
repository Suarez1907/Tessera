package com.suarez.coder.bot

/**
 * Birleşik bot yönlendirme override'ları. Kullanıcı yalnızca ana modeli seçer;
 * override'lar isteğe bağlı ince ayarlardır ve varsayılan olarak kapalıdır.
 */
data class RoutingOverrides(
    /** Zorunlu yetenek: null değilse sınıflandırma atlanır (USER_OVERRIDE). */
    val forcedCapability: BotCapability? = null,
    /** Zorunlu vites (1..5). */
    val forcedGear: Int? = null,
    /** Alt model yönlendirmesine açık izin (Settings'ten); false ise her şey ana modelle koşar. */
    val allowSubModels: Boolean = false,
    /** Her kararda Critic kapısını zorla. */
    val criticAlways: Boolean = false,
)

/**
 * Tek Birleşik Sohbet Botu kaydı. Kullanıcı yalnızca [primaryModel] (ana model) seçer;
 * capability/mode/alt-model seçimi [IntentRouter] + [ModelRouter] tarafından otomatik yapılır.
 *
 * [schemaVersion] = [SCHEMA_VERSION] (v2) birleşik botu, v1 eski uzman bot kayıtlarını belirtir;
 * geçiş [LegacyBotMigration] ile idempotent ve veri kayıpsızdır.
 */
data class UnifiedBot(
    val id: String,
    val name: String,
    /** Ana model ("provider/model"); boş olamaz. */
    val primaryModel: String,
    val schemaVersion: Int = SCHEMA_VERSION,
    val overrides: RoutingOverrides = RoutingOverrides(),
    /** v1'den migrate edildiyse eski tip etiketi (ör. "feature-builder"); null ise yerli birleşik bot. */
    val legacyType: String? = null,
    /** Bilinmeyen legacy tipler için güvenli düşüş: salt-okunur varsayılan. */
    val defaultReadOnly: Boolean = false,
) {
    init {
        require(id.isNotBlank()) { "UnifiedBot.id must not be blank" }
        require(primaryModel.isNotBlank()) { "UnifiedBot.primaryModel (ana model) must not be blank" }
    }

    companion object {
        const val SCHEMA_VERSION_V1 = 1
        const val SCHEMA_VERSION = 2
        const val UNIFIED_BOT_ID = "unified-tessera-bot"
        const val UNIFIED_BOT_HANDLE = "@birlesik"
        const val UNIFIED_BOT_NAME = "Tessera Birleşik Sohbet Botu"

        /** Yeni birleşik bot: tek gerekli girdi ana model. */
        fun create(
            primaryModel: String,
            name: String = UNIFIED_BOT_NAME,
            id: String = UNIFIED_BOT_ID,
        ): UnifiedBot = UnifiedBot(id = id, name = name, primaryModel = primaryModel)
    }
}
