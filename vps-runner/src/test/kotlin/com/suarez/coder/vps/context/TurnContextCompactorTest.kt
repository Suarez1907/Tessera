package com.suarez.coder.vps.context

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TurnContextCompactorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun oldTurnsWithError(): List<TurnEntry> =
        listOf(
            TurnEntry(role = "tool", content = "read_file src/Budget.kt\nfun parseBudget(x: Int) = x\n" + "filler\n".repeat(30)),
            TurnEntry(role = "tool", content = "e: src/Budget.kt:1: error: parseBudget mismatch", toolName = "run_gradle", exitCode = 1),
        ) + List(4) { TurnEntry(role = "assistant", content = "recent $it " + "y".repeat(20_000)) }

    private class FakeRecall(
        private val pages: List<L2RecalledPage>,
        private val workdir: File? = null,
    ) : L2PageRecall {
        var lastQuery: String? = null

        override suspend fun search(query: String, topK: Int): List<L2RecalledPage> {
            lastQuery = query
            return pages.take(topK)
        }

        override fun isStale(sourceLabel: String, storedAtMs: Long): Boolean =
            workdir?.let { isStaleFilePage(it, sourceLabel, storedAtMs) } ?: false
    }

    private fun sectionOf(summary: String): String =
        summary.substringAfter("[L2 GERİ ÇAĞRILAN", missingDelimiterValue = "").substringBefore("[/COMPACTED_OLD_TURNS]")

    @Test
    fun l2RecallAddsRelevantExcerptWithPathAndLinesWithinBudget() = runBlocking {
        val recall =
            FakeRecall(
                listOf(
                    L2RecalledPage("src/Budget.kt", "noise\nfun parseBudget(x: Int) = x\nmore", storedAtMs = 0L),
                    L2RecalledPage("src/Other.kt", "x".repeat(4_000), storedAtMs = 0L),
                ),
            )

        val result =
            TurnContextCompactor.compactWithL2Recall(
                oldTurnsWithError(),
                keepRecentTurns = 4,
                targetTokenBudget = 1_000,
                jobPrompt = "Fix parseBudget in Budget.kt",
                recall = recall,
            )

        assertTrue(result.compacted)
        assertTrue(recall.lastQuery!!.contains("Fix parseBudget in Budget.kt"))
        assertTrue(recall.lastQuery!!.contains("parseBudget mismatch"))
        assertTrue(result.summaryBlock.contains("- src/Budget.kt:1-3"))
        assertTrue(result.summaryBlock.contains("fun parseBudget(x: Int) = x"))
        assertTrue(result.summaryBlock.endsWith("[/COMPACTED_OLD_TURNS]"))
        assertTrue(sectionOf(result.summaryBlock).length <= TurnContextCompactor.L2_RECALL_BUDGET_CHARS)
    }

    @Test
    fun l2RecallIsCappedAtFourPagesAndBudgetChars() = runBlocking {
        val pages = List(10) { i ->
            L2RecalledPage("src/File$i.kt", "fun parseBudget$i() {}\n" + "line\n".repeat(400), storedAtMs = 0L)
        }
        val result =
            TurnContextCompactor.compactWithL2Recall(
                oldTurnsWithError(),
                keepRecentTurns = 4,
                targetTokenBudget = 1_000,
                jobPrompt = "parseBudget",
                recall = FakeRecall(pages),
            )

        val section = sectionOf(result.summaryBlock)
        assertTrue(section.length <= TurnContextCompactor.L2_RECALL_BUDGET_CHARS)
        assertTrue(section.lineSequence().count { it.startsWith("- src/File") } <= TurnContextCompactor.L2_RECALL_MAX_PAGES)
        assertTrue(section.contains("src/File0.kt"))
    }

    @Test
    fun stalePageWhoseFileChangedIsSkipped() = runBlocking {
        val workdir = tmp.newFolder("wt")
        val file = File(workdir, "src/Budget.kt").apply { parentFile.mkdirs(); writeText("fun parseBudget(x: Int) = x\n") }
        file.setLastModified(10_000L)
        val recall =
            FakeRecall(
                listOf(L2RecalledPage("src/Budget.kt", "fun parseBudget(x: Int) = old\n", storedAtMs = 5_000L)),
                workdir = workdir,
            )

        val result =
            TurnContextCompactor.compactWithL2Recall(
                oldTurnsWithError(),
                keepRecentTurns = 4,
                targetTokenBudget = 1_000,
                jobPrompt = "parseBudget",
                recall = recall,
            )

        assertFalse(result.summaryBlock.contains("= old"))
        assertFalse(result.summaryBlock.contains("[L2 GERİ ÇAĞRILAN"))
        assertEquals(TurnContextCompactor.compact(oldTurnsWithError(), 4, 1_000).summaryBlock, result.summaryBlock)
    }

    @Test
    fun l2FailureLeavesTodaysSummaryUnchanged() = runBlocking {
        val failing =
            object : L2PageRecall {
                override suspend fun search(query: String, topK: Int): List<L2RecalledPage> =
                    throw IllegalStateException("embedding backend down")

                override fun isStale(sourceLabel: String, storedAtMs: Long): Boolean = false
            }
        val turns = oldTurnsWithError()

        val result = TurnContextCompactor.compactWithL2Recall(turns, 4, 1_000, "parseBudget", failing)

        assertTrue(result.compacted)
        assertEquals(TurnContextCompactor.compact(turns, 4, 1_000).summaryBlock, result.summaryBlock)
    }

    @Test
    fun cancellationFromRecallIsNotSwallowed() {
        val cancelling =
            object : L2PageRecall {
                override suspend fun search(query: String, topK: Int): List<L2RecalledPage> =
                    throw kotlinx.coroutines.CancellationException("cancelled")

                override fun isStale(sourceLabel: String, storedAtMs: Long): Boolean = false
            }
        try {
            runBlocking { TurnContextCompactor.compactWithL2Recall(oldTurnsWithError(), 4, 1_000, "parseBudget", cancelling) }
            fail("cancellation must propagate")
        } catch (expected: kotlinx.coroutines.CancellationException) {
            assertEquals("cancelled", expected.message)
        }
    }

    @Test
    fun `tail thresholds ignore fixed prefix and retain model specific hysteresis`() {
        val budget = TurnContextCompactor.budgetForContextWindow(128_000)
        assertEquals(60_000, budget.high)
        assertEquals(40_000, budget.target)
        val prefix = org.json.JSONObject().put("role", "user").put("content", "x".repeat(100_000))
        val tail = org.json.JSONObject().put("role", "user").put("content", "x".repeat(100_000))
        assertFalse(TurnContextCompactor.shouldCompactTail(listOf(prefix, tail), 1, 5, -1, budget))
        val longTail = org.json.JSONObject().put("role", "user").put("content", "x".repeat(215_000))
        assertTrue(TurnContextCompactor.shouldCompactTail(listOf(prefix, longTail), 1, 5, -1, budget))
        assertFalse(TurnContextCompactor.shouldCompactTail(listOf(prefix, longTail), 1, 6, 5, budget))
        assertTrue(TurnContextCompactor.shouldCompactTail(listOf(prefix, longTail), 1, 8, 5, budget))
        assertEquals(18_000, TurnContextCompactor.budgetForContextWindow(64_000).target)
    }

    @Test
    fun `compaction counts tool call payloads in tail budget`() {
        val payload = org.json.JSONObject().put("role", "assistant").put("content", "").put("tool_calls", "x".repeat(15_000))
        val turns = listOf(TurnEntry.fromChatMessage(payload)) + List(4) { TurnEntry(role = "user", content = "recent") }
        assertTrue(TurnContextCompactor.compact(turns, keepRecentTurns = 4, targetTokenBudget = 1_000).compacted)
    }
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

    @Test
    fun keptTailNeverStartsWithToolResultAndKeepsItsToolCallMessage() {
        val turns =
            listOf(
                TurnEntry(role = "user", content = "u".repeat(20_000)),
                TurnEntry(role = "user", content = "plan"),
                TurnEntry(role = "assistant", content = "", toolName = "read_file,run_shell"),
                TurnEntry(role = "tool", content = "read ok"),
                TurnEntry(role = "tool", content = "shell ok"),
                TurnEntry(role = "user", content = "next"),
                TurnEntry(role = "assistant", content = "reply"),
                TurnEntry(role = "user", content = "last"),
            )

        // Index size - keep = 4 is the second tool result, so the cut moves back to the assistant tool_calls message.
        val result = TurnContextCompactor.compact(turns, keepRecentTurns = 4, targetTokenBudget = 1_000)

        assertTrue(result.compacted)
        assertEquals(2, result.compactedTurns)
        assertEquals(turns.drop(2), result.keptTurns)
        assertEquals("assistant", result.keptTurns.first().role)
    }

    @Test
    fun lastVerificationRunStaysVerbatimInKeptTail() {
        val turns =
            listOf(
                TurnEntry(role = "user", content = "u".repeat(20_000)),
                TurnEntry(role = "assistant", content = "", toolName = "run_gradle"),
                TurnEntry(role = "tool", content = "e: AppTest.kt:42: error: expected true"),
                TurnEntry(role = "assistant", content = "", toolName = "read_file"),
                TurnEntry(role = "tool", content = "file body"),
                TurnEntry(role = "user", content = "next"),
                TurnEntry(role = "assistant", content = "reply"),
                TurnEntry(role = "user", content = "last"),
            )

        val result = TurnContextCompactor.compact(turns, keepRecentTurns = 4, targetTokenBudget = 1_000)

        assertTrue(result.compacted)
        assertEquals(1, result.compactedTurns)
        assertEquals(turns.drop(1), result.keptTurns)
    }

    @Test
    fun anEarlyVerificationRunDoesNotPinTheWholeHistory() {
        val turns =
            listOf(
                TurnEntry(role = "user", content = "task"),
                TurnEntry(role = "assistant", content = "", toolName = "run_gradle"),
                TurnEntry(role = "tool", content = "e: early failure"),
            ) +
                (1..12).flatMap {
                    listOf(
                        TurnEntry(role = "assistant", content = "", toolName = "read_file"),
                        TurnEntry(role = "tool", content = "x".repeat(4_000)),
                    )
                }

        val result = TurnContextCompactor.compact(turns, keepRecentTurns = 4, targetTokenBudget = 1_000)

        assertTrue(result.compacted)
        assertEquals(4, result.keptTurns.size)
    }
}
