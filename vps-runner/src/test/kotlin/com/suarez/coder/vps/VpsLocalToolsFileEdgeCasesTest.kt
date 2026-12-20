package com.suarez.coder.vps

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Read/write/patch/search edge cases of [VpsLocalTools]: binary guard, line endings, bounded search, clear errors. */
class VpsLocalToolsFileEdgeCasesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun readFileReturnsPlaceholderInsteadOfBinaryBytes() {
        val root = tmp.newFolder("bin-read")
        File(root, "logo.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0, 0, 0, 0x0D))

        val out = VpsLocalTools(root).readFile("logo.png")

        assertEquals("Binary dosya metin olarak gösterilmez: logo.png (8 bayt)", out)
    }

    @Test
    fun patchFileRefusesBinaryFileAndLeavesItUntouched() {
        val root = tmp.newFolder("bin-patch")
        val original = byteArrayOf(0x00, 0x01, 0x02, 0x41, 0x42)
        File(root, "data.bin").writeBytes(original)

        try {
            VpsLocalTools(root).patchFile("data.bin", "AB", "XY")
            fail("expected the binary guard to reject the patch")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("ikili"))
        }
        assertArrayEquals(original, File(root, "data.bin").readBytes())
    }

    @Test
    fun patchFileRefusesNonUtf8TextAndKeepsBytesIntact() {
        val root = tmp.newFolder("latin1")
        // "café" in ISO-8859-1: the lone 0xE9 byte is not valid UTF-8, so a read/write round trip would corrupt it.
        val original = "caf\u00e9 one\nline two\n".toByteArray(Charsets.ISO_8859_1)
        File(root, "legacy.txt").writeBytes(original)

        try {
            VpsLocalTools(root).patchFile("legacy.txt", "line two", "line 2")
            fail("expected the UTF-8 guard to reject the patch")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("UTF-8"))
        }
        assertArrayEquals(original, File(root, "legacy.txt").readBytes())
    }

    @Test
    fun applyPatchRollsBackOnBinaryFileWithoutWriting() {
        val root = tmp.newFolder("bin-apply")
        val original = byteArrayOf(0x41, 0x00, 0x42)
        File(root, "blob.dat").writeBytes(original)

        val result =
            VpsLocalTools(root).applyPatch("blob.dat", listOf(VpsLocalTools.PatchHunk("A", "Z")))

        assertTrue(result, result.startsWith("apply_patch ROLLBACK"))
        assertArrayEquals(original, File(root, "blob.dat").readBytes())
    }

    @Test
    fun patchFileInCrlfFileKeepsCrlfWhenSingleLineMatchHasMultiLineReplacement() {
        val root = tmp.newFolder("crlf-exact")
        File(root, "Main.kt").writeText("fun alpha()\r\nfun beta()\r\n")

        VpsLocalTools(root).patchFile("Main.kt", "fun alpha()", "fun one()\nfun two()")

        assertEquals("fun one()\r\nfun two()\r\nfun beta()\r\n", File(root, "Main.kt").readText())
    }

    @Test
    fun writeFileToDirectoryFailsWithCleanMessage() {
        val root = tmp.newFolder("dir-write")
        File(root, "src").mkdirs()

        try {
            VpsLocalTools(root).writeFile("src", "text")
            fail("expected a directory error")
        } catch (e: IOException) {
            assertEquals("write_file: hedef bir dizin, dosya değil: src", e.message)
        }
    }

    @Test
    fun rgSearchSkipsBinaryFilesAndStaysBounded() {
        val root = tmp.newFolder("search")
        File(root, "data.bin").writeBytes(byteArrayOf(0, 'n'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte(), 'd'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte()))
        File(root, "many.txt").writeText((1..250).joinToString("\n") { "needle $it" })

        val result = VpsLocalTools(root).rgSearch("needle")

        assertTrue(result, result.contains(VpsLocalTools.RG_SEARCH_TRUNCATED_MARKER))
        assertTrue("data.bin must not produce hits", result.lines().none { it.startsWith("data.bin") })
        val hitLines = result.lines().count { it.startsWith("many.txt:") }
        assertEquals(VpsLocalTools.MAX_RG_SEARCH_HITS, hitLines)
    }
}
