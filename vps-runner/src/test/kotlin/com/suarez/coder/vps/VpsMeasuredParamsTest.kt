package com.suarez.coder.vps

import com.suarez.coder.evolution.science.EvolvableConfig
import com.suarez.coder.vps.core.CoreHarness
import com.suarez.coder.vps.core.CoreTestRepo
import com.suarez.coder.vps.core.LayerSwitches
import com.suarez.coder.vps.core.ScriptedHost
import com.suarez.coder.vps.harness.HarnessFlagOverrides
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Evolution only "wins" honestly when the measured replay runs with the candidate's values. These tests fail when a
 * measured parameter has no job field, or when the runner ignores the field it arrives in.
 */
class VpsMeasuredParamsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy { CoreTestRepo(tmp.newFolder("wt").canonicalFile) }

    private fun spec(fields: JSONObject = JSONObject()): VpsJobSpec {
        val o =
            JSONObject()
                .put("repo", "Suarez1907/Tessera")
                .put("baseBranch", "main")
                .put("newBranch", "feat/measured")
                .put("prompt", "görev")
                .put("evalOnly", true)
        fields.keys().forEach { o.put(it, fields.get(it)) }
        return VpsJobSpec.fromJson(o, jobId = "job")
    }

    @Test
    fun everyMeasuredParameterHasAJobField() {
        val missing =
            EvolvableConfig.PARAMS
                .filter { it.measured && it.name !in EvolvableConfig.APP_RESOLVED && it.name !in EvolvableConfig.RUNNER_FIELDS }
                .map { it.name }
        assertTrue("Measured params with no VPS job field: $missing", missing.isEmpty())
    }

    @Test
    fun everyMeasuredParameterChangesWhatTheRunnerRuns() {
        val base = spec(EvolvableConfig.runnerFields(EvolvableConfig.DEFAULT))
        val ignored = mutableListOf<String>()
        for (name in EvolvableConfig.RUNNER_FIELDS.keys) {
            val p = EvolvableConfig.param(name)
            val candidates: List<Any> =
                when (p.type) {
                    EvolvableConfig.Type.INT -> listOf(p.min.toInt(), p.max.toInt())
                    EvolvableConfig.Type.DOUBLE -> listOf(p.min, p.max)
                    EvolvableConfig.Type.BOOL -> listOf(!(p.default as Boolean))
                    EvolvableConfig.Type.CHOICE -> p.choices
                }.filter { it != p.default }
            val changed =
                candidates.any { v ->
                    val cfg = EvolvableConfig(EvolvableConfig.DEFAULT.values + (name to v), id = "cand")
                    spec(EvolvableConfig.runnerFields(cfg)) != base
                }
            if (!changed) ignored += name
        }
        assertTrue("Runner ignores measured params: $ignored", ignored.isEmpty())
    }

    @Test
    fun aLayerThatEvolutionSwitchesIsALayerOfTheLoop() {
        fun layers(config: EvolvableConfig): Set<String> {
            val flags = HarnessFlagOverrides(spec(EvolvableConfig.runnerFields(config)).harnessFlags)
            val setup = CoreHarness.Setup("görev", switches = LayerSwitches(flags, { null }, cheapWorker = true))
            return CoreHarness(repo.root, repo.tools, setup, ScriptedHost()).layers.map { it.id }.toSet()
        }
        val shipped = layers(EvolvableConfig.DEFAULT)
        val switched = EvolvableConfig.PARAMS.filter { it.measured && it.name.startsWith("core.") }
        for (p in switched) {
            val other = layers(EvolvableConfig(EvolvableConfig.DEFAULT.values + (p.name to !(p.default as Boolean)), id = "cand"))
            assertEquals(p.name, 1, ((shipped - other) + (other - shipped)).size)
            assertEquals("${p.name} is on as shipped", p.default, shipped.containsAll(other))
        }
        assertEquals(6, switched.size)
    }

    @Test
    fun aRealJobGetsOnlyWhatEvolutionMoved() {
        assertEquals(0, EvolvableConfig.runnerFields(EvolvableConfig.DEFAULT, onlyChangedFrom = EvolvableConfig.DEFAULT).length())
        val moved = EvolvableConfig(EvolvableConfig.DEFAULT.values + ("wheel.gear3Files" to 10), id = "champ")
        val fields = EvolvableConfig.runnerFields(moved, onlyChangedFrom = EvolvableConfig.DEFAULT)
        assertEquals(setOf("gear2MinFiles", "gear2MaxFiles"), fields.keys().asSequence().toSet())
        val s = spec(fields)
        assertEquals(3, s.gear2MinFiles)
        assertEquals(10, s.gear2MaxFiles)
        val quieter = EvolvableConfig(EvolvableConfig.DEFAULT.values + ("core.batch" to false), id = "champ")
        assertEquals(mapOf("TESSERA_CORE_BATCH" to false), spec(EvolvableConfig.runnerFields(quieter, onlyChangedFrom = EvolvableConfig.DEFAULT)).harnessFlags)
    }
}
