package com.suarez.coder.vps

import com.suarez.coder.mutation.MutantStatus
import com.suarez.coder.mutation.SyntheticMutant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Mutation Kill Score kapısı: mutant koşusu, dosya geri yükleme ve rapor hesabı. */
class VpsMutationGateRunnerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun toolsFor(dir: File): VpsLocalTools =
        VpsLocalTools(
            root = dir,
            commandRunner = { _, _ -> VpsLocalTools.CommandResult(1, "") },
        )

    @Test
    fun runMutantRestoresFileAndClassifiesSurvived() {
        val dir = tmp.newFolder("mut")
        val path = "core/src/main/java/com/suarez/coder/F.kt"
        val file =
            File(dir, path).apply {
                parentFile.mkdirs()
                writeText("if (a >= 3) return\n")
            }
        val mutant =
            SyntheticMutant(
                id = "M1",
                filePath = path,
                lineNumber = 1,
                operatorKind = com.suarez.coder.mutation.MutationOperatorKind.RELATIONAL_BOUNDARY,
                originalLine = "if (a >= 3) return",
                mutatedLine = "if (a > 3) return",
            )
        var seenDuringRun = ""
        val runner =
            VpsMutationGateRunner(
                tools = toolsFor(dir),
                testRunner = { m ->
                    seenDuringRun = file.readText()
                    com.suarez.coder.mutation
                        .MutantOutcome(m, MutantStatus.SURVIVED, 5L)
                },
            )
        val outcome = runner.runMutant(mutant)
        assertEquals(MutantStatus.SURVIVED, outcome.status)
        assertTrue(seenDuringRun.contains("a > 3"))
        assertEquals("if (a >= 3) return\n", file.readText())
    }

    @Test
    fun runMutantRestoresFileWhenTestRunnerThrows() {
        val dir = tmp.newFolder("mut-throw")
        val path = "core/src/main/java/com/suarez/coder/F.kt"
        val file =
            File(dir, path).apply {
                parentFile.mkdirs()
                writeText("if (a >= 3) return\n")
            }
        val mutant =
            SyntheticMutant(
                id = "M1",
                filePath = path,
                lineNumber = 1,
                operatorKind = com.suarez.coder.mutation.MutationOperatorKind.RELATIONAL_BOUNDARY,
                originalLine = "if (a >= 3) return",
                mutatedLine = "if (a > 3) return",
            )
        val runner =
            VpsMutationGateRunner(
                tools = toolsFor(dir),
                testRunner = { throw IllegalStateException("boom") },
            )
        val outcome = runner.runMutant(mutant)
        assertEquals(MutantStatus.COMPILE_ERROR, outcome.status)
        assertEquals("if (a >= 3) return\n", file.readText())
    }

    @Test
    fun runProducesKillScoreReport() {
        val dir = tmp.newFolder("mut-run")
        val path = "core/src/main/java/com/suarez/coder/F.kt"
        File(dir, path).apply {
            parentFile.mkdirs()
            writeText("if (a >= 3) return\nif (b == 2) return\n")
        }
        val runner =
            VpsMutationGateRunner(
                tools = toolsFor(dir),
                testRunner = { m ->
                    val status = if (m.id == "M1") MutantStatus.KILLED else MutantStatus.SURVIVED
                    com.suarez.coder.mutation
                        .MutantOutcome(m, status, 3L)
                },
            )
        val report = runner.run(listOf(path), maxMutants = 6)
        assertEquals(2, report.totalAttempted)
        assertEquals(1, report.killed)
        assertEquals(1, report.survived)
        assertEquals(50, report.killScorePercent)
        assertTrue(report.renderMarkdownCard().contains("Kill Score: 50%"))
        assertEquals("if (a >= 3) return\nif (b == 2) return\n", File(dir, path).readText())
    }

    @Test
    fun runWithNoProductionChangesIsEmptyReport() {
        val dir = tmp.newFolder("mut-empty")
        val runner =
            VpsMutationGateRunner(
                tools = toolsFor(dir),
                testRunner = { m ->
                    com.suarez.coder.mutation
                        .MutantOutcome(m, MutantStatus.KILLED, 1L)
                },
            )
        val report = runner.run(listOf("README.md"), maxMutants = 6)
        assertEquals(0, report.totalAttempted)
        assertEquals(100, report.killScorePercent)
    }
}
