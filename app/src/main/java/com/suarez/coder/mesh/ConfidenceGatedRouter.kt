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
    ): RiskAssessment {
        var score = 10
        val reasons = ArrayList<String>()

        val fileNames = targetPaths.map { it.substringAfterLast('/') }.toSet()
        val touchedCore = fileNames.filter { it in CORE_FILES }
        if (touchedCore.isNotEmpty()) {
            score += 40
            reasons += "Çekirdek dosya (${touchedCore.joinToString()})"
        }

        if (targetPaths.size >= 4) {
            score += 20
            reasons += "${targetPaths.size} dosya değişikliği"
        } else if (targetPaths.size >= 2) {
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

        val clamped = score.coerceIn(0, 100)
        val lane = when {
            clamped <= 35 -> Lane.FAST_CHEAP
            clamped <= 70 -> Lane.MICRO_CONSULT
            else -> Lane.LOCKED_ARCHITECT_FULL
        }
        return RiskAssessment(
            score = clamped,
            lane = lane,
            reasons = reasons.ifEmpty { listOf("Düşük riskli kapsam") },
            requiresBlindDiffVerify = clamped >= 71 || touchedCore.isNotEmpty() || targetPaths.size >= 4,
        )
    }
}
