package com.suarez.coder.bots

import com.suarez.coder.bot.BotCapability
import com.suarez.coder.bot.CapabilityDispatcher
import com.suarez.coder.bot.ExecutionPlan
import com.suarez.coder.bot.ExecutionPlanner
import com.suarez.coder.bot.IntentRouter
import com.suarez.coder.bot.LegacyBotMigration
import com.suarez.coder.bot.ModelRouter
import com.suarez.coder.bot.RoutingDecision
import com.suarez.coder.bot.RoutingOverrides
import com.suarez.coder.bot.UnifiedBot

/**
 * Android köprüsü: mevcut [BotProfile] kayıt düzeni ile :core birleşik bot yönlendirme
 * çekirdeği ([IntentRouter], [ModelRouter], [CapabilityDispatcher]) arasındaki tek temas noktası.
 *
 * Geri uyumluluk: hiçbir mevcut [BotProfile] verisi değiştirilmez; eski uzman botlar
 * [LegacyBotMigration] üzerinden çalışma anında [UnifiedBot] görünümü kazanır.
 * Sert değişmez: `allowAutoMerge = false` her katmanda korunur.
 */
object UnifiedBotBridge {
    const val UNIFIED_PROFILE_ID = "template-unified-conversational"
    const val UNIFIED_HANDLE = "@birlesik"
    const val UNIFIED_DISPLAY_NAME = UnifiedBot.UNIFIED_BOT_NAME
    const val UNIFIED_ROLE = "Birleşik Sohbet Botu"

    /** Bir bot profilinin birleşik sohbet botu olup olmadığı. */
    fun isUnified(profile: BotProfile?): Boolean {
        if (profile == null) return false
        if (profile.id == UNIFIED_PROFILE_ID) return true
        // Omni-Bot ailesi de birleşik yönlendirici kabul edilir (tek bot, tüm yetenekler).
        return OmniBotProfile.isOmni(profile)
    }

    /**
     * Bot creation: kullanıcı YALNIZCA ana modeli seçer. Tüm yetenekler tek botta açıktır;
     * capability/mode/alt-model seçimi doğal dilden otomatik yapılır.
     */
    fun createUnifiedProfile(
        primaryModel: String,
        defaultRepo: String = "",
        allowSubModels: Boolean = false,
    ): BotProfile {
        require(primaryModel.isNotBlank()) { "Ana model (primaryModel) zorunludur" }
        return BotProfile(
            id = UNIFIED_PROFILE_ID,
            name = UNIFIED_DISPLAY_NAME,
            handle = UNIFIED_HANDLE,
            role = UNIFIED_ROLE,
            roleInstruction =
                "Tek birleşik sohbet botu: gelen her doğal dil mesajını IntentRouter ile " +
                    "sınıflandır (Coding, Research, Gardener, Autopilot, SecurityAudit, PR/Release) ve uygun " +
                    "yürütme modunu (ReadOnly, Gear, ParallelSwarm, CriticReview) otomatik seç. Kullanıcı yalnızca " +
                    "ana modeli seçer; alt model yönlendirmesi yalnızca Settings izniyle. Salt-okunur niyetlerde " +
                    "yazma araçları verilmez, PR/merge/release her zaman kullanıcı onayı ister ve allowAutoMerge=false korunur.",
            defaultRepo = defaultRepo,
            branchPrefix = "feat/",
            supervisorModelId = primaryModel,
            workerModelPolicy = WorkerModelPolicy.BALANCED,
            autonomyLevel = AutonomyLevel.SUPERVISED,
            allowAutoMerge = false,
            readOnly = false,
            preferredSkillCategories = SkillCategory.entries.toSet(),
        ).sanitized()
    }

    /** Mevcut (eski/yeni) bot profili → [UnifiedBot] görünümü (persist verisi değişmez). */
    fun toUnified(profile: BotProfile): UnifiedBot {
        if (profile.id == UNIFIED_PROFILE_ID || OmniBotProfile.isOmni(profile)) {
            return UnifiedBot(
                id = profile.id,
                name = profile.name,
                primaryModel = profile.supervisorModelId.ifBlank { LegacyBotMigration.DEFAULT_PRIMARY_MODEL },
                schemaVersion = UnifiedBot.SCHEMA_VERSION,
                overrides = RoutingOverrides(allowSubModels = false),
                legacyType = if (profile.id == UNIFIED_PROFILE_ID) null else profile.id,
                defaultReadOnly = profile.readOnly,
            )
        }
        val legacyType = legacyTypeFor(profile)
        return LegacyBotMigration.migrate(
            LegacyBotMigration.LegacyBotRecord(
                id = profile.id,
                name = profile.name,
                type = legacyType,
                modelId = profile.supervisorModelId,
                readOnly = profile.readOnly,
            ),
        )
    }

    /** Chat wiring: birleşik botla sohbette tek giriş noktası. */
    suspend fun route(
        profile: BotProfile,
        userText: String,
        router: IntentRouter = IntentRouter(),
    ): RoutingDecision = router.route(userText, toUnified(profile))

    /** Karar → model seçimi (ana model zorunlu; alt model yalnızca açık izinle). */
    fun selectModel(
        profile: BotProfile,
        decision: RoutingDecision,
    ): ModelRouter.ModelSelection = ModelRouter.select(toUnified(profile), decision)

    /** Karar → birleşik yürütme planı (Critic/Security kapıları + hard-stop'lar). */
    fun plan(decision: RoutingDecision): ExecutionPlan = ExecutionPlanner.planFor(decision)

    /** Karar → araç/izin maskesi. */
    fun grant(decision: RoutingDecision): CapabilityDispatcher.CapabilityGrant = CapabilityDispatcher.dispatch(decision)

    private fun legacyTypeFor(profile: BotProfile): String =
        when {
            profile.id == "template-feature-builder" -> "feature-builder"
            profile.id == "template-self-evo-free" -> "self-evo"
            profile.id == "template-ci-bug-fixer" -> "ci-bug-fixer"
            profile.id == "template-test-qa" -> "test-qa"
            profile.id == ResearcherBotProfile.BOT_ID -> "researcher"
            profile.readOnly -> "researcher"
            profile.role.isNotBlank() -> profile.role
            else -> profile.name
        }

    /** Birleşik botun desteklediği tüm yetenekler (UI rozetleri için). */
    fun unifiedCapabilities(): List<BotCapability> = BotCapability.entries.toList()
}
