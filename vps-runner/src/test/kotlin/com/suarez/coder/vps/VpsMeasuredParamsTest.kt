package com.suarez.coder.vps

import com.suarez.coder.evolution.science.EvolvableConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Evolution only "wins" honestly when the measured replay runs with the candidate's values. These tests fail when a
 * measured parameter has no job field, or when the runner ignores the field it arrives in.
 */
class VpsMeasuredParamsTest {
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
    fun aRealJobGetsOnlyWhatEvolutionMoved() {
        assertEquals(0, EvolvableConfig.runnerFields(EvolvableConfig.DEFAULT, onlyChangedFrom = EvolvableConfig.DEFAULT).length())
        val moved = EvolvableConfig(EvolvableConfig.DEFAULT.values + ("wheel.gear3Files" to 10), id = "champ")
        val fields = EvolvableConfig.runnerFields(moved, onlyChangedFrom = EvolvableConfig.DEFAULT)
        assertEquals(setOf("gear2MinFiles", "gear2MaxFiles"), fields.keys().asSequence().toSet())
        val s = spec(fields)
        assertEquals(3, s.gear2MinFiles)
        assertEquals(10, s.gear2MaxFiles)
    }
}
