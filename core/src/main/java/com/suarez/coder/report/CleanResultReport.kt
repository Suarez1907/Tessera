package com.suarez.coder.report

/** Son kullanıcıya gösterilen durum rozeti. */
enum class ReportStatus {
    SUCCESS,
    PARTIAL,
    FAILED,
    RUNNING,
    EMPTY,
}

/**
 * Gemini / Claude Code tarzı temiz sonuç raporu: birincil yüzeyde yalnızca
 * "Ne yapıldı / Değişen dosyalar / Sonuç·PR" bilgisi taşınır. Tüm ham telemetri
 * (KV-cache, SHA-256, SSE, adım dökümleri) [detailsRaw] içinde katlanık "Detaylar"a gider.
 *
 * Saf Kotlin: Android bağımlılığı yok, IO yok.
 */
data class CleanResultReport(
    /** 1-3 cümlelik, telemetriden arındırılmış Türkçe özet. */
    val whatHappened: String,
    /** Dokunulan dosyaların temiz listesi (diff --stat satırlarından ayrıştırılır). */
    val changedFiles: List<String> = emptyList(),
    /** Liste boşsa diff özet satırından ("N files changed") alınan sayı. */
    val declaredFileCount: Int? = null,
    val status: ReportStatus = ReportStatus.SUCCESS,
    val prNumber: Int? = null,
    val prUrl: String? = null,
    val testVerdict: String? = null,
    val ciVerdict: String? = null,
    /** Ham telemetri yükü; sır maskeleme uygulanmış halde "Detaylar" bölümünde gösterilir. */
    val detailsRaw: String = "",
    /** detailsRaw içinde sır maskelemesi yapıldıysa true. */
    val redacted: Boolean = false,
) {
    val fileCount: Int
        get() = changedFiles.size.takeIf { it > 0 } ?: (declaredFileCount ?: 0)

    val statusLabelTr: String
        get() =
            when (status) {
                ReportStatus.SUCCESS -> "Tamamlandı"
                ReportStatus.PARTIAL -> "Kısmen tamamlandı"
                ReportStatus.FAILED -> "Başarısız"
                ReportStatus.RUNNING -> "Çalışıyor"
                ReportStatus.EMPTY -> "Değişiklik yok"
            }

    /** Düz metin Türkçe özet: Ne yapıldı / Değişen dosyalar / Sonuç. */
    fun renderPlainTr(): String = ResultSummaryFormatter.renderPlainTr(this)
}
