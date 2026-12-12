package com.suarez.coder.vps

import com.suarez.coder.evolution.science.EvolvableConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The evolution loop only "wins" honestly if the measured replay really runs with the candidate's values.
 * These tests fail when a REPLAY-scope parameter is added to EvolvableConfig but the runner ignores it.
 */
class VpsJobTuningTest {
    private fun specJson(
        evalOnly: Boolean = false,
        extra: JSONObject.() -> Unit = {},
    ): JSONObject =
        JSONObject()
            .put("repo", "Suarez1907/Tessera")
            .put("baseBranch", "main")
            .put("newBranch", "feat/tuning")
            .put("prompt", "görev")
            .put("evalOnly", evalOnly)
            .apply(extra)

    private fun withConfig(
        cfg: EvolvableConfig,
        evalOnly: Boolean = true,
        extra: JSONObject.() -> Unit = {},
    ): VpsJobSpec =
        VpsJobSpec.fromJson(
            specJson(evalOnly) {
                put("evolvableConfig", EvolvableConfig.replayPayload(cfg))
                extra()
            },
            jobId = "job",
        )

    private fun cfg(vararg pairs: Pair<String, Any>): EvolvableConfig =
        EvolvableConfig(EvolvableConfig.DEFAULT.values + pairs, id = "cand")

    @Test
    fun withoutTuningTheSpecIsUnchanged() {
        val spec = VpsJobSpec.fromJson(specJson(), jobId = "job")
        assertFalse(spec.cascadeEnabled)
        assertEquals("", spec.tuningId)
        assertNull(spec.maxWorkerTurns)
        assertEquals(VpsJobSpec.DEFAULT_CRITIC_REVIEW_CYCLES, spec.maxCriticReviewCycles)
    }

    @Test
    fun everyReplayParameterChangesWhatTheRunnerRuns() {
        val base = withConfig(EvolvableConfig.DEFAULT)
        val ignored = mutableListOf<String>()
        for (name in EvolvableConfig.REPLAY_PARAMS) {
            if (name in VpsJobSpec.APP_RESOLVED_TUNING) continue
            val p = EvolvableConfig.param(name)
            val candidates: List<Any> =
                when (p.type) {
                    EvolvableConfig.Type.INT -> listOf(p.min.toInt(), p.max.toInt())
                    EvolvableConfig.Type.DOUBLE -> listOf(p.min, p.max)
                    EvolvableConfig.Type.BOOL -> listOf(!(p.default as Boolean))
                    EvolvableConfig.Type.CHOICE -> p.choices
                }.filter { it != p.default }
            val changed = candidates.any { v -> withConfig(cfg(name to v)).copy(tuningId = "") != base.copy(tuningId = "") }
            if (!changed) ignored += name
        }
        assertTrue("Runner ignores REPLAY params: $ignored", ignored.isEmpty())
    }

    @Test
    fun aRealJobKeepsTheUsersSettingsWhereEvolutionHasNoEvidence() {
        val spec =
            withConfig(EvolvableConfig.DEFAULT, evalOnly = false) {
                put("maxCriticReviewCycles", 1)
                put("swarmMaxBranches", 3)
            }
        assertEquals(1, spec.maxCriticReviewCycles)
        assertEquals(3, spec.swarmMaxBranches)
        assertNull(spec.maxWorkerTurns)
        assertTrue("cheap-first default turns the cascade on", spec.cascadeEnabled)
        assertEquals("default", spec.tuningId)
    }

    @Test
    fun aRealJobTakesWhatEvolutionMoved() {
        val spec = withConfig(cfg("budget.workerTurns" to 60, "review.criticCycles" to 0), evalOnly = false)
        assertEquals(60, spec.maxWorkerTurns)
        assertEquals(0, spec.maxCriticReviewCycles)
        assertFalse(spec.enableCriticReview)
    }

    @Test
    fun cascadeStaysOffForReadOnlyAndFreeTierJobs() {
        assertFalse(withConfig(EvolvableConfig.DEFAULT) { put("readOnly", true) }.cascadeEnabled)
        assertFalse(withConfig(EvolvableConfig.DEFAULT) { put("freeTierMode", true) }.cascadeEnabled)
        assertFalse(withConfig(cfg("router.cheapFirst" to false)).cascadeEnabled)
    }

    @Test
    fun cascadeClimbsFromTheImplementerToStrongerBindingsInOrder() {
        fun b(
            role: String,
            model: String,
        ) = JSONObject().put("role", role).put("model", model).put("baseUrl", "https://api.example/v1").put("apiKey", "k")
        val spec =
            withConfig(cfg("cascade.escalateAfterRed" to 2)) {
                put(
                    "modelBindings",
                    JSONArray()
                        .put(b("implementer", "cheap"))
                        .put(b("escalation", "mid"))
                        .put(b("escalation", "cheap"))
                        .put(b("architect", "frontier")),
                )
            }
        val runner = VpsWheelJobRunner()
        val ladder = runner.buildCascade(spec, runner.resolveRoles(spec))
        assertEquals(listOf("cheap", "mid", "frontier"), ladder.tiers.map { it.model })
        assertNull(ladder.onRed())
        val first = ladder.onRed()
        assertNotEquals(null, first)
        assertEquals("mid", ladder.current.model)
        ladder.onRed()
        ladder.onRed()
        assertEquals("frontier", ladder.current.model)
        assertNull("top tier never escalates further", ladder.onRed())
        ladder.onGreen()
        assertEquals(2, ladder.toJson { it.model }.getInt("solvedTier"))
    }
}
