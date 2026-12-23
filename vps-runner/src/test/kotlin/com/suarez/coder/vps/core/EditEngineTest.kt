package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditEngineTest {
    private val file = "class A {\n    fun one() = 1\n\n    fun two(): Int {\n        return 2\n    }\n}\n"

    private fun applied(
        old: String,
        new: String,
        content: String = file,
        all: Boolean = false,
    ) = EditEngine.apply(content, old, new, all) as EditEngine.Outcome.Applied

    private fun rejected(
        old: String,
        new: String,
        content: String = file,
    ) = (EditEngine.apply(content, old, new) as EditEngine.Outcome.Rejected).reason

    @Test
    fun appliesAnExactEdit() {
        val out = applied("fun one() = 1", "fun one() = 11")
        assertTrue(out.content.contains("fun one() = 11"))
        assertEquals("", out.note)
    }

    @Test
    fun ignoresCopiedLineNumbers() {
        val out = applied("4|    fun two(): Int {\n5|        return 2", "4|    fun two(): Int {\n5|        return 22")
        assertTrue(out.content, out.content.contains("    fun two(): Int {\n        return 22\n    }"))
        val padded = applied("    4 |     fun two(): Int {\n    5 |         return 2", "    4 |     fun two(): Int {\n    5 |         return 22")
        assertEquals(out.content, padded.content)
    }

    @Test
    fun ignoresTheBarAfterTheLineNumber() {
        val table = "| name | does |\n|---|---|\n| `a` | one |\n"
        // Shown as "3|| `a` | one |".
        val row = applied("|| `a` | one |", "|| `a` | one |\n|| `b` | two |", table)
        assertEquals(table + "| `b` | two |\n", row.content)
        assertTrue(row.note, "|" in row.note)
        assertEquals(row.content, applied("|| `a` | one |", "| `a` | one |\n| `b` | two |", table).content)
        assertTrue("fun one() = 11" in applied("|    fun one() = 1", "|    fun one() = 11").content)
    }

    @Test
    fun ignoresIndentationDrift() {
        val out = applied("fun two(): Int {\n    return 2\n}", "fun two(): Int {\n    return 3\n}")
        assertTrue(out.content, out.content.contains("    fun two(): Int {\n        return 3\n    }"))
        assertTrue(out.note.contains("indentation"))
    }

    @Test
    fun neverGuessesBetweenTwoPlaces() {
        val twice = "a = 1\nb = 2\na = 1\n"
        assertTrue(rejected("a = 1", "a = 3", twice).contains("lines 1, 3"))
        assertEquals("a = 3\nb = 2\na = 3\n", applied("a = 1", "a = 3", twice, all = true).content)
    }

    @Test
    fun aMissShowsTheClosestLines() {
        val reason = rejected("    fun two(): Int {\n        return 5\n    }", "x")
        assertTrue(reason, reason.contains("4|    fun two(): Int {"))
        assertTrue(reason, reason.contains("5|        return 2"))
    }

    @Test
    fun aSmallDifferenceIsPointedOut() {
        val source = "val a = 1\nprivate val guard = Regex(\"\\\\b(if|while)\\\\s*\\\\(\\s*!\")\nval b = 2\n"
        val reason = rejected("private val guard = Regex(\"\\\\b(if|while)\\\\s*\\\\(\\\\s*!\")", "private val guard = null", source)
        assertTrue(reason, reason.contains("Line 2 has `ile)\\\\s*\\\\(\\s*!\")` where old_string has `ile)\\\\s*\\\\(\\\\s*!\")`."))
        val other = rejected("    fun two(): Long {\n        return something(else)", "x")
        assertTrue(other, other.contains("Line 4 has `fun two(): Int {` where old_string has `fun two(): Long {`."))
        val flat = rejected("    fun two(): Int {\n    return 2\n    }", "x")
        assertTrue(flat, flat.contains("Line 5 is indented by 8, in old_string by 4."))
        assertTrue("lines that have little in common are only shown", "where old_string has" !in rejected("fun three(a: String, b: String): Int {\n        return 2", "x"))
    }

    @Test
    fun saysWhenTheEditIsAlreadyThere() {
        assertTrue(rejected("fun zero() = 0 // old", "    fun two(): Int {\n        return 2").contains("already there"))
    }

    @Test
    fun refusesPlaceholders() {
        assertTrue(rejected("fun one() = 1", "fun one() = 1\n    // ... existing code ...").contains("placeholder"))
        assertNull(EditEngine.placeholderIn("// the rest of the list is kept", null))
        assertNotNull(EditEngine.placeholderIn("a\n    // ... rest of the file unchanged\n", null))
    }

    @Test
    fun warnsAboutBracketsTheEditLeftOpen() {
        val broken = file.replace("        return 2\n    }\n", "        return 2\n")
        assertTrue(EditEngine.bracketWarning("A.kt", file, broken)!!.contains("1 '{' never closed"))
        assertNull(EditEngine.bracketWarning("A.kt", file, file.replace("return 2", "return listOf(\"(\", \"\${a(\"x\")}\").size // (")))
        assertNull(EditEngine.bracketWarning("A.kt", file, file.replace("return 2", "return if (c == '{') 1 else 2")))
        assertNull(EditEngine.bracketWarning("notes.md", file, broken))
    }
}
