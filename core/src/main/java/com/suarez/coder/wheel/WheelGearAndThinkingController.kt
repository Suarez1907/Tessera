package com.suarez.coder.wheel

import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.orchestrator.OrchestratorMode
import java.util.concurrent.atomic.AtomicInteger

/**
 * G4: pure rules that move the auto effort one step from measured job signals.
 * - Cost over 70% of the budget drops one step (floor "low"). It wins over the streak rule.
 * - A failure streak of 2 or more raises one step, capped at "high". "xhigh" never comes out of this rule.
 * - Anything else returns null, so the controller's choice stands.
 */
object MeasuredEffortRules {
    const val STREAK_THRESHOLD = 2
    const val BUDGET_DROP_FRACTION = 0.7
    private val ladder = listOf("low", "medium", "high", "xhigh")
    private const val RAISE_CEILING = "high"

    fun adjust(
        baseEffort: String,
        signals: WheelGearAndThinkingController.MeasuredEffortSignals,
    ): WheelGearAndThinkingController.MeasuredEffortAdjustment? {
        val base = baseEffort.lowercase()
        val index = ladder.indexOf(base)
        if (index < 0) return null
        val budgetPressure =
            signals.budgetUsd > 0.0 && signals.spentUsd > signals.budgetUsd * BUDGET_DROP_FRACTION
        val to: String
        val reason: String
        when {
            budgetPressure -> {
                to = ladder[maxOf(0, index - 1)]
                reason = "Harcama bütçenin %70'ini aştı"
            }
            signals.failureStreak >= STREAK_THRESHOLD -> {
                to = ladder[minOf(index + 1, ladder.indexOf(RAISE_CEILING))]
                reason = "${signals.failureStreak} art arda doğrulama hatası"
            }
            else -> return null
        }
        if (to == base) return null
        return WheelGearAndThinkingController.MeasuredEffortAdjustment(from = base, to = to, reason = reason)
    }
}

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

/** Eşmerkezli Çift Halka çalışma bölgesi (Wheel v2). */
enum class WheelRing(val shortLabel: String, val badgeLabel: String) {
    SINGLE_TRACK("Tek Hat", "Tek Hat · Vites 1/2"),
    INNER_STRATEGY("İç Halka", "İç Halka · Strateji"),
    OUTER_PARALLEL_WORKERS("Dış Halka", "Dış Halka · Paralel İşçi"),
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
    val activeRing: WheelRing = WheelRing.SINGLE_TRACK,
    val parallelWorkerCount: Int = 1,
    val l1LockedFilesCount: Int = 0,
    val l1LockConflictCount: Int = 0,
    val failureChordCount: Int = 0,
    val activePrefixHash: String = "",
    val prefixCacheReuseRate: Double = 0.0,
    val snapshotBroadcastCount: Int = 0,
    val snapshotReuseCount: Int = 0,
) {
    val highCombinedCount: Int
        get() = effortHighCount + effortXHighCount

    val l2SavedTokensEstimate: Int
        get() = l2SavedChars / 4

    val effortSummaryLabel: String
        get() = "LOW:$effortLowCount · MED:$effortMediumCount · HIGH:$highCombinedCount"

    val prefixCacheReusePercent: Int
        get() = (prefixCacheReuseRate * 100.0).toInt().coerceIn(0, 100)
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
        /** Fewest files for gear 2 (evolution's `wheel.gear2Files`; the default keeps the shipped 3). */
        val gear2MinFiles: Int = DEFAULT_GEAR2_MIN_FILES,
        /** Most files gear 2 still handles; more is gear 3 (evolution's `wheel.gear3Files`; default 6). */
        val gear2MaxFiles: Int = DEFAULT_GEAR2_MAX_FILES,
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
        val wheelNode: WheelNode? = null,
        val activeRing: WheelRing? = null,
        val isPlanOrAuditTurn: Boolean = false,
        val isOuterParallelWorker: Boolean = false,
        /** F7: the architect is splitting the work into subtasks. Never xhigh. */
        val isSplitTurn: Boolean = false,
        /** F7: the number of parts, when the caller knows it before the call. Null means unknown. */
        val splitPartCount: Int? = null,
        /** The reply before this one was cut while the model was still thinking. Its thoughts are kept, so this turn acts on them. */
        val followsCutThought: Boolean = false,
        /** G4: measured signals from the job. Applied only in auto effort mode. Null means no measured adjustment. */
        val measured: MeasuredEffortSignals? = null,
    )

    /**
     * G4: measured job signals that can move the auto effort choice. Pure data, no clocks or I/O.
     * [turnsSinceLastEdit] is carried for telemetry; no rule reads it yet.
     */
    data class MeasuredEffortSignals(
        /** Consecutive failed verify runs in this job. */
        val failureStreak: Int = 0,
        val turnsSinceLastEdit: Int? = null,
        val spentUsd: Double = 0.0,
        /** Job budget in USD. 0 or less means uncapped, so the cost rule never fires. */
        val budgetUsd: Double = 0.0,
    )

    /** G4: one step the measured signals moved the effort, with a human-readable reason. */
    data class MeasuredEffortAdjustment(
        val from: String,
        val to: String,
        val reason: String,
    )

    data class ConcentricRingPlan(
        val ring: WheelRing,
        val effectiveGear: WheelGear,
        val parallelWorkerLanes: Int,
        val useParallelOuterRing: Boolean,
        val gracefulSingleTrackFallback: Boolean,
        val workerModelHint: String,
        val workerThinking: ThinkingEffort,
        val innerStrategyThinking: ThinkingEffort,
        val reason: String,
    )

    data class TurnEffortDecision(
        val wireValue: String,
        val bucket: ThinkingEffort,
        val isDynamicAuto: Boolean,
        val allowTemperature: Boolean,
        val clampedForCarbon: Boolean,
        val clampedMinimalForGemini4: Boolean,
        val reason: String,
        /** G4: set only when measured signals changed the effort. */
        val measuredAdjustment: MeasuredEffortAdjustment? = null,
    )

    @Volatile
    var currentGear: WheelGear = WheelGear.GEAR_1_FAST
        private set

    @Volatile
    var currentRing: WheelRing = WheelRing.SINGLE_TRACK
        private set

    @Volatile
    var activeParallelWorkers: Int = 1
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
        val g2 = input.gear2MinFiles.coerceIn(1, 32)
        val g2Max = input.gear2MaxFiles.coerceIn(g2, 64)
        val gear = when {
            effectiveFiles > g2Max -> WheelGear.GEAR_3_ARCHITECT
            effectiveFiles in g2..g2Max -> {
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

    /** İç Halka (Strateji): `ROUTER ↔ PLANNER ↔ VERIFIER` turları için halka durumunu işaretler. */
    @Suppress("UNUSED_PARAMETER")
    fun enterInnerStrategyRing(node: WheelNode = WheelNode.PLANNER): WheelRing {
        currentRing = WheelRing.INNER_STRATEGY
        activeParallelWorkers = 1
        return currentRing
    }

    /**
     * Eşmerkezli Çift Halka planlayıcısı:
     * - Tek alt görev veya küçük kapsamda (`<= 1` alt görev ya da paralel kapasite 1) gereksiz paralel hat
     *   açmadan Vites 1 / Vites 2 tek hat (`SINGLE_TRACK`) akışına güvenli geri çekilir.
     * - 2+ alt görevde dosya çakışması olmayan bağımsız görevleri (2–3 adet) Dış Halka paralel işçi
     *   hatlarına (`OUTER_PARALLEL_WORKERS`) atar; tüm alt görevler aynı dosyada çakışıyorsa sıralı hatta alır.
     */
    fun planConcentricExecution(
        subtaskFileGroups: List<List<String>>,
        requestedMaxParallel: Int = 3,
        fastWorkerHint: String = DEFAULT_FAST_WORKER_MODEL,
    ): ConcentricRingPlan {
        val normalizedGroups = subtaskFileGroups.map { files ->
            files.map { NpuVirtualMemoryMmu.normalizeLedgerPath(it) }
                .filter { it.isNotBlank() }
                .distinct()
        }
        val distinctFileCount = normalizedGroups.flatten().distinct().size

        if (normalizedGroups.size <= 1 || requestedMaxParallel <= 1) {
            if (currentGear == WheelGear.GEAR_3_ARCHITECT && distinctFileCount <= 6) {
                currentGear = if (distinctFileCount <= 2) WheelGear.GEAR_1_FAST else WheelGear.GEAR_2_BALANCED
            }
            currentRing = WheelRing.SINGLE_TRACK
            activeParallelWorkers = 1
            val workerThink = if (distinctFileCount <= 1) ThinkingEffort.LOW else ThinkingEffort.MEDIUM
            return ConcentricRingPlan(
                ring = WheelRing.SINGLE_TRACK,
                effectiveGear = currentGear,
                parallelWorkerLanes = 1,
                useParallelOuterRing = false,
                gracefulSingleTrackFallback = true,
                workerModelHint = fastWorkerHint,
                workerThinking = workerThink,
                innerStrategyThinking = ThinkingEffort.HIGH,
                reason = "Tek alt görev / küçük kapsam: paralel hat açılmadan ${currentGear.shortLabel} tek yoldan devam ediyor",
            )
        }

        val cap = requestedMaxParallel.coerceIn(2, 3)
        val claimed = HashSet<String>()
        var maxDisjointInWave = 0
        for (group in normalizedGroups) {
            if (maxDisjointInWave >= cap) break
            if (group.any { it in claimed }) continue
            claimed += group
            maxDisjointInWave++
        }

        if (maxDisjointInWave >= 2) {
            currentRing = WheelRing.OUTER_PARALLEL_WORKERS
            activeParallelWorkers = maxDisjointInWave
            return ConcentricRingPlan(
                ring = WheelRing.OUTER_PARALLEL_WORKERS,
                effectiveGear = currentGear,
                parallelWorkerLanes = maxDisjointInWave,
                useParallelOuterRing = true,
                gracefulSingleTrackFallback = false,
                workerModelHint = fastWorkerHint,
                workerThinking = ThinkingEffort.MEDIUM,
                innerStrategyThinking = ThinkingEffort.HIGH,
                reason = "$maxDisjointInWave çakışmasız alt görev Dış Halka paralel işçi hatlarında koşuyor",
            )
        }

        currentRing = WheelRing.SINGLE_TRACK
        activeParallelWorkers = 1
        return ConcentricRingPlan(
            ring = WheelRing.SINGLE_TRACK,
            effectiveGear = currentGear,
            parallelWorkerLanes = 1,
            useParallelOuterRing = false,
            gracefulSingleTrackFallback = true,
            workerModelHint = fastWorkerHint,
            workerThinking = ThinkingEffort.MEDIUM,
            innerStrategyThinking = ThinkingEffort.HIGH,
            reason = "Dosya çakışması nedeniyle alt görevler yarışsız sıralı (serial) hatta alındı",
        )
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
                ctx.followsCutThought -> {
                    rawRequested = "low"
                    reason = "Uzayan düşünme kesildi, sıra uygulamada"
                }
                // F7: a split never gets xhigh. A small split (2-3 parts) gets medium, and any other split gets high.
                ctx.isSplitTurn -> {
                    val parts = ctx.splitPartCount
                    rawRequested = if (parts != null && parts in 2..3) "medium" else "high"
                    reason = if (parts != null && parts in 2..3) "Mimar bölmesi küçük (2-3 parça)" else "Mimar bölme turu"
                }
                ctx.isArchitectRecovery || ctx.repeatedErrorCount >= 2 -> {
                    rawRequested = "xhigh"
                    reason = "2+ tekrarlanan hata / Mimar kurtarma"
                }
                (ctx.activeRing == WheelRing.INNER_STRATEGY || ctx.wheelNode in INNER_STRATEGY_NODES) && ctx.isPlanOrAuditTurn -> {
                    rawRequested = "high"
                    reason = "İç Halka (Strateji) plan/denetim turu"
                }
                ctx.isOuterParallelWorker || ctx.activeRing == WheelRing.OUTER_PARALLEL_WORKERS -> {
                    when {
                        ctx.isVerifierBackpressure || ctx.isFirstCompileOrTestFailure -> {
                            rawRequested = "high"
                            reason = "Dış Halka derleme/denetçi onarımı"
                        }
                        !ctx.isReadOnlyOrSearch && (ctx.isSingleFilePatch || ctx.touchedFileCount >= 1) -> {
                            rawRequested = "medium"
                            reason = "Dış Halka paralel işçi yama turu"
                        }
                        else -> {
                            rawRequested = "low"
                            reason = "Dış Halka hızlı paralel işçi turu"
                        }
                    }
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

        // G4: measured signals move the auto choice one step. Manual locks are never touched.
        val measuredAdjustment =
            if (autoMode) ctx.measured?.let { MeasuredEffortRules.adjust(rawRequested, it) } else null
        val requestedAfterMeasured = measuredAdjustment?.to ?: rawRequested
        val finalReason = if (measuredAdjustment != null) "${measuredAdjustment.reason} · $reason" else reason

        var effective = when (requestedAfterMeasured.ifBlank { "low" }) {
            "extra", "extra_high", "extra-high", "max" -> "xhigh"
            else -> requestedAfterMeasured.ifBlank { "low" }
        }
        var clampedMinimal = false
        var clampedCarbon = false
        if (isG4 && effective in setOf("minimal", "none", "off")) {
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
            reason = finalReason,
            measuredAdjustment = measuredAdjustment,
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
        currentRing = WheelRing.SINGLE_TRACK
        activeParallelWorkers = 1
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
        const val DEFAULT_GEAR2_MIN_FILES = 3
        const val DEFAULT_GEAR2_MAX_FILES = 6
        private val FILE_MENTION_REGEX = Regex("""[\w./-]+\.[A-Za-z0-9]{1,8}""")
        val INNER_STRATEGY_NODES: Set<WheelNode> = setOf(
            WheelNode.ROUTER,
            WheelNode.PLANNER,
            WheelNode.VERIFIER,
        )
        const val DEFAULT_FAST_WORKER_MODEL = "qwen/qwen4-max"
    }
}
