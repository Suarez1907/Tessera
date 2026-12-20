package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VpsEvalIsolationTest {
    private fun git(dir: File, vararg args: String): String {
        val p = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + args)
            .directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out
    }

    @Test
    fun isolatedWorktreeHasOneCommitAndNoLaterHistory() {
        val repo = Files.createTempDirectory("eval-iso").toFile()
        try {
            git(repo, "init", "-q")
            File(repo, "A.kt").writeText("base")
            git(repo, "add", "-A")
            git(repo, "commit", "-qm", "base")
            val base = git(repo, "rev-parse", "HEAD").trim()
            File(repo, "A.kt").writeText("the answer")
            git(repo, "commit", "-qam", "fix: the answer")
            git(repo, "checkout", "-q", "--detach", base)

            val r = VpsLocalTools(repo).isolateHistoryForEval()

            assertEquals(r.output, 0, r.exitCode)
            assertEquals("base", File(repo, "A.kt").readText())
            assertEquals("1", git(repo, "rev-list", "--all", "--count").trim())
            assertFalse(git(repo, "log", "--all", "--format=%s").contains("the answer"))
            assertTrue(git(repo, "status", "--porcelain").isBlank())
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun evalFilesRejectEscapingPathsAndGitInternals() {
        val o = JSONObject()
            .put("core/src/test/X.kt", "ok")
            .put("../etc/passwd", "no")
            .put("/abs", "no")
            .put(".git/config", "no")
            .put("a/../../b", "no")
        val parsed = VpsJobSpec.parseEvalFiles(o)
        assertEquals(setOf("core/src/test/X.kt"), parsed.keys)
    }

    @Test
    fun hiddenFilesBypassWriteGuardsAndFailuresFailTheOutcome() {
        val root = Files.createTempDirectory("eval-hidden").toFile()
        try {
            val tools = VpsLocalTools(root)
            val runner = VpsWheelJobRunner()
            val test = File(root, "core/src/test/HiddenTest.kt")
            test.parentFile.mkdirs()
            test.writeText("class AgentTest {\n" + "    fun test() = 1\n".repeat(100) + "}\n")
            assertTrue(runCatching { tools.writeFile("core/src/test/HiddenTest.kt", "hidden") }.isFailure)

            val errors = runner.writeHiddenEvalFiles(
                tools,
                linkedMapOf(
                    "core/src/test/HiddenTest.kt" to "hidden",
                    "new/tests/OtherTest.kt" to "other",
                    "../outside" to "unsafe",
                    ".git/config" to "unsafe",
                    "core/src/test/HiddenTest.kt/child" to "unwritable",
                ),
            )
            assertEquals("hidden", test.readText())
            assertEquals("other", File(root, "new/tests/OtherTest.kt").readText())
            assertEquals(3, errors.size)
            assertTrue(errors.any { it.startsWith("../outside:") })
            assertTrue(errors.any { it.startsWith(".git/config:") })
            val failed = runner.hiddenEvalOutcome(0, errors)
            assertFalse(failed.getBoolean("passed"))
            assertEquals(3, failed.getJSONArray("hiddenWriteErrors").length())
            assertTrue(runner.hiddenEvalOutcome(0, emptyList()).getBoolean("passed"))
            assertFalse(runner.hiddenEvalOutcome(1, emptyList()).getBoolean("passed"))
        } finally {
            root.deleteRecursively()
        }
    }
}
