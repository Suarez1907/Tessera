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
