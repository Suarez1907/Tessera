package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.RoleBindingResolver
import kotlinx.coroutines.CompletableDeferred

/**
 * Evrim triage hakemi için etkin `(provider, model)` çiftini çözer.
 *
 * Sıra:
 * 1. `settings.draftJudgeModel` "provider/model" biçiminde açıkça yazılmışsa o ref kullanılır.
 * 2. Çıplak model id yazılmışsa sağlayıcı, API anahtarı tanımlı ilk geçerli rolden alınır:
 *    `AgentRole.VERIFIER` → `AgentRole.PLANNER` → `settings.provider`.
 * 3. `draftJudgeModel` boşsa aynı rol sırasıyla güvenli fallback yapılır; hiçbir rolün anahtarı
 *    yoksa ana sohbet sağlayıcısı + `currentModel` kullanılır.
 *
 * Kırmızı çizgi: `architectModel` okunmaz/ezilmez; `locked = true` rol bağlamaları
 * [com.suarez.coder.llm.RoleBindingResolver.resolve] üzerinden aynen korunur (yalnızca okunur).
 */
internal fun resolveEvolutionJudgeRef(settings: Settings): ModelRef {
    val explicit = settings.draftJudgeModel.trim()
    ModelRef.parse(explicit)?.let { return it }
    val roleRef =
        listOf(
            com.suarez.coder.data.AgentRole.VERIFIER,
            com.suarez.coder.data.AgentRole.PLANNER,
        ).firstNotNullOfOrNull { role ->
            runCatching {
                com.suarez.coder.llm.RoleBindingResolver
                    .resolve(settings, role)
            }.getOrNull()
                ?.takeIf { it.apiKey.isNotBlank() && it.ref.model.isNotBlank() }
                ?.ref
        }
    if (explicit.isNotBlank()) {
        return ModelRef(roleRef?.provider ?: settings.provider, explicit)
    }
    return roleRef ?: ModelRef(settings.provider, settings.currentModel)
}

class PendingConfirm(
    val title: String,
    val body: String,
    val okText: String,
    val cancelText: String,
    val answer: CompletableDeferred<Boolean>,
)

/**
 * Free Tier havuzunun canlı durumu (Kokpit kartı bunu okur).
 * Kırmızı çizgi: bu modelde API anahtarı alanı YOKTUR; SSE olaylarından yalnızca
 * sağlayıcı etiketi / model / rotasyon sayısı / özet alınır, anahtar asla saklanmaz ya da loglanmaz.
 */
data class FreeTierPoolStatus(
    val enabled: Boolean = false,
    val activeLabel: String = "",
    val activeProvider: String = "",
    val activeModel: String = "",
    val rotationCount: Int = 0,
    val summary: String = "",
)

/** Parallel Swarm DAG canlı fazı (Kokpit `ParallelSwarmCard` bunu okur). */
enum class SwarmPhase {
    IDLE,
    PLANNING,
    RUNNING,
    MERGING,
    INTEGRATED,
    FALLBACK,
}

/** Swarm alt görevi canlı satırı: yalnızca id/branch/status; payload gövdesi saklanmaz. */
data class SwarmSubtaskUi(
    val id: String,
    val branch: String,
    val status: String,
)

/**
 * Parallel Swarm DAG canlı durumu (Kokpit kartı bunu okur).
 * Kırmızı çizgi: bu modelde anahtar/token alanı YOKTUR; SSE olaylarından yalnızca
 * subtask id / branch / status / mergedBranches / kısa özet alınır.
 */
data class SwarmUiStatus(
    val enabled: Boolean = false,
    val maxBranches: Int = 3,
    val phase: SwarmPhase = SwarmPhase.IDLE,
    val subtasks: List<SwarmSubtaskUi> = emptyList(),
    val mergedBranches: List<String> = emptyList(),
    val summary: String = "",
)

/** Mutation Kill Score canlı fazı (Kokpit `MutationGateCard` bunu okur). */
enum class MutationPhase {
    IDLE,
    RUNNING,
    DONE,
    UNAVAILABLE,
}

/**
 * Mutation Kill Score canlı durumu (Kokpit kartı bunu okur).
 * Kırmızı çizgi: bu modelde anahtar/token alanı YOKTUR; SSE olayından yalnızca
 * killScorePercent / killed / survived / compileErrors / timeouts / survived konumları alınır.
 */
data class MutationUiStatus(
    val enabled: Boolean = false,
    val maxMutants: Int = 6,
    val phase: MutationPhase = MutationPhase.IDLE,
    val killScorePercent: Int = 100,
    val killed: Int = 0,
    val survived: Int = 0,
    val compileErrors: Int = 0,
    val timeouts: Int = 0,
    val survivedLocations: List<String> = emptyList(),
    val summary: String = "",
)

/** State of an in-app APK download, keyed by the link it came from. */
sealed class DownloadState {
    data class Running(
        val percent: Int,
    ) : DownloadState()

    data class Ready(
        val path: String,
    ) : DownloadState()

    data class Failed(
        val message: String,
    ) : DownloadState()
}
