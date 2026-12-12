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
}
