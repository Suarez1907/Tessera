package com.suarez.coder.orchestrator

/**
 * Otonom kurtarma politikası.
 *
 * SecretScanner, VpsFastCompile, CrossModelDiffVerifier, SymbolContractGuard ve ağ/timeout hataları RECOVERABLE
 * sayılır: engel ve çözüm yönergesi aktif ajana geri enjekte edilir, görev devam eder. Yalnızca [RedLineCheck]
 * kırmızı çizgileri HARD_STOP üretir.
 */
object AutoRecoveryPolicy {

    private val NETWORK = listOf(
        "timeout", "timed out", "zaman aşım", "bağlantı", "connection", "socket", "ağ hatası", "network",
        "502", "503", "504", "429", "rate limit", "unreachable",
    )
    private val MISSING_INFO = listOf(
        "bulunamadı", "not found", " 404", "eksik bilgi", "bilgi yok", "okunamadı", "harici bilgi", "no such file",
    )

    /** Engeli sınıflandırır: kırmızı çizgi değilse RECOVERABLE ve yönerge üretir. */
    fun classify(signal: String, redLines: RedLineCheck = RedLineCheck.from(signal)): RecoveryDecision {
        redLines.violation()?.let { why ->
            return RecoveryDecision(
                kind = ObstacleKind.HARD_RED_LINE,
                verdict = RecoveryVerdict.HARD_STOP,
                what = why,
                guidance = "Dur ve kullanıcıya sor: $why. Onay olmadan bu değişiklik uygulanmaz.",
                impact = "Hiçbir dosya, dal veya ayar değişmedi; plan güvenle duraklatıldı.",
                stopReason = "KIRMIZI ÇİZGİ: $why",
            )
        }
        val s = signal.lowercase()
        if (SecretScanner.looksLikeSecretSignal(signal)) return secret(signal)
        return when {
            "vpsfastcompile" in s || ("vps" in s && "compile" in s) -> recover(
                ObstacleKind.VPS_COMPILE,
                what = "VpsFastCompile hızlı derleme kapısı yamayı geri aldı: ${signal.take(160)}",
                guidance = "Derleme hatasını oku, en küçük düzeltmeyi yap ve yamayı yeniden uygula. Geri alınan " +
                    "dosya listesini koru; derleme yeşil olana kadar tekrar dene.",
                impact = "Değişiklik kaybolmadı; yalnızca hatalı yama geri alındı, düzeltilip yeniden uygulandı.",
            )
            "crossmodeldiffverifier" in s || "kör diff" in s -> recover(
                ObstacleKind.CROSS_MODEL_DIFF,
                what = "Çapraz-model kör denetim BLOCKER buldu: ${signal.take(160)}",
                guidance = "Yalnızca BLOCKER maddelerini düzelt: yetim sınıf veya ölü ayar bırakma, tip/import " +
                    "hatasını gider ve ProofCarryingPatchGate kapısını atlamadan yeniden commit et.",
                impact = "Kod tek turda düzeltildi; kırmızı çizgiler ve kapı atlanmadı.",
            )
            "symbolcontractguard" in s || "imza ihlali" in s || "sembol" in s -> recover(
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
            else -> recover(
                ObstacleKind.UNKNOWN,
                what = "Alt görev başarısız: ${signal.take(160)}",
                guidance = "Engeli oku, en küçük düzeltmeyi uygula ve alt görevi yeniden dene; görevi iptal etme.",
                impact = "Görev durmadı, otomatik yeniden deneme yapıldı.",
            )
        }
    }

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
