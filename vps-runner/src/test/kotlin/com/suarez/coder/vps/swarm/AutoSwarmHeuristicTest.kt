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
            "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Pool.kt",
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
    fun `fewer than four logical targets is insufficient`() {
        val decision =
            decide(
                plannedFiles = disjointFiles.take(3),
                explicitOptIn = true,
            )

        assertFalse(decision.enabled)
        assertEquals("insufficient independent scope", decision.reason)
    }

    @Test
    fun `four files in one package do not form disjoint groups`() {
        val decision =
            decide(
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/A.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/B.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/C.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/D.kt",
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

    @Test
    fun `production file and its matching test file count as one logical target`() {
        val decision =
            decide(
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                        "core/src/test/kotlin/com/suarez/coder/core/alpha/AlphaTest.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
                        "vps-runner/src/test/kotlin/com/suarez/coder/vps/swarm/SwarmTest.kt",
                    ),
            )

        assertFalse(decision.enabled)
        assertEquals("insufficient independent scope", decision.reason)
    }

    @Test
    fun `prod and test pairs in two groups enable swarm when four logical targets remain`() {
        val decision =
            decide(
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                        "core/src/test/kotlin/com/suarez/coder/core/alpha/AlphaTest.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Gamma.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
                        "vps-runner/src/test/kotlin/com/suarez/coder/vps/swarm/SwarmTest.kt",
                    ),
            )

        assertTrue(decision.enabled)
        assertEquals(2, decision.recommendedBranches)
        assertEquals("2 disjoint groups detected", decision.reason)
    }

    @Test
    fun `test files with the same stem in another package are separate targets`() {
        val decision =
            decide(
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                        "core/src/test/kotlin/com/suarez/coder/core/beta/AlphaTest.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/gamma/Gamma.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
                    ),
            )

        assertTrue(decision.enabled)
        assertEquals("4 disjoint groups detected", decision.reason)
    }

    @Test
    fun `files under a read-only section are ignored`() {
        val plan =
            """
            ## Changes
            - core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt
            - core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt
            - vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt

            ## Read-only reference
            - vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Pool.kt
            """.trimIndent()
        val decision =
            decide(
                planSummary = plan,
                plannedFiles = disjointFiles,
            )

        assertFalse(decision.enabled)
        assertEquals("insufficient independent scope", decision.reason)
    }

    @Test
    fun `read-only section ends at the next heading`() {
        val plan =
            """
            ## Read-only reference
            - core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt

            ## Changes
            - core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt
            - vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt
            - vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Pool.kt
            - app/src/main/kotlin/com/suarez/coder/ui/Chat.kt
            """.trimIndent()
        val decision =
            decide(
                planSummary = plan,
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Pool.kt",
                        "app/src/main/kotlin/com/suarez/coder/ui/Chat.kt",
                    ),
            )

        assertTrue(decision.enabled)
        assertEquals("3 disjoint groups detected", decision.reason)
    }

    @Test
    fun `inline read-only label excludes only its own paths`() {
        val plan =
            """
            Edit core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt and core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt.
            Read-only: core/src/main/kotlin/com/suarez/coder/core/gamma/Gamma.kt
            Edit vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt
            Edit vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Pool.kt
            """.trimIndent()
        val decision =
            decide(
                planSummary = plan,
                plannedFiles =
                    listOf(
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt",
                        "core/src/main/kotlin/com/suarez/coder/core/gamma/Gamma.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Swarm.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Pool.kt",
                    ),
            )

        assertTrue(decision.enabled)
        assertEquals("2 disjoint groups detected", decision.reason)
    }

    @Test
    fun `file also listed as a change outside the read-only section stays a target`() {
        val plan =
            """
            ## Read-only reference
            - vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Pool.kt

            ## Changes
            - vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Pool.kt
            """.trimIndent()
        val decision =
            decide(
                planSummary = plan,
                plannedFiles = disjointFiles,
            )

        assertTrue(decision.enabled)
        assertEquals("2 disjoint groups detected", decision.reason)
    }

    private fun decide(
        plannedFiles: List<String> = disjointFiles,
        planSummary: String? = "Independent implementation work",
        explicitOptIn: Boolean = false,
        readOnly: Boolean = false,
        activeJobs: Int = 0,
        maxConcurrentJobs: Int = 4,
    ): SwarmDecision =
        AutoSwarmHeuristic.shouldEnableSwarm(
            planSummary = planSummary,
            plannedFiles = plannedFiles,
            explicitOptIn = explicitOptIn,
            readOnly = readOnly,
            activeJobs = activeJobs,
            maxConcurrentJobs = maxConcurrentJobs,
        )
}
