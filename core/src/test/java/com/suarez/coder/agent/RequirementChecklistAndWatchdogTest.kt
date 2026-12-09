package com.suarez.coder.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for:
 * - Fix 1: [RequirementChecklistGate] parsing, missing-item detection, and turn-level nudge generation
 * - Fix 2: [ExecutionWatchdog] verification progress vs genuine stagnation distinction
 */
class RequirementChecklistAndWatchdogTest {
    @Test
    fun fix1_checklist_inactive_when_fewer_than_two_numbered_items_and_skips_code_blocks() {
        val singleItemPrompt =
            """
            Please fix the bug in Main.kt.
            1. Rename `foo` to `bar`
            ```kotlin
            1. fake inside code block
            2. another fake line inside code block
            ```
            """.trimIndent()
        val gate = RequirementChecklistGate.fromPrompt(singleItemPrompt)
        assertFalse(gate.isActive)
        assertTrue(gate.evaluate("done", emptyList()).allAddressed)
    }

    @Test
    fun fix1_checklist_detects_unaddressed_items_even_when_sharing_same_filename() {
        val prompt =
            """
            1. **Auto-Prune Stale Worktrees (`VpsLocalTools.kt`):**
               Run `pruneBlockingWorktreesBeforeFetch` before `git fetch --prune`.
            2. **Fix `git add` & Empty Commit Guard (`VpsLocalTools.kt`):**
               Use `hasStagedChangesToCommit` and `stageAllExcludingCaches`.
            3. **Add `RequirementChecklistGate` (`RequirementChecklistGate.kt`):**
               Parse numbered requirements before `done = true`.
            """.trimIndent()

        val gate = RequirementChecklistGate.fromPrompt(prompt)
        assertTrue(gate.isActive)
        assertEquals(listOf(1, 2, 3), gate.items.map { it.number })

        // Worker only completed #1 on VpsLocalTools.kt; #2 and #3 must STILL be reported missing!
        val partialEval =
            gate.evaluate(
                summaryText = "Implemented #1 pruneBlockingWorktreesBeforeFetch in VpsLocalTools.kt",
                touchedFiles = listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsLocalTools.kt"),
            )
        assertFalse(partialEval.allAddressed)
        assertEquals(listOf(2, 3), partialEval.missingItems.map { it.number })
        val nudge = partialEval.nudgeMessage()
        assertTrue("Expected #2 in nudge: $nudge", nudge.contains("#2"))
        assertTrue("Expected #3 in nudge: $nudge", nudge.contains("#3"))
        assertTrue(nudge.contains("Tüm maddeleri tamamlamadan bitirme."))

        // Once worker completes #2 and #3 too, checklist passes cleanly.
        val completeEval =
            gate.evaluate(
                summaryText =
                    "Completed #1 pruneBlockingWorktreesBeforeFetch, #2 stageAllExcludingCaches + hasStagedChangesToCommit, " +
                        "and #3 RequirementChecklistGate.",
                touchedFiles =
                    listOf(
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsLocalTools.kt",
                        "core/src/main/java/com/suarez/coder/agent/RequirementChecklistGate.kt",
                    ),
            )
        assertTrue(completeEval.allAddressed)
        assertEquals(emptyList<Int>(), completeEval.missingItems.map { it.number })
    }

    @Test
    fun fix1_numbered_markdown_headings_are_extracted_alongside_plain_items() {
        val prompt =
            """
            Görev özeti.
            ### 1. IO dispatcher güvenliği
            PersistentVpsRunnerClient içinde blocking çağrıları IO'ya al.
            #### 2. Free Tier kokpit kartı
            CockpitScreen içinde canlı havuz kartı göster.
            3. Düz madde satırı da sayılmalı
            #### 4. Checklist başlık ayrıştırması
            RequirementChecklistGate numaralı başlıkları da okumalı.
            """.trimIndent()

        val gate = RequirementChecklistGate.fromPrompt(prompt)
        assertTrue(gate.isActive)
        assertEquals(listOf(1, 2, 3, 4), gate.items.map { it.number })
        assertTrue(
            gate.items
                .first { it.number == 1 }
                .title
                .contains("IO dispatcher", ignoreCase = true),
        )
        assertTrue(
            gate.items
                .first { it.number == 2 }
                .title
                .contains("Free Tier", ignoreCase = true),
        )
        assertTrue(
            gate.items
                .first { it.number == 4 }
                .title
                .contains("Checklist", ignoreCase = true),
        )

        val eval =
            gate.evaluate(
                summaryText = "Completed #1 #2 #3 #4",
                touchedFiles = emptyList(),
            )
        assertTrue(eval.allAddressed)
    }

    @Test
    fun fix1_four_numbered_h4_headings_are_all_extracted() {
        val prompt =
            """
            #### 1. Birinci gereksinim başlığı
            #### 2. İkinci gereksinim başlığı
            #### 3. Üçüncü gereksinim başlığı
            #### 4. Dördüncü gereksinim başlığı
            """.trimIndent()

        val gate = RequirementChecklistGate.fromPrompt(prompt)
        assertTrue(gate.isActive)
        assertEquals(listOf(1, 2, 3, 4), gate.items.map { it.number })
    }

    @Test
    fun fix2_watchdog_advances_on_passing_tests_new_errors_and_unique_exploration_but_stops_on_stagnation() {
        var now = 0L
        val watchdog = ExecutionWatchdog(hardStopStagnationMs = 15 * 60_000L, clock = { now })

        // 1. Unique exploration reads advance heartbeat; duplicate reads do NOT.
        now = 200_000L
        assertTrue(watchdog.recordExplorationProgress("read_file", "path=A.kt|start=|end=", "A.kt"))
        assertEquals(now, watchdog.lastMeaningfulProgressMs)
        now = 400_000L
        assertFalse(watchdog.recordExplorationProgress("read_file", "path=A.kt|start=|end=", "A.kt"))
        assertEquals(200_000L, watchdog.lastMeaningfulProgressMs)

        // 2. Verification shell commands (./gradlew, ktlint, pytest, npm test) advance on pass OR new error;
        //    non-verification shell commands (git status) do NOT advance stagnation.
        assertTrue(ExecutionWatchdog.isVerificationShellCommand("./gradlew :core:test --parallel"))
        assertTrue(ExecutionWatchdog.isVerificationShellCommand("ktlint --format Foo.kt"))
        assertTrue(ExecutionWatchdog.isVerificationShellCommand("actionlint .github/workflows/build.yml"))
        assertTrue(ExecutionWatchdog.isVerificationShellCommand("pytest -q"))
        assertTrue(ExecutionWatchdog.isVerificationShellCommand("npm test"))
        assertFalse(ExecutionWatchdog.isVerificationShellCommand("git status --short"))

        now = 500_000L
        assertFalse(watchdog.recordVerificationShellResult("git status --short", 0, ""))
        assertTrue(watchdog.recordVerificationShellResult("./gradlew :core:test", 1, "e: A.kt:1:1 Unresolved reference foo"))
        assertEquals(500_000L, watchdog.lastMeaningfulProgressMs)

        // Repeating the exact same error 5 minutes later does NOT reset stagnation!
        now = 800_000L
        assertFalse(watchdog.recordGradleCompletion(":core:test", 1, "e: A.kt:1:1 Unresolved reference foo"))
        assertEquals(500_000L, watchdog.lastMeaningfulProgressMs)

        // A NEW distinct failure signature DOES advance progress.
        now = 850_000L
        assertTrue(watchdog.recordGradleCompletion(":core:test", 1, "e: B.kt:5:2 Return type mismatch"))
        assertEquals(850_000L, watchdog.lastMeaningfulProgressMs)

        // Passing test resets stagnation cleanly and clears last failure signature.
        now = 1_100_000L
        assertTrue(watchdog.recordGradleCompletion("testDebugUnitTest", 0, "BUILD SUCCESSFUL"))
        assertEquals(1_100_000L, watchdog.lastMeaningfulProgressMs)
        assertTrue(watchdog.evaluate() is ExecutionWatchdog.Verdict.Healthy)

        // Genuine 15m stagnation repeating an identical error still triggers HardStopStagnation.
        now = 1_110_000L
        assertTrue(watchdog.recordGradleCompletion("testDebugUnitTest", 1, "e: Z.kt:9:1 Persistent syntax error"))
        now = 1_110_000L + (15 * 60_000L) + 180_000L // past handoff grace (900s + 180s if handoff triggered)
        watchdog.evaluate()
        now += 200_000L
        assertTrue(watchdog.evaluate() is ExecutionWatchdog.Verdict.HardStopStagnation)
    }
}
