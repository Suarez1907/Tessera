package com.suarez.coder.wheel

import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.orchestrator.OrchestratorMode
import java.util.concurrent.atomic.AtomicInteger

/** 5 aktif tekerlek düğümü (merkezde cihaz-içi NPU kara tahtası). */
enum class WheelNode(val order: Int, val labelTr: String) {
    ROUTER(0, "Yönlendirici"),
    PLANNER(1, "Planlayıcı"),
    DAG(2, "DAG"),
    WORKER(3, "İşçi"),
    VERIFIER(4, "Kör Denetçi"),
}

/** 3-Vitesli Tekerlek Topolojisi: kapsam büyüdükçe düğüm sayısı artar, küçük işlerde vites küçülür. */
enum class WheelGear(
    val number: Int,
    val shortLabel: String,
    val badgeLabel: String,
    val activeNodes: List<WheelNode>,
) {
    GEAR_1_FAST(
        number = 1,
        shortLabel = "Vites 1",
        badgeLabel = "Vites 1 · Hızlı",
        activeNodes = listOf(WheelNode.WORKER, WheelNode.VERIFIER),
    ),
    GEAR_2_BALANCED(
        number = 2,
        shortLabel = "Vites 2",
        badgeLabel = "Vites 2 · Dengeli",
        activeNodes = listOf(WheelNode.PLANNER, WheelNode.WORKER, WheelNode.VERIFIER),
    ),
    GEAR_3_ARCHITECT(
        number = 3,
        shortLabel = "Vites 3",
        badgeLabel = "Vites 3 · Mimar",
        activeNodes = listOf(
            WheelNode.ROUTER,
            WheelNode.PLANNER,
            WheelNode.DAG,
            WheelNode.WORKER,
            WheelNode.VERIFIER,
        ),
    );

    /** Kısa devre / zaman aşımında tekerleği durdurmadan bir alt vitese düşer. */
    fun stepDown(): WheelGear = when (this) {
        GEAR_3_ARCHITECT -> GEAR_2_BALANCED
        GEAR_2_BALANCED -> GEAR_1_FAST
        GEAR_1_FAST -> GEAR_1_FAST
    }
}

/** Tur bazlı dinamik efor seviyeleri. */
enum class ThinkingEffort(val wireLevel: String, val shortTag: String) {
    LOW("low", "LOW"),
    MEDIUM("medium", "MED"),
    HIGH("high", "HIGH"),
    XHIGH("xhigh", "XHIGH"),
}

/** Sinir ağı kartı ve maliyet özetinde gösterilen canlı tekerlek telemetri anlık görüntüsü. */
data class WheelTelemetrySnapshot(
    val activeGear: WheelGear = WheelGear.GEAR_1_FAST,
    val activeNode: WheelNode = WheelNode.WORKER,
    val l2PagedCount: Int = 0,
    val l2SavedChars: Int = 0,
    val l2RecallHits: Int = 0,
    val hubEntriesCount: Int = 0,
    val hubRecallCount: Int = 0,
    val backpressureCount: Int = 0,
    val shortCircuitBypassCount: Int = 0,
    val effortLowCount: Int = 0,
    val effortMediumCount: Int = 0,
    val effortHighCount: Int = 0,
    val effortXHighCount: Int = 0,
    val lastEffort: ThinkingEffort? = null,
) {
    val highCombinedCount: Int
        get() = effortHighCount + effortXHighCount

    val l2SavedTokensEstimate: Int
        get() = l2SavedChars / 4

    val effortSummaryLabel: String
        get() = "LOW:$effortLowCount · MED:$effortMediumCount · HIGH:$highCombinedCount"
}

/**
 * 3-Vitesli Çember Topolojisi & Tur Bazlı Dinamik `thinking_level` Denetleyicisi.
 *
 * - Dosya/karmaşıklık kapsamına göre otomatik vites seçer (`GEAR_1_FAST`, `GEAR_2_BALANCED`, `GEAR_3_ARCHITECT`).
 * - Yalnızca `Efor: Oto` iken tur bazlı efor ayarlar; manuel role/düşünme kilitlerine asla dokunmaz.
 * - `gemini-4-carbon` için `XHIGH` isteğini kesinlikle `HIGH` olarak kırpar; `gemini-4-*` için asla
 *   `MINIMAL` veya `temperature` üretmez.
 */
class WheelGearAndThinkingController {

    data class GearSelectionInput(
        val estimatedFileCount: Int,
        val complexityScore: Double? = null,
        val riskScore: Int = 0,
        val requestText: String = "",
        val orchestratorMode: OrchestratorMode = OrchestratorMode.OFF,
    )

    data class TurnEffortContext(
        val modelId: String,
        val roleEffortOverride: String? = null,
        val manualThinkingOverride: String? = null,
        val isReadOnlyOrSearch: Boolean = false,
        val touchedFileCount: Int = 0,
        val isSingleFilePatch: Boolean = false,
        val isFirstCompileOrTestFailure: Boolean = false,
        val isVerifierBackpressure: Boolean = false,
        val repeatedErrorCount: Int = 0,
        val isArchitectRecovery: Boolean = false,
    )

    data class TurnEffortDecision(
        val wireValue: String,
        val bucket: ThinkingEffort,
        val isDynamicAuto: Boolean,
        val allowTemperature: Boolean,
        val clampedForCarbon: Boolean,
        val clampedMinimalForGemini4: Boolean,
        val reason: String,
    )

    @Volatile
    var currentGear: WheelGear = WheelGear.GEAR_1_FAST
        private set

    @Volatile
    var lastEffort: ThinkingEffort? = null
        private set

    private val lowCount = AtomicInteger(0)
    private val mediumCount = AtomicInteger(0)
    private val highCount = AtomicInteger(0)
    private val xHighCount = AtomicInteger(0)

    fun selectGear(input: GearSelectionInput): WheelGear {
        val explicit = input.estimatedFileCount.coerceAtLeast(0)
        val effectiveFiles = if (explicit > 0) {
            explicit
        } else {
            FILE_MENTION_REGEX.findAll(input.requestText)
                .map { it.value.trim().removePrefix("./") }
                .filter { it.isNotBlank() }
                .distinct()
                .count()
                .coerceAtLeast(1)
        }
        val comp = input.complexityScore
        val gear = when {
            effectiveFiles >= 7 -> WheelGear.GEAR_3_ARCHITECT
            effectiveFiles in 3..6 -> {
                if (input.orchestratorMode == OrchestratorMode.CONTRACT_DAG ||
                    (comp != null && comp >= 2.6) ||
                    input.riskScore >= 80
                ) {
                    WheelGear.GEAR_3_ARCHITECT
                } else {
                    WheelGear.GEAR_2_BALANCED
                }
            }
            else -> {
                when {
                    comp != null && comp >= 2.7 && input.riskScore >= 80 -> WheelGear.GEAR_3_ARCHITECT
                    (comp != null && comp >= 2.0) || input.riskScore >= 70 -> WheelGear.GEAR_2_BALANCED
                    else -> WheelGear.GEAR_1_FAST
                }
            }
        }
        currentGear = gear
        return gear
    }

    @Suppress("UNUSED_PARAMETER")
    fun stepDownGear(reason: String = ""): WheelGear {
        val next = currentGear.stepDown()
        currentGear = next
        return next
    }

    /** Manuel rol veya düşünme kilidi yoksa (`null`, boş veya `"auto"`), `Efor: Oto` aktiftir. */
    fun isAutoEffort(roleEffortOverride: String?, manualThinkingOverride: String?): Boolean {
        val roleLocked = !roleEffortOverride.isNullOrBlank() && !roleEffortOverride.equals("auto", ignoreCase = true)
        val manualLocked = !manualThinkingOverride.isNullOrBlank() && !manualThinkingOverride.equals("auto", ignoreCase = true)
        return !roleLocked && !manualLocked
    }

    fun resolveTurnEffort(
        ctx: TurnEffortContext,
        recordTelemetry: Boolean = false,
    ): TurnEffortDecision {
        val isG4 = GeminiClient.isGemini4(ctx.modelId)
        val isCarbon = GeminiClient.isGemini4Carbon(ctx.modelId)
        val allowTemperature = !isG4

        val autoMode = isAutoEffort(ctx.roleEffortOverride, ctx.manualThinkingOverride)
        val rawRequested: String
        val reason: String
        if (!autoMode) {
            rawRequested = when {
                !ctx.roleEffortOverride.isNullOrBlank() && !ctx.roleEffortOverride.equals("auto", ignoreCase = true) ->
                    ctx.roleEffortOverride.trim().lowercase()
                else -> ctx.manualThinkingOverride.orEmpty().trim().lowercase()
            }
            reason = "Manuel efor kilidi ($rawRequested) korundu"
        } else {
            when {
                ctx.isArchitectRecovery || ctx.repeatedErrorCount >= 2 -> {
                    rawRequested = "xhigh"
                    reason = "2+ tekrarlanan hata / Mimar kurtarma"
                }
                ctx.isVerifierBackpressure || ctx.isFirstCompileOrTestFailure || ctx.touchedFileCount >= 2 -> {
                    rawRequested = "high"
                    reason = "İlk derleme/test/denetçi geri-akışı veya çoklu dosya"
                }
                ctx.isSingleFilePatch || (!ctx.isReadOnlyOrSearch && ctx.touchedFileCount == 1) -> {
                    rawRequested = "medium"
                    reason = "Standart tek-dosya yama"
                }
                else -> {
                    rawRequested = "low"
                    reason = "Rutin okuma/arama (0 hata)"
                }
            }
        }

        var effective = rawRequested.ifBlank { "low" }
        var clampedMinimal = false
        var clampedCarbon = false
        if (isG4 && effective == "minimal") {
            effective = "low"
            clampedMinimal = true
        }
        if (isCarbon && effective == "xhigh") {
            effective = "high"
            clampedCarbon = true
        }

        val bucket = when (effective) {
            "xhigh" -> ThinkingEffort.XHIGH
            "high" -> ThinkingEffort.HIGH
            "medium" -> ThinkingEffort.MEDIUM
            else -> ThinkingEffort.LOW
        }
        if (recordTelemetry) {
            recordEffort(bucket)
        }
        return TurnEffortDecision(
            wireValue = effective,
            bucket = bucket,
            isDynamicAuto = autoMode,
            allowTemperature = allowTemperature,
            clampedForCarbon = clampedCarbon,
            clampedMinimalForGemini4 = clampedMinimal,
            reason = reason,
        )
    }

    fun recordEffort(bucket: ThinkingEffort) {
        lastEffort = bucket
        when (bucket) {
            ThinkingEffort.LOW -> lowCount.incrementAndGet()
            ThinkingEffort.MEDIUM -> mediumCount.incrementAndGet()
            ThinkingEffort.HIGH -> highCount.incrementAndGet()
            ThinkingEffort.XHIGH -> xHighCount.incrementAndGet()
        }
    }

    fun effortCounts(): EffortCounts = EffortCounts(
        low = lowCount.get(),
        medium = mediumCount.get(),
        high = highCount.get(),
        xHigh = xHighCount.get(),
        lastEffort = lastEffort,
    )

    fun resetRunEffortCounters() {
        lowCount.set(0)
        mediumCount.set(0)
        highCount.set(0)
        xHighCount.set(0)
        lastEffort = null
    }

    fun reset() {
        currentGear = WheelGear.GEAR_1_FAST
        resetRunEffortCounters()
    }

    data class EffortCounts(
        val low: Int,
        val medium: Int,
        val high: Int,
        val xHigh: Int,
        val lastEffort: ThinkingEffort?,
    )

    companion object {
        private val FILE_MENTION_REGEX = Regex("""[\w./-]+\.[A-Za-z0-9]{1,8}""")
    }
}
