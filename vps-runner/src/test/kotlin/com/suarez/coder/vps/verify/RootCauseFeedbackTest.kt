package com.suarez.coder.vps.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootCauseFeedbackTest {
    private val compileError =
        """
        > Task :app:compileKotlin FAILED
        e: file:///root/coder/app/src/main/java/com/x/Foo.kt:12:5 Unresolved reference: bar
        FAILURE: Build failed with an exception.
        """.trimIndent()

    @Test
    fun compileErrorPutsRootCauseFirstInFeedback() {
        val root = RootCauseFeedback.summarize(compileError)
        assertTrue("summary should name the Kotlin compile error", root!!.contains("KotlinCompileError"))
        assertTrue(root.length <= RootCauseFeedback.MAX_SUMMARY_CHARS)

        val focused = "e: file:///root/coder/app/src/main/java/com/x/Foo.kt:12:5 Unresolved reference: bar"
        val msg =
            RootCauseFeedback.verifyFeedbackMessage(
                turn = 3,
                baselineNote = "",
                focusedFeedback = focused,
                exemplarHint = null,
                rootCause = root,
            )
        assertTrue(msg.startsWith("Doğrulama geri bildirimi (tur #3):\nKök neden özeti:\n"))
        assertTrue(msg.indexOf("Kök neden özeti") < msg.indexOf("Unresolved reference"))
        assertTrue(msg.contains(focused))
    }

    @Test
    fun extractorExceptionFallsBackToNull() {
        val root = RootCauseFeedback.summarize(compileError) { error("boom") }
        assertNull(root)
    }

    @Test
    fun extractorBlankResultFallsBackToNull() {
        assertNull(RootCauseFeedback.summarize(compileError) { "   " })
        assertNull(RootCauseFeedback.summarize("   "))
    }

    @Test
    fun noRootCauseKeepsLegacyMessageExactly() {
        val focused = "some failure\nline two"
        val hint = "hint text"
        val legacy = "Doğrulama geri bildirimi (tur #7):\n\n${focused.take(6_000)}" + "\n\n$hint"
        val msg =
            RootCauseFeedback.verifyFeedbackMessage(
                turn = 7,
                baselineNote = "",
                focusedFeedback = focused,
                exemplarHint = hint,
                rootCause = null,
            )
        assertEquals(legacy, msg)
    }

    @Test
    fun rootCauseIsSizeBoundedAndBodyShrinksToKeepTotalLimit() {
        val longFocused = "x".repeat(10_000)
        val root = "r".repeat(RootCauseFeedback.MAX_SUMMARY_CHARS)
        val msg =
            RootCauseFeedback.verifyFeedbackMessage(
                turn = 1,
                baselineNote = "",
                focusedFeedback = longFocused,
                exemplarHint = null,
                rootCause = root,
            )
        // Legacy total: header (with its newline) + baselineNote("") + "\n" + body(<=6000).
        val legacyMax = "Doğrulama geri bildirimi (tur #1):\n".length + 1 + 6_000
        assertTrue("total must not exceed the legacy size limit", msg.length <= legacyMax)
        assertTrue(msg.contains(root))
    }
}
