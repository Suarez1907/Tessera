package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WriteFileShrinkGuardTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun lines(count: Int): String = (1..count).joinToString("\n") { "line $it" }

    @Test
    fun newFilesAndFilesAtThresholdAreNotRestricted() {
        assertNull(WriteFileShrinkGuard.rejectionReason(null, ""))
        assertNull(WriteFileShrinkGuard.rejectionReason(lines(50), "tiny"))
    }

    @Test
    fun shrinkBelowHalfIsRejectedAndExactlyHalfIsAllowed() {
        val existing = lines(100)

        val reason = WriteFileShrinkGuard.rejectionReason(existing, lines(49))
        assertTrue(reason!!.contains("destructive shrink"))
        assertTrue(reason.contains("replace_in_file"))
        assertNull(WriteFileShrinkGuard.rejectionReason(existing, lines(50)))
    }

    @Test
    fun explicitOptInAllowsIntentionalDestructiveReplacement() {
        assertNull(WriteFileShrinkGuard.rejectionReason(lines(101), "replacement", allowDestructiveShrink = true))
    }

    @Test
    fun writeFileEnforcesGuardWithoutChangingDiskOrStagingAndSupportsOptIn() {
        val root = tmp.newFolder("write-guard")
        val tools = VpsLocalTools(root)
        val original = lines(80)
        File(root, "Large.kt").writeText(original)

        val failure = runCatching { tools.writeFile("Large.kt", "truncated") }
        assertTrue(failure.isFailure)
        assertTrue(failure.exceptionOrNull()!!.message!!.contains("replace_in_file"))
        assertEquals(original, File(root, "Large.kt").readText())
        assertFalse(tools.staged.paths().contains("Large.kt"))

        tools.readFile("Large.kt")
        tools.writeFile("Large.kt", "intentional", allowDestructiveShrink = true)
        assertEquals("intentional", File(root, "Large.kt").readText())
    }

    @Test
    fun readFileMarksEofOnlyWhenReturnedWindowReachesEnd() {
        val root = tmp.newFolder("eof")
        val tools = VpsLocalTools(root)
        File(root, "A.txt").writeText(lines(5))

        val middle = tools.readFile("A.txt", 1, 2)
        assertFalse(middle.contains("[EOF"))
        assertTrue(tools.readFile("A.txt", 4, 5).endsWith("[EOF - line 5 of 5]"))
        assertTrue(tools.readFile("A.txt", 4, 99).endsWith("[EOF - line 5 of 5]"))
        assertTrue(tools.readFile("A.txt", 99, 120).endsWith("[EOF - line 5 of 5]"))
    }
}
