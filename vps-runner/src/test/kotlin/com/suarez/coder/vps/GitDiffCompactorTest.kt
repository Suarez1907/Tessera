package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitDiffCompactorTest {
    private fun fileSection(
        path: String,
        vararg bodyLines: String,
    ): String =
        buildString {
            appendLine("diff --git a/$path b/$path")
            appendLine("index 1234567..89abcde 100644")
            appendLine("--- a/$path")
            appendLine("+++ b/$path")
            for (line in bodyLines) appendLine(line)
        }

    @Test
    fun `empty diff returns empty result`() {
        val result = GitDiffCompactor.compact("")
        assertEquals(0, result.totalFiles)
        assertEquals("", result.text)
        assertEquals(0, result.originalChars)
        assertEquals(0, result.compactedChars)
        assertTrue(result.omittedFiles.isEmpty())
        assertTrue(result.truncatedFiles.isEmpty())
    }

    @Test
    fun `small diff passes through unchanged and in original order`() {
        val a = fileSection("src/main/kotlin/A.kt", "@@ -1,2 +1,2 @@", "-old line", "+new line")
        val b = fileSection("src/main/kotlin/B.kt", "@@ -1 +1 @@", "-x", "+y")
        val raw = a + b
        val result = GitDiffCompactor.compact(raw)
        assertEquals(2, result.totalFiles)
        assertEquals(raw, result.text)
        assertEquals(raw.length, result.compactedChars)
        assertEquals(raw.length, result.originalChars)
        assertTrue(result.omittedFiles.isEmpty())
        assertTrue(result.truncatedFiles.isEmpty())
    }

    @Test
    fun `lockfiles are replaced with one-line summary`() {
        val lockBody = (1..50).joinToString("\n") { "+lock entry $it" }
        val raw = fileSection("package-lock.json", "@@ -1,50 +1,50 @@", lockBody)
        val result = GitDiffCompactor.compact(raw)
        assertEquals(1, result.totalFiles)
        assertTrue(result.omittedFiles.isEmpty())
        assertEquals(
            "[omitted generated/lockfile diff: package-lock.json (+50/-0 lines)]",
            result.text.trim(),
        )
        assertTrue(result.compactedChars < result.originalChars)
    }

    @Test
    fun `all noisy patterns are classified`() {
        val noisyPaths =
            listOf(
                "yarn.lock",
                "pnpm-lock.yaml",
                "Cargo.lock",
                "sub/dir/Gemfile.lock",
                "dist/app.min.js",
                "dist/app.min.css",
                "assets/logo.svg",
                "__snapshots__/App.test.ts.snap",
            )
        for (path in noisyPaths) {
            val raw = fileSection(path, "@@ -1 +1 @@", "-a", "+b")
            val result = GitDiffCompactor.compact(raw)
            assertEquals("noisy path not omitted: $path", 1, result.totalFiles)
            assertTrue("expected omitted summary for $path", result.text.startsWith("[omitted generated/lockfile diff: $path"))
        }
    }

    @Test
    fun `binary file diffs are omitted`() {
        val raw =
            "diff --git a/img.png b/img.png\n" +
                "index 111..222 100644\n" +
                "Binary files a/img.png and b/img.png differ\n"
        val result = GitDiffCompactor.compact(raw)
        assertEquals(1, result.totalFiles)
        assertEquals("[omitted generated/lockfile diff: img.png (+0/-0 lines)]", result.text.trim())
    }

    @Test
    fun `omitted summary counts added and removed lines`() {
        val raw =
            fileSection(
                "Cargo.lock",
                "@@ -1,3 +1,3 @@",
                " context",
                "-removed one",
                "-removed two",
                "+added one",
                "+added two",
                "+added three",
            )
        val result = GitDiffCompactor.compact(raw)
        assertEquals(
            "[omitted generated/lockfile diff: Cargo.lock (+3/-2 lines)]",
            result.text.trim(),
        )
    }

    @Test
    fun `test files are prioritized over source and other files under tight budget`() {
        val testSection = fileSection("src/test/kotlin/FooTest.kt", "@@ -1 +1 @@", "-a", "+b")
        val sourceSection = fileSection("src/main/kotlin/Foo.kt", "@@ -1 +1 @@", "-c", "+d")
        val readmeSection = fileSection("README.md", "@@ -1 +1 @@", "-e", "+f")
        // Reverse order in the raw diff to prove prioritization is not order-based.
        val raw = readmeSection + sourceSection + testSection
        val budget = testSection.length + sourceSection.length + 1
        val result = GitDiffCompactor.compact(raw, maxChars = budget)
        assertEquals(3, result.totalFiles)
        assertTrue(result.text.contains("FooTest.kt"))
        assertTrue(result.text.contains("Foo.kt"))
        assertFalse(result.text.contains("README.md"))
        assertEquals(listOf("README.md"), result.omittedFiles)
    }

    @Test
    fun `oversized section is truncated cleanly at line boundary with marker`() {
        val body = (1..500).joinToString("\n") { "+line $it with some content" }
        val raw = fileSection("src/main/kotlin/Big.kt", "@@ -0,0 +1,500 @@", body)
        val budget = 400
        val result = GitDiffCompactor.compact(raw, maxChars = budget)
        assertEquals(1, result.totalFiles)
        assertTrue("compactedChars=${result.compactedChars} budget=$budget", result.compactedChars <= budget)
        assertTrue(result.truncatedFiles.contains("src/main/kotlin/Big.kt"))
        assertTrue(result.text.contains("[... truncated "))
        assertTrue(result.text.endsWith(" chars ...]"))
        // No mid-line corruption: every line before the marker must be complete.
        val lines = result.text.split("\n")
        val markerIndex = lines.indexOfLast { it.startsWith("[... truncated ") }
        assertTrue(markerIndex > 0)
        for (i in 0 until markerIndex) {
            val line = lines[i]
            assertTrue(
                "line $i corrupted: $line",
                line.startsWith("+") || line.startsWith("diff --git") || line.startsWith("index ") || line.startsWith("---") ||
                    line.startsWith("+++") ||
                    line.startsWith("@@"),
            )
        }
        // Truncated content must be a prefix of the original body lines.
        assertEquals("+line 1 with some content", lines[5])
    }

    @Test
    fun `truncation marker char count matches dropped chars`() {
        val body = (1..300).joinToString("\n") { "+x $it" }
        val raw = fileSection("src/main/kotlin/Big.kt", "@@ -0,0 +1,300 @@", body)
        val result = GitDiffCompactor.compact(raw, maxChars = 300)
        val markerLine = result.text.lineSequence().last { it.startsWith("[... truncated ") }
        val dropped = markerLine.removePrefix("[... truncated ").removeSuffix(" chars ...]").toInt()
        // dropped counts characters removed from the rendered section text;
        // the joined output may add newline separators between sections.
        val separators =
            result.text.length - result.text.replace("\n", "").length -
                (raw.length - raw.replace("\n", "").length)
        // The marker reports characters dropped from the section body; the rendered
        // output also contains the marker line plus its newline separator.
        val markerLineLen = markerLine.length + 1
        assertEquals(raw.length - dropped, result.text.length - separators.coerceAtLeast(0) - markerLineLen)
        assertTrue(result.compactedChars <= 300)
    }

    @Test
    fun `budget too small for marker omits section entirely`() {
        val body = (1..100).joinToString("\n") { "+y $it" }
        val raw = fileSection("src/main/kotlin/Big.kt", "@@ -0,0 +1,100 @@", body)
        val result = GitDiffCompactor.compact(raw, maxChars = 10)
        assertEquals(1, result.totalFiles)
        assertEquals(listOf("src/main/kotlin/Big.kt"), result.omittedFiles)
        assertTrue(result.truncatedFiles.isEmpty())
        assertEquals("", result.text)
    }

    @Test
    fun `output order matches original diff order`() {
        val a = fileSection("src/main/kotlin/A.kt", "@@ -1 +1 @@", "-a", "+b")
        val lock = fileSection("yarn.lock", "@@ -1 +1 @@", "-c", "+d")
        val c = fileSection("src/main/kotlin/C.kt", "@@ -1 +1 @@", "-e", "+f")
        val raw = a + lock + c
        val result = GitDiffCompactor.compact(raw)
        val lines = result.text.split("\n")
        assertTrue(lines[0].startsWith("diff --git a/src/main/kotlin/A.kt"))
        val lockIndex = lines.indexOfFirst { it.startsWith("[omitted generated/lockfile diff: yarn.lock") }
        val cIndex = lines.indexOfFirst { it.startsWith("diff --git a/src/main/kotlin/C.kt") }
        assertTrue(lockIndex in 1 until cIndex)
    }

    @Test
    fun `default maxChars is 18000`() {
        // Build a diff larger than 18k chars; with default budget it must be truncated.
        val body = (1..2000).joinToString("\n") { "+padding line number $it to grow the diff" }
        val raw = fileSection("src/main/kotlin/Huge.kt", "@@ -0,0 +1,2000 @@", body)
        assertTrue(raw.length > 18_000)
        val result = GitDiffCompactor.compact(raw)
        assertTrue(result.compactedChars <= 18_000)
        assertTrue(result.truncatedFiles.contains("src/main/kotlin/Huge.kt"))
    }

    @Test
    fun `compacted chars never exceed maxChars for mixed diff`() {
        val sections = mutableListOf<String>()
        sections += fileSection("src/test/kotlin/T.kt", "@@ -1 +1 @@", "-a", "+b")
        sections += fileSection("package-lock.json", "@@ -1,999 +1,999 @@", (1..999).joinToString("\n") { "+lock $it" })
        sections += fileSection("src/main/kotlin/M.kt", "@@ -0,0 +1,400 @@", (1..400).joinToString("\n") { "+mid $it" })
        val raw = sections.joinToString("")
        val result = GitDiffCompactor.compact(raw, maxChars = 500)
        assertTrue(result.compactedChars <= 500)
        assertTrue(result.totalFiles == 3)
        assertEquals(3, result.omittedFiles.size + result.truncatedFiles.size + countFullyKept(result))
    }

    private fun countFullyKept(result: GitDiffCompactor.CompactedDiff): Int {
        val kept = result.totalFiles - result.omittedFiles.size - result.truncatedFiles.size
        return kept.coerceAtLeast(0)
    }

    @Test
    fun `deterministic - repeated compaction yields identical output`() {
        val raw =
            fileSection("src/main/kotlin/A.kt", "@@ -1 +1 @@", "-a", "+b") +
                fileSection("dist/app.min.js", "@@ -1 +1 @@", "-c", "+d") +
                fileSection("src/main/kotlin/Big.kt", "@@ -0,0 +1,200 @@", (1..200).joinToString("\n") { "+z $it" })
        val first = GitDiffCompactor.compact(raw, maxChars = 600)
        val second = GitDiffCompactor.compact(raw, maxChars = 600)
        assertEquals(first.text, second.text)
        assertEquals(first.omittedFiles, second.omittedFiles)
        assertEquals(first.truncatedFiles, second.truncatedFiles)
    }

    @Test
    fun `original and compacted char counts are reported`() {
        val raw = fileSection("src/main/kotlin/A.kt", "@@ -1 +1 @@", "-a", "+b")
        val result = GitDiffCompactor.compact(raw)
        assertEquals(raw.length, result.originalChars)
        assertEquals(result.text.length, result.compactedChars)
    }
}
