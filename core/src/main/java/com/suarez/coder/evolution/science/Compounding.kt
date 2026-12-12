package com.suarez.coder.evolution.science

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/*
 * Compounding evolution: the pieces that turn a bounded, logarithmic score curve into compounding growth.
 *
 *  - [AxisBandit]: the improver learns which kind of change pays (Thompson sampling over the open axes) instead of
 *    walking the axes in a fixed order. This is the "improves its own improvement" step.
 *  - [Crossover]: two champions that won on different axes are combined, so independent gains add up instead of
 *    replacing each other.
 *  - [CapabilityLedger]: coverage only (difficulty-weighted scenarios ever solved; grows with the pool, so it is not
 *    a growth measure). Growth is measured on [FrozenBenchmark]: pass rate (bounded, logarithmic) and solved tasks
 *    per dollar (unbounded), and [ExponentialFit.ofEfficiency] says whether
 *    it does, with a doubling time.
 *  - [CompoundingBudget]: rounds per day follow measured return per dollar; good rounds buy more rounds, always under
 *    the user's daily cap.
 *
 * Nothing here simulates a win: every number comes from rounds that really ran.
 */

/** Thompson sampling over evolution axes. Reward = accepted round; ties broken by mean net gain. */
object AxisBandit {
    data class Arm(val axis: Int, val accepts: Int, val rejects: Int, val meanGain: Double)

    fun arms(history: List<CurvePoint>, axes: List<Int>): List<Arm> = axes.map { a ->
        val on = history.filter { it.axis == a }
        val acc = on.filter { it.accepted }
        Arm(a, acc.size, on.size - acc.size, if (acc.isEmpty()) 0.0 else acc.sumOf { it.gain } / acc.size)
    }

    /**
     * Picks one of [open] axes. Each arm draws from Beta(accepts+1, rejects+1) scaled by (1 + mean gain / 10), so an
     * axis that wins often and by a lot is chosen most, while a rarely tried axis still gets explored.
     * Axes in [saturated] are only drawn when every open axis is saturated.
     */
    fun pick(history: List<CurvePoint>, open: List<Int>, saturated: Set<Int>, random: Random): Int {
        require(open.isNotEmpty())
        val live = open.filter { it !in saturated }.ifEmpty { open }
        return arms(history, live).maxByOrNull { arm ->
            betaSample(arm.accepts + 1.0, arm.rejects + 1.0, random) * (1.0 + max(0.0, arm.meanGain) / 10.0)
        }!!.axis
    }

    /** Beta(a, b) as X/(X+Y) with X~Gamma(a), Y~Gamma(b) (Marsaglia-Tsang). */
    fun betaSample(a: Double, b: Double, random: Random): Double {
        val x = gamma(a, random); val y = gamma(b, random)
        return if (x + y == 0.0) 0.5 else x / (x + y)
    }

    private fun gamma(shape: Double, random: Random): Double {
        if (shape < 1.0) return gamma(shape + 1.0, random) * Math.pow(random.nextDouble().coerceAtLeast(1e-12), 1.0 / shape)
        val d = shape - 1.0 / 3.0
        val c = 1.0 / sqrt(9.0 * d)
        while (true) {
            var x: Double; var v: Double
            do {
                x = gaussian(random); v = 1.0 + c * x
            } while (v <= 0.0)
            v = v * v * v
            val u = random.nextDouble()
            if (u < 1.0 - 0.0331 * x * x * x * x) return d * v
            if (ln(u.coerceAtLeast(1e-300)) < 0.5 * x * x + d * (1.0 - v + ln(v))) return d * v
        }
    }

    private fun gaussian(random: Random): Double {
        val u1 = random.nextDouble().coerceAtLeast(1e-12); val u2 = random.nextDouble()
        return sqrt(-2.0 * ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2)
    }
}

/** Combines what two champions changed relative to the default, preferring [primary] on conflicts. */
object Crossover {
    /**
     * Child = DEFAULT + changes of [secondary] + changes of [primary] (primary wins where both changed a key).
     * Null when the child would equal [primary] (nothing new to combine).
     */
    fun combine(primary: EvolvableConfig, secondary: EvolvableConfig, base: EvolvableConfig = EvolvableConfig.DEFAULT): EvolvableConfig? {
        val fromSecondary = secondary.values.filter { (k, v) -> base.values[k] != v }
        val merged = LinkedHashMap(primary.values)
        var changed = false
        for ((k, v) in fromSecondary) {
            val primaryChanged = primary.values[k] != base.values[k]
            if (!primaryChanged && merged[k] != v) { merged[k] = v; changed = true }
        }
        return if (!changed) null else EvolvableConfig(merged, parentId = primary.id)
    }

    /** The partner: the best non-retired archive entry that won on a different axis than [primaryAxis]. */
    fun partner(entries: List<ChampionArchive.Entry>, primaryAxis: Int): ChampionArchive.Entry? =
        entries.filter { !it.retired && it.axis != primaryAxis }.maxByOrNull { it.netScore }
}

/**
 * Unbounded capability: after each round, the difficulty-weighted count of scenarios the champion passed in that
 * round, added to a running total of distinct solved scenarios. The pool grows with real work, so the total can keep
 * rising; whether it compounds is a measured question for [ExponentialFit].
 */
class CapabilityLedger(private val file: File?) {
    data class Point(val round: Int, val at: Long, val capability: Double, val solved: Int, val poolSize: Int)

    private val mem = ArrayList<Point>()
    private val solvedMem = LinkedHashMap<String, Double>()

    @Synchronized fun points(): List<Point> {
        val f = file ?: return mem.toList()
        val pf = File(f.parentFile, f.name + ".points")
        if (!pf.isFile) return emptyList()
        return pf.readLines().mapNotNull { l -> runCatching { JSONObject(l).let { Point(it.getInt("round"), it.getLong("at"), it.getDouble("capability"), it.getInt("solved"), it.getInt("pool")) } }.getOrNull() }
    }

    @Synchronized private fun solved(): MutableMap<String, Double> {
        val f = file ?: return solvedMem
        if (!f.isFile) return LinkedHashMap()
        val o = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return LinkedHashMap()
        return LinkedHashMap<String, Double>().also { m -> o.keys().forEach { k -> m[k] = o.getDouble(k) } }
    }

    /** Weight of a scenario: its difficulty (1-3) times how rare a pass is on it (harder-to-pass counts more). */
    fun weight(difficulty: Int, historicalPassRate: Double): Double =
        difficulty.coerceIn(1, 5) * (1.0 + (1.0 - historicalPassRate.coerceIn(0.0, 1.0)))

    /**
     * Records the scenarios the champion (or accepted candidate) passed this round. A scenario counts once, at its
     * highest weight seen; the capability is the sum.
     */
    @Synchronized fun record(round: Int, passed: Map<String, Double>, poolSize: Int, now: Long = System.currentTimeMillis()): Point {
        val s = solved()
        for ((id, w) in passed) s[id] = max(s[id] ?: 0.0, w)
        val p = Point(round, now, s.values.sum(), s.size, poolSize)
        val f = file
        if (f == null) {
            solvedMem.clear(); solvedMem.putAll(s); mem += p
        } else {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(JSONObject(s as Map<*, *>).toString())
            if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
            File(f.parentFile, f.name + ".points").appendText(
                JSONObject().put("round", p.round).put("at", p.at).put("capability", p.capability).put("solved", p.solved).put("pool", p.poolSize).toString() + "\n",
            )
        }
        return p
    }

    fun csv(): String = "round,date,capability,solved,pool\n" + points().joinToString("\n") {
        "${it.round},${java.time.Instant.ofEpochMilli(it.at)},${"%.2f".format(java.util.Locale.US, it.capability)},${it.solved},${it.poolSize}"
    }
}

/**
 * The honest yardstick for growth: a FROZEN set of scenarios that evolution never selects on, never samples for its
 * held-out slice, and that never changes once chosen. Every new champion (and the first one, as a baseline) is run
 * on it once per scenario. Two curves come out:
 *  - pass rate on the frozen set: bounded by 100%, so it can only grow logarithmically (that is what it should do);
 *  - solved tasks per dollar on the same set: unbounded, the only measure that can honestly compound.
 * [CapabilityLedger] stays as "coverage" (distinct scenarios ever solved); it grows with the pool, so no growth claim
 * is made from it.
 */
class FrozenBenchmark(private val file: File?) {
    data class Point(val round: Int, val at: Long, val passRate: Double, val solved: Int, val n: Int, val costUsd: Double) {
        val solvedPerUsd: Double get() = if (costUsd > 0) solved / costUsd else 0.0
        val usdPerSolved: Double get() = if (solved > 0) costUsd / solved else Double.POSITIVE_INFINITY
        fun toJson(): JSONObject = JSONObject().put("round", round).put("at", at).put("passRate", passRate).put("solved", solved)
            .put("n", n).put("costUsd", costUsd)

        companion object {
            fun fromJson(o: JSONObject) = Point(o.getInt("round"), o.getLong("at"), o.getDouble("passRate"), o.getInt("solved"),
                o.getInt("n"), o.getDouble("costUsd"))
        }
    }

    private var memIds: Set<String> = emptySet()
    private val memPoints = ArrayList<Point>()
    private val idsFile get() = file
    private val pointsFile get() = file?.let { File(it.parentFile, it.name + ".points") }

    @Synchronized fun ids(): Set<String> {
        val f = idsFile ?: return memIds
        if (!f.isFile) return emptySet()
        val a = runCatching { JSONArray(f.readText()) }.getOrNull() ?: return emptySet()
        return (0 until a.length()).map { a.getString(it) }.toSet()
    }

    /**
     * Freezes the set once the pool is big enough to spare it: [FRACTION] of the pool, between [MIN_SIZE] and
     * [MAX_SIZE], chosen by SHA-256 of the id (no cherry-picking). Never changes afterwards.
     */
    @Synchronized fun ensureFrozen(pool: List<ReplayScenario>): Set<String> {
        val have = ids()
        if (have.isNotEmpty() || pool.size < MIN_POOL) return have
        val n = (pool.size * FRACTION).toInt().coerceIn(MIN_SIZE, MAX_SIZE)
        val chosen = pool.sortedBy { ReplayScenario.sha256("frozen:" + it.id) }.take(n).map { it.id }.toSet()
        val f = idsFile
        if (f == null) memIds = chosen else { f.parentFile?.mkdirs(); f.writeText(JSONArray(chosen.sorted()).toString()) }
        return chosen
    }

    @Synchronized fun points(): List<Point> {
        val pf = pointsFile ?: return memPoints.toList()
        if (!pf.isFile) return emptyList()
        return pf.readLines().mapNotNull { l -> runCatching { Point.fromJson(JSONObject(l)) }.getOrNull() }
    }

    @Synchronized fun record(p: Point) {
        val pf = pointsFile
        if (pf == null) memPoints += p else { pf.parentFile?.mkdirs(); pf.appendText(p.toJson().toString() + "\n") }
    }

    /** One run per frozen scenario with [config]; recorded only when every scenario ran (a partial set is not the set). */
    suspend fun measure(round: Int, config: EvolvableConfig, pool: List<ReplayScenario>, executor: ScenarioExecutor, budgetUsd: Double,
                        now: Long = System.currentTimeMillis()): Point? {
        val set = pool.filter { it.id in ids() }
        if (set.isEmpty()) return null
        var cost = 0.0
        var solved = 0
        for (s in set) {
            if (cost >= budgetUsd) return null
            val r = executor.run(s, config, 0) ?: return null
            cost += r.costUsd
            if (r.passed) solved++
        }
        return Point(round, now, solved.toDouble() / set.size, solved, set.size, cost).also { record(it) }
    }

    companion object {
        const val MIN_POOL = 20
        const val FRACTION = 0.25
        const val MIN_SIZE = 5
        const val MAX_SIZE = 12
    }
}

/** y = a·e^(b·x) by least squares on ln(y); "compounding" needs b > 0, R² ≥ 0.7 and at least 5 points. */
object ExponentialFit {
    data class Fit(val a: Double, val b: Double, val r2: Double, val n: Int) {
        val compounding: Boolean get() = n >= 5 && b > 0 && r2 >= 0.7
        /** Rounds for the capability to double (infinite when not growing). */
        val doublingRounds: Double get() = if (b > 0) ln(2.0) / b else Double.POSITIVE_INFINITY
        fun predict(x: Double) = a * exp(b * x)
    }

    fun fit(points: List<Pair<Double, Double>>): Fit {
        val pts = points.filter { it.second > 0 && it.first.isFinite() }
        if (pts.size < 2) return Fit(pts.firstOrNull()?.second ?: 0.0, 0.0, 0.0, pts.size)
        val xs = pts.map { it.first }; val ys = pts.map { ln(it.second) }
        val mx = xs.average(); val my = ys.average()
        val sxx = xs.sumOf { (it - mx) * (it - mx) }
        val b = if (sxx == 0.0) 0.0 else xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / sxx
        val lnA = my - b * mx
        val ssTot = ys.sumOf { (it - my) * (it - my) }
        val ssRes = xs.indices.sumOf { val e = ys[it] - (lnA + b * xs[it]); e * e }
        return Fit(exp(lnA), b, if (ssTot == 0.0) 0.0 else 1 - ssRes / ssTot, pts.size)
    }

    /** Coverage only: the cumulative ledger grows with the pool, so its fit says nothing about improvement. */
    fun ofLedger(points: List<CapabilityLedger.Point>): Fit = fit(points.map { it.round.toDouble() to it.capability })

    /** The growth claim: solved frozen-set tasks per dollar, round by round (straight line on a log scale = exponential). */
    fun ofEfficiency(points: List<FrozenBenchmark.Point>): Fit = fit(points.map { it.round.toDouble() to it.solvedPerUsd })
}

/**
 * Rounds allowed today. Base [baseRounds]; every recent net point per dollar adds rounds (positive feedback), a run of
 * rejections takes them away. Always bounded by what the daily USD cap pays for and by [maxRounds].
 */
object CompoundingBudget {
    data class Plan(val rounds: Int, val gainPerUsd: Double, val reason: String)

    fun plan(history: List<CurvePoint>, dailyCapUsd: Double, spentTodayUsd: Double, roundCostUsd: Double, baseRounds: Int = 1, maxRounds: Int = 12, window: Int = 10): Plan {
        val left = (dailyCapUsd - spentTodayUsd).coerceAtLeast(0.0)
        val affordable = if (roundCostUsd <= 0) maxRounds else (left / roundCostUsd).toInt()
        if (affordable <= 0) return Plan(0, 0.0, "Günlük bütçe doldu")
        val recent = history.sortedBy { it.round }.takeLast(window)
        val spent = recent.sumOf { max(it.avgCostUsd, 0.0) } * 2 * EvolutionRound.REPEATS * 12
        val gain = recent.sumOf { it.gain }
        val gpu = if (spent > 0) gain / spent else 0.0
        val misses = recent.reversed().takeWhile { !it.accepted }.size
        val boost = when {
            recent.isEmpty() -> 0
            gpu >= 20 -> 3
            gpu >= 5 -> 2
            gpu > 0 -> 1
            else -> 0
        }
        val damp = if (misses >= AxisScheduler.MAX_MISSES) 1 else 0
        val rounds = min(min(maxRounds, affordable), max(1, baseRounds * (1 shl boost) - damp))
        val reason = "Son ${recent.size} tur: %.1f puan / $ → %d tur (bütçe %d tura yetiyor)".format(java.util.Locale.US, gpu, rounds, affordable)
        return Plan(rounds, gpu, reason)
    }
}

/** Plain JSON view of the compounding state for the UI and the repo report. */
object CompoundingReport {
    fun json(curve: List<CurvePoint>, ledger: List<CapabilityLedger.Point>, plan: CompoundingBudget.Plan?, axes: List<Int>,
             frozen: List<FrozenBenchmark.Point> = emptyList()): JSONObject {
        val fit = ExponentialFit.ofEfficiency(frozen)
        val last = frozen.lastOrNull()
        val arms = AxisBandit.arms(curve, axes)
        return JSONObject()
            .put("frozenPassRate", last?.passRate ?: JSONObject.NULL)
            .put("frozenN", last?.n ?: 0)
            .put("solvedPerUsd", last?.solvedPerUsd ?: JSONObject.NULL)
            .put("measurements", frozen.size)
            .put("coverageSolved", ledger.lastOrNull()?.solved ?: 0)
            .put("pool", ledger.lastOrNull()?.poolSize ?: 0)
            .put("compounding", fit.compounding)
            .put("growthPerRound", fit.b)
            .put("doublingRounds", if (fit.doublingRounds.isFinite()) fit.doublingRounds else JSONObject.NULL)
            .put("r2", fit.r2)
            .put("roundsToday", plan?.rounds ?: 0)
            .put("planReason", plan?.reason ?: "")
            .put("arms", JSONArray(arms.map { JSONObject().put("axis", it.axis).put("accepts", it.accepts).put("rejects", it.rejects).put("meanGain", it.meanGain) }))
    }
}
