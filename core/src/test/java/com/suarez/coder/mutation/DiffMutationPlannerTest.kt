package com.suarez.coder.mutation

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffMutationPlannerTest {
    private fun mutant(
        id: String,
        status: MutantStatus,
    ) = MutantOutcome(
        mutant =
            SyntheticMutant(
                id = id,
                filePath = "core/src/main/java/com/suarez/coder/X.kt",
                lineNumber = 7,
                operatorKind = MutationOperatorKind.RELATIONAL_BOUNDARY,
                originalLine = "if (x >= 3) return",
                mutatedLine = "if (x > 3) return",
            ),
        status = status,
        elapsedMs = 12L,
    )

    @Test
    fun killScoreExcludesCompileErrorsAndEmptyIs100() {
        assertEquals(100, MutationKillReport.killScorePercent(0, 0))
        assertEquals(66, MutationKillReport.killScorePercent(2, 1))
        assertEquals(100, MutationKillReport.killScorePercent(3, 0))
        assertEquals(0, MutationKillReport.killScorePercent(0, 2))
        val report = DiffMutationPlanner.buildReport(listOf(mutant("M1", MutantStatus.KILLED), mutant("M2", MutantStatus.COMPILE_ERROR)))
        assertEquals(100, report.killScorePercent)
        assertEquals(1, report.compileErrors)
        assertEquals(2, report.totalAttempted)
    }

    @Test
    fun markdownCardShowsScoreCountsAndSurvivedLocations() {
        val report =
            DiffMutationPlanner.buildReport(
                listOf(
                    mutant("M1", MutantStatus.KILLED),
                    mutant("M2", MutantStatus.SURVIVED),
                    mutant("M3", MutantStatus.TIMEOUT),
                ),
            )
        val card = report.renderMarkdownCard()
        assertTrue(card.contains("Kill Score: 50%"))
        assertTrue(card.contains("Killed: 1"))
        assertTrue(card.contains("Survived: 1"))
        assertTrue(card.contains("Timeouts: 1"))
        assertTrue(card.contains("X.kt:7"))
        val json: JSONObject = report.toJson()
        assertEquals(50, json.optInt("killScorePercent"))
        assertEquals(3, json.optJSONArray("outcomes").length())
    }

    @Test
    fun generatesEachOperatorKind() {
        val content =
            listOf(
                "package com.suarez.coder",
                "fun f(a: Int, b: Int, flag: Boolean): Int {",
                "    if (a >= 3) return 1",
                "    if (a == b) return 2",
                "    if (flag && ready) return 3",
                "    if (flag) return 4",
                "    return a + b",
                "}",
            ).joinToString("\n")
        val mutants =
            DiffMutationPlanner.generateMutants(
                mapOf("core/src/main/java/com/suarez/coder/F.kt" to (content to setOf(3, 4, 5, 6, 7))),
                maxMutants = 12,
            )
        val kinds = mutants.map { it.operatorKind }.toSet()
        assertTrue(MutationOperatorKind.RELATIONAL_BOUNDARY in kinds)
        assertTrue(MutationOperatorKind.EQUALITY_INVERSION in kinds)
        assertTrue(MutationOperatorKind.BOOLEAN_LOGIC in kinds)
        assertTrue(MutationOperatorKind.GUARD_NEGATION in kinds)
        assertTrue(MutationOperatorKind.ARITHMETIC_SIGN in kinds)
        assertEquals(listOf("M1", "M2", "M3", "M4", "M5"), mutants.map { it.id })
        assertTrue(mutants.all { it.originalLine != it.mutatedLine })
    }

    @Test
    fun skipsTestsImportsCommentsAnnotationsAndStringOnlyLines() {
        val content =
            listOf(
                "import kotlin.math.max",
                "// if (a >= 3) return",
                "@Deprecated(\"x\")",
                "val s = \"a >= b && c == d\"",
                "if (a >= 3) return",
            ).joinToString("\n")
        val mutants =
            DiffMutationPlanner.generateMutants(
                mapOf(
                    "core/src/main/java/com/suarez/coder/F.kt" to (content to setOf(1, 2, 3, 4, 5)),
                    "core/src/test/java/com/suarez/coder/FTest.kt" to ("if (a >= 3) return" to setOf(1)),
                    "app/src/main/java/com/suarez/coder/G.kt" to ("if (a >= 3) return" to setOf(1)),
                ),
                maxMutants = 12,
            )
        // Only line 5 of F.kt and G.kt qualify; test path excluded.
        assertEquals(2, mutants.size)
        assertTrue(mutants.none { it.filePath.contains("src/test") })
        assertTrue(mutants.all { it.mutatedLine.contains("a > 3") })
    }

    @Test
    fun spreadsRoundRobinAcrossFilesAndClampsCap() {
        fun file(n: Int) = (1..n).joinToString("\n") { "if (a >= $it) return $it" }
        val changed =
            mapOf(
                "core/src/main/java/com/suarez/coder/B.kt" to (file(3) to setOf(1, 2, 3)),
                "core/src/main/java/com/suarez/coder/A.kt" to (file(3) to setOf(1, 2, 3)),
            )
        val mutants = DiffMutationPlanner.generateMutants(changed, maxMutants = 4)
        assertEquals(4, mutants.size)
        assertEquals(listOf("A.kt", "B.kt", "A.kt", "B.kt"), mutants.map { it.filePath.substringAfterLast('/') })
        assertEquals(1, DiffMutationPlanner.generateMutants(changed, maxMutants = 0).size)
        assertEquals(6, DiffMutationPlanner.generateMutants(changed, maxMutants = 99).size)
    }

    @Test
    fun unchangedLinesAreNotMutated() {
        val content = "if (a >= 3) return\nif (b <= 2) return"
        val mutants =
            DiffMutationPlanner.generateMutants(
                mapOf("core/src/main/java/com/suarez/coder/F.kt" to (content to setOf(2))),
            )
        assertEquals(1, mutants.size)
        assertEquals(2, mutants[0].lineNumber)
        assertFalse(mutants[0].mutatedLine.contains(">="))
    }
}
