package com.suarez.coder.repair

import com.suarez.coder.harness.PreFlightValidator
import com.suarez.coder.harness.StagedTransaction
import com.suarez.coder.proof.InvariantMiner
import com.suarez.coder.proof.ProofCarryingPatchGate

/**
 * Faz 9 — 4 Kademeli Otonom Onarım Merdiveni (`SelfHealingLadder`).
 *
 * Maliyet-sıralı deterministik onarım döngüsü:
 * - Kademe 0 (`$0.0000` · `<150 ms`): [CompilerQuickFixer] + [ErrorFixCache]
 * - Kademe 1 (`$0.0000`): Ücretsiz kota / yerel Tier-0 + `TypedHoleSynthesizer` + `ddmin`
 * - Kademe 2 (`~$0.001–$0.005`): MAP-Elites / Cost-to-Green ücretli Uygulayıcı + `OutputDiet`
 * - Kademe 3 (Kesin Çözüm — Kilitli Mimar): Kullanıcının seçtiği kilitli **Mimar** modeli (asla değiştirilmez)
 *
 * Kapalı Öğrenme Döngüsü: Başarılı küçük düzeltmeler otomatik [ErrorFixCache]'e kaydedilir.
 */
class SelfHealingLadder(
    val fixCache: ErrorFixCache = ErrorFixCache(),
    private val tier1FreeRepair: (suspend (errorLog: String, files: Map<String, String>) -> Map<String, String>?)? = null,
    private val tier2PaidImplementer: (suspend (errorLog: String, files: Map<String, String>) -> Pair<Map<String, String>?, Double>)? = null,
    private val tier3LockedArchitect: (suspend (lockedArchitectId: String, errorLog: String, files: Map<String, String>) -> Pair<Map<String, String>?, Double>)? = null,
    private val microConsultChannel: com.suarez.coder.mesh.MicroConsultChannel? = null,
) {

    enum class Tier(val index: Int, val label: String, val zeroCost: Boolean) {
        TIER_0_DETERMINISTIC(0, "Kademe 0 ($0.00)", true),
        TIER_1_FREE_QUOTA(1, "Kademe 1 ($0.00)", true),
        TIER_2_PAID_IMPLEMENTER(2, "Kademe 2 (Uygulayıcı)", false),
        TIER_2_5_MICRO_CONSULT(25, "Kademe 2.5 (MicroConsult)", false),
        TIER_3_LOCKED_ARCHITECT(3, "Kademe 3 (Kilitli Mimar)", false),
        UNRESOLVED(-1, "Çözülemedi", false),
    }

    data class HealingResult(
        val resolved: Boolean,
        val tier: Tier,
        val staged: StagedTransaction,
        val llmCallsMade: Int,
        val costUsd: Double,
        val lockedArchitectModelId: String,
        val summary: String,
    ) {
        fun timelineNotice(): String =
            "Otonom Onarım (${tier.label}): $summary"
    }

    suspend fun heal(
        errorLog: String,
        files: Map<String, String>,
        lockedArchitectModelId: String,
        symbolPackages: Map<String, List<String>> = emptyMap(),
        invariants: List<InvariantMiner.Invariant> = emptyList(),
        oscillationDetected: Boolean = false,
        verifyFix: (StagedTransaction) -> Boolean = { it.edits().isNotEmpty() },
        /** True only when [verifyFix] really builds/tests the patch; otherwise results say "not verified yet". */
        verifierRuns: Boolean = false,
        handoffPacket: com.suarez.coder.mesh.HandoffPacket? = null,
        lockedRoleBindings: Map<com.suarez.coder.data.AgentRole, com.suarez.coder.data.RoleEndpointBinding> = emptyMap(),
    ): HealingResult {
        val lockedArchBinding = lockedRoleBindings[com.suarez.coder.data.AgentRole.ARCHITECT]
        val effectiveArchitectId = if (lockedArchBinding != null && lockedArchBinding.locked && lockedArchBinding.modelId.isNotBlank()) {
            lockedArchBinding.toModelRef()?.key ?: lockedArchitectModelId
        } else {
            lockedArchitectModelId
        }
        val implementerLocked = lockedRoleBindings[com.suarez.coder.data.AgentRole.IMPLEMENTER]?.locked == true
        var llmCalls = 0
        var totalCost = 0.0
        // The default verifier only checks that something changed: never announce "CI passed" on that basis.
        val verified = if (verifierRuns) "doğrulandı" else "aday yama (CI henüz çalışmadı)"

        fun validateTx(updatedFiles: Map<String, String>): StagedTransaction? {
            val tx = StagedTransaction()
            for ((path, after) in updatedFiles) {
                val before = files[path]
                if (before != after) tx.stage(path, before, after)
            }
            if (tx.edits().isEmpty()) return null
            if (tx.edits().flatMap { PreFlightValidator.check(it.path, it.before, it.after) }.isNotEmpty()) return null
            if (invariants.isNotEmpty() && ProofCarryingPatchGate.verify(tx, invariants).blocked) return null
            if (!verifyFix(tx)) return null
            return tx
        }

        // Tier 0A ($0): ErrorFixCache (<20 ms)
        val cached = fixCache.tryRecallAndApply(errorLog, files, verifyPostApply = { tx ->
            (invariants.isEmpty() || !ProofCarryingPatchGate.verify(tx, invariants).blocked) && verifyFix(tx)
        })
        if (cached.applied) {
            return HealingResult(true, Tier.TIER_0_DETERMINISTIC, cached.staged, 0, 0.0, lockedArchitectModelId, "Hata-imza önbelleğinden yama · $verified")
        }

        // Tier 0B ($0): CompilerQuickFixer (<100 ms)
        val quick = CompilerQuickFixer.tryFix(errorLog, files, symbolPackages, invariants)
        if (quick.fixed && verifyFix(quick.staged)) {
            return HealingResult(true, Tier.TIER_0_DETERMINISTIC, quick.staged, 0, 0.0, lockedArchitectModelId, "${quick.rulesApplied.size} mekanik düzeltme (${quick.rulesApplied.joinToString(", ")}) · $verified")
        }

        val t1 = tier1FreeRepair
        val t2 = tier2PaidImplementer
        val t3 = tier3LockedArchitect

        // Tier 1 ($0): ZeroCostWaterfall / local Tier-0 (skipped when IMPLEMENTER is explicitly locked)
        if (!oscillationDetected && !implementerLocked && t1 != null) {
            llmCalls++
            val cand = com.suarez.coder.util.runCatchingCancellable { t1.invoke(errorLog, files) }.getOrNull()
            if (cand != null) {
                validateTx(cand)?.let { tx ->
                    return HealingResult(true, Tier.TIER_1_FREE_QUOTA, tx, llmCalls, 0.0, effectiveArchitectId, "Ücretsiz kota/yerel katman yaması · $verified")
                }
            }
        }

        // Tier 2 (low cost): Paid Implementer (skipped directly to Tier 3 on oscillation)
        if (!oscillationDetected && t2 != null) {
            llmCalls++
            val (cand, cost) = com.suarez.coder.util.runCatchingCancellable { t2.invoke(errorLog, files) }.getOrDefault(null to 0.0)
            totalCost += cost.coerceAtLeast(0.0)
            if (cand != null) {
                validateTx(cand)?.let { tx ->
                    return HealingResult(true, Tier.TIER_2_PAID_IMPLEMENTER, tx, llmCalls, totalCost, effectiveArchitectId, "Uygulayıcı modeli yaması · $verified")
                }
            }
        }

        // Tier 2.5 (MicroConsult): Kilitli Mimardan ~250 token cerrahi yönlendirme alıp ucuz uygulayıcıya tamamlama
        val mc = microConsultChannel
        if (!oscillationDetected && mc != null && t2 != null && effectiveArchitectId.isNotBlank()) {
            val digest = com.suarez.coder.mesh.FailureRootCauseExtractor.extract(errorLog)
            val basePacket = (handoffPacket ?: com.suarez.coder.mesh.HandoffPacket(
                taskId = "heal-${errorLog.hashCode().toUInt()}",
                goalSummary = "Kademe 2 sonrası derleme/test onarımı",
                targetFiles = files.keys.take(4).map { com.suarez.coder.mesh.TargetRange(it, 1, 80) },
                rootCauseDigest = digest,
            )).let { if (it.rootCauseDigest.isBlank()) it.copy(rootCauseDigest = digest) else it }
            val consult = com.suarez.coder.util.runCatchingCancellable {
                mc.requestSurgicalGuidance(effectiveArchitectId, basePacket, files)
            }.getOrNull()
            if (consult != null && consult.guidance.isNotBlank()) {
                llmCalls += 2
                totalCost += consult.costUsd.coerceAtLeast(0.0)
                val guidedError = "$errorLog\n\n[Tier-2.5 MicroConsult ($effectiveArchitectId)]\n${consult.guidance}"
                val (cand, cost) = com.suarez.coder.util.runCatchingCancellable { t2.invoke(guidedError, files) }.getOrDefault(null to 0.0)
                totalCost += cost.coerceAtLeast(0.0)
                if (cand != null) {
                    validateTx(cand)?.let { tx ->
                        return HealingResult(true, Tier.TIER_2_5_MICRO_CONSULT, tx, llmCalls, totalCost, effectiveArchitectId, "Kademe 2.5 MicroConsult ($effectiveArchitectId) yönlendirmesiyle uygulayıcı yaması · $verified")
                    }
                }
            }
        }

        // Tier 3 (Final resolution): User's locked Architect model
        if (t3 != null) {
            llmCalls++
            val (cand, cost) = com.suarez.coder.util.runCatchingCancellable { t3.invoke(effectiveArchitectId, errorLog, files) }.getOrDefault(null to 0.0)
            totalCost += cost.coerceAtLeast(0.0)
            if (cand != null) {
                validateTx(cand)?.let { tx ->
                    return HealingResult(true, Tier.TIER_3_LOCKED_ARCHITECT, tx, llmCalls, totalCost, effectiveArchitectId, "Kilitli Mimar ($effectiveArchitectId) yaması · $verified")
                }
            }
        }

        return HealingResult(false, Tier.UNRESOLVED, StagedTransaction(), llmCalls, totalCost, effectiveArchitectId, "4 kademede de çözülemedi.")
    }
}
