package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GitExcludeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun git(
        dir: File,
        vararg args: String,
    ): String {
        val p = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false") + args).directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "git ${args.joinToString(" ")}: $out" }
        return out
    }

    @Test
    fun hidesTheDirectoryInAWorktreeOfAMirror() {
        val clone = tmp.newFolder("clone")
        git(clone, "init", "-q")
        git(clone, "commit", "-q", "--allow-empty", "-m", "x")
        val worktree = File(tmp.root, "wt")
        git(clone, "worktree", "add", "-q", worktree.path)
        File(worktree, ".tessera/tmp").mkdirs()
        File(worktree, ".tessera/tmp/check-1.log").writeText("log")
        assertEquals("?? .tessera/", git(worktree, "status", "--short").trim())

        assertTrue(GitExclude.add(worktree, listOf("/.tessera/tmp/")))
        assertTrue(GitExclude.add(worktree, listOf("/.tessera/tmp/", "*.pyc")))
        assertEquals("", git(worktree, "status", "--short").trim())
        assertEquals("written once", 1, File(clone, ".git/info/exclude").readLines().count { it == "/.tessera/tmp/" })
    }

    @Test
    fun aFolderWithoutGitIsLeftAlone() {
        val plain = tmp.newFolder("plain")
        assertFalse(GitExclude.add(plain, listOf("/x/")))
        assertEquals(0, plain.listFiles()!!.size)
    }

    @Test
    fun workersDoNotSeeTheScratchFolder() {
        val dir = tmp.newFolder("repo")
        git(dir, "init", "-q")
        val run = VpsLocalTools(root = dir).runRawShell("echo x > \"\$TMPDIR/note.txt\"; git status --short", 20)
        assertEquals(run.output, 0, run.exitCode)
        assertEquals("", run.output.trim())
    }

    @Test
    fun whatTestToolsLeaveBehindIsNoChange() {
        val dir = tmp.newFolder("python")
        git(dir, "init", "-q")
        val leave = "mkdir -p app/__pycache__ web/node_modules/x && touch app/__pycache__/a.cpython-312.pyc web/node_modules/x/index.js .coverage app/a.py"
        val run = VpsLocalTools(root = dir).runRawShell("$leave && git status --short --untracked-files=all", 20)
        assertEquals("?? app/a.py", run.output.trim())
    }
}
