package com.suarez.coder.vps.checklist

import com.suarez.coder.agent.RequirementChecklistGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecklistCoverageTest {
    private val threeItems =
        RequirementChecklistGate
            .fromPrompt(
                """
                Implement the following.
                1. Change `RunShellLoopGuard` in VpsWheelJobRunner.kt so verification commands are never counted.
                2. Update the nudge policy in RunShellLoopNudgePolicy.kt to use the guard count.
                3. Add a diff-based coverage check in ChecklistCoverage.kt.
                """.trimIndent(),
            ).items

    @Test
    fun itemsCoveredByChangedFilesAreNotMissing() {
        val changed =
            listOf(
                "vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsWheelJobRunner.kt",
                "vps-runner/src/main/kotlin/com/suarez/coder/vps/resilience/RunShellLoopNudgePolicy.kt",
                "vps-runner/src/main/kotlin/com/suarez/coder/vps/checklist/ChecklistCoverage.kt",
            )
        val result = ChecklistCoverage.evaluate(threeItems, changed, diff = "")
        assertTrue(result.allAddressed)
        assertEquals(listOf(1, 2, 3), result.addressedNumbers)
    }

    @Test
    fun untouchedFileLeavesItsItemMissingEvenWithoutAnySummary() {
        val changed =
            listOf(
                "vps-runner/src/main/kotlin/com/suarez/coder/vps/resilience/RunShellLoopNudgePolicy.kt",
                "vps-runner/src/main/kotlin/com/suarez/coder/vps/checklist/ChecklistCoverage.kt",
            )
        val result = ChecklistCoverage.evaluate(threeItems, changed, diff = "")
        assertFalse(result.allAddressed)
        assertEquals(listOf(1), result.missingItems.map { it.number })
        assertEquals(listOf(2, 3), result.addressedNumbers)
    }

    @Test
    fun symbolNamedByItemCountsWhenItAppearsInTheDiff() {
        val diff = "+class RunShellLoopGuard(\n+    val threshold: Int = 12,\n"
        val result = ChecklistCoverage.evaluate(threeItems, changedPaths = emptyList(), diff = diff)
        // Item 1 names RunShellLoopGuard (backticked) and VpsWheelJobRunner.kt; only the symbol is in the diff.
        assertEquals(listOf(1), result.addressedNumbers)
        assertEquals(listOf(2, 3), result.missingItems.map { it.number })
    }

    @Test
    fun symbolMatchIsCaseInsensitive() {
        val diff = "+ val guard = RUNSHELLLOOPGUARD()"
        val result = ChecklistCoverage.evaluate(threeItems, changedPaths = emptyList(), diff = diff)
        assertTrue(result.addressedNumbers.contains(1))
    }

    @Test
    fun nameInsideALongerIdentifierDoesNotCount() {
        val items =
            RequirementChecklistGate
                .fromPrompt(
                    """
                    1. Update `Loop` in Loop.kt.
                    2. Document the change.
                    """.trimIndent(),
                ).items
        // "ResolveLoop.kt" contains "loop" and "loop.kt", but not as whole names.
        val result = ChecklistCoverage.evaluate(items, listOf("src/ResolveLoop.kt"), diff = "+ val resolveLoop = 1")
        assertEquals(listOf(1), result.missingItems.map { it.number })
    }

    @Test
    fun windowsSeparatorsAndDotSlashPrefixAreNormalized() {
        val changed = listOf(".\\vps-runner\\src\\main\\kotlin\\com\\suarez\\coder\\vps\\VpsWheelJobRunner.kt")
        val result = ChecklistCoverage.evaluate(threeItems, changed, diff = "")
        assertFalse(result.missingItems.any { it.number == 1 })
    }

    @Test
    fun itemThatNamesNoFileOrSymbolIsNotMissing() {
        val items =
            RequirementChecklistGate
                .fromPrompt(
                    """
                    1. Make the change easy to review.
                    2. Keep the existing behaviour intact.
                    """.trimIndent(),
                ).items
        val result = ChecklistCoverage.evaluate(items, changedPaths = emptyList(), diff = "")
        assertTrue(result.allAddressed)
    }

    @Test
    fun nudgeListsOnlyTheMissingItems() {
        val changed = listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/checklist/ChecklistCoverage.kt")
        val result = ChecklistCoverage.evaluate(threeItems, changed, diff = "")
        val nudge = result.nudgeMessage()
        assertTrue(nudge.contains("#1 ("))
        assertTrue(nudge.contains("#2 ("))
        assertFalse(nudge.contains("#3 ("))
    }
}
