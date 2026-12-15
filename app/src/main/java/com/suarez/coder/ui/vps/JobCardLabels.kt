package com.suarez.coder.ui.vps

import com.suarez.coder.vps.VpsJobDetail
import com.suarez.coder.vps.VpsJobStatus

/**
 * P6 iş kartı sözleşmesi: durum → dokunma ipucu, kompakt maliyet/performans rozetleri ve
 * hızlı durum filtresi. Saf fonksiyonlar — Compose'dan bağımsız, birim testlerle doğrulanır.
 *
 * KIRMIZI KURAL: Terminal durumdaki (COMPLETED / CANCELLED / FAILED / interrupted) işler
 * ASLA "Canlı akışa bağlanmak için dokun" demez; her zaman "Raporu görmek için dokun" der.
 */
object JobCardLabels {
    const val HINT_OPEN_REPORT = "Raporu görmek için dokun"
    const val HINT_ATTACH_LIVE = "Canlı akışa bağlanmak için dokun"

    /** Kartın dokunma ipucu: terminal → rapor, değil → canlı akış. */
    fun tapHint(status: VpsJobStatus): String = if (status.isTerminal) HINT_OPEN_REPORT else HINT_ATTACH_LIVE

    /** Ham durum metni + terminal bayrağından ipucu (liste kartları için). */
    fun tapHint(
        rawStatus: String,
        terminalFlag: Boolean,
    ): String = tapHint(VpsJobStatus.from(rawStatus, terminalFlag))

    /** Kompakt süre rozeti: "45 sn", "12 dk", "1 sa 5 dk", "2 gün". 0 → boş. */
    fun formatDuration(durationMs: Long): String {
        if (durationMs <= 0L) return ""
        val sec = durationMs / 1_000L
        return when {
            sec < 60L -> {
                "$sec sn"
            }

            sec < 3_600L -> {
                "${sec / 60L} dk"
            }

            sec < 86_400L -> {
                val h = sec / 3_600L
                val m = (sec % 3_600L) / 60L
                if (m > 0L) "$h sa $m dk" else "$h sa"
            }

            else -> {
                "${sec / 86_400L} gün"
            }
        }
    }

    /** Kompakt maliyet rozeti: "$0.42", "$12.3". 0 → boş. */
    fun formatCost(costUsd: Double): String {
        if (costUsd <= 0.0) return ""
        return if (costUsd <
            10.0
        ) {
            String.format(java.util.Locale.US, "$%.2f", costUsd)
        } else {
            String.format(java.util.Locale.US, "$%.1f", costUsd)
        }
    }

    /**
     * Kart rozetleri: süre, maliyet, KV-cache %, model. Boş/0 değerler rozet üretmez;
     * hiçbir veri yoksa boş liste (kartta rozet satırı gösterilmez).
     */
    fun cardBadges(
        durationMs: Long,
        costUsd: Double,
        cacheHitPct: Int,
        model: String,
    ): List<String> {
        val out = ArrayList<String>(4)
        formatDuration(durationMs).takeIf { it.isNotBlank() }?.let { out += it }
        formatCost(costUsd).takeIf { it.isNotBlank() }?.let { out += it }
        if (cacheHitPct in 1..100) out += "cache %$cacheHitPct"
        model.trim().takeIf { it.isNotBlank() }?.let { out += it.substringAfterLast('/').take(24) }
        return out
    }

    /** Detay görünümü "Maliyet & Performans" satırları (saf metin; test edilebilir). */
    fun metricsLines(detail: VpsJobDetail): List<Pair<String, String>> {
        val m = detail.metrics
        val out = ArrayList<Pair<String, String>>()
        formatCost(m.costUsd).takeIf { it.isNotBlank() }?.let { out += "Maliyet" to it }
        m.model
            .trim()
            .takeIf { it.isNotBlank() }
            ?.let { out += "Model" to it }
        formatDuration(detail.durationMs).takeIf { it.isNotBlank() }?.let { out += "Süre" to it }
        if (m.turns > 0) out += "Tur" to "${m.turns}"
        if (m.cacheHitPct in 1..100) out += "KV-cache" to "%${m.cacheHitPct}"
        if (m.inputTokens > 0L) out += "Girdi token" to "${m.inputTokens}"
        if (m.outputTokens > 0L) out += "Çıktı token" to "${m.outputTokens}"
        if (m.cachedTokens > 0L) out += "Cache token" to "${m.cachedTokens}"
        if (m.rateLimits429 > 0) out += "429 limiti" to "${m.rateLimits429}"
        if (m.errorsCount > 0) out += "Hata" to "${m.errorsCount}"
        return out
    }
}

/** Hızlı durum filtre çipleri: `Tümü`, `Çalışan`, `Tamamlanan`, `İptal/Hata`. */
enum class VpsJobFilter(
    val label: String,
) {
    ALL("Tümü"),
    RUNNING("Çalışan"),
    COMPLETED("Tamamlanan"),
    CANCELLED_FAILED("İptal/Hata"),
}

/** Filtre eşleşmesi: RUNNING → aktif işler (queued/running/paused/unknown), COMPLETED → yalnız tamamlanan. */
fun vpsJobFilterMatches(
    status: VpsJobStatus,
    filter: VpsJobFilter,
): Boolean =
    when (filter) {
        VpsJobFilter.ALL -> true
        VpsJobFilter.RUNNING -> !status.isTerminal
        VpsJobFilter.COMPLETED -> status == VpsJobStatus.COMPLETED
        VpsJobFilter.CANCELLED_FAILED -> status == VpsJobStatus.CANCELLED || status == VpsJobStatus.FAILED
    }
