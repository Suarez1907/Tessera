package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JobChangeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var repo: CoreTestRepo
    private lateinit var change: JobChange
    private val changed get() = TreeState(repo.root, change::start, ::git).changedFiles()

    private fun git(args: List<String>) = repo.tools.runCommandInFull(args).let { TreeState.Result(it.exitCode, it.output) }

    private fun head(ref: String = "HEAD") = repo.git("rev-parse", ref).trim()

    /** `main` has two files, and the worktree stands beside the branches as it does in a job. */
    @Before
    fun setUp() {
        repo = CoreTestRepo(tmp.newFolder("repo"))
        repo.git("config", "user.name", "t")
        repo.git("config", "user.email", "t@localhost")
        repo.git("config", "commit.gpgsign", "false")
        repo.git("checkout", "-q", "-b", "main")
        repo.write("a.txt", "a\n")
        repo.write("b.txt", "b\n")
        repo.commit()
        repo.git("checkout", "-q", "--detach")
        change = JobChange(repo.root, "main") { git(it) }
        change.begin()
    }

    /** The pull request of the chat has changed a.txt and added c.txt. */
    private fun openPullRequest() {
        repo.write("a.txt", "changed\n")
        repo.write("c.txt", "c\n")
        repo.commit()
        change.begin(delivered = head())
    }

    /** Another change reaches `main` while the job works. */
    private fun moveMain(
        file: String,
        text: String,
    ): String {
        val here = head()
        repo.git("checkout", "-q", "main")
        repo.write(file, text)
        repo.commit()
        repo.git("checkout", "-q", "--detach", here)
        return head("main")
    }

    @Test
    fun whatTheWorkerCommittedItselfIsPartOfTheChange() {
        val before = head()
        repo.write("a.txt", "one\n")
        repo.commit()
        repo.write("b.txt", "two\n")

        assertEquals(listOf("a.txt", "b.txt"), changed)
        change.takeIn()
        assertEquals(before, head())
        assertEquals(listOf("a.txt", "b.txt"), changed)
        assertEquals("one\n", repo.read("a.txt"))
    }

    @Test
    fun aWorkerOnTheBaseBranchDoesNotMoveIt() {
        val before = head()
        repo.git("checkout", "-q", "main")
        change.takeIn()
        repo.write("a.txt", "one\n")
        assertEquals("a commit of the harness moves no branch", 1, git(listOf("git", "symbolic-ref", "-q", "HEAD")).exitCode)

        repo.git("checkout", "-q", "main")
        repo.commit()
        assertEquals(listOf("a.txt"), changed)
        change.takeIn()
        assertEquals(before, head())
        assertEquals(before, head("main"))
        assertEquals(listOf("a.txt"), changed)
    }

    @Test
    fun aBaseBranchThatTheWorkerPulledCountsAsTheNewOne() {
        val github = tmp.newFolder("github")
        repo.git("clone", "-q", "--bare", repo.root.path, github.path)
        val main = moveMain("b.txt", "someone else\n")
        repo.git("push", "-q", github.path, "main")
        repo.git("branch", "-q", "-f", "main", "main~1")
        change.begin()
        repo.git("checkout", "-q", "main")
        repo.git("pull", "-q", github.path, "main")
        repo.write("a.txt", "one\n")
        repo.commit()

        assertEquals(main, change.start())
        change.takeIn()
        assertEquals("the branch is what GitHub has", main, head("main"))
        assertEquals(listOf("a.txt"), changed)
    }

    @Test
    fun workThatWasCommittedBeforeCountsToo() {
        val before = head()
        repo.write("a.txt", "from a branch\n")
        repo.commit()
        change.begin(before)
        repo.write("b.txt", "two\n")

        assertEquals(listOf("a.txt", "b.txt"), changed)
        val merged = head()
        change.takeIn()
        assertEquals("commits of the harness stay", merged, head())
    }

    @Test
    fun aPullRequestIsTakenBackInAnyOfGitsWays() {
        openPullRequest()
        val delivered = head()
        assertFalse(change.isTakenBack() || change.isUndelivered())
        val ways =
            listOf(
                listOf("restore", "--source=HEAD~1", "--staged", "--worktree", "--", "."),
                listOf("revert", "--no-edit", "HEAD"),
                listOf("revert", "--no-commit", "HEAD"),
                listOf("reset", "-q", "--hard", "HEAD~1"),
                listOf("checkout", "-q", "main"),
            )
        for (way in ways) {
            repo.git(*way.toTypedArray())
            assertEquals("$way", listOf("a.txt", "c.txt"), changed)
            assertTrue("$way", change.isTakenBack())
            change.takeIn()
            assertEquals("$way", delivered, head())
            assertTrue("$way", change.isTakenBack() && change.isUndelivered())
            assertEquals("$way", listOf("a.txt", "c.txt"), changed)
            repo.git("reset", "-q", "--hard", delivered)
        }
    }

    @Test
    fun takingBackAPartIsAChangeLikeAnyOther() {
        openPullRequest()
        repo.write("a.txt", "a\n")

        assertTrue(change.isUndelivered())
        assertFalse(change.isTakenBack())
    }

    @Test
    fun filesFromANewerBaseBranchTakeAPullRequestBackToo() {
        openPullRequest()
        moveMain("a.txt", "someone else\n")
        repo.git("checkout", "-q", "main", "--", "a.txt")
        assertFalse("c.txt is still there", change.isTakenBack())
        repo.git("rm", "-q", "-f", "c.txt")

        assertTrue(change.isTakenBack())
    }

    @Test
    fun aBaseBranchThatTheWorkerMergedIsNoneOfItsWork() {
        openPullRequest()
        val main = moveMain("b.txt", "someone else\n")
        repo.git("merge", "-q", "--no-edit", "main")
        val merged = head()

        assertEquals(main, change.start())
        assertEquals(listOf("a.txt", "c.txt"), changed)
        assertTrue(change.isUndelivered())
        change.takeIn()
        assertEquals("the merge stays", merged, head())
        change.begin(change.fork()!!, delivered = merged)
        repo.git("restore", "--source=main", "--staged", "--worktree", "--", ".")
        assertTrue(change.isTakenBack())
    }

    @Test
    fun inTheMiddleOfAMergeOnlyTheOwnSideCounts() {
        openPullRequest()
        moveMain("b.txt", "someone else\n")
        val main = moveMain("a.txt", "another idea\n")
        assertEquals(1, git(listOf("git", "merge", "main")).exitCode)

        assertEquals(main, change.start())
        assertEquals(listOf("a.txt", "c.txt"), changed)
        assertEquals(listOf("a.txt"), TreeState(repo.root, change::start, ::git).conflicted())
        val before = head()
        change.takeIn()
        assertEquals(before, head())
        repo.write("a.txt", "both\n")
        repo.commit()
        assertEquals(listOf("a.txt", "c.txt"), changed)

        repo.git("reset", "-q", "--hard", before)
        assertEquals(1, git(listOf("git", "merge", "main")).exitCode)
        change.leaveNothingHalfDone()
        assertEquals("changed\n", repo.read("a.txt"))
        assertEquals("", repo.git("status", "--porcelain"))
    }

    @Test
    fun aRebaseOnACommitThatOnlyTheFetchKnowsIsSeenToo() {
        val github = tmp.newFolder("github")
        repo.git("clone", "-q", "--bare", repo.root.path, github.path)
        openPullRequest()
        val main = moveMain("b.txt", "someone else\n")
        repo.git("push", "-q", github.path, "main")
        repo.git("branch", "-q", "-f", "main", "main~1")
        repo.git("fetch", "-q", github.path, "main")
        repo.git("rebase", "-q", "FETCH_HEAD")

        assertEquals(main, change.start())
        assertEquals(listOf("a.txt", "c.txt"), changed)
        val rebased = head()
        change.takeIn()
        assertEquals("nothing of the others is taken for its own", rebased, head())
    }

    @Test
    fun aRebaseThatStoppedIsTakenBack() {
        openPullRequest()
        moveMain("a.txt", "another idea\n")
        val before = head()
        assertEquals(1, git(listOf("git", "rebase", "main")).exitCode)
        assertTrue(TreeState(repo.root, git = ::git).isRebasing())

        change.leaveNothingHalfDone()
        assertFalse(TreeState(repo.root, git = ::git).isRebasing())
        assertEquals(before, head())
        assertEquals("changed\n", repo.read("a.txt"))
    }

    @Test
    fun aRepositoryWithoutThatBaseBranchWorksTheSame() {
        val other = JobChange(repo.root, "develop") { git(it) }.apply { begin(delivered = head()) }
        repo.write("a.txt", "one\n")
        repo.commit()

        assertEquals(head("main"), other.start())
        assertTrue(other.isUndelivered())
        assertFalse(other.isTakenBack())
        other.takeIn()
        assertEquals(head("main"), head())
    }

    @Test
    fun aHeadingWithEqualsSignsIsNoConflict() {
        repo.write("a.txt", "Title\n=======\n\n<<<<<<< not alone\n")
        repo.commit()
        change.begin()
        repo.write("b.txt", "Title\n=======\n")
        val tree = TreeState(repo.root, change::start, ::git)
        assertEquals(emptyList<String>(), tree.conflicted())

        repo.write("b.txt", "<<<<<<< HEAD\nmine\n=======\ntheirs\n>>>>>>> main\n")
        assertEquals(listOf("b.txt"), tree.conflicted())
    }
}
