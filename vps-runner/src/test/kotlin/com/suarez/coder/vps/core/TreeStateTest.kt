package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TreeStateTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var repo: CoreTestRepo
    private lateinit var tree: TreeState

    @Before
    fun setUp() {
        repo = CoreTestRepo(tmp.root.canonicalFile)
        repo.write("a.txt", "one\n")
        repo.commit()
        tree =
            TreeState(repo.root) { args ->
                val p = ProcessBuilder(args).directory(repo.root).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                TreeState.Result(p.waitFor(), out)
            }
    }

    @Test
    fun theFilesOfASnapshotComeBackAndNewerOnesGo() {
        repo.write("a.txt", "two\n")
        repo.write("new.txt", "n\n")
        val then = tree.snapshot()!!
        repo.write("a.txt", "three\n")
        repo.write("later.txt", "l\n")
        assertEquals(listOf("a.txt", "later.txt"), tree.restore(then)!!.sorted())
        assertEquals("two\n" to "n\n", repo.read("a.txt") to repo.read("new.txt"))
        assertFalse(File(repo.root, "later.txt").exists())
        assertEquals("the index of the repository is as it was", "", repo.git("diff", "--cached"))
    }

    /** Git takes a file for unchanged when size and second are the same, unless the index was written in that second too. */
    @Test
    fun aChangeInTheSecondOfTheCheckoutIsSeen() {
        repo.git("config", "core.trustctime", "false")
        val file = File(repo.root, "a.txt")
        val then = System.currentTimeMillis() - 10_000
        file.setLastModified(then)
        repo.git("update-index", "--refresh", "-q")
        val before = tree.snapshot()!!

        file.writeText("two\n")
        file.setLastModified(then)
        File(repo.root, ".git/index").setLastModified(then)
        val changed = tree.snapshot()!!
        assertNotEquals(before, changed)
        assertEquals("two\n", repo.git("show", "$changed:a.txt"))

        assertEquals(listOf("a.txt"), tree.restore(before))
        assertEquals("one\n", repo.read("a.txt"))
    }
}
