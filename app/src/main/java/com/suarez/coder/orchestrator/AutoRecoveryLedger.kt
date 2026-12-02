package com.suarez.coder.orchestrator

/**
 * Görev boyunca yapılan otonom müdahaleleri toplar ve sonunda tek bir Türkçe
 * "Otonom Çözüm ve Etki Raporu" üretir (Ne oldu, Nasıl düzelttim, Sana etkisi ne).
 */
class AutoRecoveryLedger {

    data class Entry(
        val taskId: String,
        val attempt: Int,
        val decision: RecoveryDecision,
        /** Üçüncü denemede Kilitli Mimar devreye girdi mi. */
        val architectConsulted: Boolean = false,
    )

    private val items = mutableListOf<Entry>()

    @Synchronized
    fun entries(): List<Entry> = items.toList()

    @Synchronized
    fun size(): Int = items.size

    @Synchronized
    fun isEmpty(): Boolean = items.isEmpty()

    @Synchronized
    fun hardStops(): List<Entry> = items.filter { it.decision.hardStop }

    @Synchronized
    fun record(taskId: String, attempt: Int, decision: RecoveryDecision): Entry {
        val entry = Entry(taskId, attempt, decision)
        items += entry
        return entry
    }

    /** İşçi iki denemede çözemedi: Kilitli Mimar devreye girdi, son kaydı işaretle. */
    @Synchronized
    fun noteArchitect(taskId: String) {
        val idx = items.indexOfLast { it.taskId == taskId }
        if (idx >= 0) items[idx] = items[idx].copy(architectConsulted = true)
    }

    /** Müdahale yoksa boş metin döner (rapor basılmaz). */
    @Synchronized
    fun report(): String {
        val all = items.toList()
        if (all.isEmpty()) return ""
        return buildString {
            appendLine("🧾 Otonom Çözüm ve Etki Raporu")
            all.forEachIndexed { i, e ->
                appendLine()
                appendLine(
                    "${i + 1}) ${e.taskId} · deneme ${e.attempt} — ${e.decision.kind.label}" +
                        (if (e.architectConsulted) " (3. denemede Kilitli Mimar devreye girdi)" else ""),
                )
                appendLine("Ne oldu → ${e.decision.what}")
                appendLine("Nasıl düzelttim → ${e.decision.guidance}")
                appendLine("Sana etkisi ne → ${e.decision.impact}")
            }
        }.trim()
    }
}
