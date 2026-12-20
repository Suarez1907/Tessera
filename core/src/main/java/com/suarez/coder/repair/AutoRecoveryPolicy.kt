package com.suarez.coder.repair

import com.suarez.coder.orchestrator.ObstacleKind
import com.suarez.coder.orchestrator.RecoveryDecision
import com.suarez.coder.orchestrator.RecoveryVerdict
import com.suarez.coder.orchestrator.RedLineCheck
import com.suarez.coder.orchestrator.SecretScanner

/**
 * Ortak Otonom Kurtarma Politikası.
 *
 * Sahte anahtar (SecretScanner), VpsFastCompile/derleme, CrossModelDiffVerifier, SymbolContractGuard
 * ve ağ/timeout engellerinde akışı DURDURMAK yerine hatayı aktif ajana geri besler:
 *  - İşçi en fazla [maxWorkerRounds] (2) turda kendisi dener; derleme engelinde [maxBuildWorkerRounds] (6).
 *  - Çözemezse kilitli Mimar'a devredilir (en fazla [maxArchitectRounds] tur).
 *  - O da çözemezse veya [RedLineCheck] kırmızı çizgisi ihlal edilirse görünür raporla durur.
 *  - Sayaçlar yalnızca ilerleme yokken tükenir: hata sayısı düşerse, hata imzası değişirse veya
 *    geçen test sayısı artarsa sayaçlar sıfırlanır. Son durdurma kararı spin breaker ve bütçeye kalır.
 *
 * SecretScanner ve kırmızı çizgi kurallarına dokunmaz; yalnızca engel SONRASI akışı yönetir.
 */
class AutoRecoveryPolicy(
    private val maxWorkerRounds: Int = 2,
    private val maxArchitectRounds: Int = 1,
    private val maxBuildWorkerRounds: Int = 6,
    val ledger: AutoRecoveryLedger = AutoRecoveryLedger(),
) {
    enum class Kind { SECRET_SCAN, BUILD, CROSS_MODEL, SYMBOL_CONTRACT, OTHER }

    enum class Action { FEED_WORKER, ESCALATE_ARCHITECT, STOP_WITH_REPORT }

    data class Decision(val action: Action, val kind: Kind, val round: Int, val feedback: String)

    private val workerRounds = HashMap<Kind, Int>()
    private var architectRounds = 0
    private var lastSignature: String? = null
    private var bestErrorCount: Int? = null
    private var bestPassedTests: Int? = null

    companion object {
        private val NETWORK = listOf(
            "unknownhost", "timeout", "timed out", "zaman aşım", "bağlantı", "connection", "socket",
            "ağ hatası", "network", "502", "503", "504", "429", "rate limit", "unreachable",
        )
        private val MISSING_INFO = listOf(
            "bulunamadı", "not found", " 404", "eksik bilgi", "bilgi yok", "okunamadı", "harici bilgi", "no such file",
        )
        private val BUILD_HINTS = listOf(
            "derleme", "compile", "build", "unresolved reference",
        )
        private val ERROR_LINE = Regex("(?i)^e: |error|failed|exception|unresolved")
        private val DIGITS = Regex("[0-9]+")

        /**
         * Agent'ın diff'i veya yapılandırması kırmızı çizgiye çarparsa HARD_STOP döner; aksi halde null.
         * Doğrulama (Gradle/test/shell) çıktısı buradan geçmez: test adları ve git çıktısı yanlış pozitif üretir.
         */
        fun diffRedLineDecision(diffOrConfig: String): RecoveryDecision? =
            RedLineCheck.from(diffOrConfig).violation()?.let { redLineStop(it) }

        /**
         * Engeli tek ortak kaynaktan sınıflandırır: kırmızı çizgi değilse RECOVERABLE ve yönerge üretir.
         * [redLines] varsayılan olarak yalnızca bütçe aşımını hata metninden okur: dal, applicationId ve auto-merge
         * eşleşmeleri test adları ve git çıktısında yanlış pozitif verdiği için yalnızca diff/config için
         * [diffRedLineDecision] ile taranır. Bütçe aşımı ise yeniden denemeyle düzelmez, bu yüzden hâlâ durdurur.
         */
        fun classifyDecision(
            signal: String,
            redLines: RedLineCheck = RedLineCheck(budgetExceeded = RedLineCheck.from(signal).budgetExceeded),
        ): RecoveryDecision {
            redLines.violation()?.let { return redLineStop(it) }
            val s = signal.lowercase()
            if (SecretScanner.looksLikeSecretSignal(signal) ||
                "secretscanner" in s || "sahte anahtar" in s || "gizli anahtar" in s
            ) {
                return secret(signal)
            }
            return when {
                "vpsfastcompile" in s || ("vps" in s && "compile" in s) -> recover(
                    ObstacleKind.VPS_COMPILE,
                    what = "VpsFastCompile hızlı derleme kapısı yamayı geri aldı: ${signal.take(160)}",
                    guidance = "Derleme hatasını oku, en küçük düzeltmeyi yap ve yamayı yeniden uygula. Geri alınan " +
                        "dosya listesini koru; derleme yeşil olana kadar tekrar dene.",
                    impact = "Değişiklik kaybolmadı; yalnızca hatalı yama geri alındı, düzeltilip yeniden uygulandı.",
                )
                "crossmodeldiffverifier" in s || "çapraz-model" in s || "cross-model" in s ||
                    "kör denetim" in s || "kör diff" in s -> recover(
                    ObstacleKind.CROSS_MODEL_DIFF,
                    what = "Çapraz-model kör denetim BLOCKER buldu: ${signal.take(160)}",
                    guidance = "Yalnızca BLOCKER maddelerini düzelt: yetim sınıf veya ölü ayar bırakma, tip/import " +
                        "hatasını gider ve ProofCarryingPatchGate kapısını atlamadan yeniden commit et.",
                    impact = "Kod tek turda düzeltildi; kırmızı çizgiler ve kapı atlanmadı.",
                )
                "symbolcontractguard" in s || "imza ihlali" in s || "sembol sözleşmesi" in s ||
                    "symbol contract" in s || "sembol" in s -> recover(
                    ObstacleKind.SYMBOL_CONTRACT,
                    what = "SymbolContractGuard sembol/imza ihlali buldu: ${signal.take(160)}",
                    guidance = "Eksik sembol veya import ekle ya da imzayı tüm çağıranlarla birlikte güncelle; sonra " +
                        "derlemeyi tekrar çalıştır.",
                    impact = "Kırık imza repoya girmedi; çağıranlar aynı turda güncellendi.",
                )
                NETWORK.any { it in s } -> recover(
                    ObstacleKind.NETWORK_TIMEOUT,
                    what = "Ağ/timeout hatası: ${signal.take(160)}",
                    guidance = "İsteği daha küçük parçalara böl ve aynı işlemi bir kez daha dene; kalıcıysa VPS yerine " +
                        "GitHub Actions derlemesine düş.",
                    impact = "Görev durmadı; geçici ağ hatası otomatik atlatıldı.",
                )
                MISSING_INFO.any { it in s } -> recover(
                    ObstacleKind.EXTERNAL_INFO_MISSING,
                    what = "Harici bilgi eksik: ${signal.take(160)}",
                    guidance = "Bilgi şu an doğrulanamıyor. Güvenli TODO(external) placeholder bırak, derlemeyi bozma " +
                        "ve sonraki alt göreve geç.",
                    impact = "İş akışı bloklanmadı; eksik bilgi sonra tamamlanmak üzere işaretlendi.",
                    placeholder = "TODO(external): doğrulanmamış bilgi - " + signal.take(160),
                )
                BUILD_HINTS.any { it in s } -> recover(
                    ObstacleKind.VPS_COMPILE,
                    what = "Derleme hatası: ${signal.take(160)}",
                    guidance = "Derleme hatasını oku, eksik import/tipi düzelt ve tekrar uygula.",
                    impact = "Hatalı derleme düzeltilip yeniden denendi.",
                )
                else -> recover(
                    ObstacleKind.UNKNOWN,
                    what = "Alt görev başarısız: ${signal.take(160)}",
                    guidance = "Engeli oku, en küçük düzeltmeyi uygula ve alt görevi yeniden dene; görevi iptal etme.",
                    impact = "Görev durmadı, otomatik yeniden deneme yapıldı.",
                )
            }
        }

        /** Engel çıktısını kural değiştirmeden sınıflandırır. */
        fun classify(message: String): Kind = kindOf(classifyDecision(message), message)

        /** Orkestratör çağrıları için açık [RedLineCheck] destekli karar sınıflandırması. */
        fun classify(signal: String, redLines: RedLineCheck): RecoveryDecision =
            classifyDecision(signal, redLines)

        internal fun kindOf(decision: RecoveryDecision, rawMessage: String): Kind {
            val m = rawMessage.lowercase()
            return when (decision.kind) {
                ObstacleKind.FAKE_SECRET, ObstacleKind.SECRET_LEAK -> Kind.SECRET_SCAN
                ObstacleKind.CROSS_MODEL_DIFF -> Kind.CROSS_MODEL
                ObstacleKind.SYMBOL_CONTRACT -> Kind.SYMBOL_CONTRACT
                ObstacleKind.VPS_COMPILE -> Kind.BUILD
                else -> if ("secret" in m || "api key" in m) Kind.SECRET_SCAN else Kind.OTHER
            }
        }

        fun label(kind: Kind): String = when (kind) {
            Kind.SECRET_SCAN -> "Sahte anahtar taraması"
            Kind.BUILD -> "Derleme"
            Kind.CROSS_MODEL -> "Çapraz-model denetim"
            Kind.SYMBOL_CONTRACT -> "Sembol sözleşmesi"
            Kind.OTHER -> "Engel"
        }

        private fun redLineStop(why: String) = RecoveryDecision(
            kind = ObstacleKind.HARD_RED_LINE,
            verdict = RecoveryVerdict.HARD_STOP,
            what = why,
            guidance = "Dur ve kullanıcıya sor: $why. Onay olmadan bu değişiklik uygulanmaz.",
            impact = "Hiçbir dosya, dal veya ayar değişmedi; plan güvenle duraklatıldı.",
            stopReason = "KIRMIZI ÇİZGİ: $why",
        )

        private fun secret(signal: String): RecoveryDecision {
            val findings = SecretScanner.scan(signal)
            val fake = findings.isEmpty() || findings.all { it.placeholder }
            if (fake) return recover(
                ObstacleKind.FAKE_SECRET,
                what = "Commit kapısı sahte/örnek anahtar gördü: " + (findings.firstOrNull()?.preview ?: "AIza…"),
                guidance = "Anahtarı koddan çıkar, değeri BuildConfig/ayarlardan oku ve yerine ***REDACTED*** " +
                    "placeholder bırak. Sonra yalnızca ilgili dosyayı yeniden yaz ve commite devam et.",
                impact = "Gerçek sır repoya girmedi ve iş akışı durmadı; sonraki alt görevler normal ilerledi.",
                placeholder = "***REDACTED***",
            )
            return recover(
                ObstacleKind.SECRET_LEAK,
                what = "Kodda gerçek sır olabilecek değer bulundu: " + findings.joinToString { it.kind + "@" + it.line },
                guidance = "Değeri koddan çıkar ve ***REDACTED*** ile maskele; kullanıcıya anahtarı iptal edip " +
                    "yenilemesini bildir. Maskelemeden sonra yalnızca ilgili dosyayı yeniden yaz ve commite devam et.",
                impact = "Sır repoya işlenmedi; raporda anahtarın yenilenmesi gerektiği açıkça yazıyor.",
            )
        }

        private fun recover(
            kind: ObstacleKind,
            what: String,
            guidance: String,
            impact: String,
            placeholder: String? = null,
        ) = RecoveryDecision(kind, RecoveryVerdict.RECOVERABLE, what, guidance, impact, placeholder = placeholder)
    }

    /**
     * Engel çıktısını sınıflandırıp sıradaki adımı seçer; her çağrı bir işçi turu tüketir.
     * [errorCount] ve [passedTests] verilirse ilerleme ölçümünde kullanılır (bkz. sınıf belgesi).
     */
    fun onBlocked(message: String, errorCount: Int? = null, passedTests: Int? = null): Decision {
        val decision = classifyDecision(message)
        val kind = kindOf(decision, message)
        if (decision.hardStop) {
            return Decision(Action.STOP_WITH_REPORT, kind, 0, decision.stopReason ?: decision.what)
        }
        if (observeProgress(message, errorCount, passedTests)) {
            workerRounds.clear()
            architectRounds = 0
        }
        val workerLimit = if (kind == Kind.BUILD) maxBuildWorkerRounds else maxWorkerRounds
        val round = (workerRounds[kind] ?: 0) + 1
        workerRounds[kind] = round
        return when {
            round <= workerLimit -> Decision(
                Action.FEED_WORKER,
                kind,
                round,
                "Otomatik kurtarma turu $round/$workerLimit (${label(kind)}): aşağıdaki engeli kök nedeninden çöz ve tekrar dene.\n" +
                    "${decision.guidance}\n${message.take(2_000)}",
            )
            architectRounds < maxArchitectRounds -> {
                architectRounds++
                Decision(
                    Action.ESCALATE_ARCHITECT,
                    kind,
                    round,
                    "İşçi $workerLimit turda çözemedi (${label(kind)}); Mimar'dan kesin düzeltme talimatı isteniyor.\n" +
                        message.take(2_000),
                )
            }
            else -> Decision(Action.STOP_WITH_REPORT, kind, round, exhaustedReport(kind, message, workerLimit))
        }
    }

    /**
     * Ilerleme var mi? Hata imzası değiştiyse, hata sayısı en iyi değerinin altına indiyse veya geçen
     * test sayısı arttıysa true. İlk gözlemde taban yoktur, ilerleme sayılmaz.
     */
    private fun observeProgress(message: String, errorCount: Int?, passedTests: Int?): Boolean {
        val signature = signatureOf(message)
        val previousSignature = lastSignature
        lastSignature = signature
        val previousErrors = bestErrorCount
        if (errorCount != null) bestErrorCount = minOf(errorCount, previousErrors ?: errorCount)
        val previousPassed = bestPassedTests
        if (passedTests != null) bestPassedTests = maxOf(passedTests, previousPassed ?: passedTests)
        if (previousSignature == null) return false
        if (signature != previousSignature) return true
        if (errorCount != null && previousErrors != null && errorCount < previousErrors) return true
        return passedTests != null && previousPassed != null && passedTests > previousPassed
    }

    /** Tekrar eden hatalarda aynı imzayı üretmek için satır numaraları ve süreler sayılardan arındırılır. */
    private fun signatureOf(message: String): String {
        val lines = message.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val errorLines = lines.filter { ERROR_LINE.containsMatchIn(it) }.ifEmpty { lines }
        return errorLines.take(5).joinToString("|") { it.replace(DIGITS, "#") }.take(400)
    }

    /**
     * Stop message when worker and architect rounds are used up. It names the obstacle; the ledger's
     * "no recovery needed" text must never become the error of a failed job.
     */
    private fun exhaustedReport(kind: Kind, message: String, workerLimit: Int): String =
        buildString {
            append("Otomatik kurtarma tükendi (").append(label(kind)).append("): ")
            append("işçi ").append(workerLimit).append(" tur, Mimar ").append(architectRounds)
            append(" tur denedi; engel çözülmedi.")
            val obstacle = message.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(6)
                .joinToString(" | ").take(600)
            if (obstacle.isNotEmpty()) append("\nSon engel: ").append(obstacle)
            if (!ledger.isEmpty()) append("\n").append(ledger.report())
        }

    /** Engel çözüldü: sayacı sıfırla ve deftere kullanıcıya dönük kayıt yaz. */
    fun onResolved(what: String, fix: String, impact: String) {
        workerRounds.remove(classify(what))
        ledger.record(what, fix, impact)
    }

    fun report(): String = ledger.report()
}
