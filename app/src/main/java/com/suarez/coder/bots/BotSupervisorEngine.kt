package com.suarez.coder.bots

import com.suarez.coder.notifications.MissionSnapshot

/**
 * Supervisor / Worker separation engine.
 * Converts user ideas into technical briefs, inspects Worker turns and CI returns,
 * validates every action via [BotPolicyGateway], and emits one of 5 autonomous decisions.
 */
class BotSupervisorEngine(
    private val profileStore: BotProfileStore? = null,
    private val onNotify: ((MissionSnapshot) -> Unit)? = null,
    private val playbookStore: BotPlaybookStore? = null,
    private val walletGuard: BotWalletGuard? = null,
    private val researchSkillLoader: ResearchSkillLoader? = null,
    private val researchReportStore: ResearchReportStore? = null,
) {
    sealed class SupervisorOutcome {
        data class Continue(val nextPrompt: String) : SupervisorOutcome()
        data class AskLockedArchitect(val question: String) : SupervisorOutcome()
        data class RetryWithHint(val ciErrorSummary: String) : SupervisorOutcome()
        data class PauseForUser(val reason: String, val options: List<String>) : SupervisorOutcome()
        data class CompleteWithReport(val report: BotMissionReport) : SupervisorOutcome()
    }

    data class WorkerTurnSnapshot(
        val workerOutput: String = "",
        val isWorkFinished: Boolean = false,
        val hasDesignAmbiguity: Boolean = false,
        val ambiguityQuestion: String = "",
        val consecutiveFailures: Int = 0,
        val ciFailed: Boolean = false,
        val ciErrorLog: String = "",
        val ciGreen: Boolean = false,
        val prUrl: String? = null,
        val testResult: String = "",
        val artifactInfo: String? = null,
        val requestedDestructiveOp: Pair<String, String>? = null,
        val needsUserProductDecision: String? = null,
        val userDecisionOptions: List<String> = emptyList(),
        val learnedFacts: List<String> = emptyList(),
        val turnCostUsd: Double = 0.0,
    )

    /** Converts a raw user idea into a structured technical Worker brief using the bot profile. */
    fun buildWorkerBrief(
        profile: BotProfile,
        userIdea: String,
        repoOverride: String? = null,
        freeOnlyMode: Boolean = false,
    ): String {
        val safe = profile.sanitized()
        val repo = (repoOverride?.takeIf { it.isNotBlank() } ?: safe.defaultRepo).ifBlank { "(aktif repo)" }
        val skillsLine = if (safe.preferredSkillCategories.isEmpty()) {
            "Genel"
        } else {
            safe.preferredSkillCategories.joinToString(", ") { it.label }
        }
        val effectivePolicy = if (freeOnlyMode) WorkerModelPolicy.FREE_ONLY else safe.workerModelPolicy
        return buildString {
            appendLine("[BOT GÖREV BRİFİ]")
            appendLine("Bot: ${safe.name} (${safe.handle} · ${safe.role})")
            appendLine("Repo: $repo")
            appendLine("Dal Ön Eki: ${safe.branchPrefix}")
            appendLine("Worker Model Politikası: ${effectivePolicy.name}")
            safe.endpointBinding?.takeIf { it.modelId.isNotBlank() }?.let { b ->
                appendLine("Bağlı API / Model: ${b.provider.label} · ${b.modelId}${if (b.locked) " (Kilitli)" else ""}")
            }
            appendLine("Öncelikli Skill Kategorileri: $skillsLine")
            if (safe.readOnly) {
                appendLine("Salt-Okunur Kuralı: YALNIZCA araştırma ve okuma araçları (fetch_md, web_search, research_load_skill, research_save_report, GitHub read). Kod yazma/PR/merge kesinlikle yasak.")
                appendLine("Rapor Formatı: Açık, açıklayıcı Türkçe makale. Bölümler tam olarak şöyle olsun: \"## Özet\", \"## Öne Çıkan Gelişmeler ve Neden Önemli?\", \"## Projemize Etkisi\", \"## Önerilen Aksiyonlar\".")
                appendLine("Özet 3-5 cümle. Her bölümde neden önemli olduğunu anlat. Ham URL listesi yığma; kaynak, tarih ve güven derecesini cümle içinde an, URL'leri research_save_report alanına ayrı gir.")
            }
            if (safe.roleInstruction.isNotBlank()) {
                appendLine("Rol Talimatı: ${safe.roleInstruction}")
            }
            playbookStore?.readSync(safe.id, safe.name)?.takeIf { it.isNotBlank() }?.let { pb ->
                appendLine("Yaşayan Playbook Özeti:")
                appendLine(pb.lines().take(12).joinToString("\n"))
            }
            if (safe.persistentMemory.isNotEmpty()) {
                appendLine("Kalıcı Bot Belleği:")
                safe.persistentMemory.takeLast(8).forEach { appendLine("- ${it.text}") }
            }
            if (safe.readOnly) {
                researchSkillLoader?.buildPromptIndexBlock(userIdea)?.let { idxBlock ->
                    appendLine()
                    appendLine(idxBlock)
                }
            } else {
                researchReportStore?.latestContextForCoders(2)?.takeIf { it.isNotBlank() }?.let { ctxBlock ->
                    appendLine()
                    appendLine("Araştırmacı Bot Son Bulguları (Salt-Okunur Bağlam):")
                    appendLine(ctxBlock)
                }
            }
            if (!safe.readOnly) {
                appendLine(
                    "VPS kalıcı motor: ${if (safe.preferVpsPersistent) "açık" else "kapalı"} · " +
                        "run_shell: ${if (safe.enableShellTool) "açık" else "kapalı"} · " +
                        "maksimum işçi turu: ${safe.maxWorkerTurns} · " +
                        "otomatik rebase: ${if (safe.autoRebase) "açık" else "kapalı"} · " +
                        "GitHub CI takibi: ${if (safe.waitForCi) "açık" else "kapalı"}",
                )
                if (safe.preferVpsPersistent && safe.enableShellTool) {
                    appendLine("Araçlar: run_shell, list_files, apply_patch, git_inspect, run_gradle. Draft PR aç, asla merge etme.")
                }
            }
            appendLine("Güvenlik: ${if (safe.readOnly) "Salt-okunur; dosya yazamaz, run_shell kullanamaz ve repo değiştiremezsin." else "PR açabilirsin ama merge edemezsin; kilitli Mimar değiştirilemez."}")
            appendLine()
            appendLine("Kullanıcı Fikri:")
            append(userIdea.trim())
        }
    }

    /**
     * Evaluates a Worker turn or CI return and produces the next autonomous Supervisor decision,
     * gated by [BotPolicyGateway].
     */
    fun decideNextStep(
        profile: BotProfile,
        mission: BotMission,
        snapshot: WorkerTurnSnapshot,
        freeOnlyMode: Boolean = false,
    ): Pair<BotMission, SupervisorOutcome> {
        val safe = profile.sanitized()
        val effectiveFreeOnly = freeOnlyMode || safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY
        val updatedCost = if (effectiveFreeOnly) {
            0.0
        } else {
            mission.spentUsd + snapshot.turnCostUsd.coerceAtLeast(0.0)
        }
        var current = mission.copy(
            spentUsd = updatedCost,
            updatedAt = System.currentTimeMillis(),
        )

        // 1. Destructive repo operation check (always gated -> PAUSE_FOR_USER).
        snapshot.requestedDestructiveOp?.let { (op, target) ->
            val verdict = BotPolicyGateway.evaluate(safe, current, BotPolicyGateway.BotAction.DestructiveRepoOp(op, target))
            current = BotPolicyGateway.applyViolation(current, verdict)
            notifyIfAllowed(safe, current, MissionSnapshot.Phase.RUNNING, "Kullanıcı onayı: ${verdict.reason}")
            return current to SupervisorOutcome.PauseForUser(
                reason = verdict.reason,
                options = current.pauseOptions,
            )
        }

        // 2. Explicit user product decision required.
        snapshot.needsUserProductDecision?.takeIf { it.isNotBlank() }?.let { question ->
            val options = snapshot.userDecisionOptions.ifEmpty { listOf("Devam Et", "İptal Et") }
            val paused = current.copy(
                status = BotMissionStatus.PAUSED_FOR_USER,
                pauseReason = question,
                pauseOptions = options,
                decisionLog = current.decisionLog + SupervisorDecision(
                    type = SupervisorDecisionType.PAUSE_FOR_USER,
                    summary = question,
                ),
            )
            notifyIfAllowed(safe, paused, MissionSnapshot.Phase.RUNNING, "Karar bekleniyor: $question")
            return paused to SupervisorOutcome.PauseForUser(question, options)
        }

        // 3. Completion check: work finished and CI is green.
        if (snapshot.isWorkFinished && snapshot.ciGreen) {
            val report = BotMissionReport(
                summary = snapshot.workerOutput.ifBlank { "Görev tamamlandı ve CI yeşil." }.take(600),
                prUrl = snapshot.prUrl,
                testResult = snapshot.testResult.ifBlank { "CI Yeşil" },
                spentUsd = current.spentUsd,
                artifactInfo = snapshot.artifactInfo,
                learnedFacts = snapshot.learnedFacts,
            )
            val completed = current.copy(
                status = BotMissionStatus.COMPLETED,
                finalReport = report,
                pauseReason = null,
                pauseOptions = emptyList(),
                decisionLog = current.decisionLog + SupervisorDecision(
                    type = SupervisorDecisionType.COMPLETE_WITH_REPORT,
                    summary = "Görev tamamlandı" + (report.prUrl?.let { " · $it" } ?: ""),
                ),
            )
            snapshot.learnedFacts.forEach { fact -> profileStore?.addMemoryFact(safe.id, fact) }
            playbookStore?.let { store ->
                val newSteps = store.extractReusableSteps(completed, report)
                store.proposeAndAppendStepsSync(safe.id, safe.name, newSteps)
            }
            val phase = if (report.artifactInfo != null) MissionSnapshot.Phase.APK_READY else MissionSnapshot.Phase.PR_READY
            notifyIfAllowed(safe, completed, phase, report.summary.take(120))
            return completed to SupervisorOutcome.CompleteWithReport(report)
        }

        // 4. Budget / daily wallet / turn limit check via PolicyGateway before taking another active step.
        val gateVerdict = BotPolicyGateway.evaluate(
            safe,
            current,
            BotPolicyGateway.BotAction.ContinueWork("next"),
            walletGuard = walletGuard,
        )
        if (!gateVerdict.allowed) {
            val paused = BotPolicyGateway.applyViolation(current, gateVerdict)
            notifyIfAllowed(safe, paused, MissionSnapshot.Phase.RUNNING, gateVerdict.reason)
            return paused to SupervisorOutcome.PauseForUser(
                reason = gateVerdict.reason,
                options = paused.pauseOptions,
            )
        }

        // 5. Escalate to locked Architect if enabled and ambiguity or consecutive failures hit threshold.
        // Never escalate to a paid locked Architect when global freeOnlyMode is enabled.
        if (!freeOnlyMode && safe.autoAskArchitect &&
            (snapshot.hasDesignAmbiguity || snapshot.consecutiveFailures >= safe.architectEscalationFailures)
        ) {
            val question = snapshot.ambiguityQuestion.ifBlank {
                "Üst üste ${snapshot.consecutiveFailures} hata oluştu; kök neden ve mimari yönlendirme nedir?"
            }
            val next = current.copy(
                status = BotMissionStatus.WAITING_ARCHITECT,
                supervisorTurnsUsed = current.supervisorTurnsUsed + 1,
                decisionLog = current.decisionLog + SupervisorDecision(
                    type = SupervisorDecisionType.ASK_LOCKED_ARCHITECT,
                    summary = question.take(180),
                ),
            )
            return next to SupervisorOutcome.AskLockedArchitect(question)
        }

        // 6. CI failed -> RETRY_WITH_HINT if within maxCiRetries, else PAUSE_FOR_USER.
        if (snapshot.ciFailed) {
            if (current.ciRetriesUsed < safe.maxCiRetries) {
                val hint = summarizeCiError(snapshot.ciErrorLog)
                val next = current.copy(
                    status = BotMissionStatus.RUNNING,
                    supervisorTurnsUsed = current.supervisorTurnsUsed + 1,
                    ciRetriesUsed = current.ciRetriesUsed + 1,
                    decisionLog = current.decisionLog + SupervisorDecision(
                        type = SupervisorDecisionType.RETRY_WITH_HINT,
                        summary = "CI tekrar (${current.ciRetriesUsed + 1}/${safe.maxCiRetries}): $hint",
                    ),
                )
                return next to SupervisorOutcome.RetryWithHint(hint)
            } else {
                val reason = "CI tekrar limiti doldu (${current.ciRetriesUsed}/${safe.maxCiRetries})."
                val options = listOf("Tekrar Dene", "Sohbeti Aç", "Durdur")
                val paused = current.copy(
                    status = BotMissionStatus.PAUSED_FOR_USER,
                    pauseReason = reason,
                    pauseOptions = options,
                    decisionLog = current.decisionLog + SupervisorDecision(
                        type = SupervisorDecisionType.PAUSE_FOR_USER,
                        summary = reason,
                    ),
                )
                notifyIfAllowed(safe, paused, MissionSnapshot.Phase.RUNNING, reason)
                return paused to SupervisorOutcome.PauseForUser(reason, options)
            }
        }

        // 7. Default: CONTINUE to drive Worker to the next step.
        val nextPrompt = "Sıradaki adımı tamamla, eksik testleri yaz ve CI yeşil olana kadar ilerle."
        val next = current.copy(
            status = BotMissionStatus.RUNNING,
            supervisorTurnsUsed = current.supervisorTurnsUsed + 1,
            decisionLog = current.decisionLog + SupervisorDecision(
                type = SupervisorDecisionType.CONTINUE,
                summary = "Worker devam ettirildi (tur ${current.supervisorTurnsUsed + 1}/${safe.maxSupervisorTurns}).",
            ),
        )
        return next to SupervisorOutcome.Continue(nextPrompt)
    }

    private fun summarizeCiError(raw: String): String {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotBlank() }
        val keyLines = lines.filter { l ->
            l.contains("error:", ignoreCase = true) ||
                l.contains("exception", ignoreCase = true) ||
                l.contains("FAILED", ignoreCase = false)
        }
        return (keyLines.ifEmpty { lines }).take(4).joinToString(" | ").ifBlank { "CI hatası algılandı." }.take(300)
    }

    private fun notifyIfAllowed(
        profile: BotProfile,
        mission: BotMission,
        phase: MissionSnapshot.Phase,
        stage: String,
    ) {
        val isFinalOrPause = mission.status == BotMissionStatus.COMPLETED ||
            mission.status == BotMissionStatus.PAUSED_FOR_USER ||
            mission.status == BotMissionStatus.FAILED
        if (profile.notifyOnlyOnFinalOrPause && !isFinalOrPause) return
        onNotify?.invoke(
            MissionSnapshot(
                repo = profile.defaultRepo.ifBlank { profile.name },
                stage = stage,
                costUsd = mission.spentUsd,
                phase = phase,
            ),
        )
    }
}
