package com.suarez.coder.bots

/**
 * Claude Duet: Attention Triage (Dikkat Önceliklendirme).
 * Grup odasındaki rutin bilgi loglarını arka plana alıp yalnızca kullanıcı kararı gerektiren
 * öğeleri (HIGH: Onay Kartı, Bütçe Uyarısı, Mimari Çakışma) en üste sabitler.
 */
object AttentionTriageFilter {

    enum class Priority(val rank: Int, val label: String) {
        HIGH(0, "HIGH"),
        NORMAL(1, "NORMAL"),
        LOW(2, "LOW"),
    }

    data class TriagedItem(
        val id: String,
        val priority: Priority,
        val tag: String,
        val title: String,
        val body: String,
        val botId: String? = null,
        val missionId: String? = null,
        val timestamp: Long = 0L,
        val isWalletCard: Boolean = false,
        val isApprovalCard: Boolean = false,
        val isArchitecturalConflict: Boolean = false,
    )

    data class TriageResult(
        val pinnedHigh: List<TriagedItem>,
        val normal: List<TriagedItem>,
        val low: List<TriagedItem>,
    ) {
        val allOrdered: List<TriagedItem> get() = pinnedHigh + normal + low
        val hiddenRoutineCount: Int get() = low.size
    }

    fun triage(
        missions: List<BotMission>,
        boardTasks: List<BoardTask>,
        roomMessages: List<MailMessage>,
        bots: List<BotProfile> = emptyList(),
    ): TriageResult {
        val items = ArrayList<TriagedItem>()

        fun botHandle(botId: String?): String = when (botId) {
            null, "" -> "sistem"
            "user" -> "Kullanıcı"
            "architect" -> "Mimar"
            "supervisor" -> "Supervisor"
            "sentry" -> "Nöbetçi"
            else -> bots.firstOrNull { it.id == botId }?.handle?.ifBlank { null }
                ?: bots.firstOrNull { it.id == botId }?.name
                ?: botId.take(10)
        }

        // 1. Missions needing user decision, wallet cap increase, or architect conflict
        missions.forEach { m ->
            val reason = m.pauseReason.orEmpty()
            val isWallet = reason.contains("Cüzdan", true) ||
                reason.contains("bütçe", true) ||
                m.pauseOptions.contains(BotWalletGuard.OPTION_INCREASE_LIMIT)
            val isArch = m.status == BotMissionStatus.WAITING_ARCHITECT ||
                reason.contains("Mimar", true) ||
                reason.contains("çakışma", true)
            when (m.status) {
                BotMissionStatus.PAUSED_FOR_USER -> items += TriagedItem(
                    id = "mission-${m.missionId}",
                    priority = Priority.HIGH,
                    tag = if (isWallet) "Bütçe Uyarısı" else "Onay Kartı",
                    title = "${botHandle(m.botId)} · ${m.userIdea.take(64)}",
                    body = reason.ifBlank { "Kullanıcı kararı bekleniyor." },
                    botId = m.botId,
                    missionId = m.missionId,
                    timestamp = m.updatedAt,
                    isWalletCard = isWallet,
                    isApprovalCard = true,
                    isArchitecturalConflict = isArch,
                )
                BotMissionStatus.WAITING_ARCHITECT -> items += TriagedItem(
                    id = "arch-${m.missionId}",
                    priority = Priority.HIGH,
                    tag = "Mimari Çakışma",
                    title = "${botHandle(m.botId)} · Mimar Onayı Bekliyor",
                    body = reason.ifBlank { m.decisionLog.lastOrNull()?.summary ?: m.userIdea },
                    botId = m.botId,
                    missionId = m.missionId,
                    timestamp = m.updatedAt,
                    isArchitecturalConflict = true,
                )
                BotMissionStatus.FAILED -> items += TriagedItem(
                    id = "fail-${m.missionId}",
                    priority = Priority.HIGH,
                    tag = "CI / Görev Hatası",
                    title = "${botHandle(m.botId)} · Başarısız",
                    body = reason.ifBlank { "Görev hata ile sonlandı." },
                    botId = m.botId,
                    missionId = m.missionId,
                    timestamp = m.updatedAt,
                )
                BotMissionStatus.RUNNING, BotMissionStatus.CONFIGURING -> items += TriagedItem(
                    id = "run-${m.missionId}",
                    priority = Priority.NORMAL,
                    tag = "Çalışıyor",
                    title = "${botHandle(m.botId)} · ${m.userIdea.take(64)}",
                    body = m.decisionLog.lastOrNull()?.summary ?: "Yürütülüyor",
                    botId = m.botId,
                    missionId = m.missionId,
                    timestamp = m.updatedAt,
                )
                else -> items += TriagedItem(
                    id = "done-${m.missionId}",
                    priority = Priority.LOW,
                    tag = m.status.label,
                    title = "${botHandle(m.botId)} · ${m.userIdea.take(64)}",
                    body = m.finalReport?.summary?.take(120) ?: m.status.label,
                    botId = m.botId,
                    missionId = m.missionId,
                    timestamp = m.updatedAt,
                )
            }
        }

        // 2. Blocked tasks with file conflicts are HIGH; routine done/open tasks are LOW/NORMAL
        boardTasks.forEach { t ->
            val p = when (t.status) {
                BoardTaskStatus.BLOCKED -> Priority.HIGH
                BoardTaskStatus.CLAIMED, BoardTaskStatus.IN_PROGRESS -> Priority.NORMAL
                BoardTaskStatus.OPEN, BoardTaskStatus.DONE -> Priority.LOW
            }
            if (t.status == BoardTaskStatus.BLOCKED) {
                items += TriagedItem(
                    id = "task-${t.id}",
                    priority = p,
                    tag = "Blokeli Görev",
                    title = "${botHandle(t.ownerBotId)} · ${t.title}",
                    body = if (t.targetFiles.isNotEmpty()) "Dosya çakışması/engel: ${t.targetFiles.joinToString()}" else "Blokeli",
                    botId = t.ownerBotId,
                    missionId = t.missionId.ifBlank { null },
                    timestamp = t.updatedAt,
                    isArchitecturalConflict = t.targetFiles.isNotEmpty(),
                )
            }
        }

        // 3. Mailbox messages: wallet approval, budget warning, conflict, approval requests -> HIGH; routine logs -> LOW
        roomMessages.forEach { msg ->
            val p = classifyMailPriority(msg)
            val isWallet = msg.body.contains(BotWalletGuard.WALLET_CARD_PREFIX) ||
                msg.body.contains("cüzdan tavanı", ignoreCase = true)
            val isArch = msg.body.contains("çakışma", ignoreCase = true) ||
                msg.body.contains("Mimari", ignoreCase = true) ||
                msg.toBotId == "architect"
            items += TriagedItem(
                id = "mail-${msg.id}",
                priority = p,
                tag = when {
                    isWallet -> "Bütçe Uyarısı"
                    isArch && p == Priority.HIGH -> "Mimari Çakışma"
                    p == Priority.HIGH -> "Onay Kartı"
                    p == Priority.NORMAL -> "Mesaj"
                    else -> "Rutin Log"
                },
                title = "${botHandle(msg.fromBotId)} → ${botHandle(msg.toBotId)}",
                body = msg.body,
                botId = msg.fromBotId,
                missionId = msg.missionId.ifBlank { null },
                timestamp = msg.at,
                isWalletCard = isWallet,
                isApprovalCard = isWallet || msg.body.contains("Onay", ignoreCase = true),
                isArchitecturalConflict = isArch,
            )
        }

        val sorted = items.sortedWith(compareBy<TriagedItem> { it.priority.rank }.thenByDescending { it.timestamp })
        return TriageResult(
            pinnedHigh = sorted.filter { it.priority == Priority.HIGH },
            normal = sorted.filter { it.priority == Priority.NORMAL },
            low = sorted.filter { it.priority == Priority.LOW },
        )
    }

    fun classifyMailPriority(msg: MailMessage): Priority {
        val text = msg.body
        val highSignal = text.contains(BotWalletGuard.WALLET_CARD_PREFIX) ||
            text.contains("cüzdan tavanı", ignoreCase = true) ||
            text.contains("bütçe", ignoreCase = true) ||
            text.contains("Onay Gerekli", ignoreCase = true) ||
            text.contains("Limit Artır", ignoreCase = true) ||
            text.contains("çakışma", ignoreCase = true) ||
            text.contains("BLOCKER", ignoreCase = true) ||
            text.contains("Kilitli Mimar sorusu", ignoreCase = true)
        if (highSignal && !msg.acked) return Priority.HIGH
        if (!msg.acked && (msg.toBotId == "user" || text.startsWith("@"))) return Priority.NORMAL
        return Priority.LOW
    }
}
