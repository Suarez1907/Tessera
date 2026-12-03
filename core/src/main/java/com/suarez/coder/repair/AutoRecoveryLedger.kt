package com.suarez.coder.repair

import com.suarez.coder.orchestrator.RecoveryDecision

/**
 * Ortak otonom kurtarma defteri: hem tek-tur onarım özetlerini (`record(what, fix, impact)`)
 * hem de orkestratör görev kararlarını (`record(taskId, attempt, decision)`) tek kaynakta tutar.
 */
class AutoRecoveryLedger {
    data class Entry(
        val what: String,
        val fix: String,
        val impact: String,
        val taskId: String? = null,
        val attempt: Int = 0,
        val decision: RecoveryDecision? = null,
        /** Üçüncü denemede Kilitli Mimar devreye girdi mi. */
        val architectConsulted: Boolean = false,
    )

    private val entries = ArrayList<Entry>()

    val size: Int
        @Synchronized get() = entries.size

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun isEmpty(): Boolean = entries.isEmpty()

    @Synchronized
    fun entries(): List<Entry> = entries.toList()

    @Synchronized
    fun hardStops(): List<Entry> = entries.filter { it.decision?.hardStop == true }

    @Synchronized
    fun record(what: String, fix: String, impact: String) {
        val w = what.trim().take(300)
        if (w.isBlank()) return
        entries += Entry(
            what = w,
            fix = fix.trim().take(300).ifBlank { "otomatik onarım" },
            impact = impact.trim().take(300).ifBlank { "Ek işlem gerekmiyor." },
        )
    }

    @Synchronized
    fun record(taskId: String, attempt: Int, decision: RecoveryDecision): Entry {
        val entry = Entry(
            what = decision.what.trim().take(300).ifBlank { decision.kind.label },
            fix = decision.guidance.trim().take(300).ifBlank { "otomatik onarım" },
            impact = decision.impact.trim().take(300).ifBlank { "Ek işlem gerekmiyor." },
            taskId = taskId,
            attempt = attempt,
            decision = decision,
        )
        entries += entry
        return entry
    }

    /** İşçi iki denemede çözemedi: Kilitli Mimar devreye girdi, son kaydı işaretle. */
    @Synchronized
    fun noteArchitect(taskId: String) {
        val idx = entries.indexOfLast { it.taskId == taskId }
        if (idx >= 0) entries[idx] = entries[idx].copy(architectConsulted = true)
    }

    @Synchronized
    fun report(): String =
        if (entries.isEmpty()) "Otomatik kurtarma gerekmedi; akış normal tamamlandı."
        else entries.joinToString("\n\n") { e ->
            "🔧 Ne oldu: ${e.what}\n→ Nasıl düzelttim: ${e.fix}\n→ Sana etkisi ne: ${e.impact}"
        }

    /** Orkestratör raporu: müdahale yoksa boş metin döner (rapor basılmaz). */
    @Synchronized
    fun orchestratorReport(): String {
        val all = entries.toList()
        if (all.isEmpty()) return ""
        return buildString {
            appendLine("🧾 Otonom Çözüm ve Etki Raporu")
            all.forEachIndexed { i, e ->
                appendLine()
                val label = e.decision?.kind?.label ?: "otomatik kurtarma"
                val taskLabel = e.taskId?.takeIf { it.isNotBlank() } ?: "genel"
                val attemptPart = if (e.attempt > 0) " · deneme ${e.attempt}" else ""
                appendLine(
                    "${i + 1}) $taskLabel$attemptPart — $label" +
                        (if (e.architectConsulted) " (3. denemede Kilitli Mimar devreye girdi)" else ""),
                )
                appendLine("Ne oldu → ${e.decision?.what ?: e.what}")
                appendLine("Nasıl düzelttim → ${e.decision?.guidance ?: e.fix}")
                appendLine("Sana etkisi ne → ${e.decision?.impact ?: e.impact}")
            }
        }.trim()
    }
}
