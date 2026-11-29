package com.suarez.coder

import com.suarez.coder.evolution.FuzzyPatchRepairEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FuzzyPatchRepairEngineTest {
    private val engine = FuzzyPatchRepairEngine()

    private val open = "<".repeat(7) + " SEARCH"
    private val close = ">".repeat(7) + " REPLACE"
    private val sep = "=".repeat(7)

    private val file = """package com.suarez.coder.demo

class Demo {
    fun a(): Int {
        val first = 1
        val second = 2
        return first + second
    }
}
"""

    private fun diff(path: String, search: List<String>, replace: List<String>, separator: String = sep): String =
        (listOf(path, open) + search + listOf(separator) + replace + listOf(close)).joinToString("\n")

    @Test
    fun repairsBrokenSeparator() {
        val broken = diff(
            "app/src/Demo.kt",
            listOf("        val second = 2"),
            listOf("        val second = 3"),
            separator = "-------",
        )
        val result = engine.repair(broken, file)
        assertTrue(result.ok)
        assertEquals(FuzzyPatchRepairEngine.Strategy.MARKER_REPAIR, result.strategy)
        assertTrue(result.diff.contains(sep))
        assertFalse(result.diff.contains("-------"))
    }

    @Test
    fun repairsShiftedIndentationAndKeepsExactFileLines() {
        val shifted = diff(
            "app/src/Demo.kt",
            listOf("val first = 1", "val second = 2"),
            listOf("        val first = 10", "        val second = 20"),
        )
        val result = engine.repair(shifted, file)
        assertTrue(result.ok)
        assertTrue(result.diff.contains("        val first = 1"))
        assertTrue(result.diff.contains("        val first = 10"))
    }

    @Test
    fun rejectsAmbiguousMultipleMatches() {
        val ambiguousFile = """class Dup {
    val count = 100
    val total = 200
    val count = 100
    val total = 200
}
"""
        val patch = diff(
            "app/src/Dup.kt",
            listOf("val cnt = 100", "val total = 200"),
            listOf("val cnt = 300", "val total = 400"),
        )
        val result = engine.repair(patch, ambiguousFile)
        assertFalse(result.ok)
        assertEquals(FuzzyPatchRepairEngine.Strategy.REJECT, result.strategy)
        assertTrue(result.message.contains("aday") || result.message.contains("deterministik"))
    }

    @Test
    fun replaceLinesRejectsTruncatedContent() {
        val truncated = engine.replaceLines(file, 3, 8, "    class Demo {\n        fun a(): Int {")
        assertFalse(truncated.ok)
        assertTrue(truncated.error!!.contains("truncation"))
    }

    @Test
    fun replaceLinesWritesBalancedRange() {
        val ok = engine.replaceLines(file, 5, 6, "        val first = 10\n        val second = 20")
        assertTrue(ok.ok)
        assertTrue(ok.newText!!.contains("val second = 20"))
        assertFalse(ok.newText!!.contains("val second = 2\n"))
    }

    @Test
    fun repairIsDeterministic() {
        val patch = diff(
            "app/src/Demo.kt",
            listOf("        val second = 2"),
            listOf("        val second = 3"),
        )
        val first = engine.repair(patch, file)
        val second = engine.repair(patch, file)
        assertEquals(first.ok, second.ok)
        assertEquals(first.diff, second.diff)
        assertEquals(first.strategy, second.strategy)
    }
}
