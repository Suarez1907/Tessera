package com.suarez.coder.orchestrator

/**
 * Geriye dönük uyumluluk yönlendirmesi: gerçek sınıflandırma tek ortak kaynak olan
 * [com.suarez.coder.repair.AutoRecoveryPolicy.classifyDecision] üzerindedir.
 */
@Deprecated("Ortak kaynak com.suarez.coder.repair.AutoRecoveryPolicy kullanın.")
object AutoRecoveryPolicy {
    fun classify(signal: String, redLines: RedLineCheck = RedLineCheck.from(signal)): RecoveryDecision =
        com.suarez.coder.repair.AutoRecoveryPolicy.classifyDecision(signal, redLines)
}
