package com.suarez.coder.repair

/**
 * Otonom kurtarma defteri: her otomatik düzeltmeyi kullanıcıya dönük
 * "Ne oldu → Nasıl düzelttim → Sana etkisi ne" biçiminde kaydeder ve raporlar.
 */
class AutoRecoveryLedger {
    data class Entry(val what: String, val fix: String, val impact: String)

    private val entries = ArrayList<Entry>()

    val size: Int get() = entries.size

    fun record(what: String, fix: String, impact: String) {
        val w = what.trim().take(300)
        if (w.isBlank()) return
        entries += Entry(
            w,
            fix.trim().take(300).ifBlank { "otomatik onarım" },
            impact.trim().take(300).ifBlank { "Ek işlem gerekmiyor." },
        )
    }

    fun report(): String =
        if (entries.isEmpty()) "Otomatik kurtarma gerekmedi; akış normal tamamlandı."
        else entries.joinToString("\n\n") { e ->
            "🔧 Ne oldu: ${e.what}\n→ Nasıl düzelttim: ${e.fix}\n→ Sana etkisi ne: ${e.impact}"
        }
}
