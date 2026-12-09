package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mutation Kill Score (Killer-2): tel sözleşmesi varsayılanları ve clamp davranışı. */
class VpsJobModelsMutationTest {
    private fun specJson(extra: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject()
            .put("repo", "Suarez1907/Tessera")
            .put("baseBranch", "main")
            .put("newBranch", "feat/killer2-mutation-kill-score")
            .put("prompt", "görev")
            .apply(extra)

    @Test
    fun mutationDefaultsOffForBackwardCompatibility() {
        val spec = VpsJobSpec.fromJson(specJson(), jobId = "job-1", envProvider = { null })
        assertFalse(spec.mutationGateEnabled)
        assertEquals(6, spec.mutationMaxMutants)
        assertFalse(spec.effectiveMutationGateEnabled())
        assertEquals(6, spec.clampedMutationMaxMutants())
    }

    @Test
    fun mutationFieldsParsedAndClamped() {
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("mutationGateEnabled", true)
                    put("mutationMaxMutants", 99)
                },
                jobId = "job-2",
                envProvider = { null },
            )
        assertTrue(spec.mutationGateEnabled)
        assertEquals(12, spec.mutationMaxMutants)
        assertTrue(spec.effectiveMutationGateEnabled())

        val low =
            VpsJobSpec.fromJson(
                specJson {
                    put("mutationGateEnabled", true)
                    put("mutationMaxMutants", 0)
                },
                jobId = "job-3",
                envProvider = { null },
            )
        assertEquals(1, low.mutationMaxMutants)
    }

    @Test
    fun mutationForcedOffForReadOnlyJobs() {
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("mutationGateEnabled", true)
                    put("readOnly", true)
                },
                jobId = "job-4",
                envProvider = { null },
            )
        assertFalse(spec.mutationGateEnabled)
        assertFalse(spec.effectiveMutationGateEnabled())
    }
}
