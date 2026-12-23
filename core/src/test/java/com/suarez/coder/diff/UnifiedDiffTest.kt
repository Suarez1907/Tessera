package com.suarez.coder.diff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedDiffTest {
    private val before = (1..20).joinToString("\n", postfix = "\n") { "line $it" }

    @Test
    fun showsAChangeWithItsRealLineNumbers() {
        val change = UnifiedDiff.of("src/A.kt", before, before.replace("line 10\n", "line ten\nline ten and a half\n"))!!

        assertEquals(
            """
            --- a/src/A.kt
            +++ b/src/A.kt
            @@ -8,5 +8,6 @@
             line 8
             line 9
            -line 10
            +line ten
            +line ten and a half
             line 11
             line 12
            """.trimIndent(),
            change.text,
        )
        assertEquals(2 to 1, change.added to change.removed)
    }

    @Test
    fun changesFarFromEachOtherAreSeparateHunks() {
        val change = UnifiedDiff.of("A.kt", before, before.replace("line 2\n", "two\n").replace("line 18\n", ""))!!

        val file = UnifiedDiff.parse(change.text).single()
        assertEquals("A.kt", file.path)
        assertEquals(2, file.hunks.size)
        assertEquals(listOf(UnifiedDiff.Line('-', 2, null, "line 2"), UnifiedDiff.Line('+', null, 2, "two")), file.hunks[0].filter { it.kind != ' ' })
        assertEquals(listOf(UnifiedDiff.Line('-', 18, null, "line 18")), file.hunks[1].filter { it.kind != ' ' })
        assertEquals("the lines behind it moved up", 18, file.hunks[1].last { it.text == "line 19" }.newNo)
    }

    @Test
    fun aNewFileIsAllAdded() {
        val change = UnifiedDiff.of("New.kt", "", "a\n\nb\n")!!

        assertEquals(3 to 0, change.added to change.removed)
        assertEquals(listOf("a", "", "b"), UnifiedDiff.parse(change.text).single().hunks.single().map { it.text })
    }

    @Test
    fun anUnchangedFileHasNoDiff() {
        assertNull(UnifiedDiff.of("A.kt", before, before))
        assertNull(UnifiedDiff.of("A.kt", "", ""))
    }

    @Test
    fun aLongChangeIsCutButCountedInFull() {
        val change = UnifiedDiff.of("A.kt", "", (1..5_000).joinToString("\n") { "a rather long line with the number $it" }, maxChars = 1_000)!!

        assertTrue(change.text.length < 1_050)
        assertEquals(5_000, change.added)
        assertTrue(change.text, change.text.lines().last().matches(Regex("""\\ \d+ more lines""")))
        val two = UnifiedDiff.parse(change.text + "\n" + UnifiedDiff.of("B.kt", "x", "y")!!.text)
        assertEquals("the next file is read behind a cut one", listOf("A.kt", "B.kt"), two.map { it.path })
        assertEquals(listOf(change.text.lines().size - 4, 2), two.map { it.hunks.single().size })
    }

    @Test
    fun aWholeRewriteOfALargeFileStaysFast() {
        val old = (1..3_000).joinToString("\n") { "old $it" }
        val change = UnifiedDiff.of("A.kt", old, (1..3_000).joinToString("\n") { "new $it" })!!

        assertEquals(3_000 to 3_000, change.added to change.removed)
    }

    @Test
    fun readsTheDiffOfGitWithSeveralFiles() {
        val files =
            UnifiedDiff.parse(
                """
                diff --git a/one.txt b/one.txt
                index 1..2 100644
                --- a/one.txt
                +++ b/one.txt
                @@ -1 +1 @@
                --- old
                +++ new
                diff --git a/gone.txt b/gone.txt
                --- a/gone.txt
                +++ /dev/null
                @@ -1,1 +0,0 @@
                -bye
                """.trimIndent(),
            )

        assertEquals(listOf("one.txt", "gone.txt"), files.map { it.path })
        assertEquals(listOf("-- old", "++ new"), files[0].hunks.single().map { it.text })
    }
}
