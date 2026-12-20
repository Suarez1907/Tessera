package com.suarez.coder.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionReadDeduplicatorTest {
    @Test
    fun deduplicatesUnchangedFullAndSubRangeReadsAndTracksTokenSavings() {
        val deduper = SessionReadDeduplicator(minBytesToDeduplicate = 128)
        val rawContent = (1..40).joinToString("\n") { line -> "val line_$line = \"sample payload line $line\"" }
        val fullRendered = rawContent.lines().mapIndexed { idx, l -> "${idx + 1}: $l" }.joinToString("\n")

        // First full read -> returns full rendered file.
        val first =
            deduper.recordOrDeduplicate(
                path = "./src/Sample.kt",
                rawFileContent = rawContent,
                renderedOutput = fullRendered,
                startLine = null,
                endLine = null,
                step = 3,
            )
        assertFalse(first.deduplicated)
        assertEquals(fullRendered, first.output)
        assertEquals(0, first.bytesSaved)

        // Second identical read -> compact stub referencing step 3 & sha256.
        val second =
            deduper.recordOrDeduplicate(
                path = "src/Sample.kt",
                rawFileContent = rawContent,
                renderedOutput = fullRendered,
                startLine = null,
                endLine = null,
                step = 7,
            )
        assertTrue(second.deduplicated)
        assertEquals(3, second.priorStep)
        assertEquals(40, second.omittedLines)
        assertTrue(second.output.startsWith("[UNCHANGED since step 3; sha256="))
        assertTrue(second.output.contains("40 lines omitted"))
        assertTrue(second.bytesSaved > 500)
        assertTrue(second.estimatedTokensSaved > 100)

        // Sub-range within an already-read full file is also deduplicated.
        val subRendered = (10..20).joinToString("\n") { "$it: val line_$it = \"sample payload line $it\"" }
        val third =
            deduper.recordOrDeduplicate(
                path = "src/Sample.kt",
                rawFileContent = rawContent,
                renderedOutput = subRendered,
                startLine = 10,
                endLine = 20,
                step = 9,
            )
        assertTrue(third.deduplicated)
        assertEquals(11, third.omittedLines)
        assertEquals(2, deduper.deduplicatedReads())
        assertTrue(deduper.totalEstimatedTokensSaved() > 100L)
    }

    @Test
    fun invalidatesOnFileEditOrShellMutationAndContentShaChange() {
        val deduper = SessionReadDeduplicator(minBytesToDeduplicate = 100)
        val v1 = (1..20).joinToString("\n") { "fun f$it() = $it // padding padding" }
        val v2 = v1.replace("fun f1() = 1", "fun f1() = 999")

        deduper.recordOrDeduplicate("A.kt", v1, v1, 1, 20, step = 1)
        assertTrue(deduper.recordOrDeduplicate("A.kt", v1, v1, 1, 20, step = 2).deduplicated)

        // write_file / patch_file / apply_patch invalidates A.kt
        deduper.onMutationTool("patch_file", path = "A.kt", output = "patch_file OK: A.kt")
        val afterPatch = deduper.recordOrDeduplicate("A.kt", v2, v2, 1, 20, step = 4)
        assertFalse(afterPatch.deduplicated)
        assertEquals(v2, afterPatch.output)

        // Failed patch does not invalidate another path B.kt
        deduper.recordOrDeduplicate("B.kt", v1, v1, 1, 20, step = 5)
        deduper.onMutationTool("apply_patch", path = "B.kt", output = "apply_patch ROLLBACK hunk#0")
        assertTrue(deduper.recordOrDeduplicate("B.kt", v1, v1, 1, 20, step = 6).deduplicated)

        // Mutating run_shell clears all paths
        deduper.onMutationTool("run_shell", output = "exit=0 duration_ms=5\nmodified")
        assertEquals(0, deduper.trackedPathCount())
        assertFalse(deduper.recordOrDeduplicate("B.kt", v1, v1, 1, 20, step = 8).deduplicated)
    }

    @Test
    fun resetForgetsAllReadsButKeepsTelemetryTotals() {
        val deduper = SessionReadDeduplicator(minBytesToDeduplicate = 100)
        val content = (1..20).joinToString("\n") { "fun g$it() = $it // padding padding" }

        deduper.recordOrDeduplicate("C.kt", content, content, 1, 20, step = 1)
        assertTrue(deduper.recordOrDeduplicate("C.kt", content, content, 1, 20, step = 2).deduplicated)
        val savedBefore = deduper.totalBytesSaved()

        deduper.reset()

        assertEquals(0, deduper.trackedPathCount())
        val afterReset = deduper.recordOrDeduplicate("C.kt", content, content, 1, 20, step = 3)
        assertFalse(afterReset.deduplicated)
        assertEquals(content, afterReset.output)
        assertEquals(1, deduper.deduplicatedReads())
        assertEquals(savedBefore, deduper.totalBytesSaved())
    }
}
