package com.suarez.coder.vps.rust

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KeptCargoBuildTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val kept by lazy { File(tmp.root, "cargo-build") }

    private fun File.write(
        path: String,
        text: String = "x",
    ): File =
        File(this, path).apply {
            parentFile.mkdirs()
            writeText(text)
            setLastModified(OLD)
        }

    private fun worktree(name: String): File =
        tmp.newFolder(name).apply {
            write("backend/src/lib.rs")
            write("backend/src/target/mod.rs")
            write(".git/index")
        }

    private fun build(
        worktree: File,
        repo: String = "o-r-backend",
    ) = KeptCargoBuild(worktree, File(worktree, "backend/target"), File(kept, repo))

    @Test
    fun theBuildFolderGoesFromJobToJob() {
        val first = worktree("first")
        val job = build(first)
        job.take()
        assertEquals("nothing to take yet, and nothing touched", OLD, File(first, "backend/src/lib.rs").lastModified())
        first.write("backend/target/debug/libserde.rlib", "crate")
        job.giveBack()
        assertFalse(File(first, "backend/target").exists())

        val started = System.currentTimeMillis()
        val second = worktree("second")
        build(second).take()
        assertEquals("crate", File(second, "backend/target/debug/libserde.rlib").readText())
        assertEquals("what belongs to other crates is not built again", OLD, File(second, "backend/target/debug/libserde.rlib").lastModified())
        // Cargo compares nothing but times. With an old one it would take the code of the first worktree for this one.
        listOf("backend/src/lib.rs", "backend/src/target/mod.rs").forEach { assertTrue(it, File(second, it).lastModified() >= started - 1_000) }
        assertEquals(OLD, File(second, ".git/index").lastModified())

        val third = worktree("third")
        build(third).take()
        assertFalse("one job at a time has it", File(third, "backend/target").exists())
    }

    @Test
    fun aJobWithoutACargoCommandLeavesItWhereItIs() {
        kept.write("o-r-backend/debug/x")
        val worktree = worktree("docs")
        build(worktree).giveBack()
        assertTrue(File(kept, "o-r-backend/debug/x").isFile)
        assertEquals(OLD, File(worktree, "backend/src/lib.rs").lastModified())
    }

    @Test
    fun theNewestFolderStaysAndOldOnesGo() {
        repeat(3) { kept.write("other-$it/x").parentFile.setLastModified(System.currentTimeMillis() - 1_000_000L * (it + 1)) }
        kept.write("ancient/x").parentFile.setLastModified(OLD)
        val worktree = worktree("wt")
        val job = build(worktree)
        job.take()
        worktree.write("backend/target/new")
        kept.write("o-r-backend/from-a-job-that-ended-earlier")
        job.giveBack()
        assertEquals(listOf("o-r-backend", "other-0", "other-1"), kept.list().orEmpty().sorted())
        assertEquals(listOf("new"), File(kept, "o-r-backend").list().orEmpty().toList())
    }

    private companion object {
        const val OLD = 1_700_000_000_000L
    }
}
