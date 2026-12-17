package com.suarez.coder.vps.planning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileLinePlanValidatorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun validSingleLineAndRangeAnchorsProduceNoWarning() {
        val root = tmp.newFolder("valid")
        File(root, "src").mkdirs()
        File(root, "src/App.kt").writeText("one\ntwo\nthree\n")

        val result = FileLinePlanValidator.validate("Edit src/App.kt:2 and src/App.kt:1-3", root)

        assertEquals(2, result.referencedCount)
        assertEquals(2, result.verifiedCount)
        assertTrue(result.missingPaths.isEmpty())
        assertTrue(result.outOfRangeLines.isEmpty())
        assertTrue(result.warningBlock.isEmpty())
    }

    @Test
    fun missingFileProducesGroundingWarning() {
        val result = FileLinePlanValidator.validate("Edit src/Missing.kt:12", tmp.root)

        assertEquals(1, result.referencedCount)
        assertEquals(0, result.verifiedCount)
        assertEquals(listOf("src/Missing.kt"), result.missingPaths)
        assertTrue(result.warningBlock.contains("read_file"))
        assertTrue(result.warningBlock.contains("src/Missing.kt"))
    }

    @Test
    fun outOfRangeLineProducesGroundingWarning() {
        val root = tmp.newFolder("range")
        File(root, "App.kt").writeText("one\ntwo")

        val result = FileLinePlanValidator.validate("Edit App.kt:2-9", root)

        assertEquals(1, result.referencedCount)
        assertEquals(0, result.verifiedCount)
        assertTrue(result.outOfRangeLines.single().contains("App.kt:2-9"))
        assertTrue(result.warningBlock.contains("2 satır"))
    }

    @Test
    fun newFileTagsAndUrlsAreIgnored() {
        val plan =
            """
            NEW: src/New.kt:1
            create src/Created.kt:10
            yeni dosya src/Yeni.kt:2
            See https://example.test/src/Remote.kt:999
            """.trimIndent()

        val result = FileLinePlanValidator.validate(plan, tmp.root)

        assertEquals(0, result.referencedCount)
        assertEquals(0, result.verifiedCount)
        assertTrue(result.warningBlock.isEmpty())
    }

    @Test
    fun shortMockPlanWithoutReferencesIsAccepted() {
        val result = FileLinePlanValidator.validate("Plan: implement Sample.kt", tmp.root)

        assertEquals(0, result.referencedCount)
        assertTrue(result.warningBlock.isEmpty())
    }

    @Test
    fun traversalCannotEscapeWorkdir() {
        val outside = tmp.newFolder("outside")
        File(outside, "Secret.kt").writeText("one")
        val root = tmp.newFolder("work")

        val result = FileLinePlanValidator.validate("Edit ../outside/Secret.kt:1", root)

        assertEquals(listOf("../outside/Secret.kt"), result.missingPaths)
        assertTrue(result.warningBlock.isNotBlank())
    }
}
