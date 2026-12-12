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
 *  - [ProbeSet] + [CapabilityLedger]: the champion measured on a frozen set it never trained on: pass rate (bounded,
 *    logarithmic at best) and solved tasks per dollar (unbounded). [ExponentialFit] is applied only to the latter.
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
 * A frozen probe set: scenarios picked once from the 30% side that selection never sees, then never changed, never
 * used for selection and never part of the fresh held-out slice. Every champion is measured on the same set, so the
 * numbers on it are comparable across rounds. (The old capability ledger counted distinct solved scenarios in a pool
 * that keeps growing, which rises even when nothing improves.)
 */
class ProbeSet(private val file: File?) {
    private var mem: Set<String>? = null

    @Synchronized fun ids(): Set<String> {
        mem?.let { return it }
        val f = file ?: return emptySet()
        if (!f.isFile) return emptySet()
        val a = runCatching { JSONObject(f.readText()).getJSONArray("ids") }.getOrNull() ?: return emptySet()
        return (0 until a.length()).map { a.getString(it) }.toSet().also { mem = it }
    }

    /**
     * Freezes the set the first time [candidates] (runnable, non-selection-side scenarios) has at least [MIN_SIZE]
     * entries; afterwards always returns the same ids, whatever the pool does.
     */
    @Synchronized fun ensure(pool: ReplayScenarioPool, candidates: List<ReplayScenario>, size: Int = DEFAULT_SIZE): Set<String> {
        val have = ids()
        if (have.isNotEmpty()) return have
        if (candidates.size < MIN_SIZE) return emptySet()
        val picked = pool.stratifiedSample(minOf(size, candidates.size), candidates, seed = 7L).map { it.id }.toSet()
        mem = picked
        file?.let { f ->
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(JSONObject().put("v", 1).put("frozenAt", System.currentTimeMillis()).put("ids", JSONArray(picked.toList())).toString())
            if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
        }
        return picked
    }

    companion object {
        const val MIN_SIZE = 12
        const val DEFAULT_SIZE = 24
    }
}

/**
 * The honest progress record: the champion's pass rate and cost per SOLVED task on the frozen [ProbeSet].
 *  - [Point.capability] is the pass rate in percent; it is bounded, so it can only grow logarithmically.
 *  - [Point.solvedPerUsd] (solved tasks per dollar) is unbounded: cheaper models, better routing and caching keep
 *    multiplying it. This is the only curve [ExponentialFit] is applied to: "compounding" means the cost of a solved
 *    task keeps halving while the pass rate holds.
 */
class CapabilityLedger(private val file: File?) {
    data class Point(
        val round: Int,
        val at: Long,
        /** Pass rate on the probe set, 0-100. */
        val capability: Double,
        val solved: Int,
        /** Probe scenarios that ran this time. */
        val poolSize: Int,
        val usdPerSolved: Double = Double.NaN,
        val solvedPerUsd: Double = 0.0,
        val championId: String = "",
    )

    private val mem = ArrayList<Point>()

    private fun pointsFile(f: File) = File(f.parentFile, f.name + ".points")

    @Synchronized fun points(): List<Point> {
        val f = file ?: return mem.toList()
        val pf = pointsFile(f)
        if (!pf.isFile) return emptyList()
        return pf.readLines().mapNotNull { l ->
            runCatching {
                val o = JSONObject(l)
                // Lines written before the probe set measured a growing pool, not capability: they are not comparable.
                if (!o.optBoolean("probe")) return@runCatching null
                Point(o.getInt("round"), o.getLong("at"), o.getDouble("capability"), o.getInt("solved"), o.getInt("pool"),
                    o.optDouble("usdPerSolved", Double.NaN), o.optDouble("solvedPerUsd", 0.0), o.optString("champion"))
            }.getOrNull()
        }
    }

    /** Records one measurement of [championId] on the probe set. */
    @Synchronized fun record(round: Int, probeRuns: List<ScenarioRun>, championId: String, now: Long = System.currentTimeMillis()): Point {
        val solved = probeRuns.count { it.passed }
        val usd = probeRuns.sumOf { it.costUsd.coerceAtLeast(0.0) }
        val p = Point(
            round, now,
            capability = if (probeRuns.isEmpty()) 0.0 else 100.0 * solved / probeRuns.size,
            solved = solved, poolSize = probeRuns.size,
            usdPerSolved = if (solved == 0) Double.NaN else usd / solved,
            solvedPerUsd = if (usd <= 0.0) 0.0 else solved / usd,
            championId = championId,
        )
        val f = file
        if (f == null) { mem += p; return p }
        f.parentFile?.mkdirs()
        pointsFile(f).appendText(
            JSONObject().put("probe", true).put("round", p.round).put("at", p.at).put("capability", p.capability).put("solved", p.solved)
                .put("pool", p.poolSize).put("usdPerSolved", if (p.usdPerSolved.isNaN()) JSONObject.NULL else p.usdPerSolved)
                .put("solvedPerUsd", p.solvedPerUsd).put("champion", p.championId).toString() + "\n",
        )
        return p
    }

    fun csv(): String = "round,date,pass_pct,solved,probe_size,usd_per_solved,solved_per_usd\n" + points().joinToString("\n") {
        listOf(it.round, java.time.Instant.ofEpochMilli(it.at), "%.2f".format(java.util.Locale.US, it.capability), it.solved, it.poolSize,
            if (it.usdPerSolved.isNaN()) "" else "%.5f".format(java.util.Locale.US, it.usdPerSolved),
            "%.3f".format(java.util.Locale.US, it.solvedPerUsd)).joinToString(",")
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

    /** Fitted on solved tasks per dollar (unbounded), never on the bounded pass rate. */
    fun ofLedger(points: List<CapabilityLedger.Point>): Fit = fit(points.map { it.round.toDouble() to it.solvedPerUsd })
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
    fun json(curve: List<CurvePoint>, ledger: List<CapabilityLedger.Point>, plan: CompoundingBudget.Plan?, axes: List<Int>): JSONObject {
        val fit = ExponentialFit.ofLedger(ledger)
        val arms = AxisBandit.arms(curve, axes)
        return JSONObject()
            .put("capability", ledger.lastOrNull()?.capability ?: 0.0)
            .put("usdPerSolved", ledger.lastOrNull()?.usdPerSolved?.takeIf { !it.isNaN() } ?: JSONObject.NULL)
            .put("solvedPerUsd", ledger.lastOrNull()?.solvedPerUsd ?: 0.0)
            .put("solved", ledger.lastOrNull()?.solved ?: 0)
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
