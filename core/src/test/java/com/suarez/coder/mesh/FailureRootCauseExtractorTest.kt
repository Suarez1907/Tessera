package com.suarez.coder.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the extractor contract the VPS runner relies on for the worker's verify feedback (G3). */
class FailureRootCauseExtractorTest {
    private val gradleCompileFailure =
        """
        > Task :app:compileKotlin FAILED
        e: file:///root/coder/app/src/main/java/com/x/Foo.kt:12:5 Unresolved reference: bar
        FAILURE: Build failed with an exception.
        """.trimIndent()

    @Test
    fun compileErrorIsTheRootCauseHeadline() {
        val digest = FailureRootCauseExtractor.extractStructured(gradleCompileFailure)
        assertEquals("KotlinCompileError", digest.errorType)
        assertEquals("src/main/java/com/x/Foo.kt:12", digest.location)
        val text = digest.format()
        assertTrue(text.lineSequence().first().startsWith("Kök Neden [KotlinCompileError]"))
        assertTrue(text.contains("Unresolved reference: bar"))
    }

    @Test
    fun formatNeverExceedsMaxLines() {
        val many = (1..50).joinToString("\n") { "e: file:///root/coder/app/src/F$it.kt:$it:1: Unresolved reference: x$it" }
        val lines = FailureRootCauseExtractor.extract(many).lines()
        assertTrue(lines.size <= FailureRootCauseExtractor.MAX_LINES)
    }

    @Test
    fun blankInputReportsEmptyError() {
        val digest = FailureRootCauseExtractor.extractStructured("  \n ")
        assertEquals("EmptyError", digest.errorType)
    }
}
