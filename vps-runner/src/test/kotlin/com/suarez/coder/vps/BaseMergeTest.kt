package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Brings a job up to date with a base branch that moved on, on real repositories. */
class BaseMergeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var github: File
    private lateinit var others: File
    private lateinit var work: File
    private lateinit var tools: VpsLocalTools

    private fun git(
        dir: File,
        vararg args: String,
    ): String {
        val identity = arrayOf("-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false")
        val p = ProcessBuilder(listOf("git", *identity, *args)).directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "git ${args.joinToString(" ")}: $out" }
        return out.trim()
    }

    @Before
    fun setUp() {
        others = tmp.newFolder("others")
        git(others, "init", "-q", "-b", "main")
        File(others, "Price.kt").writeText("val price = 1\n")
        File(others, "Other.kt").writeText("val other = 1\n")
        git(others, "add", "-A")
        git(others, "commit", "-q", "-m", "first")
        github = File(tmp.root, "github.git")
        git(tmp.root, "clone", "-q", "--bare", others.path, github.path)
        git(others, "remote", "add", "origin", github.path)
        work = File(tmp.root, "work")
        git(tmp.root, "clone", "-q", github.path, work.path)
        git(work, "checkout", "-q", "--detach")
        tools = VpsLocalTools(root = work, envProvider = { null })
    }

    /** Someone else's change reaches `main`. */
    private fun moveMain(
        file: String,
        text: String?,
    ): String {
        if (text == null) File(others, file).delete() else File(others, file).writeText(text)
        git(others, "add", "-A")
        git(others, "commit", "-q", "-m", "theirs: $file")
        git(others, "push", "-q", "origin", "main")
        return git(others, "rev-parse", "HEAD")
    }

    private fun write(
        file: String,
        text: String,
    ) = File(work, file).writeText(text)

    private fun read(file: String) = File(work, file).readText()

    private fun head() = git(work, "rev-parse", "HEAD")

    private fun status() = git(work, "status", "--porcelain").lines().filter { it.isNotBlank() }.map { it.takeLast(it.length - 2).trim() }

    private fun rebase(leaveConflicts: Boolean = false) = tools.rebaseOntoBase("main", leaveConflicts = leaveConflicts, commitWorkAs = "feat: a new price")

    @Test
    fun workThatFitsStaysUncommittedOnTheNewBase() {
        write("Price.kt", "val price = 2\n")
        write("New.kt", "val new = 1\n")
        val main = moveMain("Other.kt", "val other = 2\n")

        val result = rebase()

        assertEquals(VpsLocalTools.RebaseResult.Kind.CLEAN, result.kind)
        assertTrue(result.codeFilesChanged && !result.merged)
        assertEquals(main, head())
        assertEquals(listOf("New.kt", "Price.kt"), status().sorted())
        assertEquals("val price = 2\n" to "val other = 2\n", read("Price.kt") to read("Other.kt"))
        assertEquals("", git(work, "stash", "list"))
        assertEquals(VpsLocalTools.RebaseResult.Kind.UP_TO_DATE, rebase().kind)
    }

    @Test
    fun aConflictLeavesTheWorkAsItWas() {
        write("Price.kt", "val price = 2\n")
        moveMain("Price.kt", "val price = 3\n")
        val before = head()

        val result = rebase()

        assertEquals(VpsLocalTools.RebaseResult.Kind.CONFLICT, result.kind)
        assertEquals(listOf("Price.kt"), result.conflictingFiles)
        assertFalse(result.merged)
        assertEquals("no marks of a conflict in the file", "val price = 2\n", read("Price.kt"))
        assertEquals(before, head())
        assertEquals(listOf("Price.kt"), status())
        assertEquals("", git(work, "stash", "list"))
    }

    @Test
    fun theWorkerSolvesAConflictInTheFile() {
        write("Price.kt", "val price = 2\n")
        write("New.kt", "val new = 1\n")
        val main = moveMain("Price.kt", "val price = 3\n")

        val result = rebase(leaveConflicts = true)

        assertEquals(VpsLocalTools.RebaseResult.Kind.CONFLICT, result.kind)
        assertTrue(result.merged)
        assertEquals(listOf("Price.kt"), result.conflictingFiles)
        val both = read("Price.kt")
        assertTrue(both, listOf("val price = 1", "val price = 2", "val price = 3").all { it in both } && "|||||||" in both)
        val told = VpsLocalTools.mergeConflictFeedback(result, "main")
        assertTrue(told, "- Price.kt" in told && "CONFLICT (content)" in told)

        val again = rebase(leaveConflicts = true)
        assertEquals("nothing is committed with the marks in it", listOf("Price.kt"), again.conflictingFiles)

        write("Price.kt", "val price = 5\n")
        write("Late.kt", "val late = 1\n")
        val done = rebase(leaveConflicts = true)
        assertEquals(done.summary, VpsLocalTools.RebaseResult.Kind.UP_TO_DATE, done.kind)
        assertEquals("one merge commit on the work", listOf("Merge branch 'main'", "feat: a new price"), listOf("HEAD", "HEAD^1").map { git(work, "log", "-1", "--format=%s", it) })
        assertEquals(main, git(work, "rev-parse", "HEAD^2"))
        assertEquals("val price = 5\n", git(work, "show", "HEAD:Price.kt") + "\n")
        assertEquals("", git(work, "status", "--porcelain"))
        assertEquals("only the own files count", listOf("Late.kt", "New.kt", "Price.kt"), git(work, "diff", "--name-only", "${tools.baseRef("main")}...HEAD").lines())
        assertTrue(tools.hasCommitsAheadOf("main"))

        moveMain("Other.kt", "val other = 2\n")
        val later = rebase(leaveConflicts = true)
        assertEquals(later.summary, VpsLocalTools.RebaseResult.Kind.CLEAN, later.kind)
        assertTrue("a merge is never rebased: the solved conflict would come back", later.merged)
        assertEquals("val price = 5\n" to "val other = 2\n", read("Price.kt") to read("Other.kt"))
    }

    @Test
    fun withoutAFurtherTryTheMergeIsGivenUpAndTheWorkIsWhole() {
        write("Price.kt", "val price = 2\n")
        moveMain("Price.kt", "val price = 3\n")
        rebase(leaveConflicts = true)
        val work = head()

        val result = rebase()

        assertEquals(VpsLocalTools.RebaseResult.Kind.CONFLICT, result.kind)
        assertEquals(work, head())
        assertEquals("val price = 2\n", read("Price.kt"))
        assertEquals(emptyList<String>(), status())
    }

    @Test
    fun aFileThatTheOthersDeletedIsTheWorkersDecision() {
        write("Price.kt", "val price = 2\n")
        moveMain("Price.kt", null)

        val result = rebase(leaveConflicts = true)
        assertEquals(listOf("Price.kt"), result.conflictingFiles)
        assertTrue(result.summary, "CONFLICT (modify/delete)" in result.summary)

        assertEquals(VpsLocalTools.RebaseResult.Kind.UP_TO_DATE, rebase(leaveConflicts = true).kind)
        assertEquals("val price = 2", git(work, "show", "HEAD:Price.kt"))
    }

    @Test
    fun theSameChangeInTheBaseBranchLeavesNothingToDo() {
        write("Price.kt", "val price = 3\n")
        val main = moveMain("Price.kt", "val price = 3\n")

        assertEquals(VpsLocalTools.RebaseResult.Kind.CLEAN, rebase(leaveConflicts = true).kind)
        assertEquals(main, head())
        assertEquals(emptyList<String>(), status())
    }

    @Test
    fun aCheckpointWaitsForTheEndOfAMerge() {
        write("Price.kt", "val price = 2\n")
        moveMain("Price.kt", "val price = 3\n")
        rebase(leaveConflicts = true)
        val before = head()

        val checkpoint = tools.commitAndPushWipCheckpoint("feat/x", "main", "o/r", "", toolLookup = { false })

        assertFalse(checkpoint.committed)
        assertEquals(before, head())
        assertTrue("<<<<<<<" in read("Price.kt"))
    }
}
