package com.suarez.coder.bots

import com.suarez.coder.evolution.AlphaEvolveKernelRunner
import com.suarez.coder.evolution.MetaEvolutionController
import com.suarez.coder.evolution.ParetoEvolutionGate
import java.util.Calendar
import java.util.Locale

/**
 * Claude Duet: Proaktif Sabah/Akşam Brifing Motoru.
 * Arka planda biten bot işlerini, bekleyen onay kartlarını, kırılan CI'ları, Araştırmacı Bot'un
 * son bulgularını, Pareto + RRSI Kör Held-Out kapısını geçmiş Evrim / Meta-Evrim / AlphaEvolve
 * adaylarını (insan onayı zorunlu, allowAutoMerge=false) tek bir kompakt brifing kartında toplar.
 */
object ProactiveBriefingEngine {

    data class EvolutionEvidenceCard(
        val candidateId: String,
        val indexNumber: Int,
        val title: String,
        val branchName: String,
        val summaryLine: String,
        val diffSummary: String,
        val prNumber: Int? = null,
        val prUrl: String? = null,
        val allowAutoMerge: Boolean = false,
        val selectionVsHeldOutSummary: String = "",
    )

    data class BriefingCard(
        val title: String,
        val periodLabel: String,
        val generatedAt: Long,
        val completedCount: Int,
        val pendingApprovalCount: Int,
        val failedCiCount: Int,
        val researchFindingsCount: Int,
        val highlights: List<String>,
        val compactSummary: String,
        val evolutionCards: List<EvolutionEvidenceCard> = emptyList(),
    )

    fun buildBriefing(
        missions: List<BotMission>,
        researchReports: List<ResearchReport> = emptyList(),
        roomMessages: List<MailMessage> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
        hourOfDay: Int = Calendar.getInstance().apply { timeInMillis = nowMs }.get(Calendar.HOUR_OF_DAY),
        evolutionCandidates: List<ParetoEvolutionGate.CandidateEvaluation> = emptyList(),
        consolidationSummary: String? = null,
        mapElitesSummary: String? = null,
        velocityHighlight: String? = null,
        metaEvolutionCandidates: List<MetaEvolutionController.MetaCandidateRecord> = emptyList(),
        alphaEvolveRecords: List<AlphaEvolveKernelRunner.KernelRecord> = emptyList(),
        lineageSummary: String? = null,
        crossPollinationCount: Int = 0,
    ): BriefingCard {
        val isMorning = hourOfDay < 15
        val periodLabel = if (isMorning) "Sabah Brifingi" else "Akşam Brifingi"
        val completed = missions.filter { it.status == BotMissionStatus.COMPLETED }
        val pendingApprovals = missions.filter {
            it.status == BotMissionStatus.PAUSED_FOR_USER || it.status == BotMissionStatus.WAITING_ARCHITECT
        }
        val failedCIs = missions.filter {
            it.status == BotMissionStatus.FAILED ||
                it.decisionLog.any { d -> d.type == SupervisorDecisionType.RETRY_WITH_HINT }
        }
        val unreadWalletWarnings = roomMessages.count {
            !it.acked && it.body.contains(BotWalletGuard.WALLET_CARD_PREFIX)
        }
        val seenIds = HashSet<String>()
        val winnerEvolution = buildList {
            evolutionCandidates
                .filter { it.verdict == ParetoEvolutionGate.Verdict.WINNER && it.status == "PENDING_USER" }
                .forEach { c ->
                    seenIds += c.candidateId
                    val idx = size + 1
                    add(
                        EvolutionEvidenceCard(
                            candidateId = c.candidateId,
                            indexNumber = idx,
                            title = c.title,
                            branchName = c.branchName,
                            summaryLine = c.formatEvidenceLine(idx),
                            diffSummary = c.diffSummary.ifBlank { c.reason },
                            prNumber = c.prNumber,
                            prUrl = c.prUrl,
                            allowAutoMerge = false,
                            selectionVsHeldOutSummary = c.formatSelectionVsHeldOut(),
                        ),
                    )
                }
            metaEvolutionCandidates
                .filter { it.status == "PENDING_USER" && it.candidateId !in seenIds }
                .forEach { m ->
                    seenIds += m.candidateId
                    val idx = size + 1
                    val cmp = String.format(
                        Locale.US,
                        "Selection: %%%d | Held-Out: %%%d · Net: %.3f → %.3f",
                        m.selectionPassAt1Pct,
                        m.heldOutPassAt1Pct,
                        m.baselineNetScore,
                        m.candidateNetScore,
                    )
                    add(
                        EvolutionEvidenceCard(
                            candidateId = m.candidateId,
                            indexNumber = idx,
                            title = "Meta-Evrim Tur #${m.roundNumber} (${m.proposedConfig.preferredMutationTemplate})",
                            branchName = m.branchName,
                            summaryLine = "Meta-Evrim Adayı #$idx — $cmp",
                            diffSummary = "diversity=${m.proposedConfig.mutationDiversity}, snippet=${m.proposedConfig.contextSnippetLines}, cluster=${m.proposedConfig.errorClusterThreshold}",
                            allowAutoMerge = false,
                            selectionVsHeldOutSummary = cmp,
                        ),
                    )
                }
            alphaEvolveRecords
                .filter { it.bestCandidateId.isNotBlank() && it.bestCandidateId !in seenIds }
                .forEach { a ->
                    seenIds += a.bestCandidateId
                    val idx = size + 1
                    val scoreLine = String.format(
                        Locale.US,
                        "AlphaEvolve [%s] Skor: %.3f (%s) · Mimar: %s",
                        a.kernel.label,
                        a.score.compositeScore,
                        a.score.source,
                        a.architectModelUsed,
                    )
                    add(
                        EvolutionEvidenceCard(
                            candidateId = a.bestCandidateId,
                            indexNumber = idx,
                            title = "AlphaEvolve ${a.kernel.label}",
                            branchName = a.branchName,
                            summaryLine = "AlphaEvolve Adayı #$idx — $scoreLine",
                            diffSummary = a.diffSummary,
                            allowAutoMerge = false,
                            selectionVsHeldOutSummary = scoreLine,
                        ),
                    )
                }
        }

        val highlights = buildList {
            if (winnerEvolution.isNotEmpty()) {
                winnerEvolution.take(2).forEach { add(it.summaryLine) }
            }
            lineageSummary?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (crossPollinationCount > 0) {
                add("Çapraz-Polenleme: $crossPollinationCount mekanizma kartı dallar arası paylaşımda.")
            }
            mapElitesSummary?.takeIf { it.isNotBlank() }?.let { add(it) }
            consolidationSummary?.takeIf { it.isNotBlank() }?.let { add(it) }
            velocityHighlight?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (pendingApprovals.isNotEmpty()) {
                add("Onay bekleyen ${pendingApprovals.size} görev: ${pendingApprovals.first().userIdea.take(70)}")
            }
            if (unreadWalletWarnings > 0) {
                add("$unreadWalletWarnings adet cüzdan tavanı onay kartı bekliyor.")
            }
            if (failedCIs.isNotEmpty()) {
                add("${failedCIs.size} görevde CI hatası/tekrarı görüldü.")
            }
            if (completed.isNotEmpty()) {
                add("Tamamlanan ${completed.size} görev: ${completed.last().finalReport?.summary?.take(70) ?: completed.last().userIdea.take(70)}")
            }
            if (researchReports.isNotEmpty()) {
                val latest = researchReports.maxByOrNull { it.createdAt }!!
                add("Son araştırma (${latest.confidence}): ${latest.title.take(70)}")
            }
            if (isEmpty()) {
                add("Tüm bot slotları sakin; bekleyen onay veya kırık CI yok.")
            }
        }

        val evoSuffix = if (winnerEvolution.isNotEmpty()) " · ${winnerEvolution.size} evrim adayı" else ""
        val compact = String.format(
            Locale.US,
            "%s · %d tamamlandı · %d onay bekliyor · %d CI uyarısı · %d araştırma%s",
            periodLabel,
            completed.size,
            pendingApprovals.size + unreadWalletWarnings + winnerEvolution.size,
            failedCIs.size,
            researchReports.size,
            evoSuffix,
        )

        return BriefingCard(
            title = periodLabel,
            periodLabel = periodLabel,
            generatedAt = nowMs,
            completedCount = completed.size,
            pendingApprovalCount = pendingApprovals.size + unreadWalletWarnings + winnerEvolution.size,
            failedCiCount = failedCIs.size,
            researchFindingsCount = researchReports.size,
            highlights = highlights,
            compactSummary = compact,
            evolutionCards = winnerEvolution,
        )
    }

    fun shouldSendScheduledNotification(
        enabled: Boolean,
        configuredHour: Int,
        lastNotifiedDayHourKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Boolean, String> {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val day = cal.get(Calendar.DAY_OF_YEAR)
        val year = cal.get(Calendar.YEAR)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val key = "$year-$day-$hour"
        if (!enabled) return false to key
        if (hour != configuredHour.coerceIn(0, 23)) return false to key
        if (lastNotifiedDayHourKey == key) return false to key
        return true to key
    }
}
