package com.suarez.coder.repair

/**
 * Otonom Kurtarma Politikası.
 *
 * Sahte anahtar (SecretScanner), derleme, CrossModelDiffVerifier ve SymbolContractGuard
 * engellerinde akışı DURDURMAK yerine hatayı aktif ajana geri besler:
 *  - İşçi en fazla [maxWorkerRounds] (2) turda kendisi dener.
 *  - Çözemezse kilitli Mimar'a devredilir (en fazla [maxArchitectRounds] tur).
 *  - O da çözemezse görünür raporla durur; sessiz yutma yok.
 *
 * SecretScanner kurallarına dokunmaz; yalnızca engel SONRASI akışı yönetir.
 */
class AutoRecoveryPolicy(
    private val maxWorkerRounds: Int = 2,
    private val maxArchitectRounds: Int = 1,
    val ledger: AutoRecoveryLedger = AutoRecoveryLedger(),
) {
    enum class Kind { SECRET_SCAN, BUILD, CROSS_MODEL, SYMBOL_CONTRACT, OTHER }

    enum class Action { FEED_WORKER, ESCALATE_ARCHITECT, STOP_WITH_REPORT }

    data class Decision(val action: Action, val kind: Kind, val round: Int, val feedback: String)

    private val workerRounds = HashMap<Kind, Int>()
    private var architectRounds = 0

    companion object {
        /** Engel çıktısını kural değiştirmeden sınıflandırır. */
        fun classify(message: String): Kind {
            val m = message.lowercase()
            return when {
                "secretscanner" in m || "sahte anahtar" in m || "gizli anahtar" in m || "secret" in m || "api key" in m -> Kind.SECRET_SCAN
                "crossmodeldiffverifier" in m || "çapraz-model" in m || "cross-model" in m || "kör denetim" in m -> Kind.CROSS_MODEL
                "symbolcontractguard" in m || "sembol sözleşmesi" in m || "symbol contract" in m -> Kind.SYMBOL_CONTRACT
                "derleme" in m || "compile" in m || "build" in m || "unresolved reference" in m -> Kind.BUILD
                else -> Kind.OTHER
            }
        }

        fun label(kind: Kind): String = when (kind) {
            Kind.SECRET_SCAN -> "Sahte anahtar taraması"
            Kind.BUILD -> "Derleme"
            Kind.CROSS_MODEL -> "Çapraz-model denetim"
            Kind.SYMBOL_CONTRACT -> "Sembol sözleşmesi"
            Kind.OTHER -> "Engel"
        }
    }

    /** Engel çıktısını sınıflandırıp sıradaki adımı seçer; her çağrı bir işçi turu tüketir. */
    fun onBlocked(message: String): Decision {
        val kind = classify(message)
        val round = (workerRounds[kind] ?: 0) + 1
        workerRounds[kind] = round
        return when {
            round <= maxWorkerRounds -> Decision(
                Action.FEED_WORKER, kind, round,
                "Otomatik kurtarma turu $round/$maxWorkerRounds (${label(kind)}): aşağıdaki engeli kök nedeninden çöz ve tekrar dene.\n" +
                    message.take(2_000),
            )
            architectRounds < maxArchitectRounds -> {
                architectRounds++
                Decision(
                    Action.ESCALATE_ARCHITECT, kind, round,
                    "İşçi $maxWorkerRounds turda çözemedi (${label(kind)}); Mimar'dan kesin düzeltme talimatı isteniyor.\n" + message.take(2_000),
                )
            }
            else -> Decision(Action.STOP_WITH_REPORT, kind, round, ledger.report())
        }
    }

    /** Engel çözüldü: sayacı sıfırla ve deftere kullanıcıya dönük kayıt yaz. */
    fun onResolved(what: String, fix: String, impact: String) {
        workerRounds.remove(classify(what))
        ledger.record(what, fix, impact)
    }

    fun report(): String = ledger.report()
}
