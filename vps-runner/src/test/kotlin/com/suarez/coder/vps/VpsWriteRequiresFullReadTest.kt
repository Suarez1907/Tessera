package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VpsWriteRequiresFullReadTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun lines(n: Int) = (1..n).joinToString("\n") { "val v$it = $it" }

    private fun expectRejected(block: () -> Unit): String {
        try {
            block()
        } catch (e: VpsLocalTools.WriteGuardRejectedException) {
            return e.message.orEmpty()
        }
        fail("write_file should have been rejected")
        return ""
    }

    @Test
    fun partialReadDoesNotAllowOverwritingTheWholeFile() {
        val root = tmp.newFolder("partial")
        File(root, "A.kt").writeText(lines(20))
        val tools = VpsLocalTools(root)

        tools.readFile("A.kt", 5, 9)
        val msg = expectRejected { tools.writeFile("A.kt", "val only = 1\n") }

        assertTrue(msg.contains("not read in full"))
        assertTrue(msg.contains("patch_file"))
        assertEquals(lines(20), File(root, "A.kt").readText())
    }

    @Test
    fun fullReadAllowsWrite() {
        val root = tmp.newFolder("full")
        File(root, "A.kt").writeText(lines(20))
        val tools = VpsLocalTools(root)

        tools.readFile("A.kt")
        tools.writeFile("A.kt", lines(20) + "\nval extra = 0\n")

        assertTrue(File(root, "A.kt").readText().endsWith("val extra = 0\n"))
    }

    @Test
    fun readFromLineOneToEndCountsAsFullRead() {
        val root = tmp.newFolder("explicit-range")
        File(root, "A.kt").writeText(lines(10))
        val tools = VpsLocalTools(root)

        tools.readFile("A.kt", 1, 10)
        tools.writeFile("A.kt", lines(10) + "\n")
    }

    @Test
    fun fileWrittenByThisInstanceCanBeRewrittenWithoutReading() {
        val root = tmp.newFolder("own-write")
        val tools = VpsLocalTools(root)

        tools.writeFile("New.kt", lines(30))
        tools.writeFile("New.kt", lines(31))

        assertEquals(lines(31), File(root, "New.kt").readText())
    }

    @Test
    fun patchFileStillWorksOnPartiallyReadFile() {
        val root = tmp.newFolder("patch")
        File(root, "A.kt").writeText(lines(20))
        val tools = VpsLocalTools(root)

        tools.readFile("A.kt", 5, 9)
        tools.patchFile("A.kt", "val v7 = 7", "val v7 = 70")

        assertTrue(File(root, "A.kt").readText().contains("val v7 = 70"))
    }

    @Test
    fun shrinkGuardStillReportsItsOwnReasonFirst() {
        val root = tmp.newFolder("shrink-first")
        File(root, "Big.kt").writeText(lines(80))
        val tools = VpsLocalTools(root)

        val msg = expectRejected { tools.writeFile("Big.kt", "short") }
        assertTrue(msg.contains("destructive shrink"))
    }

    @Test
    fun listFilesReturnsOnlyCapEntriesInSortedOrderAndStopsWalking() {
        val root = tmp.newFolder("list")
        for (i in 1..50) File(root, "f%02d.txt".format(i)).writeText("x")
        val tools = VpsLocalTools(root)

        val out = tools.listFiles(".", "", 3).lines()

        assertEquals(3, out.size)
        assertEquals(out.sorted(), out)
    }
}
