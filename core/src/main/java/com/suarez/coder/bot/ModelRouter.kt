package com.suarez.coder.bot

/**
 * Ana model zorunlu, alt model seçimi tabloya bağlı model yönlendirici.
 *
 * Kural: kullanıcı yalnızca ana modeli ([UnifiedBot.primaryModel]) seçer. Alt model rolü
 * capability × mode tablosundan türetilir ve YALNIZCA [RoutingOverrides.allowSubModels]
 * (Settings'te açık izin) true ise gerçek bir alt modele çözülür; aksi halde her şey ana modelle koşar.
 */
object ModelRouter {
    const val ROLE_CRITIC = "critic"
    const val ROLE_SWARM_WORKER = "swarm-worker"
    const val ROLE_SECURITY_AUDITOR = "security-auditor"
    const val ROLE_RESEARCH_FAST = "research-fast"
    const val ROLE_GARDENER_CHEAP = "gardener-cheap"
    const val ROLE_PLANNER = "planner"
    const val ROLE_DEEP_THINKER = "deep-thinker"

    /** Bilinen tüm alt model rolleri (test/UI doğrulaması için). */
    val ALL_ROLES: Set<String> =
        setOf(
            ROLE_CRITIC,
            ROLE_SWARM_WORKER,
            ROLE_SECURITY_AUDITOR,
            ROLE_RESEARCH_FAST,
            ROLE_GARDENER_CHEAP,
            ROLE_PLANNER,
            ROLE_DEEP_THINKER,
        )

    /**
     * Model seçim sonucu.
     * @param executionModel fiilen yürütecek model (alt model izni yoksa her zaman ana model).
     * @param subModelRole atanmış alt model rolü (izin yoksa null).
     * @param usedSubModel alt modele gerçekten çıkıldı mı.
     */
    data class ModelSelection(
        val primaryModel: String,
        val executionModel: String,
        val subModelRole: String?,
        val usedSubModel: Boolean,
    )

    /**
     * @param subModelResolver rol → somut model kimliği çözümleyici (Settings/envanter).
     *        null veya çözüm boşsa ana modele düşülür — asla modelsiz yürütme yoktur.
     */
    fun select(
        bot: UnifiedBot,
        decision: RoutingDecision,
        subModelResolver: (String) -> String? = { null },
    ): ModelSelection {
        require(bot.primaryModel.isNotBlank()) { "Ana model (primaryModel) zorunludur" }
        val role = decision.subModelRole?.takeIf { it in ALL_ROLES }
        if (role == null || !bot.overrides.allowSubModels) {
            return ModelSelection(
                primaryModel = bot.primaryModel,
                executionModel = bot.primaryModel,
                subModelRole = null,
                usedSubModel = false,
            )
        }
        val resolved = subModelResolver(role)?.trim()?.takeIf { it.isNotBlank() }
        return if (resolved == null || resolved == bot.primaryModel) {
            ModelSelection(
                primaryModel = bot.primaryModel,
                executionModel = bot.primaryModel,
                subModelRole = role,
                usedSubModel = false,
            )
        } else {
            ModelSelection(
                primaryModel = bot.primaryModel,
                executionModel = resolved,
                subModelRole = role,
                usedSubModel = true,
            )
        }
    }

    /** Capability × mode → alt model rolü tablosu (decision'dan bağımsız referans). */
    fun roleFor(
        capability: BotCapability,
        mode: ExecutionMode,
    ): String? =
        when {
            mode is ExecutionMode.ParallelSwarm -> ROLE_SWARM_WORKER
            mode is ExecutionMode.CriticReview -> ROLE_CRITIC
            capability == BotCapability.SecurityAudit -> ROLE_SECURITY_AUDITOR
            capability == BotCapability.Research -> ROLE_RESEARCH_FAST
            capability == BotCapability.Gardener -> ROLE_GARDENER_CHEAP
            capability == BotCapability.Autopilot -> ROLE_PLANNER
            capability == BotCapability.Coding && mode is ExecutionMode.Gear && mode.safeLevel >= 4 -> ROLE_DEEP_THINKER
            else -> null
        }
}
