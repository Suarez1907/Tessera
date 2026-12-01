package com.suarez.coder.bots

import java.util.Locale

/**
 * Grok Bot: Olay-Tepkili Nöbetçi Mod.
 * Yalnızca manuel değil; CI kırılması, yeni PR inceleme isteği veya zamanlayıcı tetiklendiğinde
 * ilgili botun otomatik taslak analiz/çözüm başlatmasını sağlar (asla auto-merge yapmaz).
 */
object BotEventTrigger {

    sealed class TriggerEvent {
        abstract val dedupKey: String
        abstract val repo: String

        data class CiBroken(
            override val repo: String,
            val branch: String,
            val errorSummary: String,
            val runId: Long = 0L,
        ) : TriggerEvent() {
            override val dedupKey: String = "ci:${repo.lowercase(Locale.ROOT)}:${branch.lowercase(Locale.ROOT)}:$runId"
        }

        data class PrReviewRequested(
            override val repo: String,
            val prNumber: Int,
            val prTitle: String,
            val branch: String,
        ) : TriggerEvent() {
            override val dedupKey: String = "pr:${repo.lowercase(Locale.ROOT)}:$prNumber"
        }

        data class ScheduledTick(
            val jobId: String,
            val title: String,
            val prompt: String,
            override val repo: String = "",
            val targetBotId: String = "",
        ) : TriggerEvent() {
            override val dedupKey: String = "sched:${jobId.lowercase(Locale.ROOT)}:${repo.lowercase(Locale.ROOT)}"
        }
    }

    data class TriggerResult(
        val dispatched: Boolean,
        val mission: BotMission? = null,
        val targetBot: BotProfile? = null,
        val reason: String = "",
    )

    fun selectTargetBot(event: TriggerEvent, bots: List<BotProfile>): BotProfile? {
        if (bots.isEmpty()) return null
        return when (event) {
            is TriggerEvent.CiBroken ->
                bots.firstOrNull { it.id == "template-ci-bug-fixer" || it.handle == "@ci" }
                    ?: bots.firstOrNull { !it.readOnly && SkillCategory.CI_DEVOPS in it.preferredSkillCategories }
                    ?: bots.firstOrNull { !it.readOnly }
            is TriggerEvent.PrReviewRequested ->
                bots.firstOrNull { it.id == "template-test-qa" || it.handle == "@testci" }
                    ?: bots.firstOrNull { it.id == ResearcherBotProfile.BOT_ID || it.readOnly }
                    ?: bots.firstOrNull()
            is TriggerEvent.ScheduledTick -> {
                if (event.targetBotId.isNotBlank()) {
                    bots.firstOrNull { it.id == event.targetBotId || it.handle.equals(event.targetBotId, ignoreCase = true) }
                } else {
                    null
                } ?: bots.firstOrNull { it.id == ResearcherBotProfile.BOT_ID || it.readOnly }
                    ?: bots.firstOrNull()
            }
        }?.sanitized()
    }

    fun dispatch(
        event: TriggerEvent,
        bots: List<BotProfile>,
        queueStore: BotQueueStore,
        mailbox: DurableMailbox? = null,
        onNewMission: ((BotMission) -> Unit)? = null,
    ): TriggerResult {
        val target = selectTargetBot(event, bots)
            ?: return TriggerResult(dispatched = false, reason = "Uygun bot profili bulunamadı.")

        // Aktif veya sırada aynı olay anahtarına sahip görev varsa çift tetikleme yapma.
        val activeStatuses = setOf(
            BotMissionStatus.QUEUED,
            BotMissionStatus.CONFIGURING,
            BotMissionStatus.RUNNING,
            BotMissionStatus.WAITING_ARCHITECT,
            BotMissionStatus.PAUSED_FOR_USER,
        )
        val duplicate = queueStore.all().any { m ->
            m.status in activeStatuses && m.userIdea.contains("[${event.dedupKey}]")
        }
        if (duplicate) {
            return TriggerResult(
                dispatched = false,
                targetBot = target,
                reason = "Aynı olay zaten kuyrukta veya çalışıyor (${event.dedupKey}).",
            )
        }

        val safeBranch = when (event) {
            is TriggerEvent.CiBroken -> {
                val b = event.branch.trim()
                if (b.isBlank() || b == "main" || b == "master") "${target.branchPrefix}ci-fix-${System.currentTimeMillis() % 10000}" else b
            }
            is TriggerEvent.PrReviewRequested -> {
                val b = event.branch.trim()
                if (b.isBlank() || b == "main" || b == "master") "${target.branchPrefix}pr-${event.prNumber}" else b
            }
            is TriggerEvent.ScheduledTick -> "${target.branchPrefix}${event.jobId.take(18)}-${System.currentTimeMillis() % 10000}"
        }

        val prompt = when (event) {
            is TriggerEvent.CiBroken -> buildString {
                appendLine("[NÖBETÇİ TETİK: CI KIRILDI] [${event.dedupKey}]")
                appendLine("Repo: ${event.repo} · Dal: ${event.branch} · Run #${event.runId}")
                appendLine("Özet: ${event.errorSummary.take(400)}")
                append("Taslak kök neden analizi ve en küçük yamayı hazırla. Asla otomatik merge yapma.")
            }
            is TriggerEvent.PrReviewRequested -> buildString {
                appendLine("[NÖBETÇİ TETİK: PR İNCELEME] [${event.dedupKey}]")
                appendLine("Repo: ${event.repo} · PR #${event.prNumber}: ${event.prTitle}")
                append("Taslak inceleme ve test doğrulama raporu hazırla. Asla otomatik merge yapma (allowAutoMerge=false).")
            }
            is TriggerEvent.ScheduledTick -> buildString {
                appendLine("[SÜREKLİ GÖREV: ${event.title}] [${event.dedupKey}]")
                if (event.repo.isNotBlank()) appendLine("Repo: ${event.repo}")
                append(event.prompt)
            }
        }

        val mission = BotMission(
            botId = target.id,
            userIdea = prompt,
            status = BotMissionStatus.QUEUED,
            repo = event.repo.ifBlank { target.defaultRepo },
            branchName = safeBranch,
            decisionLog = listOf(
                SupervisorDecision(
                    type = SupervisorDecisionType.CONTINUE,
                    summary = "Olay-tepkili tetikleyici (${event.dedupKey}) -> ${target.handle}",
                ),
            ),
        )
        queueStore.enqueue(mission)
        mailbox?.post(
            toBotId = target.id,
            fromBotId = "sentry",
            body = "Nöbetçi tetiklendi (${target.handle}): ${prompt.lineSequence().firstOrNull().orEmpty()}",
            missionId = mission.missionId,
        )
        onNewMission?.invoke(mission)
        return TriggerResult(
            dispatched = true,
            mission = mission,
            targetBot = target,
            reason = "${target.handle} için taslak analiz/çözüm görevi kuyruğa alındı.",
        )
    }

    /** Webhook metinlerinden CI kırılması veya PR inceleme isteğini ayrıştırır. */
    fun parseWebhookSummary(summary: String, defaultRepo: String): TriggerEvent? {
        val clean = summary.trim()
        if (clean.isBlank()) return null
        val repo = Regex("([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)").find(clean)?.value ?: defaultRepo
        val prMatch = Regex("(?:PR|pull request|#)\\s*#?(\\d+)", RegexOption.IGNORE_CASE).find(clean)
        if (clean.contains("review", ignoreCase = true) || clean.contains("inceleme", ignoreCase = true)) {
            val prNum = prMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
            return TriggerEvent.PrReviewRequested(
                repo = repo,
                prNumber = prNum,
                prTitle = clean.take(120),
                branch = "pr/$prNum",
            )
        }
        if (clean.contains("fail", ignoreCase = true) ||
            clean.contains("kırıl", ignoreCase = true) ||
            clean.contains("error", ignoreCase = true) ||
            clean.contains("hata", ignoreCase = true)
        ) {
            return TriggerEvent.CiBroken(
                repo = repo,
                branch = "ci-fix",
                errorSummary = clean.take(300),
                runId = clean.hashCode().toLong() and 0x7FFFFFFFL,
            )
        }
        return null
    }
}
