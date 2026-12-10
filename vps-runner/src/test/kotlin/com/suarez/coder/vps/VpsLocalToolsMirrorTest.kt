package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Regression: `prepareWorktree` uses `<repoName>-mirror.git` while `prepareSubWorktree`
 * used `<owner>-<repo>-mirror.git`. Two bare mirrors made
 * `mergeSubBranchesIntoIntegration` fail with "not something we can merge".
 * These tests use real local git repositories (no network).
 */
class VpsLocalToolsMirrorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun git(
        vararg args: String,
        workdir: File,
    ): VpsLocalTools.CommandResult = VpsLocalTools.DefaultCommandRunner.run(listOf("git") + args.toList(), workdir)

    private fun gitOk(
        vararg args: String,
        workdir: File,
    ) {
        val r = git(*args, workdir = workdir)
        assertEquals("git ${args.joinToString(" ")} failed: ${r.output}", 0, r.exitCode)
    }

    private fun assumeGitAvailable() {
        val probe = runCatching { ProcessBuilder("git", "--version").start().waitFor() }.getOrDefault(1)
        assumeTrue("git not available", probe == 0)
    }

    /** Seed repo with one commit on `main`, mirrored as `<repoName>-mirror.git` (prepareWorktree naming). */
    private fun setupMirrorAndIntegration(parent: File): Pair<File, File> {
        val seed = File(parent, "seed").apply { mkdirs() }
        gitOk("init", "-b", "main", workdir = seed)
        File(seed, "README.md").writeText("base\n")
        gitOk("add", "-A", workdir = seed)
        gitOk("-c", "user.name=T", "-c", "user.email=t@t.local", "commit", "-m", "base", workdir = seed)
        val mirror = File(parent, "Tessera-mirror.git")
        gitOk("clone", "--mirror", seed.absolutePath, mirror.absolutePath, workdir = parent)
        val integration = File(parent, "job-integration")
        gitOk("-C", mirror.absolutePath, "worktree", "add", "--detach", integration.absolutePath, "main", workdir = parent)
        return mirror to integration
    }

    @Test
    fun subWorktreeSharesIntegrationMirrorAndMergeSucceeds() {
        assumeGitAvailable()
        val parent = tmp.newFolder("mirror-parent")
        val (mirror, integration) = setupMirrorAndIntegration(parent)
        val tools = VpsLocalTools(root = integration, envProvider = { null })

        // resolveRootMirror must return the exact <repoName>-mirror.git backing root.
        assertEquals(
            mirror.canonicalFile,
            tools.resolveRootMirror(parent, "Suarez1907/Tessera").canonicalFile,
        )

        val subDir = File(parent, "sub-1")
        tools.prepareSubWorktree("Suarez1907/Tessera", "main", "", "feat/vps-x-part-1", subDir)
        assertTrue("sub worktree created", subDir.isDirectory)
        assertFalse(
            "second mirror must not be created",
            File(parent, "Suarez1907-Tessera-mirror.git").exists(),
        )

        File(subDir, "part1.txt").writeText("part1\n")
        val commit = tools.commitSubWorktreeChanges(subDir, "swarm: part1")
        assertTrue("sub commit: $commit", commit.committed)

        val merge = tools.mergeSubBranchesIntoIntegration(integration, listOf("feat/vps-x-part-1"))
        assertTrue("merge must succeed without 'not something we can merge': ${merge.errorOutput}", merge.success)
        assertEquals(listOf("feat/vps-x-part-1"), merge.mergedBranches)
        assertTrue(File(integration, "part1.txt").exists())

        tools.cleanupSubWorktree("Suarez1907/Tessera", subDir, "feat/vps-x-part-1")
        assertFalse("sub worktree removed", subDir.exists())
        val refCheck = git("-C", mirror.absolutePath, "rev-parse", "--verify", "--quiet", "refs/heads/feat/vps-x-part-1", workdir = parent)
        assertTrue("sub branch ref removed, exit=${refCheck.exitCode}", refCheck.exitCode != 0)
        val wtList = git("-C", mirror.absolutePath, "worktree", "list", "--porcelain", workdir = parent)
        assertFalse("no stale worktree entry", wtList.output.contains(subDir.absolutePath))
    }

    @Test
    fun resolveRootMirrorFallsBackToExistingRepoMirrorWhenRootIsNotWorktree() {
        val parent = tmp.newFolder("fallback-parent")
        val root = File(parent, "job-root").apply { mkdirs() }
        val existing = File(parent, "Tessera-mirror.git").apply { mkdirs() }
        val tools =
            VpsLocalTools(
                root = root,
                commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") },
                envProvider = { null },
            )
        assertEquals(existing.canonicalFile, tools.resolveRootMirror(parent, "Suarez1907/Tessera").canonicalFile)
    }

    @Test
    fun resolveRootMirrorDefaultsToMirrorNameWhenNothingExists() {
        val parent = tmp.newFolder("empty-parent")
        val root = File(parent, "job-root").apply { mkdirs() }
        val tools =
            VpsLocalTools(
                root = root,
                commandRunner = { _, _ -> VpsLocalTools.CommandResult(1, "") },
                envProvider = { null },
            )
        assertEquals(
            File(parent, "Suarez1907-Tessera-mirror.git").canonicalFile,
            tools.resolveRootMirror(parent, "Suarez1907/Tessera").canonicalFile,
        )
    }
}
