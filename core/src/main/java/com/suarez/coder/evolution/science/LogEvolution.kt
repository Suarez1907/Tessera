package com.suarez.coder.evolution.science

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/** What one real replay produced. */
data class ScenarioRun(val scenarioId: String, val passed: Boolean, val costUsd: Double, val turns: Int)

/** Runs one scenario with one configuration for real (the VPS replay endpoint); null = could not run (not a failure). */
fun interface ScenarioExecutor {
    suspend fun run(scenario: ReplayScenario, config: EvolvableConfig, attempt: Int): ScenarioRun?
}

/** Pass rate, cost and turns of one configuration on one scenario set. */
data class SetMetrics(val passRate: Double, val avgCostUsd: Double, val avgTurns: Double, val n: Int) {
    companion object {
        fun of(runs: List<ScenarioRun>): SetMetrics =
            if (runs.isEmpty()) SetMetrics(0.0, 0.0, 0.0, 0)
            else SetMetrics(runs.count { it.passed }.toDouble() / runs.size, runs.sumOf { it.costUsd } / runs.size, runs.sumOf { it.turns }.toDouble() / runs.size, runs.size)
    }
}

/**
 * Net score on a 0-100 scale: 0.60 fresh held-out + 0.40 selection pass rate − 0.15 relative cost − 0.10 bloat
 * (the RegularizedHeldOutEvaluator formula). Cost is relative to the champion's, so it is scale-free.
 */
object NetScore {
    fun of(heldOut: SetMetrics, selection: SetMetrics, costVsChampion: Double, bloat: Double = 0.0): Double =
        100.0 * (0.60 * heldOut.passRate + 0.40 * selection.passRate - 0.15 * (costVsChampion - 1.0).coerceIn(-1.0, 2.0) - 0.10 * bloat.coerceIn(0.0, 1.0))
}

/**
 * Paired comparison with noise: each scenario was run [repeats] times per configuration; the per-scenario difference
 * of mean pass is averaged and accepted only if it beats twice its standard error (model output is random, a lucky
 * round must not become the new champion). When pass rates tie, a clearly cheaper candidate wins.
 */
object NoiseAwareComparison {
    data class Result(val meanDiff: Double, val stdErr: Double, val better: Boolean, val cheaper: Boolean, val reason: String)

    fun compare(champion: Map<String, List<ScenarioRun>>, candidate: Map<String, List<ScenarioRun>>, minEffect: Double = 0.0, requireMin: Boolean = true): Result {
        val ids = champion.keys.intersect(candidate.keys).filter { champion[it]!!.isNotEmpty() && candidate[it]!!.isNotEmpty() }
        if (ids.size < (if (requireMin) MIN_SCENARIOS else 1)) return Result(0.0, 0.0, false, false, "Yetersiz senaryo (${ids.size}/$MIN_SCENARIOS)")
        val d = ids.map { id -> candidate[id]!!.map { if (it.passed) 1.0 else 0.0 }.average() - champion[id]!!.map { if (it.passed) 1.0 else 0.0 }.average() }
        val mean = d.average()
        val sd = sqrt(d.sumOf { (it - mean) * (it - mean) } / (d.size - 1).coerceAtLeast(1))
        val se = sd / sqrt(d.size.toDouble())
        val better = mean > minEffect && mean > 2 * se
        val cCost = ids.flatMap { candidate[it]!! }.map { it.costUsd }.average()
        val hCost = ids.flatMap { champion[it]!! }.map { it.costUsd }.average()
        val tie = kotlin.math.abs(mean) <= 2 * se && mean >= -se
        // Cost is noisy (one job can take 10 or 70 minutes): a lower average alone is not "cheaper". The paired
        // per-scenario cost difference must be below zero by more than two standard errors, like success above.
        val dc = ids.map { id -> candidate[id]!!.map { it.costUsd }.average() - champion[id]!!.map { it.costUsd }.average() }
        val dcMean = dc.average()
        val dcSe = sqrt(dc.sumOf { (it - dcMean) * (it - dcMean) } / (dc.size - 1).coerceAtLeast(1)) / sqrt(dc.size.toDouble())
        val cheaper = tie && hCost > 0 && cCost <= hCost * (1 - CHEAPER_BY) && dcMean + 2 * dcSe < 0
        val reason = when {
            better -> "Başarı +%.1f puan (±%.1f, 2·SH üstü)".format(mean * 100, 2 * se * 100)
            cheaper -> "Başarı aynı, maliyet %%%.0f düşük (2·SH dışında)".format((1 - cCost / hCost) * 100)
            else -> "Fark gürültü içinde (%.1f ± %.1f puan)".format(mean * 100, 2 * se * 100)
        }
        return Result(mean, se, better, cheaper, reason)
    }

    const val MIN_SCENARIOS = 8
    const val CHEAPER_BY = 0.10
}

/**
 * Axes open one after another: 1 (thresholds) is open from the start; the next one opens when every open axis has
 * plateaued: its last [WINDOW] acceptances added less than [MIN_GAIN] net points together, or it had [MAX_MISSES]
 * rejections in a row. A plateau also asks for harder scenarios. This widening search space is what keeps the
 * improvement curve logarithmic instead of flat.
 */
class AxisScheduler(private val history: List<CurvePoint>, private val measuredAxes: List<Int> = EvolvableConfig.MEASURED_AXES) {
    fun saturated(axis: Int): Boolean {
        val onAxis = history.filter { it.axis == axis }
        if (onAxis.isEmpty()) return false
        val rejectsInARow = onAxis.reversed().takeWhile { !it.accepted }.size
        if (rejectsInARow >= MAX_MISSES) return true
        val accepted = onAxis.filter { it.accepted }
        if (accepted.size < WINDOW) return false
        return accepted.takeLast(WINDOW).sumOf { it.gain } < MIN_GAIN
    }

    /**
     * Open axes: the first axis that has a measured parameter, plus each next one whose predecessors are all
     * saturated. Axes whose parameters do not reach the replay are skipped: a round there could only measure noise.
     */
    fun openAxes(): List<Int> {
        val axes = axes()
        val open = mutableListOf(axes.first())
        for (a in axes.drop(1)) if (open.all { saturated(it) }) open += a else break
        return open
    }

    private fun axes(): List<Int> = measuredAxes.ifEmpty { (1..LAST_AXIS).toList() }

    /** The axis for the next round: the least explored open axis that is not saturated (or the newest one). */
    fun nextAxis(): Int {
        val open = openAxes()
        return open.filter { !saturated(it) }.minByOrNull { a -> history.count { it.axis == a } } ?: open.last()
    }

    /** All open axes saturated: time to escalate difficulty / add task kinds. */
    fun plateau(): Boolean = openAxes().size == axes().size && openAxes().all { saturated(it) }

    companion object {
        const val WINDOW = 5
        const val MIN_GAIN = 0.5
        const val MAX_MISSES = 8
        const val LAST_AXIS = 6
    }
}

/** One row of the evolution curve (one round). */
data class CurvePoint(
    val round: Int,
    val at: Long,
    val axis: Int,
    val heldOutPass: Double,
    val avgCostUsd: Double,
    val avgTurns: Double,
    val netScore: Double,
    val accepted: Boolean,
    /** Net score gained over the champion (0 when rejected). */
    val gain: Double,
    val note: String = "",
) {
    fun toJson(): JSONObject = JSONObject().put("round", round).put("at", at).put("axis", axis).put("heldOutPass", heldOutPass)
        .put("avgCostUsd", avgCostUsd).put("avgTurns", avgTurns).put("netScore", netScore).put("accepted", accepted)
        .put("gain", gain).put("note", note)

    companion object {
        fun fromJson(o: JSONObject) = CurvePoint(o.optInt("round"), o.optLong("at"), o.optInt("axis", 1), o.optDouble("heldOutPass"),
            o.optDouble("avgCostUsd"), o.optDouble("avgTurns"), o.optDouble("netScore"), o.optBoolean("accepted"), o.optDouble("gain"), o.optString("note"))
    }
}

/**
 * The curve, appended one line per round (never rewritten). Growth is logarithmic when the cumulative net score
 * fits y = a + b·ln(round) with b > 0 and a high R²; [fit] reports exactly that.
 */
class EvolutionCurve(private val file: File?) {
    private val mem = ArrayList<CurvePoint>()

    @Synchronized fun points(): List<CurvePoint> {
        val f = file ?: return mem.toList()
        if (!f.isFile) return emptyList()
        return f.readLines().mapNotNull { l -> runCatching { CurvePoint.fromJson(JSONObject(l)) }.getOrNull() }
    }

    @Synchronized fun append(p: CurvePoint) {
        val f = file ?: run { mem += p; return }
        f.parentFile?.mkdirs()
        f.appendText(p.toJson().toString() + "\n")
    }

    fun nextRound(): Int = (points().maxOfOrNull { it.round } ?: 0) + 1

    /** Cumulative net score after each round (champion's score; it only moves on acceptance). */
    fun cumulative(): List<Pair<Int, Double>> {
        var best = Double.NaN
        return points().sortedBy { it.round }.map { p ->
            if (best.isNaN() || (p.accepted && p.netScore > best)) best = if (best.isNaN()) p.netScore - p.gain else p.netScore
            if (p.accepted) best = p.netScore
            p.round to best
        }
    }

    data class Fit(val a: Double, val b: Double, val r2: Double, val n: Int) {
        val logarithmic: Boolean get() = n >= 5 && b > 0 && r2 >= 0.6
        fun predict(round: Int) = a + b * ln(round.toDouble())
    }

    /** Least squares y = a + b·ln(x) on the cumulative curve. */
    fun fit(points: List<Pair<Int, Double>> = cumulative()): Fit {
        val pts = points.filter { it.first >= 1 && !it.second.isNaN() }
        if (pts.size < 2) return Fit(pts.firstOrNull()?.second ?: 0.0, 0.0, 0.0, pts.size)
        val xs = pts.map { ln(it.first.toDouble()) }; val ys = pts.map { it.second }
        val mx = xs.average(); val my = ys.average()
        val sxx = xs.sumOf { (it - mx) * (it - mx) }
        val b = if (sxx == 0.0) 0.0 else xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / sxx
        val a = my - b * mx
        val ssTot = ys.sumOf { (it - my) * (it - my) }
        val ssRes = xs.indices.sumOf { val e = ys[it] - (a + b * xs[it]); e * e }
        val r2 = if (ssTot == 0.0) 0.0 else 1 - ssRes / ssTot
        return Fit(a, b, r2, pts.size)
    }

    fun csv(): String = "round,date,axis,heldout_pass,avg_cost_usd,avg_turns,net_score,accepted\n" +
        points().joinToString("\n") { p ->
            listOf(p.round, java.time.Instant.ofEpochMilli(p.at), p.axis, "%.4f".format(java.util.Locale.US, p.heldOutPass),
                "%.5f".format(java.util.Locale.US, p.avgCostUsd), "%.2f".format(java.util.Locale.US, p.avgTurns),
                "%.3f".format(java.util.Locale.US, p.netScore), p.accepted).joinToString(",")
        }
}

/**
 * Accepted configurations with their lineage (parent, axis, what changed, fresh held-out score). Parents for the next
 * round are drawn by 0.45·held-out + 0.35·child gain + 0.20·novelty; a MAP-Elites grid keeps one champion per
 * (task type × cost profile) cell so diversity is not lost to one global best. Every acceptance is a version: if the
 * next [WATCH_TASKS] real tasks go worse than before, the previous champion comes back automatically.
 */
class ChampionArchive(private val file: File?) {
    data class Entry(
        val config: EvolvableConfig,
        val axis: Int,
        val heldOut: Double,
        val netScore: Double,
        val avgCostUsd: Double,
        val childGain: Double = 0.0,
        val acceptedAt: Long = System.currentTimeMillis(),
        val cell: String = "all",
        /** Real task outcomes since this became champion (true = green). */
        val watch: List<Boolean> = emptyList(),
        val baselineSuccess: Double = Double.NaN,
        val retired: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject().put("config", config.toJson()).put("axis", axis).put("heldOut", heldOut)
            .put("netScore", netScore).put("avgCostUsd", avgCostUsd).put("childGain", childGain).put("acceptedAt", acceptedAt)
            .put("cell", cell).put("watch", JSONArray(watch)).put("baselineSuccess", if (baselineSuccess.isNaN()) JSONObject.NULL else baselineSuccess)
            .put("retired", retired)

        companion object {
            fun fromJson(o: JSONObject) = Entry(EvolvableConfig.fromJson(o.getJSONObject("config")), o.optInt("axis", 1), o.optDouble("heldOut"),
                o.optDouble("netScore"), o.optDouble("avgCostUsd"), o.optDouble("childGain", 0.0), o.optLong("acceptedAt"), o.optString("cell", "all"),
                o.optJSONArray("watch")?.let { a -> (0 until a.length()).map { a.optBoolean(it) } }.orEmpty(),
                if (o.isNull("baselineSuccess")) Double.NaN else o.optDouble("baselineSuccess", Double.NaN), o.optBoolean("retired"))
        }
    }

    private var cache: MutableList<Entry>? = null

    @Synchronized fun entries(): List<Entry> {
        cache?.let { return it.toList() }
        val list = ArrayList<Entry>()
        file?.takeIf { it.isFile }?.let { f ->
            runCatching { JSONArray(f.readText()) }.getOrNull()?.let { a -> for (i in 0 until a.length()) runCatching { list += Entry.fromJson(a.getJSONObject(i)) } }
        }
        cache = list
        return list.toList()
    }

    private fun write(list: List<Entry>) {
        cache = list.toMutableList()
        val f = file ?: return
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(JSONArray(list.map { it.toJson() }).toString())
        if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
    }

    /** The current champion (latest non-retired), or null before the first measured acceptance. */
    fun champion(): Entry? = entries().lastOrNull { !it.retired }

    @Synchronized fun accept(e: Entry, recentSuccess: Double) {
        val list = entries().toMutableList()
        val parentIdx = list.indexOfLast { it.config.id == e.config.parentId }
        if (parentIdx >= 0) list[parentIdx] = list[parentIdx].copy(childGain = list[parentIdx].childGain + (e.netScore - list[parentIdx].netScore).coerceAtLeast(0.0))
        list += e.copy(baselineSuccess = recentSuccess)
        write(list)
    }

    /**
     * Parent for the next round: weighted by held-out score, how much its children gained, and novelty (how rarely
     * it was a parent). Deterministic for a given [random].
     */
    fun pickParent(random: Random, noveltyWeight: Double = 0.20): EvolvableConfig? {
        val live = entries().filter { !it.retired }
        if (live.isEmpty()) return null
        val parentsCount = live.groupingBy { it.config.parentId }.eachCount()
        val maxGain = live.maxOf { it.childGain }.coerceAtLeast(1e-9)
        val weights = live.map { e ->
            val novelty = 1.0 / (1 + (parentsCount[e.config.id] ?: 0))
            0.45 * e.heldOut + 0.35 * (e.childGain / maxGain) + noveltyWeight * novelty + 1e-6
        }
        var r = random.nextDouble() * weights.sum()
        for (i in live.indices) { r -= weights[i]; if (r <= 0) return live[i].config }
        return live.last().config
    }

    /** One real task finished while [champion] was active; returns the champion to fall back to if it regressed. */
    @Synchronized fun recordRealTask(green: Boolean): EvolvableConfig? {
        val list = entries().toMutableList()
        val idx = list.indexOfLast { !it.retired }
        if (idx < 0) return null
        val cur = list[idx]
        val watch = (cur.watch + green).takeLast(WATCH_TASKS)
        list[idx] = cur.copy(watch = watch)
        val fallBack = if (watch.size >= WATCH_TASKS && !cur.baselineSuccess.isNaN() &&
            watch.count { it }.toDouble() / watch.size < cur.baselineSuccess - REGRESSION_MARGIN
        ) {
            list[idx] = list[idx].copy(retired = true)
            list.lastOrNull { !it.retired }?.config ?: EvolvableConfig.DEFAULT
        } else null
        write(list)
        return fallBack
    }

    companion object {
        const val WATCH_TASKS = 20
        const val REGRESSION_MARGIN = 0.15
    }
}

/**
 * One evolution round, measured for real:
 *  1. pick the axis ([AxisScheduler]) and a parent ([ChampionArchive.pickParent]), mutate it on that axis;
 *  2. run champion and candidate on a stratified sample of the selection side and on the fresh held-out slice,
 *     every scenario [REPEATS] times (noise), within [maxUsd];
 *  3. accept only if the candidate is better beyond noise on held-out (or as good and clearly cheaper);
 *  4. append one curve point either way.
 * Without an executor (no VPS) nothing runs: there are no simulated wins.
 */
class EvolutionRound(
    private val pool: ReplayScenarioPool,
    private val archive: ChampionArchive,
    private val curve: EvolutionCurve,
    private val executor: ScenarioExecutor,
    private val random: Random = Random.Default,
    private val choicesFor: (EvolvableConfig.Param) -> List<String> = { it.choices },
    /** Compounding mode: learned axis choice, crossover between champions, capability ledger (see Compounding.kt). */
    private val compounding: Boolean = false,
    private val ledger: CapabilityLedger? = null,
    /** Frozen, never-selected set: the only yardstick growth claims are made on (see [FrozenBenchmark]). */
    private val frozen: FrozenBenchmark? = null,
) {
    data class Outcome(val ran: Boolean, val accepted: Boolean, val point: CurvePoint?, val candidate: EvolvableConfig?, val reason: String, val spentUsd: Double)

    suspend fun run(recentRealSuccess: Double, maxUsd: Double = 1.0, sampleSize: Int = 36, now: Long = System.currentTimeMillis()): Outcome {
        val runnable = pool.all().filter { it.runnable }
        val frozenIds = frozen?.ensureFrozen(runnable).orEmpty()
        // The frozen set is never selected on and never part of held-out: evolution must not see it.
        val all = runnable.filter { it.id !in frozenIds }
        val heldOut = pool.freshHeldOut(now).filter { it.runnable && it.id !in frozenIds }
        val selectionPool = all.filter { it.id !in heldOut.map { h -> h.id }.toSet() && pool.isSelectionSide(it) }
        if (heldOut.size < NoiseAwareComparison.MIN_SCENARIOS / 2 || selectionPool.size < NoiseAwareComparison.MIN_SCENARIOS) {
            return Outcome(false, false, null, null, "Ölçüm seti henüz küçük: ${all.size} senaryo (${heldOut.size} taze). " +
                "Gerçek görevler bittikçe büyür; tur için en az ${NoiseAwareComparison.MIN_SCENARIOS} seçim + ${NoiseAwareComparison.MIN_SCENARIOS / 2} taze gerekir.", 0.0)
        }
        val champion = archive.champion()?.config ?: EvolvableConfig.DEFAULT
        // Only axes with something this device can actually vary (e.g. model choice needs two or more models).
        val mutableAxes = EvolvableConfig.MEASURED_AXES.filter { a ->
            EvolvableConfig.PARAMS.any { it.measured && it.axis == a && (it.type != EvolvableConfig.Type.CHOICE || choicesFor(it).size > 1) }
        }
        if (mutableAxes.isEmpty()) return Outcome(false, false, null, null, "Ölçülebilen ve değiştirilebilen parametre yok.", 0.0)
        val scheduler = AxisScheduler(curve.points(), mutableAxes)
        val history = curve.points()
        val open = scheduler.openAxes()
        val axis = if (compounding) AxisBandit.pick(history, open, open.filter { scheduler.saturated(it) }.toSet(), random) else scheduler.nextAxis()
        val parent = archive.pickParent(random, champion.double("meta.noveltyWeight")) ?: champion
        val round = curve.nextRound()
        // Every third round in compounding mode, try adding another axis's winning changes to the parent first.
        val crossed = if (compounding && round % CROSSOVER_EVERY == 0) {
            Crossover.partner(archive.entries(), axis)?.let { Crossover.combine(parent, it.config) }
        } else null
        val candidate = (crossed ?: parent.mutate(axis, random, champion.double("meta.mutationScale"), choicesFor))
            .withId("r$round-a$axis${if (crossed != null) "x" else ""}-${random.nextInt(1 shl 20).toString(16)}")
        if (candidate.diff(parent).isEmpty()) return Outcome(false, false, null, null, "Eksen $axis için değişecek parametre yok.", 0.0)

        var spent = 0.0
        suspend fun runSet(cfg: EvolvableConfig, set: List<ReplayScenario>): Map<String, List<ScenarioRun>> {
            val out = LinkedHashMap<String, MutableList<ScenarioRun>>()
            for (s in set) for (attempt in 0 until REPEATS) {
                if (spent >= maxUsd) return out
                val r = executor.run(s, cfg, attempt) ?: continue
                spent += r.costUsd
                out.getOrPut(s.id) { ArrayList() } += r
            }
            return out
        }
        val sel = pool.stratifiedSample(sampleSize, selectionPool, seed = round.toLong())
        val held = pool.stratifiedSample(sampleSize / 2, heldOut, seed = round.toLong())
        val champSel = runSet(champion, sel); val candSel = runSet(candidate, sel)
        // Cheap early stop: a candidate clearly worse on selection is not run on held-out.
        val selCmp = NoiseAwareComparison.compare(champSel, candSel)
        val champHeld = if (selCmp.meanDiff < -2 * selCmp.stdErr && selCmp.stdErr > 0) emptyMap() else runSet(champion, held)
        val candHeld = if (champHeld.isEmpty()) emptyMap() else runSet(candidate, held)
        (champSel + champHeld).values.flatten().forEach { pool.recordOutcome(it.scenarioId, it.passed) }
        (candSel + candHeld).values.flatten().forEach { pool.recordOutcome(it.scenarioId, it.passed) }
        pool.markUsedForSelection(sel.map { it.id })

        // Power: the paired difference over selection + fresh held-out together must beat 2 standard errors, AND the
        // fresh held-out slice alone must not get worse (that is what catches memorizing the selection set).
        val pooledCmp = NoiseAwareComparison.compare(champSel + champHeld, candSel + candHeld)
        val heldOnly = NoiseAwareComparison.compare(champHeld, candHeld, requireMin = false)
        val heldCmp = pooledCmp.copy(
            better = pooledCmp.better && heldOnly.meanDiff >= 0.0,
            cheaper = pooledCmp.cheaper && heldOnly.meanDiff >= -heldOnly.stdErr,
            reason = pooledCmp.reason + " · taze set: %+.1f puan".format(heldOnly.meanDiff * 100),
        )
        val mChampHeld = SetMetrics.of(champHeld.values.flatten()); val mCandHeld = SetMetrics.of(candHeld.values.flatten())
        val mChampSel = SetMetrics.of(champSel.values.flatten()); val mCandSel = SetMetrics.of(candSel.values.flatten())
        val costRatio = if (mChampHeld.avgCostUsd > 0) mCandHeld.avgCostUsd / mChampHeld.avgCostUsd else 1.0
        val champScore = NetScore.of(mChampHeld, mChampSel, 1.0)
        val candScore = NetScore.of(mCandHeld, mCandSel, costRatio)
        val accepted = champHeld.isNotEmpty() && (heldCmp.better || heldCmp.cheaper) && candScore > champScore
        val reason = if (champHeld.isEmpty()) "Seçim setinde açıkça kötü (${selCmp.reason}); taze sete geçilmedi." else heldCmp.reason
        val point = CurvePoint(round, now, axis, (if (accepted) mCandHeld else mChampHeld).passRate,
            (if (accepted) mCandHeld else mChampHeld).avgCostUsd, (if (accepted) mCandHeld else mChampHeld).avgTurns,
            if (accepted) candScore else champScore, accepted, if (accepted) candScore - champScore else 0.0,
            "eksen $axis: " + candidate.diff(parent).keys.joinToString() + " · " + reason)
        curve.append(point)
        ledger?.let { lg ->
            val byId = all.associateBy { it.id }
            val winner = if (accepted) candSel + candHeld else champSel + champHeld
            val passed = winner.filterValues { runs -> runs.any { it.passed } }.keys.mapNotNull { id ->
                byId[id]?.let { sc -> id to lg.weight(sc.difficulty, if (sc.outcomes.isEmpty()) 0.5 else sc.outcomes.count { it }.toDouble() / sc.outcomes.size) }
            }.toMap()
            lg.record(round, passed, all.size, now)
        }
        if (accepted) {
            archive.accept(ChampionArchive.Entry(candidate, axis, mCandHeld.passRate, candScore, mCandHeld.avgCostUsd), recentRealSuccess)
        }
        // Measure on the frozen set when the champion changed, and once at the start as a baseline.
        frozen?.let { fz ->
            if (frozenIds.isNotEmpty() && (accepted || fz.points().isEmpty())) {
                val measured = fz.measure(round, if (accepted) candidate else champion, runnable, executor, (maxUsd - spent).coerceAtLeast(0.0), now)
                if (measured != null) spent += measured.costUsd
            }
        }
        return Outcome(true, accepted, point, candidate, reason, spent)
    }

    companion object {
        const val REPEATS = 2
        const val CROSSOVER_EVERY = 3
    }
}
