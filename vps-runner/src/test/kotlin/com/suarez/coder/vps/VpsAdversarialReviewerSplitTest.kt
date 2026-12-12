package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** A change bigger than one critic context is reviewed in parts instead of skipping the critic. */
class VpsAdversarialReviewerSplitTest {
    @Test
    fun splitKeepsEveryChangedLine_withinBudget_cuttingBigFilesAtHunks() {
        val diff =
            buildString {
                append(fileDiff("small/A.kt", hunks = 1, linesPerHunk = 5))
                append(fileDiff("big/Many.kt", hunks = 40, linesPerHunk = 30))
                append(newFileDiff("big/New.kt", lines = 1_500))
                append(fileDiff("small/B.kt", hunks = 2, linesPerHunk = 5))
            }
        val budget = 20_000
        val parts = VpsAdversarialReviewer.splitDiff(diff, budget)
        assertTrue("parts=${parts.size}", parts.size > 2)
        parts.forEach { (text, _) -> assertTrue("part ${text.length}", text.length <= budget) }
        val joined = parts.joinToString("") { it.first }
        val changed = diff.lines().filter { (it.startsWith("+") || it.startsWith("-")) && !it.startsWith("+++") && !it.startsWith("---") }
        changed.forEach { assertTrue("missing: $it", joined.contains(it)) }
        // Every piece of a cut file repeats its header, so the critic knows the path.
        parts.filter { "big/Many.kt" in it.second }.forEach { (text, _) ->
            assertTrue(text.contains("diff --git a/big/Many.kt b/big/Many.kt"))
        }
        assertEquals(setOf("small/A.kt", "big/Many.kt", "big/New.kt", "small/B.kt"), parts.flatMap { it.second }.toSet())
    }

    @Test
    fun mergeResults_blockerWins_unreviewedPartIsNeverPass() {
        val r = VpsAdversarialReviewer()
        val pass = VpsAdversarialReviewer.Result(VpsAdversarialReviewer.Verdict.PASS)
        val unavailable = VpsAdversarialReviewer.Result(VpsAdversarialReviewer.Verdict.UNAVAILABLE, warning = "zaman aşımı")
        val fix =
            VpsAdversarialReviewer.Result(
                VpsAdversarialReviewer.Verdict.FIX_REQUIRED,
                listOf(VpsAdversarialReviewer.Finding("HIGH", "a.kt", "bug", "fix")),
            )
        assertEquals(VpsAdversarialReviewer.Verdict.PASS, r.mergeResults(listOf(pass, pass)).verdict)
        val partial = r.mergeResults(listOf(pass, unavailable))
        assertEquals(VpsAdversarialReviewer.Verdict.UNAVAILABLE, partial.verdict)
        assertTrue(partial.warning.contains("parça 2/2"))
        val blocked = r.mergeResults(listOf(unavailable, fix, pass))
        assertEquals(VpsAdversarialReviewer.Verdict.FIX_REQUIRED, blocked.verdict)
        assertEquals(1, blocked.highOrCritical.size)
    }

    @Test
    fun assembleContexts_realGit_largeChangeBecomesSeveralBoundedParts() {
        val root = Files.createTempDirectory("critic-split").toFile()
        try {
            git(root, "init", "-q", "-b", "main")
            File(root, "src").mkdirs()
            for (i in 1..6) File(root, "src/F$i.kt").writeText((1..400).joinToString("\n") { "val v${i}_$it = $it" } + "\n")
            git(root, "add", "-A")
            git(root, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "base")
            git(root, "checkout", "-q", "-b", "feat/x")
            for (i in 1..6) {
                File(root, "src/F$i.kt").writeText((1..400).joinToString("\n") { "val v${i}_$it = ${it * 2} // changed line $it" } + "\n")
            }
            git(root, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-am", "big")
            val tools = VpsLocalTools(root)
            val reviewer = VpsAdversarialReviewer()
            val contexts = reviewer.assembleContexts(tools, "main")
            assertTrue("contexts=${contexts.size}", contexts.size in 2..VpsAdversarialReviewer.MAX_REVIEW_PARTS)
            contexts.forEachIndexed { i, c ->
                assertTrue(c.length <= VpsAdversarialReviewer.MAX_CONTEXT_CHARS + 512)
                assertTrue(c.contains("## Review part ${i + 1}/${contexts.size}"))
            }
            val all = contexts.joinToString("\n")
            for (i in 1..6) assertTrue(all.lines().filter { it.contains("v${i}_40") }.joinToString("\n").take(800), all.contains("+val v${i}_400 = 800 // changed line 400"))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun fileDiff(
        path: String,
        hunks: Int,
        linesPerHunk: Int,
    ): String =
        buildString {
            append("diff --git a/$path b/$path\nindex 1111111..2222222 100644\n--- a/$path\n+++ b/$path\n")
            for (h in 0 until hunks) {
                append("@@ -${h * 100 + 1},$linesPerHunk +${h * 100 + 1},$linesPerHunk @@ fun f$h()\n")
                for (l in 0 until linesPerHunk) {
                    append("-old $path h$h l$l\n+new $path h$h l$l with some extra text to make it longer\n")
                }
            }
        }

    private fun newFileDiff(
        path: String,
        lines: Int,
    ): String =
        buildString {
            append("diff --git a/$path b/$path\nnew file mode 100644\nindex 0000000..3333333\n--- /dev/null\n+++ b/$path\n")
            append("@@ -0,0 +1,$lines @@\n")
            for (l in 0 until lines) append("+added $path line $l\n")
        }

    private fun git(
        dir: File,
        vararg args: String,
    ) {
        val p = ProcessBuilder(listOf("git") + args).directory(dir).redirectErrorStream(true).start()
        p.waitFor(30, TimeUnit.SECONDS)
        check(p.exitValue() == 0) { p.inputStream.bufferedReader().readText() }
    }
}
