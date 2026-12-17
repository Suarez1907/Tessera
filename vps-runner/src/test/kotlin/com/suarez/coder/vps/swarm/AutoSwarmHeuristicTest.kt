package com.suarez.coder.vps.swarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSwarmHeuristicTest {
    private val disjointFiles =
        listOf(
            "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
            "core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt",
            "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
        )

    @Test
    fun `readOnly blocks even with explicit opt in and capacity`() {
        val decision = decide(readOnly = true, explicitOptIn = true)

        assertFalse(decision.enabled)
        assertEquals(0, decision.recommendedBranches)
        assertEquals("readOnly mode", decision.reason)
    }

    @Test
    fun `capacity limit blocks swarm`() {
        val decision = decide(activeJobs = 2, maxConcurrentJobs = 2)

        assertFalse(decision.enabled)
        assertEquals("capacity limit", decision.reason)
    }

    @Test
    fun `fewer than three independent files is insufficient`() {
        val decision =
            decide(
                plannedFiles = disjointFiles.take(2),
                explicitOptIn = true,
            )

        assertFalse(decision.enabled)
        assertEquals("insufficient independent scope", decision.reason)
    }

    @Test
    fun `three files in one package do not form disjoint groups`() {
        val decision =
            decide(
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/A.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/B.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/C.kt",
                    ),
            )

        assertFalse(decision.enabled)
        assertEquals("insufficient independent scope", decision.reason)
    }

    @Test
    fun `core and vps-runner packages produce two branches`() {
        val decision = decide()

        assertTrue(decision.enabled)
        assertEquals(2, decision.recommendedBranches)
        assertEquals("2 disjoint groups detected", decision.reason)
    }

    @Test
    fun `three disjoint packages produce three branches`() {
        val decision =
            decide(
                plannedFiles =
                    disjointFiles +
                        listOf(
                            "app/src/main/kotlin/com/suarez/coder/ui/Chat.kt",
                            "app/src/main/kotlin/com/suarez/coder/agent/Agent.kt",
                        ),
            )

        assertTrue(decision.enabled)
        assertEquals(3, decision.recommendedBranches)
        assertEquals("4 disjoint groups detected", decision.reason)
    }

    @Test
    fun `explicit opt in is respected outside readOnly mode`() {
        val decision = decide(explicitOptIn = true)

        assertTrue(decision.enabled)
        assertEquals(2, decision.recommendedBranches)
        assertTrue(decision.reason.contains("explicit opt-in"))
    }

    @Test
    fun `hub files do not merge or inflate disjoint groups`() {
        val decision =
            decide(
                plannedFiles =
                    disjointFiles +
                        listOf(
                            "vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsWheelJobRunner.kt",
                            "vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsHttpServer.kt",
                        ),
            )

        assertTrue(decision.enabled)
        assertEquals(2, decision.recommendedBranches)
        assertEquals("2 disjoint groups detected", decision.reason)
    }

    @Test
    fun `hub files alone cannot satisfy independent scope`() {
        val decision =
            decide(
                plannedFiles =
                    listOf(
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsWheelJobRunner.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsHttpServer.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                    ),
            )

        assertFalse(decision.enabled)
        assertEquals("insufficient independent scope", decision.reason)
    }

    private fun decide(
        plannedFiles: List<String> = disjointFiles,
        explicitOptIn: Boolean = false,
        readOnly: Boolean = false,
        activeJobs: Int = 0,
        maxConcurrentJobs: Int = 4,
    ): SwarmDecision =
        AutoSwarmHeuristic.shouldEnableSwarm(
            planSummary = "Independent implementation work",
            plannedFiles = plannedFiles,
            explicitOptIn = explicitOptIn,
            readOnly = readOnly,
            activeJobs = activeJobs,
            maxConcurrentJobs = maxConcurrentJobs,
        )
}
