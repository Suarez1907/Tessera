package com.suarez.coder.mesh

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer
import com.suarez.coder.evolution.ImpactRadiusGuard

/**
 * 7. ConfidenceGatedRouter (Proaktif Risk Yönlendiricisi).
 *
 * Görev veya yama öncesinde deterministik `RiskScore` (`0–100`) hesaplar:
 *  - `0–35` (`FAST_CHEAP`): Ucuz/FreeOnly Uygulayıcı + VPS hızlı derleme
 *  - `36–70` (`MICRO_CONSULT`): Uygulayıcı + Tier-2.5 `MicroConsultChannel`
 *  - `71–100` (`LOCKED_ARCHITECT_FULL`): Baştan Kilitli Mimar planı + Çapraz-Model Kör Diff Denetimi
 *
 * Kırmızı Çizgi: Kullanıcının kilitli `architectModel` tercihi asla değiştirilmez.
 */
object ConfidenceGatedRouter {

    enum class Lane(val label: String) {
        FAST_CHEAP("Hızlı/Ekonomik"),
        MICRO_CONSULT("Dengeli + Tier-2.5 MicroConsult"),
        LOCKED_ARCHITECT_FULL("Kilitli Mimar + Çapraz Diff Denetimi"),
    }

    data class RiskAssessment(
        val score: Int,
        val lane: Lane,
        val reasons: List<String>,
        val requiresBlindDiffVerify: Boolean,
    )

    data class RiskThresholds(
        val fastCheapMax: Int = DEFAULT_FAST_CHEAP_MAX,
        val microConsultMax: Int = DEFAULT_MICRO_CONSULT_MAX,
    ) {
        fun clamped(): RiskThresholds {
            val fast = fastCheapMax.coerceIn(15, 55)
            val micro = microConsultMax.coerceIn(fast + 15, 88)
            return RiskThresholds(fast, micro)
        }
    }

    const val DEFAULT_FAST_CHEAP_MAX = 35
    const val DEFAULT_MICRO_CONSULT_MAX = 70

    @Volatile
    var activeThresholds: RiskThresholds = RiskThresholds()
        private set

    fun applyThresholds(next: RiskThresholds): RiskThresholds {
        val safe = next.clamped()
        activeThresholds = safe
        return safe
    }

    fun resetThresholds() {
        activeThresholds = RiskThresholds()
    }

    val CORE_FILES = setOf(
        "Agent.kt",
        "ToolRegistry.kt",
        "Settings.kt",
        "ProofCarryingPatchGate.kt",
        "ExecutionBackend.kt",
    )

    fun assess(
        goalText: String,
        targetPaths: List<String>,
        oscillationCount: Int = 0,
        recentFailures: Int = 0,
        graph: RepoDependencyGraph? = null,
        changes: List<Triple<String, String?, String?>> = emptyList(),
        cachedDecision: SemanticDecisionCache.CacheHit? = null,
    ): RiskAssessment {
        var score = 10
        val reasons = ArrayList<String>()

        val mergedPaths = if (cachedDecision != null) {
            (targetPaths + cachedDecision.targetFiles).distinct()
        } else targetPaths
        val fileNames = mergedPaths.map { it.substringAfterLast('/') }.toSet()
        val touchedCore = fileNames.filter { it in CORE_FILES }
        if (touchedCore.isNotEmpty()) {
            score += 40
            reasons += "Çekirdek dosya (${touchedCore.joinToString()})"
        }

        if (mergedPaths.size >= 4) {
            score += 20
            reasons += "${mergedPaths.size} dosya değişikliği"
        } else if (mergedPaths.size >= 2) {
            score += 8
        }

        if (oscillationCount > 0) {
            score += (oscillationCount * 20).coerceAtMost(30)
            reasons += "Salınım (${oscillationCount}x)"
        }
        if (recentFailures > 0) {
            score += (recentFailures * 12).coerceAtMost(24)
            reasons += "Tekrarlayan hata (${recentFailures}x)"
        }

        if (graph != null && changes.isNotEmpty()) {
            val impact = ImpactRadiusGuard(SymbolIndexer(graph), graph).check(changes)
            if (impact.blocked) {
                score += 25
                reasons += "İmza/çağıran etki yarıçapı (${impact.changes.sumOf { it.unupdatedCallSites.size }})"
            }
        }

        val lower = goalText.lowercase()
        if (Regex("\\b(mimari|refactor|güvenlik|security|migrate|dag|protocol|architect)\\b").containsMatchIn(lower)) {
            score += 18
            reasons += "Mimari/güvenlik kapsamlı hedef"
        }

        val thresholds = activeThresholds
        val clamped = score.coerceIn(0, 100)
        var lane = when {
            clamped <= thresholds.fastCheapMax -> Lane.FAST_CHEAP
            clamped <= thresholds.microConsultMax -> Lane.MICRO_CONSULT
            else -> Lane.LOCKED_ARCHITECT_FULL
        }
        if (cachedDecision != null) {
            if (cachedDecision.recommendedMinLane.ordinal > lane.ordinal) {
                lane = cachedDecision.recommendedMinLane
            }
            reasons += "0-token NPU önbellek (${cachedDecision.backendUsed}, sim=${"%.2f".format(java.util.Locale.US, cachedDecision.similarity)} → min ${cachedDecision.recommendedMinLane.name})"
        }
        return RiskAssessment(
            score = clamped,
            lane = lane,
            reasons = reasons.ifEmpty { listOf("Düşük riskli kapsam") },
            requiresBlindDiffVerify = lane == Lane.LOCKED_ARCHITECT_FULL || clamped > thresholds.microConsultMax || touchedCore.isNotEmpty() || mergedPaths.size >= 4,
        )
    }

    /**
     * Sert Kilit Kuralı: Rol kilidi (`locked = true`) varsa önerilen rol ataması kilitli sağlayıcı/modeli ASLA ezemez.
     */
    fun enforceRoleLocks(
        matrix: com.suarez.coder.data.RoleRoutingMatrix,
        proposed: Map<com.suarez.coder.data.AgentRole, com.suarez.coder.llm.ModelRef>,
    ): Map<com.suarez.coder.data.AgentRole, com.suarez.coder.llm.ModelRef> {
        val out = LinkedHashMap(proposed)
        for (role in com.suarez.coder.data.AgentRole.entries) {
            val binding = matrix.bindingFor(role)
            if (binding != null && binding.locked) {
                binding.toModelRef()?.let { out[role] = it } ?: out.remove(role)
            }
        }
        return out
    }

    fun maySwitchToArchitect(matrix: com.suarez.coder.data.RoleRoutingMatrix, activeRole: com.suarez.coder.data.AgentRole): Boolean {
        val binding = matrix.bindingFor(activeRole) ?: return true
        return !binding.locked
    }
}
