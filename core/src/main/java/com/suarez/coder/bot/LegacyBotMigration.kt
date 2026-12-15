package com.suarez.coder.bot

import org.json.JSONArray
import org.json.JSONObject

/**
 * v1 (eski uzman bot/preset) → v2 [UnifiedBot] geçişi.
 *
 * Garantiler:
 * - Idempotent: v2 kayıt aynen geçer; iki kez migrate aynı sonucu verir.
 * - Veri kaybı yok: eski tip [UnifiedBot.legacyType] içinde korunur, readOnly bayrağı taşınır.
 * - Bilinmeyen tipler güvenli düşer: Coding yeteneği + salt-okunur varsayılan (yazma asla otomatik açılmaz).
 * - allowAutoMerge hiçbir migrate çıktısında etkinleşmez (alan hiç yoktur; RoutingDecision'da sabit false).
 */
object LegacyBotMigration {
    /** v1 persist kaydı (uygulama katmanı kendi JSON'undan bu asgari temsile indirger). */
    data class LegacyBotRecord(
        val id: String,
        val name: String,
        /** v1 tip/preset etiketi: "feature-builder", "researcher", "gardener", ... */
        val type: String,
        val modelId: String = "",
        val readOnly: Boolean = false,
    )

    /** v1 tip etiketi → birleşik bot eşlemesi. Bilinmeyen → null (güvenli düşüş). */
    fun capabilityForLegacyType(type: String): BotCapability? {
        val folded = IntentClassifier.foldTurkish(type.trim())
        return when {
            folded.isEmpty() -> {
                null
            }

            folded.contains("research") || folded.contains("arastir") || folded.contains("read-only") ||
                folded.contains("salt") -> {
                BotCapability.Research
            }

            folded.contains("gardener") || folded.contains("bahcivan") -> {
                BotCapability.Gardener
            }

            folded.contains("autopilot") || folded.contains("otopilot") -> {
                BotCapability.Autopilot
            }

            folded.contains("security") || folded.contains("guvenlik") || folded.contains("audit") -> {
                BotCapability.SecurityAudit
            }

            folded.contains("release") || folded.contains("merge") || folded.contains("pr-") -> {
                BotCapability.PrMergeRelease
            }

            folded.contains("feature") || folded.contains("kodcu") || folded.contains("coder") ||
                folded.contains("coding") || folded.contains("ci") || folded.contains("evo") ||
                folded.contains("evrim") || folded.contains("test") || folded.contains("builder") -> {
                BotCapability.Coding
            }

            folded.contains("omni") || folded.contains("unified") || folded.contains("birlesik") -> {
                null
            }

            else -> {
                null
            }
        }
    }

    fun migrate(legacy: LegacyBotRecord): UnifiedBot {
        val known = capabilityForLegacyType(legacy.type)
        val isUnifiedLegacy =
            IntentClassifier.foldTurkish(legacy.type).let {
                it.contains("omni") || it.contains("unified") || it.contains("birlesik")
            }
        val model = legacy.modelId.trim().ifBlank { DEFAULT_PRIMARY_MODEL }
        return if (isUnifiedLegacy) {
            // Zaten birleşik bot ailesinden: zorlanmış yetenek yok, tam otomatik yönlendirme.
            UnifiedBot(
                id = legacy.id,
                name = legacy.name,
                primaryModel = model,
                schemaVersion = UnifiedBot.SCHEMA_VERSION,
                overrides = RoutingOverrides(),
                legacyType = legacy.type.trim().ifBlank { null },
                defaultReadOnly = legacy.readOnly,
            )
        } else if (known != null) {
            UnifiedBot(
                id = legacy.id,
                name = legacy.name,
                primaryModel = model,
                schemaVersion = UnifiedBot.SCHEMA_VERSION,
                // Eski uzman tip başlangıç yeteneği olarak korunur; kullanıcı override'ı kaldırabilir.
                overrides = RoutingOverrides(forcedCapability = known),
                legacyType = legacy.type.trim().ifBlank { null },
                defaultReadOnly =
                    legacy.readOnly || known == BotCapability.Research ||
                        known == BotCapability.SecurityAudit,
            )
        } else {
            // Bilinmeyen tip → güvenli düşüş: Coding + salt-okunur (yazma asla otomatik açılmaz).
            UnifiedBot(
                id = legacy.id,
                name = legacy.name,
                primaryModel = model,
                schemaVersion = UnifiedBot.SCHEMA_VERSION,
                overrides = RoutingOverrides(forcedCapability = BotCapability.Coding),
                legacyType = legacy.type.trim().ifBlank { "unknown" },
                defaultReadOnly = true,
            )
        }
    }

    /** Idempotent geçiş: v2 kayıtlar aynen döner. */
    fun ensureMigrated(bot: UnifiedBot): UnifiedBot =
        if (bot.schemaVersion >= UnifiedBot.SCHEMA_VERSION) {
            bot
        } else {
            bot.copy(schemaVersion = UnifiedBot.SCHEMA_VERSION)
        }

    fun migrateAll(records: List<LegacyBotRecord>): List<UnifiedBot> = records.map { migrate(it) }

    fun isMigrated(bot: UnifiedBot): Boolean = bot.schemaVersion >= UnifiedBot.SCHEMA_VERSION

    /** v1 JSON kayıtlarını v2 şemaya yükseltir (persist uyumluluğu). Bilinmeyen alanlar korunur. */
    fun upgradeJson(v1: JSONObject): JSONObject {
        val out = JSONObject(v1.toString())
        val version = out.optInt("schemaVersion", UnifiedBot.SCHEMA_VERSION_V1)
        if (version >= UnifiedBot.SCHEMA_VERSION) return out
        val type = out.optString("type", out.optString("legacyType", ""))
        val known = capabilityForLegacyType(type)
        val foldedType = IntentClassifier.foldTurkish(type)
        val isUnifiedFamily =
            foldedType.contains("omni") || foldedType.contains("unified") ||
                foldedType.contains("birlesik")
        out.put("schemaVersion", UnifiedBot.SCHEMA_VERSION)
        if (type.isNotBlank() && !out.has("legacyType")) out.put("legacyType", type)
        val overrides = out.optJSONObject("overrides") ?: JSONObject()
        if (known != null && !overrides.has("forcedCapability")) {
            overrides.put("forcedCapability", known.name)
        } else if (!isUnifiedFamily && known == null && type.isNotBlank() && !overrides.has("forcedCapability")) {
            overrides.put("forcedCapability", BotCapability.Coding.name)
            out.put("defaultReadOnly", true)
        }
        out.put("overrides", overrides)
        return out
    }

    /** UnifiedBot → JSON (persist). */
    fun toJson(bot: UnifiedBot): JSONObject =
        JSONObject()
            .put("id", bot.id)
            .put("name", bot.name)
            .put("primaryModel", bot.primaryModel)
            .put("schemaVersion", bot.schemaVersion)
            .put(
                "overrides",
                JSONObject().apply {
                    bot.overrides.forcedCapability?.let { put("forcedCapability", it.name) }
                    bot.overrides.forcedGear?.let { put("forcedGear", it) }
                    put("allowSubModels", bot.overrides.allowSubModels)
                    put("criticAlways", bot.overrides.criticAlways)
                },
            ).apply {
                bot.legacyType?.let { put("legacyType", it) }
                put("defaultReadOnly", bot.defaultReadOnly)
            }

    /** JSON → UnifiedBot (v1 kayıtlar otomatik yükseltilir). */
    fun fromJson(obj: JSONObject): UnifiedBot {
        val upgraded = upgradeJson(obj)
        val overridesJson = upgraded.optJSONObject("overrides")
        val overrides =
            if (overridesJson == null) {
                RoutingOverrides()
            } else {
                RoutingOverrides(
                    forcedCapability = BotCapability.fromNameOrNull(overridesJson.optString("forcedCapability", "")),
                    forcedGear = overridesJson.optInt("forcedGear", 0).takeIf { it > 0 },
                    allowSubModels = overridesJson.optBoolean("allowSubModels", false),
                    criticAlways = overridesJson.optBoolean("criticAlways", false),
                )
            }
        return UnifiedBot(
            id = upgraded.optString("id").ifBlank { UnifiedBot.UNIFIED_BOT_ID },
            name = upgraded.optString("name").ifBlank { UnifiedBot.UNIFIED_BOT_NAME },
            primaryModel = upgraded.optString("primaryModel").ifBlank { DEFAULT_PRIMARY_MODEL },
            schemaVersion = upgraded.optInt("schemaVersion", UnifiedBot.SCHEMA_VERSION),
            overrides = overrides,
            legacyType = upgraded.optString("legacyType").ifBlank { null },
            defaultReadOnly = upgraded.optBoolean("defaultReadOnly", false),
        )
    }

    fun encodeAll(bots: List<UnifiedBot>): String = JSONArray().also { arr -> bots.forEach { arr.put(toJson(it)) } }.toString()

    fun decodeAll(raw: String): List<UnifiedBot> =
        runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i) }.map { fromJson(it) }
        }.getOrElse { emptyList() }

    const val DEFAULT_PRIMARY_MODEL = "openrouter/auto"
}

/**
 * Eski uzman botu birleşik bot gibi davranmaya bağlayan adaptör: mevcut persist verisini
 * değiştirmeden, çalışma anında [UnifiedBot] görünümü sağlar (geri uyumluluk).
 */
class LegacyBotAdapter(
    private val legacy: LegacyBotMigration.LegacyBotRecord,
) {
    val unified: UnifiedBot = LegacyBotMigration.migrate(legacy)

    /** Adaptör üzerinden yönlendirme: zorlanmış legacy yetenek yerine serbest yönlendirme istenirse. */
    fun withAutoRouting(): UnifiedBot = unified.copy(overrides = unified.overrides.copy(forcedCapability = null))

    suspend fun route(
        userText: String,
        router: IntentRouter = IntentRouter(),
    ): RoutingDecision = router.route(userText, unified)
}
