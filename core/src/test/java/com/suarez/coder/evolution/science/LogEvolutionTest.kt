package com.suarez.coder.evolution.science

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.random.Random

class LogEvolutionTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun sc(i: Int, cat: String = "bugfix", diff: Int = 1, at: Long = 0L, used: Boolean = true, outcomes: List<Boolean> = emptyList(), red: Boolean = false) =
        ReplayScenario("s$i", "me/app", "abcdef$i".padEnd(12, '0').take(12).replace(Regex("[^0-9a-f]"), "a"), "görev $i",
            listOf("A$i.kt"), "./gradlew test", category = cat, difficulty = diff, createdAt = at, sourceTaskId = "t$i",
            outcomes = outcomes, usedForSelection = used, redThenFixed = red)

    @Test fun poolKeepsRunnableUniqueAndCapsPerCellKeepingCanariesAndRedThenFixed() {
        val pool = ReplayScenarioPool(tmp.newFile("pool.json").also { it.delete() })
        assertTrue(pool.add(sc(1)))
        assertFalse(pool.add(sc(1)))                                      // same id
        assertFalse(pool.add(sc(2).copy(sourceTaskId = "t1")))           // same task
        assertFalse(pool.add(sc(3).copy(baseSha = "main")))              // not runnable
        for (i in 10 until 10 + ReplayScenarioPool.PER_CELL_CAP + 15) {
            val outs = when { i % 3 == 0 -> List(6) { true }; i % 3 == 1 -> List(6) { it % 2 == 0 }; else -> List(6) { false } }
            pool.add(sc(i, outcomes = outs, red = i == 11))
        }
        val cell = pool.all().filter { it.cell == "bugfix:1" }
        assertEquals(ReplayScenarioPool.PER_CELL_CAP, cell.size)
        assertTrue(cell.any { it.id == "s11" })                           // red-then-fixed always stays
        assertTrue(cell.count { it.alwaysPasses } >= (ReplayScenarioPool.PER_CELL_CAP * ReplayScenarioPool.CANARY_SHARE).toInt() - 1)
        assertTrue(cell.count { it.informativeness > 0.2 } > cell.count { it.outcomes.isNotEmpty() && it.outcomes.none { o -> o } })
        // Reload from disk.
        assertEquals(pool.size(), ReplayScenarioPool(tmp.root.resolve("pool.json")).size())
    }

    @Test fun damagedPoolFileIsQuarantinedNotOverwritten() {
        val f = tmp.newFile("bad.json").apply { writeText("{not json") }
        val pool = ReplayScenarioPool(f)
        assertEquals(0, pool.size())
        assertTrue(tmp.root.listFiles()!!.any { it.name.startsWith("bad.json.corrupt-") })
    }

    @Test fun stratifiedSampleCoversEveryCellAndFreshHeldOutIsNewAndUnused() {
        val pool = ReplayScenarioPool(null)
        val now = 10L * 24 * 3_600_000L
        listOf("bugfix", "ui", "build").forEachIndexed { c, cat -> repeat(6) { pool.add(sc(c * 10 + it, cat, 1 + it % 2, at = now - 3_600_000L, used = it % 2 == 0)) } }
        pool.add(sc(99, "test", 3, at = 0L, used = false))                // old: not fresh
        val sample = pool.stratifiedSample(6)
        assertEquals(6, sample.size)
        assertTrue(sample.map { it.cell }.toSet().size >= 5)
        val fresh = pool.freshHeldOut(now)
        assertTrue(fresh.isNotEmpty() && fresh.all { !it.usedForSelection && now - it.createdAt <= ReplayScenarioPool.FRESH_MS })
        assertFalse(fresh.any { it.id == "s99" })
    }

    private val ALL_AXES = (1..AxisScheduler.LAST_AXIS).toList()

    @Test fun unmeasuredParametersAreNeverMutatedAndTheirAxesStayClosed() {
        val r = Random(9)
        var c = EvolvableConfig.DEFAULT
        repeat(300) { c = c.mutate(1 + it % AxisScheduler.LAST_AXIS, r, 0.5) }
        assertTrue(c.diff(EvolvableConfig.DEFAULT).keys.all { EvolvableConfig.param(it).measured })
        assertEquals(EvolvableConfig.MEASURED_AXES.first(), AxisScheduler(emptyList()).openAxes().single())
        assertTrue(AxisScheduler(emptyList()).openAxes().all { it in EvolvableConfig.MEASURED_AXES })
    }

    @Test fun aCandidateAlwaysDiffersFromItsParent() {
        repeat(200) { assertTrue("seed $it", EvolvableConfig.DEFAULT.mutate(5, Random(it)).diff(EvolvableConfig.DEFAULT).isNotEmpty()) }
    }

    @Test fun configMutatesOnlyItsAxisInsideBounds() {
        val r = Random(4)
        var c = EvolvableConfig.DEFAULT
        repeat(200) {
            val n = c.mutate(5, r, 0.5)
            val changed = n.diff(c).keys
            assertTrue(changed.all { EvolvableConfig.param(it).axis == 5 && EvolvableConfig.param(it).measured })
            EvolvableConfig.PARAMS.filter { it.type == EvolvableConfig.Type.INT }.forEach { p -> assertTrue(n.int(p.name) in p.min.toInt()..p.max.toInt()) }
            EvolvableConfig.PARAMS.filter { it.type == EvolvableConfig.Type.DOUBLE }.forEach { p -> assertTrue(n.double(p.name) in p.min..p.max) }
            c = n
        }
        val back = EvolvableConfig.fromJson(c.withId("x").toJson())
        assertEquals(c.values, back.values)
        val choice = EvolvableConfig.DEFAULT.mutate(2, Random(1), 0.3) { p -> if (p.type == EvolvableConfig.Type.CHOICE) listOf("a/m1", "b/m2") else p.choices }
        assertTrue(choice.diff(EvolvableConfig.DEFAULT).isNotEmpty())
        assertEquals(EvolvableConfig.DEFAULT, EvolvableConfig.load(tmp.newFile("none.json")))
    }

    private fun runs(id: String, passes: List<Boolean>, cost: Double = 0.01) = passes.map { ScenarioRun(id, it, cost, 3) }

    @Test fun noiseIsNotAWinButAClearGainOrSameForLessIs() {
        val ids = (1..20).map { "s$it" }
        val champ = ids.associateWith { runs(it, listOf(it.hashCode() % 2 == 0, it.hashCode() % 3 == 0)) }
        val same = ids.associateWith { champ[it]!! }
        assertFalse(NoiseAwareComparison.compare(champ, same).better)
        val oneLucky = ids.associateWith { if (it == "s1") runs(it, listOf(true, true)) else champ[it]!! }
        assertFalse(NoiseAwareComparison.compare(champ, oneLucky).better)
        val clearly = ids.associateWith { runs(it, listOf(true, true)) }
        assertTrue(NoiseAwareComparison.compare(champ, clearly).better)
        val cheaper = ids.associateWith { champ[it]!!.map { r -> r.copy(costUsd = 0.005) } }
        val c = NoiseAwareComparison.compare(champ, cheaper)
        assertTrue(!c.better && c.cheaper)
        assertFalse(NoiseAwareComparison.compare(champ.entries.take(3).associate { it.toPair() }, clearly).better) // too few
    }

    @Test fun aLowerAverageCostInsideTheNoiseIsNotCheaper() {
        val ids = (1..20).map { "s$it" }
        val champ = ids.associateWith { runs(it, listOf(true, false), cost = 1.0) }
        // 13% lower on average, but driven by three lucky scenarios; most cost more: noise, not a cheaper config.
        val noisy = ids.associateWith { id ->
            val c = when (id) { "s1", "s2", "s3" -> 0.01; else -> 1.02 }
            champ[id]!!.map { r -> r.copy(costUsd = c) }
        }
        val r = NoiseAwareComparison.compare(champ, noisy)
        assertFalse(r.cheaper)
        // The same 15% everywhere is a real saving.
        val steady = ids.associateWith { champ[it]!!.map { r2 -> r2.copy(costUsd = 0.85) } }
        assertTrue(NoiseAwareComparison.compare(champ, steady).cheaper)
    }

    private fun point(r: Int, axis: Int, accepted: Boolean, gain: Double) = CurvePoint(r, r.toLong(), axis, 0.5, 0.01, 3.0, 50.0 + gain, accepted, gain)

    @Test fun axesOpenOneByOneWhenTheOpenOnesPlateau() {
        assertEquals(listOf(1), AxisScheduler(emptyList(), ALL_AXES).openAxes())
        val small = (1..5).map { point(it, 1, true, 0.05) }
        assertTrue(AxisScheduler(small, ALL_AXES).saturated(1))
        assertEquals(listOf(1, 2), AxisScheduler(small, ALL_AXES).openAxes())
        assertEquals(2, AxisScheduler(small, ALL_AXES).nextAxis())
        val big = (1..5).map { point(it, 1, true, 2.0) }
        assertEquals(listOf(1), AxisScheduler(big, ALL_AXES).openAxes())
        val misses = (1..AxisScheduler.MAX_MISSES).map { point(it, 1, false, 0.0) }
        assertTrue(AxisScheduler(misses, ALL_AXES).saturated(1))
        assertFalse(AxisScheduler(misses, ALL_AXES).plateau())
    }

    @Test fun logarithmicGrowthIsRecognisedAndAFlatLineIsNot() {
        val curve = EvolutionCurve(null)
        val logPts = (1..30).map { it to 40.0 + 6.0 * ln(it.toDouble()) }
        val fit = curve.fit(logPts)
        assertTrue(abs(fit.b - 6.0) < 1e-6 && fit.r2 > 0.999 && fit.logarithmic)
        assertEquals(40.0 + 6.0 * ln(50.0), fit.predict(50), 1e-6)
        assertFalse(curve.fit((1..30).map { it to 50.0 }).logarithmic)
        val file = EvolutionCurve(tmp.newFile("curve.jsonl").also { it.delete() })
        file.append(point(1, 1, true, 1.0)); file.append(point(2, 1, false, 0.0))
        assertEquals(3, file.nextRound())
        assertTrue(file.csv().lines().size == 3 && file.csv().startsWith("round,date,axis"))
    }

    @Test fun archiveKeepsLineageAndFallsBackWhenRealTasksRegress() {
        val a = ChampionArchive(tmp.newFile("arch.json").also { it.delete() })
        assertNull(a.champion())
        val c1 = EvolvableConfig.DEFAULT.withId("c1")
        a.accept(ChampionArchive.Entry(c1, 1, 0.6, 60.0, 0.01), recentSuccess = 0.8)
        val c2 = c1.mutate(5, Random(2)).withId("c2")
        a.accept(ChampionArchive.Entry(c2, 1, 0.7, 70.0, 0.01), recentSuccess = 0.8)
        assertEquals("c2", a.champion()!!.config.id)
        assertTrue(a.entries().first { it.config.id == "c1" }.childGain > 0)
        assertNotNull(a.pickParent(Random(3)))
        repeat(ChampionArchive.WATCH_TASKS - 1) { assertNull(a.recordRealTask(it % 2 == 0)) }
        val back = a.recordRealTask(false)                                // 10/20 green < 0.8 - 0.15
        assertEquals("c1", back!!.id)
        assertEquals("c1", a.champion()!!.config.id)
    }

    /**
     * End to end with a deterministic fake world: the true pass probability peaks at gear3Files = 12 with the review
     * layer on (both reach the replay, so evolution is allowed to move them). Rounds must only ever accept real improvements, and the champion must get better.
     */
    @Test fun roundsAcceptOnlyRealImprovementsAndTheChampionImproves() = runBlocking {
        val pool = ReplayScenarioPool(null)
        val now = 100L * 24 * 3_600_000L
        repeat(40) { pool.add(sc(it, listOf("bugfix", "ui", "feature")[it % 3], 1 + it % 3, at = 0L, used = true)) }
        repeat(16) { pool.add(sc(100 + it, listOf("bugfix", "ui")[it % 2], 1, at = now - 1000, used = false)) }
        fun truth(c: EvolvableConfig): Double =
            (0.92 - 0.07 * abs(c.int("wheel.gear3Files") - 12) - (if (c.bool("core.review")) 0.0 else 0.12)).coerceIn(0.05, 0.95)
        val executor = ScenarioExecutor { s, c, attempt ->
            val u = (ReplayScenario.sha256("${s.id}|$attempt|${c.values}").take(8).toLong(16) % 10_000) / 10_000.0
            ScenarioRun(s.id, u < truth(c), 0.01, 3)
        }
        val archive = ChampionArchive(null)
        val curve = EvolutionCurve(null)
        val round = EvolutionRound(pool, archive, curve, executor, Random(11))
        val start = truth(EvolvableConfig.DEFAULT)
        var accepted = 0; var ran = 0
        repeat(25) { val o = round.run(0.8, maxUsd = 100.0, now = now); if (o.ran) ran++; if (o.accepted) accepted++ }
        val champ = archive.champion()?.config ?: EvolvableConfig.DEFAULT
        assertTrue("accepted=$accepted", accepted >= 1)
        assertTrue("champion ${truth(champ)} vs start $start", truth(champ) > start)
        // Every accepted step was a true improvement (no noise-driven acceptance).
        var best = start
        archive.entries().forEach { e -> assertTrue(truth(e.config) >= best - 0.02); best = maxOf(best, truth(e.config)) }
        assertEquals(ran, curve.points().size) // one curve point per round that ran (no silent rounds)
    }

    @Test fun theFrozenSetIsNeverSelectedOnAndMeasuresEachNewChampion() = runBlocking {
        val pool = ReplayScenarioPool(null)
        val now = 100L * 24 * 3_600_000L
        repeat(40) { pool.add(sc(it, listOf("bugfix", "ui", "feature")[it % 3], 1 + it % 3, at = 0L, used = true)) }
        repeat(16) { pool.add(sc(100 + it, listOf("bugfix", "ui")[it % 2], 1, at = now - 1000, used = false)) }
        val frozen = FrozenBenchmark(null)
        val seenInRounds = HashSet<String>()
        var measuring = false
        val executor = ScenarioExecutor { s, c, attempt ->
            if (!measuring) seenInRounds += s.id
            val good = c.int("wheel.gear3Files") >= 8
            val u = (ReplayScenario.sha256("${s.id}|$attempt|${c.values}").take(8).toLong(16) % 10_000) / 10_000.0
            ScenarioRun(s.id, u < (if (good) 0.9 else 0.4), 0.01, 3)
        }
        val wrapped = ScenarioExecutor { s, c, a -> if (s.id in frozen.ids()) { measuring = true; executor.run(s, c, a).also { measuring = false } } else executor.run(s, c, a) }
        val round = EvolutionRound(pool, ChampionArchive(null), EvolutionCurve(null), wrapped, Random(3), frozen = frozen)
        repeat(6) { round.run(0.8, maxUsd = 100.0, now = now) }
        val ids = frozen.ids()
        assertTrue("frozen ${ids.size}", ids.size in FrozenBenchmark.MIN_SIZE..FrozenBenchmark.MAX_SIZE)
        assertTrue("selected on a frozen scenario", seenInRounds.intersect(ids).isEmpty())
        assertTrue(frozen.points().isNotEmpty()) // baseline at least
        frozen.points().forEach { assertEquals(ids.size, it.n) }
        // Frozen means frozen: a bigger pool does not change it.
        repeat(30) { pool.add(sc(300 + it, "feature", 2, at = 0L, used = true)) }
        assertEquals(ids, frozen.ensureFrozen(pool.all()))
    }

    @Test fun noRoundWithoutEnoughRealScenarios() = runBlocking {
        val out = EvolutionRound(ReplayScenarioPool(null), ChampionArchive(null), EvolutionCurve(null), { _, _, _ -> null }).run(0.8)
        assertFalse(out.ran)
        assertTrue(out.reason.contains("Ölçüm seti henüz küçük"))
    }
}
