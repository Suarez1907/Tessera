package com.suarez.coder.wheel

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticWheelBusVerifierDefectTest {
    private val bus = SemanticWheelBus()

    /** A red build whose only generic words sit in ordinary (non-failure) Gradle lines. */
    private val plainGradleOutput =
        """
        > Task :core:dependencies
        > Task :app:compileDebugKotlin UP-TO-DATE
        Resolving dependency graph for the interface schema of the module
        BUILD SUCCESSFUL in 4s
        """.trimIndent()

    private val unresolvedReferenceLine = "e: /w/app/src/main/Foo.kt:10:5 Unresolved reference: bar"

    @Test
    fun plainGradleOutputWithGenericWordsIsLocalDefectForTwoFiles() {
        val defect = bus.classifyVerifierDefect(
            findings = emptyList(),
            affectedFiles = listOf("app/src/main/A.kt", "core/src/main/B.kt"),
            fullErrorOrStacktrace = plainGradleOutput,
            consecutiveLocalFailures = 0,
        )
        assertEquals(SemanticWheelBus.VerifierDefectClass.LOCAL_DEFECT, defect)
    }

    @Test
    fun errorLineWithoutDesignWordsIsLocalDefectEvenWhenProseHasGenericWords() {
        val output = plainGradleOutput + "\n" + unresolvedReferenceLine
        val defect = bus.classifyVerifierDefect(
            findings = emptyList(),
            affectedFiles = listOf("app/src/main/A.kt", "core/src/main/B.kt"),
            fullErrorOrStacktrace = output,
            consecutiveLocalFailures = 0,
        )
        assertEquals(SemanticWheelBus.VerifierDefectClass.LOCAL_DEFECT, defect)
    }

    @Test
    fun contractErrorLineIsArchitecturalDefect() {
        val defect = bus.classifyVerifierDefect(
            findings = emptyList(),
            affectedFiles = listOf("app/src/main/Foo.kt"),
            fullErrorOrStacktrace = "e: /w/app/src/main/Foo.kt:10:5 Overrides nothing: fun bar()",
            consecutiveLocalFailures = 0,
        )
        assertEquals(SemanticWheelBus.VerifierDefectClass.ARCHITECTURAL_DEFECT, defect)
    }

    @Test
    fun designErrorLineAcrossTwoFilesIsArchitecturalDefect() {
        val defect = bus.classifyVerifierDefect(
            findings = emptyList(),
            affectedFiles = listOf("app/src/main/A.kt", "core/src/main/B.kt"),
            fullErrorOrStacktrace = "e: /w/app/src/main/A.kt:3:1 Type mismatch against the interface of B",
            consecutiveLocalFailures = 0,
        )
        assertEquals(SemanticWheelBus.VerifierDefectClass.ARCHITECTURAL_DEFECT, defect)
    }

    @Test
    fun twoConsecutiveLocalFailuresAreArchitecturalDefect() {
        val defect = bus.classifyVerifierDefect(
            findings = emptyList(),
            affectedFiles = listOf("app/src/main/A.kt"),
            fullErrorOrStacktrace = plainGradleOutput,
            consecutiveLocalFailures = 2,
        )
        assertEquals(SemanticWheelBus.VerifierDefectClass.ARCHITECTURAL_DEFECT, defect)
    }

    @Test
    fun routeVerifierFailureKeepsPlainGradleOutputOnLocalBackEdge() = runBlocking {
        val resolution = bus.routeVerifierFailure(
            findings = emptyList(),
            affectedFiles = listOf("app/src/main/A.kt", "core/src/main/B.kt"),
            fullErrorOrStacktrace = plainGradleOutput,
            consecutiveLocalFailures = 0,
        )
        assertTrue(resolution is SemanticWheelBus.VerifierFailureResolution.LocalBackEdge)
        assertEquals(null, bus.latestFailureChord())
    }

    @Test
    fun routeVerifierFailureSendsRealErrorToPlannerChord() = runBlocking {
        val resolution = bus.routeVerifierFailure(
            findings = emptyList(),
            affectedFiles = listOf("app/src/main/Foo.kt"),
            fullErrorOrStacktrace = "e: /w/app/src/main/Foo.kt:10:5 Overrides nothing: fun bar()",
            consecutiveLocalFailures = 0,
        )
        assertTrue(resolution is SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord)
    }

    @Test
    fun parsedErrorLinesKeepsOnlyFailureLines() {
        val output = listOf(
            "> Task :a:compile",
            "e: /x/A.kt:1:1 bad",
            "> Task :a:test FAILED",
            "Caused by: java.lang.IllegalStateException: no",
            "plain dependency line",
        ).joinToString("\n")
        assertEquals(
            listOf(
                "e: /x/A.kt:1:1 bad",
                "> Task :a:test FAILED",
                "Caused by: java.lang.IllegalStateException: no",
            ),
            SemanticWheelBus.parsedErrorLines(output),
        )
    }
}
