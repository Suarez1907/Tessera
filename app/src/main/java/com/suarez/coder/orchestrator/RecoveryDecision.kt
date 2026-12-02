package com.suarez.coder.orchestrator

/** Kendi kendini onarabilen engel türleri. */
enum class ObstacleKind(val label: String) {
    FAKE_SECRET("sahte/placeholder anahtar"),
    SECRET_LEAK("gerçek sır ihtimali"),
    VPS_COMPILE("VpsFastCompile derleme kapısı"),
    CROSS_MODEL_DIFF("CrossModelDiffVerifier kör diff denetimi"),
    SYMBOL_CONTRACT("SymbolContractGuard sembol kilidi"),
    NETWORK_TIMEOUT("ağ/timeout"),
    EXTERNAL_INFO_MISSING("eksik harici bilgi"),
    UNKNOWN("bilinmeyen engel"),
    HARD_RED_LINE("geri döndürülemez kırmızı çizgi")}

enum class RecoveryVerdict { RECOVERABLE, HARD_STOP }

/** Tek bir engel için karar: kurtar (yönergeyi ajana geri enjekte et) veya dur. */
data class RecoveryDecision(
    val kind: ObstacleKind,
    val verdict: RecoveryVerdict,
    /** Ne oldu */
    val what: String,
    /** Nasıl düzelttim: aktif ajana geri enjekte edilen çözüm yönergesi. */
    val guidance: String,
    /** Sana etkisi ne */
    val impact: String,
    val stopReason: String? = null,
    /** Harici bilgi eksikse sonraki alt görevlere taşınan güvenli placeholder. */
    val placeholder: String? = null,
) {
    val recoverable: Boolean get() = verdict == RecoveryVerdict.RECOVERABLE
    val hardStop: Boolean get() = verdict == RecoveryVerdict.HARD_STOP
}

/**
 * Yalnızca geri döndürülemez kırmızı çizgiler HARD_STOP üretir: main dalı, applicationId,
 * allowAutoMerge=true, kilitli architectModel değişikliği ve bütçe üst sınırı.
 */
data class RedLineCheck(
    val branch: String = "",
    val applicationIdChanged: Boolean = false,
    val allowAutoMerge: Boolean = false,
    val lockedArchitectChanged: Boolean = false,
    val budgetExceeded: Boolean = false,
) {
    fun violation(): String? = when {
        branch.trim().equals("main", true) || branch.trim().equals("master", true) ->
            "main dalına yazma engellendi (dal: ${branch.trim()})"
        applicationIdChanged -> "applicationId değişikliği engellendi"
        allowAutoMerge -> "allowAutoMerge=true engellendi"
        lockedArchitectChanged -> "kilitli architectModel değişikliği engellendi"
        budgetExceeded -> "bütçe üst sınırı aşıldı"
        else -> null
    }

    companion object {
        private val MAIN_BRANCH = Regex("(?i)(dal|branch)\\s*[:=]?\\s*[\"']?(main|master)\\b")
        private val AUTO_MERGE = Regex("(?i)allowAutoMerge\\s*[=:]\\s*true")
        private val BUDGET = Regex("(?i)(bütçe|budget)[^\\n]{0,30}(aşıl|exceed|limit)")
        private val CHANGE = listOf("değiş", "değiştir", "ezme", "ezildi", "changed", "override", "rewrite")

        /** Hata metninden kırmızı çizgi izlerini çıkarır (hızlı metin kontrolü). */
        fun from(signal: String): RedLineCheck {
            val s = signal.lowercase()
            val change = CHANGE.any { it in s }
            return RedLineCheck(
                branch = if (MAIN_BRANCH.containsMatchIn(signal)) "main" else "",
                applicationIdChanged = "applicationid" in s && change,
                allowAutoMerge = AUTO_MERGE.containsMatchIn(signal),
                lockedArchitectChanged = ("architectmodel" in s || "kilitli mimar" in s) && change,
                budgetExceeded = BUDGET.containsMatchIn(signal),
            )
        }
    }
}
