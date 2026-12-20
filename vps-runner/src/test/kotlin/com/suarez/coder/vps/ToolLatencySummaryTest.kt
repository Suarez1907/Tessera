package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolLatencySummaryTest {
    @Test
    fun distinctToolNamesAreBoundedWithoutLosingCountsOrCrossingJobs() {
        val first = ToolLatencySummary()
        repeat(ToolLatencySummary.MAX_TRACKED_TOOLS * 3) {
            first.recordToolCall("tool-$it", 1, it % 2 == 0)
        }
        assertEquals(ToolLatencySummary.MAX_TRACKED_TOOLS, first.stats().size)
        assertEquals(ToolLatencySummary.MAX_TRACKED_TOOLS * 3, first.toJson().getInt("totalCalls"))
        assertEquals(ToolLatencySummary.MAX_TRACKED_TOOLS * 3 / 2, first.toJson().getInt("totalErrors"))
        assertEquals(0, ToolLatencySummary().toJson().getInt("totalCalls"))
    }

    @Test
    fun cachePercentageDoesNotOverflowDuringMultiplication() {
        val summary = ToolLatencySummary()
        summary.recordLlmUsage(Long.MAX_VALUE, Long.MAX_VALUE / 2)
        assertEquals(50, summary.cacheHitPct)
        val record = VpsJobStore.Record(jobId = "job", inputTokens = Long.MAX_VALUE, cachedTokens = Long.MAX_VALUE / 2)
        assertEquals(50, record.effectiveCacheHitPct)
    }

    @Test
    fun aggregatesCallsTotalsAndMaxPerTool() {
        val s = ToolLatencySummary()
        s.recordToolCall("read_file", 40, false)
        s.recordToolCall("read_file", 60, false)
        s.recordToolCall("run_gradle", 1_500, false)

        val byTool = s.stats().associateBy { it.tool }
        assertEquals(2, byTool.getValue("read_file").calls)
        assertEquals(100L, byTool.getValue("read_file").totalMs)
        assertEquals(50L, byTool.getValue("read_file").avgMs)
        assertEquals(60L, byTool.getValue("read_file").maxMs)
        assertEquals(3, s.totalCalls)
        assertEquals("run_gradle", s.stats().first().tool)
    }

    @Test
    fun countsErrorsAndClampsBadInput() {
        val s = ToolLatencySummary()
        s.recordToolCall("run_shell", 10, true)
        s.recordToolCall("run_shell", -5, false)
        s.recordToolCall("  ", 1, true)

        assertEquals(2, s.totalErrors)
        val shell = s.stats().first { it.tool == "run_shell" }
        assertEquals(2, shell.calls)
        assertEquals(1, shell.errors)
        assertEquals(10L, shell.totalMs)
        assertTrue(s.stats().any { it.tool == "unknown" })
        assertEquals(2, s.toJson().getInt("totalErrors"))
    }

    @Test
    fun errorResultDetection() {
        assertTrue(ToolLatencySummary.isErrorResult("read_file", "ARAÇ HATASI (read_file): boom"))
        assertTrue(ToolLatencySummary.isErrorResult("run_gradle", "exit=1\nFAILED"))
        assertTrue(!ToolLatencySummary.isErrorResult("run_gradle", "exit=0\nOK"))
        assertTrue(!ToolLatencySummary.isErrorResult("read_file", "exit=1 is just file text"))
    }

    @Test
    fun cacheHitPctFromLlmUsage() {
        val s = ToolLatencySummary()
        s.recordLlmUsage(inputTokens = 1_000, cachedTokens = 250)
        s.recordLlmUsage(inputTokens = 1_000, cachedTokens = 750)
        s.recordLlmUsage(inputTokens = 100, cachedTokens = 9_999) // cached clamped to input
        assertEquals((1_100L * 100 / 2_100).toInt(), s.cacheHitPct)
        assertEquals(3, s.toJson().getInt("llmCalls"))
    }

    @Test
    fun emptyRunFormatsAndSerializes() {
        val s = ToolLatencySummary()
        assertEquals("tools: none | kv-cache 0%", s.format())
        val json = s.toJson()
        assertEquals(0, json.getInt("totalCalls"))
        assertEquals(0, json.getInt("cacheHitPct"))
        assertEquals(0, json.getJSONArray("tools").length())
    }

    @Test
    fun formatListsTopToolsAndCollapsesRest() {
        val s = ToolLatencySummary()
        s.recordToolCall("run_gradle", 1_500, true)
        s.recordToolCall("read_file", 40, false)
        for (i in 1..5) s.recordToolCall("t$i", i.toLong(), false)
        s.recordLlmUsage(100, 50)

        val text = s.format()
        assertTrue(text, text.startsWith("tools: 7 calls, 1 err | run_gradle 1x 1.5s (1 err), read_file 1x 40ms"))
        assertTrue(text, text.contains("+2 more"))
        assertTrue(text, text.endsWith("kv-cache 50%"))
    }
}
