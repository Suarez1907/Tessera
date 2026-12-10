package com.suarez.coder.ui

import com.suarez.coder.wheel.WheelRing
import com.suarez.coder.wheel.WheelTelemetrySnapshot

/**
 * VPS Persistent SSE olayından çıkarılmış, ham yük saklamayan hafif telemetri özeti.
 * Yalnızca sayısal/hash alanları taşınır; JSON ayrıştırma [ChatViewModel.applyVpsWheelEvent] içindedir.
 */
internal data class VpsWheelDelta(
    val activePrefixHash: String? = null,
    val cacheInputTokens: Long = 0L,
    val cacheHitTokens: Long = 0L,
    val cachePctFallback: Int? = null,
    val parallelWorkerCount: Int? = null,
)

/** Teslim raporu kartı için tek model kullanım satırı (VPS `modelBreakdown` öğesi). */
internal data class VpsModelUsageLine(
    val role: String,
    val model: String,
    val calls: Int,
    val inputTokens: Long,
    val cachedTokens: Long,
    val outputTokens: Long,
    val cachePct: Int,
    val estimatedUsd: Double,
) {
    /** Kartta gösterilecek tek satırlık Türkçe özet. */
    fun displayLine(): String {
        val usdStr =
            when {
                estimatedUsd <= 0.0 -> "0.00"
                estimatedUsd < 0.01 -> String.format(java.util.Locale.US, "%.4f", estimatedUsd)
                else -> String.format(java.util.Locale.US, "%.2f", estimatedUsd)
            }
        val roleLabel =
            when (role.trim().lowercase(java.util.Locale.ROOT)) {
                "planner" -> "Planlayıcı"
                "architect" -> "Mimar"
                "implementer", "worker", "agent" -> "Uygulayıcı"
                "critic", "verifier" -> "Eleştirmen"
                "swarm" -> "Sürü İşçisi"
                else -> role.trim().ifBlank { "Ajan" }
            }
        return "$roleLabel · $model: $calls çağrı · " +
            "${formatTokensShort(inputTokens)}→${formatTokensShort(outputTokens)} token (önbellek %$cachePct) · \$$usdStr"
    }

    private fun formatTokensShort(n: Long): String =
        when {
            n >= 1_000_000L -> String.format(java.util.Locale.US, "%.2fM", n / 1e6)
            n >= 1_000L -> String.format(java.util.Locale.US, "%.1fk", n / 1e3)
            else -> n.toString()
        }
}

/**
 * Tamamlanan VPS işinin rapor kartı modeli: gerçek `whatWasDone` özeti, model
 * kırılımı ve doğru iş süresi. Eski payload'larda alanlar boş kalır; kart
 * genel yer tutucu metne güvenle geri döner.
 */
internal data class VpsVisualProofSummary(
    val artifactCount: Int,
    val passed: Boolean,
    val pixelDiffPct: Double?,
    val dimensionMismatch: Boolean,
) {
    fun displayLine(): String {
        val status = if (passed) "Doğrulandı" else "Doğrulanamadı"
        if (artifactCount <= 0) return "Görsel Kanıt: $status (sesli özet eklendi)"
        val parts = mutableListOf("Görsel Kanıt: $artifactCount ekran görüntüsü")
        pixelDiffPct?.let { parts += "Piksel farkı %" + String.format(java.util.Locale.US, "%.2f", it) }
        if (dimensionMismatch) parts += "Boyut uyuşmazlığı"
        parts += status
        return parts.joinToString(" · ")
    }
}

internal data class VpsDeliveryReport(
    val whatWasDone: String = "",
    val modelBreakdown: List<VpsModelUsageLine> = emptyList(),
    val elapsedMs: Long = 0L,
    val visualProof: VpsVisualProofSummary? = null,
) {
    /** Kart özeti: gerçek özet varsa o, yoksa eski genel metin. */
    val summaryText: String
        get() = whatWasDone.trim().ifBlank { "Asistanın bu turdaki işlem ve etki özeti." }

    /** Süre çipi etiketi (`36dk 38sn`); süre yoksa null. */
    val durationLabel: String?
        get() =
            if (elapsedMs > 0L) {
                val totalSec = elapsedMs / 1000L
                val hours = totalSec / 3600L
                val minutes = (totalSec % 3600L) / 60L
                val seconds = totalSec % 60L
                when {
                    hours > 0L -> "${hours}sa ${minutes}dk"
                    minutes > 0L -> "${minutes}dk ${seconds}sn"
                    else -> "${seconds}sn"
                }
            } else {
                null
            }

    /** Kart bulguları: model satırları (varsa) + isteğe bağlı ek notlar. */
    fun findingLines(extra: List<String> = emptyList()): List<String> =
        (modelBreakdown.map { it.displayLine() } + extra).filter { it.isNotBlank() }
}

internal data class VpsWheelReduceResult(
    val state: WheelTelemetrySnapshot,
    val cacheInputTokens: Long,
    val cacheHitTokens: Long,
    val fromVps: Boolean,
    val failureChord: Boolean,
)

/**
 * Saf VPS çark telemetri indirgeyicisi (Android/JSON bağımlılığı yok; JVM birim testinde koşar).
 *
 * - `prefix`: boş olmayan önek hash'i `activePrefixHash` olur.
 * - `cache`: kümülatif `cached / input` (0.0..1.0); kümülatif input <= 0 ise `cachePct / 100.0` yedeği.
 * - `failure_chord`: sayaç +1 ve halka `INNER_STRATEGY`.
 * - `swarm_plan` / `swarm_subtask` / `swarm_subtask_done`: işçi sayısı 1..3'e kırpılır; >1 ise halka dış halkaya geçer.
 * - `swarm_merge` / `swarm_integrated` / `swarm_fallback`: işçi sayısı 1'e döner.
 * - Bilinmeyen tür: değişiklik yok.
 */
internal fun reduceVpsWheelEvent(
    current: WheelTelemetrySnapshot,
    cacheInputTokens: Long,
    cacheHitTokens: Long,
    kind: String,
    delta: VpsWheelDelta,
): VpsWheelReduceResult {
    val accInput = cacheInputTokens.coerceAtLeast(0L)
    val accHit = cacheHitTokens.coerceAtLeast(0L)
    return when (kind.trim().lowercase()) {
        "prefix" -> {
            val hash = delta.activePrefixHash?.trim().orEmpty()
            if (hash.isBlank()) {
                VpsWheelReduceResult(current, accInput, accHit, fromVps = false, failureChord = false)
            } else {
                VpsWheelReduceResult(
                    state = current.copy(activePrefixHash = hash),
                    cacheInputTokens = accInput,
                    cacheHitTokens = accHit,
                    fromVps = true,
                    failureChord = false,
                )
            }
        }

        "cache" -> {
            val nextInput = accInput + delta.cacheInputTokens.coerceAtLeast(0L)
            val nextHit = accHit + delta.cacheHitTokens.coerceAtLeast(0L)
            val rate =
                if (nextInput > 0L) {
                    (nextHit.toDouble() / nextInput.toDouble()).coerceIn(0.0, 1.0)
                } else {
                    ((delta.cachePctFallback ?: 0).coerceIn(0, 100) / 100.0).coerceIn(0.0, 1.0)
                }
            VpsWheelReduceResult(
                state = current.copy(prefixCacheReuseRate = rate),
                cacheInputTokens = nextInput,
                cacheHitTokens = nextHit,
                fromVps = true,
                failureChord = false,
            )
        }

        "failure_chord" -> {
            VpsWheelReduceResult(
                state =
                    current.copy(
                        failureChordCount = current.failureChordCount + 1,
                        activeRing = WheelRing.INNER_STRATEGY,
                    ),
                cacheInputTokens = accInput,
                cacheHitTokens = accHit,
                fromVps = true,
                failureChord = true,
            )
        }

        "swarm_plan", "swarm_subtask", "swarm_subtask_done" -> {
            val count = (delta.parallelWorkerCount ?: current.parallelWorkerCount).coerceIn(1, 3)
            VpsWheelReduceResult(
                state =
                    current.copy(
                        parallelWorkerCount = count,
                        activeRing = if (count > 1) WheelRing.OUTER_PARALLEL_WORKERS else current.activeRing,
                    ),
                cacheInputTokens = accInput,
                cacheHitTokens = accHit,
                fromVps = true,
                failureChord = false,
            )
        }

        "swarm_merge", "swarm_integrated", "swarm_fallback" -> {
            VpsWheelReduceResult(
                state = current.copy(parallelWorkerCount = 1),
                cacheInputTokens = accInput,
                cacheHitTokens = accHit,
                fromVps = true,
                failureChord = false,
            )
        }

        else -> {
            VpsWheelReduceResult(current, accInput, accHit, fromVps = false, failureChord = false)
        }
    }
}
