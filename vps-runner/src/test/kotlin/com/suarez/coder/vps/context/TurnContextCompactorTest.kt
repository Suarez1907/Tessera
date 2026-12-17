package com.suarez.coder.vps.context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnContextCompactorTest {
    @Test
    fun underBudgetAndShortHistoriesAreNoOp() {
        val turns = listOf(TurnEntry(role = "user", content = "kısa plan"))

        val underBudget = TurnContextCompactor.compact(turns)
        val tooFewTurns =
            TurnContextCompactor.compact(
                List(4) { TurnEntry(role = "assistant", content = "x".repeat(30_000)) },
            )

        assertFalse(underBudget.compacted)
        assertEquals(turns, underBudget.keptTurns)
        assertEquals(0, underBudget.compactedTurns)
        assertEquals(underBudget.beforeChars, underBudget.afterChars)
        assertFalse(tooFewTurns.compacted)
        assertEquals(4, tooFewTurns.keptTurns.size)
    }

    @Test
    fun overBudgetCompactsOldTurnsAndPreservesRecentTurns() {
        val old =
            listOf(
                TurnEntry(
                    role = "tool",
                    content = "read_file src/main/App.kt\n" + "verbose file body\n".repeat(2_000),
                    toolName = "read_file",
                    exitCode = 0,
                    filePaths = listOf("src/main/App.kt"),
                ),
                TurnEntry(
                    role = "tool",
                    content =
                        "e: src/test/AppTest.kt:42: error: expected true\nAssertionError: expected <2> but was <1>\n" +
                            "stdout\n".repeat(2_000),
                    toolName = "run_gradle",
                    exitCode = 1,
                    filePaths = listOf("src/test/AppTest.kt", "src/main/App.kt"),
                ),
            )
        val recent = List(4) { index -> TurnEntry(role = "assistant", content = "recent-$index " + "y".repeat(20_000)) }

        val result = TurnContextCompactor.compact(old + recent, keepRecentTurns = 4, targetTokenBudget = 1_000)

        assertTrue(result.compacted)
        assertEquals(2, result.compactedTurns)
        assertEquals(recent, result.keptTurns)
        assertTrue(result.summaryBlock.contains("src/main/App.kt"))
        assertTrue(result.summaryBlock.contains("src/test/AppTest.kt"))
        assertEquals(1, result.summaryBlock.lineSequence().count { it == "- src/main/App.kt" })
        assertEquals(1, result.summaryBlock.lineSequence().count { it == "- src/test/AppTest.kt" })
        assertTrue(result.summaryBlock.contains("run_gradle"))
        assertTrue(result.summaryBlock.contains("exit=1"))
        assertTrue(result.summaryBlock.contains("AssertionError"))
        assertFalse(result.summaryBlock.contains("verbose file body"))
        assertFalse(result.summaryBlock.contains("stdout\nstdout"))
        assertTrue(result.afterChars < result.beforeChars)
        assertTrue(result.estimatedTokensSaved > 0)
        assertTrue(
            result.summaryBlock
                .lineSequence()
                .filter { it.contains("AssertionError") }
                .all { it.length <= 162 },
        )
    }

    @Test
    fun eventJsonAlwaysHasNonBlankTurkishMessage() {
        val result =
            TurnContextCompactor.compact(
                List(6) { TurnEntry(role = "user", content = "z".repeat(20_000)) },
                targetTokenBudget = 100,
            )

        val json = result.toEventJson()

        assertTrue(json.getString("message").isNotBlank())
        assertTrue(json.getString("message").contains("tur"))
        assertEquals(result.compactedTurns, json.getInt("compactedTurns"))
        assertEquals(result.estimatedTokensSaved, json.getInt("estimatedTokensSaved"))
    }
}
