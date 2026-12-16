package com.suarez.coder.vps

import com.suarez.coder.vps.autofix.DeterministicZeroTurnFixer
import com.suarez.coder.vps.autofix.model.ZeroTurnFixReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class DeterministicZeroTurnFixerTest {
    @Test
    fun stripTrailingSpaces() {
        val (out, rules) = DeterministicZeroTurnFixer.normalize("fun x() {  \n    val a = 1\t\n")
        assertEquals("fun x() {\n    val a = 1\n", out)
        assertTrue(rules.contains(DeterministicZeroTurnFixer.RULE_STRIP_TRAILING_SPACES))
    }

    @Test
    fun collapseThreePlusBlankLinesToTwo() {
        val (out, rules) = DeterministicZeroTurnFixer.normalize("a\n\n\n\nb\n")
        assertEquals("a\n\n\nb\n", out)
        assertTrue(rules.contains(DeterministicZeroTurnFixer.RULE_COLLAPSE_BLANK_LINES))
    }

    @Test
    fun ensureSingleTrailingNewline() {
        val missing = DeterministicZeroTurnFixer.normalize("hello")
        assertEquals("hello\n", missing.first)
        assertTrue(missing.second.contains(DeterministicZeroTurnFixer.RULE_SINGLE_TRAILING_NEWLINE))

        val extras = DeterministicZeroTurnFixer.normalize("hello\n\n")
        assertEquals("hello\n", extras.first)
        assertTrue(extras.second.contains(DeterministicZeroTurnFixer.RULE_SINGLE_TRAILING_NEWLINE))
    }

    @Test
    fun deduplicateExactImportLinesPreservingOrder() {
        val src =
            """
            import a.B
            import c.D
            import a.B
            import e.F
            import c.D
            class X
            """.trimIndent()
        val (out, rules) = DeterministicZeroTurnFixer.normalize(src)
        val expected =
            """
            import a.B
            import c.D
            import e.F
            class X
            """.trimIndent() + "\n"
        assertEquals(expected, out)
        assertTrue(rules.contains(DeterministicZeroTurnFixer.RULE_DEDUP_IMPORTS))
        val importOrder = out.lines().filter { it.startsWith("import ") }
        assertEquals(listOf("import a.B", "import c.D", "import e.F"), importOrder)
    }

    @Test
    fun reportCountsOnlyModifiedFilesAndListsRulesDeterministically() {
        val dir = Files.createTempDirectory("zero-turn-fixer")
        val dirty = dir.resolve("Dirty.kt")
        val clean = dir.resolve("Clean.kt")
        Files.writeString(
            dirty,
            "import a.A  \nimport a.A\n\n\n\nfun f() {}\n\n",
            StandardCharsets.UTF_8,
        )
        Files.writeString(clean, "fun g() {}\n", StandardCharsets.UTF_8)

        val report: ZeroTurnFixReport = DeterministicZeroTurnFixer.fixFiles(listOf(dirty, clean))
        assertEquals(1, report.filesModified)
        assertEquals(
            listOf(
                DeterministicZeroTurnFixer.RULE_STRIP_TRAILING_SPACES,
                DeterministicZeroTurnFixer.RULE_COLLAPSE_BLANK_LINES,
                DeterministicZeroTurnFixer.RULE_SINGLE_TRAILING_NEWLINE,
                DeterministicZeroTurnFixer.RULE_DEDUP_IMPORTS,
            ),
            report.rulesApplied,
        )
        val fixed = Files.readString(dirty, StandardCharsets.UTF_8)
        assertEquals("import a.A\n\n\nfun f() {}\n", fixed)
        assertFalse(fixed.contains("  \n"))
    }

    @Test
    fun unchangedFileDoesNotCount() {
        val dir = Files.createTempDirectory("zero-turn-fixer-clean")
        val file = dir.resolve("Ok.kt")
        Files.writeString(file, "fun ok() {}\n", StandardCharsets.UTF_8)
        val report = DeterministicZeroTurnFixer.fixFiles(listOf(file))
        assertEquals(0, report.filesModified)
        assertTrue(report.rulesApplied.isEmpty())
    }
}
