package com.suarez.coder.orchestrator

/**
 * Geriye dönük uyumluluk yönlendirmesi: gerçek uygulama tek ortak kaynak olan
 * [com.suarez.coder.repair.AutoRecoveryLedger] sınıfındadır.
 */
@Deprecated("Ortak kaynak com.suarez.coder.repair.AutoRecoveryLedger kullanın.")
class AutoRecoveryLedger {

    private val delegate = com.suarez.coder.repair.AutoRecoveryLedger()

    data class Entry(
        val taskId: String,
        val attempt: Int,
        val decision: RecoveryDecision,
        /** Üçüncü denemede Kilitli Mimar devreye girdi mi. */
        val architectConsulted: Boolean = false,
    )

    private fun toLegacy(e: com.suarez.coder.repair.AutoRecoveryLedger.Entry): Entry? {
        val dec = e.decision ?: return null
        return Entry(
            taskId = e.taskId.orEmpty(),
            attempt = e.attempt,
            decision = dec,
            architectConsulted = e.architectConsulted,
        )
    }

    @Synchronized
    fun entries(): List<Entry> = delegate.entries().mapNotNull(::toLegacy)

    @Synchronized
    fun size(): Int = delegate.size()

    @Synchronized
    fun isEmpty(): Boolean = delegate.isEmpty()

    @Synchronized
    fun hardStops(): List<Entry> = delegate.hardStops().mapNotNull(::toLegacy)

    @Synchronized
    fun record(taskId: String, attempt: Int, decision: RecoveryDecision): Entry {
        val stored = delegate.record(taskId, attempt, decision)
        return toLegacy(stored) ?: Entry(taskId, attempt, decision)
    }

    @Synchronized
    fun noteArchitect(taskId: String) {
        delegate.noteArchitect(taskId)
    }

    /** Müdahale yoksa boş metin döner (rapor basılmaz). */
    @Synchronized
    fun report(): String = delegate.orchestratorReport()
}
