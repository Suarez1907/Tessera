package com.suarez.coder.bot

/**
 * Birleşik botun yürütme modları. [IntentRouter] doğal dilden niyeti sınıflandırıp
 * uygun modu deterministik olarak seçer; kullanıcı mod seçmek zorunda değildir.
 */
sealed interface ExecutionMode {
    /** Kısa, stabil ad (JSON/telemetri için). */
    val code: String

    /** Salt-okunur analiz/araştırma; hiçbir yazma aracı verilmez. */
    data object ReadOnly : ExecutionMode {
        override val code: String get() = "read_only"
    }

    /** Tek geçişli basit yanıt/düzenleme. */
    data object SinglePass : ExecutionMode {
        override val code: String get() = "single_pass"
    }

    /** Vites seviyesi: 1 (hızlı/ucuz) .. 5 (derin/pahalı). */
    data class Gear(
        val level: Int,
    ) : ExecutionMode {
        val safeLevel: Int = level.coerceIn(MIN_GEAR, MAX_GEAR)
        override val code: String get() = "gear_$safeLevel"

        companion object {
            const val MIN_GEAR = 1
            const val MAX_GEAR = 5
            const val DEFAULT_GEAR = 3
        }
    }

    /** Paralel Swarm DAG: [nodeCount] eş zamanlı işçi + birleştirme adımı. */
    data class ParallelSwarm(
        val nodeCount: Int,
    ) : ExecutionMode {
        val safeNodeCount: Int = nodeCount.coerceIn(MIN_NODES, MAX_NODES)
        override val code: String get() = "parallel_swarm_$safeNodeCount"

        companion object {
            const val MIN_NODES = 2
            const val MAX_NODES = 8
            const val DEFAULT_NODES = 3
        }
    }

    /** Uygula + bağımsız Critic incelemesi kapısı. */
    data object CriticReview : ExecutionMode {
        override val code: String get() = "critic_review"
    }

    /** Gardener taraması (bulgu üretir, kod değiştirmez). */
    data object GardenerRun : ExecutionMode {
        override val code: String get() = "gardener_run"
    }

    /** Otopilot: planla → çalıştır → doğrula; push öncesi hard-stop. */
    data object AutopilotRun : ExecutionMode {
        override val code: String get() = "autopilot_run"
    }

    companion object {
        fun fromCodeOrNull(raw: String?): ExecutionMode? {
            val code = raw?.trim()?.lowercase() ?: return null
            return when {
                code == ReadOnly.code -> {
                    ReadOnly
                }

                code == SinglePass.code -> {
                    SinglePass
                }

                code == CriticReview.code -> {
                    CriticReview
                }

                code == GardenerRun.code -> {
                    GardenerRun
                }

                code == AutopilotRun.code -> {
                    AutopilotRun
                }

                code.startsWith("gear_") -> {
                    code.removePrefix("gear_").toIntOrNull()?.let { Gear(it) }
                }

                code.startsWith("parallel_swarm_") -> {
                    code.removePrefix("parallel_swarm_").toIntOrNull()?.let { ParallelSwarm(it) }
                }

                else -> {
                    null
                }
            }
        }
    }
}
