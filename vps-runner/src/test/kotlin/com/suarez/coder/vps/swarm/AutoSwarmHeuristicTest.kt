package com.suarez.coder.vps.swarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSwarmHeuristicTest {
    @Test
    fun `readOnly returns disabled`() {
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                plannedFiles = listOf("a.kt", "b.kt", "c.kt"),
                explicitOptIn = true,
                readOnly = true,
                activeJobs = 0,
                maxConcurrentJobs = 4,
            )
        assertFalse(decision.enabled)
        assertEquals(0, decision.recommendedBranches)
        assertEquals("readOnly mode", decision.reason)
    }

    @Test
    fun `capacity limit returns disabled`() {
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                plannedFiles = listOf("a.kt", "b.kt", "c.kt"),
                explicitOptIn = false,
                readOnly = false,
                activeJobs = 4,
                maxConcurrentJobs = 4,
            )
        assertFalse(decision.enabled)
        assertEquals(0, decision.recommendedBranches)
        assertEquals("capacity limit", decision.reason)
    }

    @Test
    fun `insufficient independent scope returns disabled`() {
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                plannedFiles = listOf("a.kt", "b.kt"),
                explicitOptIn = false,
                readOnly = false,
                activeJobs = 0,
                maxConcurrentJobs = 4,
            )
        assertFalse(decision.enabled)
        assertEquals(0, decision.recommendedBranches)
        assertEquals("insufficient independent scope", decision.reason)
    }

    @Test
    fun `enables for two disjoint groups with sufficient files`() {
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
                    ),
                explicitOptIn = false,
                readOnly = false,
                activeJobs = 0,
                maxConcurrentJobs = 4,
            )
        assertTrue(decision.enabled)
        assertTrue(decision.recommendedBranches >= 2)
        assertEquals("disjoint work detected", decision.reason)
    }

    @Test
    fun `explicit opt in enables when conditions met`() {
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
                    ),
                explicitOptIn = true,
                readOnly = false,
                activeJobs = 0,
                maxConcurrentJobs = 4,
            )
        assertTrue(decision.enabled)
        assertEquals("disjoint work detected", decision.reason)
    }

    @Test
    fun `explicit opt in disabled when readOnly`() {
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                plannedFiles = listOf("a.kt", "b.kt", "c.kt"),
                explicitOptIn = true,
                readOnly = true,
                activeJobs = 0,
                maxConcurrentJobs = 4,
            )
        assertFalse(decision.enabled)
        assertEquals("readOnly mode", decision.reason)
    }

    @Test
    fun `hub files do not force merge across groups`() {
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsWheelJobRunner.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsHttpServer.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
                    ),
                explicitOptIn = false,
                readOnly = false,
                activeJobs = 0,
                maxConcurrentJobs = 4,
            )
        assertTrue(decision.enabled)
        assertEquals("disjoint work detected", decision.reason)
    }

    @Test
    fun `single group returns disabled`() {
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                plannedFiles =
                    listOf(
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/a.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/b.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/c.kt",
                    ),
                explicitOptIn = false,
                readOnly = false,
                activeJobs = 0,
                maxConcurrentJobs = 4,
            )
        assertFalse(decision.enabled)
        assertEquals("insufficient independent scope", decision.reason)
    }

    @Test
    fun `three groups recommended to three branches`() {
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Other.kt",
                        "app/src/main/kotlin/com/suarez/coder/AppThing.kt",
                        "app/src/main/kotlin/com/suarez/coder/AppOther.kt",
                    ),
                explicitOptIn = false,
                readOnly = false,
                activeJobs = 0,
                maxConcurrentJobs = 4,
            )
        assertTrue(decision.enabled)
        assertTrue(decision.recommendedBranches >= 2)
        assertEquals("disjoint work detected", decision.reason)
    }

    private fun createDecision(
        disjointFiles: List<String>,
        explicitOptIn: Boolean = false,
        readOnly: Boolean = false,
        activeJobs: Int = 0,
        maxConcurrentJobs: Int = 4,
    ): SwarmDecision =
        AutoSwarmHeuristic.shouldEnableSwarm(
            planSummary = "Independent implementation work",
            plannedFiles = disjointFiles,
            explicitOptIn = explicitOptIn,
            readOnly = readOnly,
            activeJobs = activeJobs,
            maxConcurrentJobs = maxConcurrentJobs,
        )
}
