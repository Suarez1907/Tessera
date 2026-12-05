package com.suarez.coder

import com.suarez.coder.agent.SelfReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hibrit mod sahte "diff yalnızca silme içeriyor" BLOCKER regresyonu: gerçek hunk diff. */
class SelfReviewHunksTest {
    private fun hunkCount(out: String) = Regex("@@ line ").findAll(out).count()

    @Test fun farApartChangesProduceTwoCompactHunks() {
        val before = (1..900).joinToString("\n") { "line $it" }
        val after = before.lines().toMutableList().also {
            it[79] = "line 80 changed"
            it[799] = "line 800 changed"
        }.joinToString("\n")
        val out = SelfReview.hunks(before, after)
        assertEquals(2, hunkCount(out))
        assertTrue("hunk çıktısı çok uzun: ${out.length}", out.length < 2_000)
        assertTrue(out.contains("- line 80\n"))
        assertTrue(out.contains("+ line 80 changed\n"))
        assertTrue(out.contains("- line 800\n"))
        assertTrue(out.contains("+ line 800 changed\n"))
        // Dokunulmamış orta satırlar asla -/+ olarak tekrarlanmamalı.
        assertFalse(out.contains("line 400"))
        assertFalse(out.contains("- line 100\n"))
        // view() kırpma limiti her iki değişikliğin + satırlarını da korumalı.
        val view = SelfReview.view(listOf(Triple("Big.kt", before, after)), maxChars = 2_000)
        assertTrue(view.contains("+ line 80 changed"))
        assertTrue(view.contains("+ line 800 changed"))
    }

    @Test fun singleLineChange() {
        val out = SelfReview.hunks("a\nb\nc\nd\ne", "a\nb\nX\nd\ne")
        assertEquals(1, hunkCount(out))
        assertTrue(out.contains("- c\n"))
        assertTrue(out.contains("+ X\n"))
        assertTrue(out.contains("  a\n") && out.contains("  e\n"))
    }

    @Test fun prependLine() {
        val out = SelfReview.hunks("b\nc", "a\nb\nc")
        assertEquals(1, hunkCount(out))
        assertTrue(out.contains("@@ line 1\n"))
        assertTrue(out.contains("+ a\n"))
        assertFalse(out.contains("- "))
    }

    @Test fun appendLine() {
        val out = SelfReview.hunks("a\nb", "a\nb\nc")
        assertEquals(1, hunkCount(out))
        assertTrue(out.contains("+ c\n"))
        assertFalse(out.contains("- "))
    }

    @Test fun deleteLine() {
        val out = SelfReview.hunks("a\nb\nc", "a\nc")
        assertEquals(1, hunkCount(out))
        assertTrue(out.contains("- b\n"))
        assertFalse(out.contains("+ "))
    }

    @Test fun noChangeIsEmpty() {
        assertEquals("", SelfReview.hunks("", ""))
        assertEquals("", SelfReview.hunks("a\nb\nc", "a\nb\nc"))
        val big = (1..900).joinToString("\n") { "line $it" }
        assertEquals("", SelfReview.hunks(big, big))
    }

    @Test fun nearbyChangesMergeIntoOneHunk() {
        // Aralarında 4 (<= 2*ctx=6) değişmeyen satır var: tek hunk'ta birleşmeli.
        val before = (1..20).joinToString("\n") { "line $it" }
        val after = before.lines().toMutableList().also {
            it[4] = "line 5 changed"
            it[9] = "line 10 changed"
        }.joinToString("\n")
        val out = SelfReview.hunks(before, after)
        assertEquals(1, hunkCount(out))
        assertTrue(out.contains("+ line 5 changed\n") && out.contains("+ line 10 changed\n"))
        // Bağlamdaki değişmeyen satır düz satır olarak kalmalı, -/+ değil.
        assertTrue(out.contains("  line 7\n"))
    }

    @Test fun emptyBeforeIsAllAdditions() {
        val out = SelfReview.hunks("", "a\nb")
        assertTrue(out.contains("+ a\n") && out.contains("+ b\n"))
        assertFalse(out.contains("- b\n"))
    }
}
