package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsGradleErrorExtractionTest {
    @Test
    fun prioritizesAssertionFailureAndCompilerLinesOverCleanup() {
        val log = """
            Downloading 1
            Downloading 2
            Downloading 3
            e: Foo.kt:5: unresolved reference: world
            java.lang.AssertionError: expected 2 but was 1
            com.example.FooTest > sample FAILED
            java.lang.IllegalStateException: nope
            Post job cleanup.
        """.trimIndent()
        val lines = VpsWheelJobRunner.actionableGradleLines(log)
        assertTrue(lines.any { it.contains("AssertionError") })
        assertTrue(lines.any { it.contains("FAILED") })
        assertTrue(lines.any { it.contains("e: ") })
        assertTrue(lines.any { it.contains("Exception") })
        assertFalse(lines.any { it.startsWith("Downloading") })
        assertFalse(lines.any { it.contains("Post job cleanup") })
        assertTrue(lines.size <= 35)
    }

    @Test
    fun capsAt35AndFallsBackToNonBlankLinesWhenNothingIsActionable() {
        val many = (1..40).joinToString("\n") { "java.lang.AssertionError: case $it" } +
            "\n" + (1..10).joinToString("\n") { "Post job cleanup." }
        val ranked = VpsWheelJobRunner.actionableGradleLines(many)
        assertEquals(35, ranked.size)
        assertTrue(ranked.all { it.contains("AssertionError") })

        val bland = (1..40).joinToString("\n") { "step $it" }
        val fallback = VpsWheelJobRunner.actionableGradleLines(bland)
        assertEquals(35, fallback.size)
        assertEquals("step 1", fallback.first())
        assertEquals("step 35", fallback.last())
    }

    @Test
    fun compilerDiagnosticsRankFirstEvenWhenTestFailureLinesFlood() {
        // 60 FAILED/Exception lines come before the compiler error. The 35-line cap must not drop it.
        val flood = (1..60).joinToString("\n") { "com.example.Case$it > run FAILED" }
        val log =
            "> Task :compileTestKotlin FAILED\n" +
                flood + "\n" +
                "e: file:///work/src/test/kotlin/FooTest.kt:5:10 Unresolved reference: bar\n" +
                "e: file:///work/src/main/kotlin/Foo.kt:9:3 Unresolved reference: baz\n" +
                "Post job cleanup."
        val lines = VpsWheelJobRunner.actionableGradleLines(log)
        assertEquals(35, lines.size)
        assertEquals("e: file:///work/src/test/kotlin/FooTest.kt:5:10 Unresolved reference: bar", lines[0])
        assertEquals("e: file:///work/src/main/kotlin/Foo.kt:9:3 Unresolved reference: baz", lines[1])
        assertTrue(lines.none { it.contains("Post job cleanup") })
    }

    @Test
    fun capsMeaningfulLinesAt6000Characters() {
        val huge = (1..40).joinToString("\n") { "java.lang.AssertionError: " + "E".repeat(400) + " case $it" }
        val lines = VpsWheelJobRunner.actionableGradleLines(huge)
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.size <= 35)
        assertTrue(lines.joinToString("\n").length <= 6_000)
        assertTrue(lines.all { it.contains("AssertionError") })
    }
}
