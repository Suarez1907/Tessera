package com.suarez.coder.vps.swarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwarmDagAuditorTest {
    @Test
    fun validThreeBranchDagHasDeterministicTopologicalOrder() {
        val result =
            SwarmDagAuditor.audit(
                listOf(
                    task("C", "feat/c", dependsOn = listOf("A"), files = listOf("core/C.kt")),
                    task("A", "feat/a", files = listOf("core/A.kt")),
                    task("B", "feat/b", files = listOf("core/B.kt")),
                ),
            )

        assertTrue(result.violations.joinToString(), result.ok)
        assertEquals(listOf("A", "B", "C"), result.executionOrder)
        assertTrue(result.executionOrder.indexOf("A") < result.executionOrder.indexOf("C"))
    }

    @Test
    fun cycleIsRejectedWithExactTaskIds() {
        val result =
            SwarmDagAuditor.audit(
                listOf(
                    task("A", "feat/a", dependsOn = listOf("B"), files = listOf("core/A.kt")),
                    task("B", "feat/b", dependsOn = listOf("A"), files = listOf("core/B.kt")),
                ),
            )

        assertFalse(result.ok)
        assertTrue(result.executionOrder.isEmpty())
        assertTrue(result.violations.any { it.contains("döngüsü") && it.contains("A") && it.contains("B") })
    }

    @Test
    fun concurrentTasksCannotShareNormalizedFileButDependentTasksCan() {
        val concurrent =
            SwarmDagAuditor.audit(
                listOf(
                    task("A", "feat/a", files = listOf("./core/shared/Prod.kt")),
                    task("B", "feat/b", files = listOf("core\\shared\\Prod.kt")),
                ),
            )
        assertFalse(concurrent.ok)
        assertTrue(
            concurrent.violations.any {
                it.contains("core/shared/Prod.kt") && it.contains("'A'") && it.contains("'B'")
            },
        )

        val sequential =
            SwarmDagAuditor.audit(
                listOf(
                    task("A", "feat/a", files = listOf("core/shared/Prod.kt")),
                    task("B", "feat/b", dependsOn = listOf("A"), files = listOf("core/shared/Prod.kt")),
                ),
            )
        assertTrue(sequential.violations.joinToString(), sequential.ok)
        assertEquals(listOf("A", "B"), sequential.executionOrder)
    }

    @Test
    fun protectedBranchesAndExcessBranchCountAreRejected() {
        for (protected in listOf("main", "MASTER", "MaIn")) {
            val result = SwarmDagAuditor.audit(listOf(task("A", protected, files = listOf("core/A.kt"))))
            assertFalse(result.ok)
            assertTrue(result.violations.any { it.contains("korumalı") })
        }

        val tooMany =
            SwarmDagAuditor.audit(
                listOf(
                    task("A", "feat/a", files = listOf("core/A.kt")),
                    task("B", "feat/b", files = listOf("core/B.kt")),
                    task("C", "feat/c", files = listOf("core/C.kt")),
                    task("D", "feat/d", files = listOf("core/D.kt")),
                ),
            )
        assertFalse(tooMany.ok)
        assertTrue(tooMany.violations.any { it.contains("maxBranches=3") })
    }

    @Test
    fun emptyTasksDuplicateIdsAndUnknownDependenciesAreRejected() {
        assertFalse(SwarmDagAuditor.audit(emptyList()).ok)
        val result =
            SwarmDagAuditor.audit(
                listOf(
                    task("A", "feat/a", dependsOn = listOf("missing"), files = listOf("core/A.kt")),
                    task("A", "feat/other", files = listOf("core/B.kt")),
                ),
            )
        assertFalse(result.ok)
        assertTrue(result.violations.any { it.contains("Yinelenen") && it.contains("A") })
        assertTrue(result.violations.any { it.contains("missing") })
    }

    @Test
    fun jsonAlwaysContainsNonBlankTurkishMessage() {
        val valid = SwarmDagAuditor.audit(listOf(task("A", "feat/a", files = listOf("core/A.kt"))))
        val invalid = SwarmDagAuditor.audit(emptyList())
        for (result in listOf(valid, invalid)) {
            val json = result.toJson()
            assertTrue(json.getString("message").isNotBlank())
            assertTrue(json.getString("message").contains("Swarm DAG"))
            assertEquals(result.ok, json.getBoolean("ok"))
        }
    }

    private fun task(
        id: String,
        branch: String,
        dependsOn: List<String> = emptyList(),
        files: List<String>,
    ): SwarmBranchTask = SwarmBranchTask(id, branch, dependsOn, files)
}
