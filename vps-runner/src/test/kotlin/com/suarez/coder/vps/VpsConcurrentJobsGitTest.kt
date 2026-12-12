package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Dördüncü tanılama paketi: üç iş aynı repoda aynı anda koşunca, bir işin mirror fetch'i
 * (`--prune`) ötekinin henüz birleştirilmemiş swarm alt dallarını sildi ve merge
 * "not something we can merge" ile düştü. Bu testler gerçek git ile koşar.
 */
class VpsConcurrentJobsGitTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun git(
        dir: File,
        vararg args: String,
    ): String {
        val p = ProcessBuilder(listOf("git") + args).directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        check(p.waitFor() == 0) { "git ${args.joinToString(" ")}: $out" }
        return out.trim()
    }

    private fun upstreamAndMirror(): Pair<File, File> {
        val up = tmp.newFolder("up")
        git(up, "init", "-q", "-b", "main")
        git(up, "config", "user.email", "t@t")
        git(up, "config", "user.name", "t")
        File(up, "A.kt").writeText("fun a() = 1\n")
        git(up, "add", "-A")
        git(up, "commit", "-q", "-m", "seed")
        val mirror = File(tmp.root, "repo-mirror.git")
        git(tmp.root, "clone", "-q", "--mirror", up.absolutePath, mirror.absolutePath)
        return up to mirror
    }

    @Test
    fun anotherJobsMirrorFetch_keepsBranchesOfLiveWorktrees_andStillPrunesDeadOnes() {
        val (up, mirror) = upstreamAndMirror()
        val sub = File(tmp.root, "job1-swarm-1")
        git(mirror, "worktree", "add", "-q", "-b", "feat/vps-job1-part-1", sub.absolutePath, "main")
        git(mirror, "branch", "stale-local", "main")
        val tools = VpsLocalTools(File(tmp.root, "job2"), envProvider = { null })
        assertEquals(listOf("refs/heads/feat/vps-job1-part-1"), tools.liveWorktreeBranchRefs(mirror))

        tools.fetchMirrorKeepingLiveBranches(mirror, up.absolutePath, "", emptyMap())

        val branches = git(mirror, "branch", "--format=%(refname:short)").lines()
        assertTrue(branches.toString(), "feat/vps-job1-part-1" in branches)
        assertTrue("worktree hâlâ dalında olmalı", git(sub, "rev-parse", "--abbrev-ref", "HEAD") == "feat/vps-job1-part-1")
        assertTrue("canlı olmayan yerel dal eskisi gibi budanır: $branches", "stale-local" !in branches)
    }

    @Test
    fun staleMainCheckoutIsDetached_soTheBaseIsFresh_whileOtherJobsBranchesSurvive() {
        val (up, mirror) = upstreamAndMirror()
        val staleMain = File(tmp.root, "stale-main")
        git(mirror, "worktree", "add", "-q", staleMain.absolutePath, "main")
        val sub = File(tmp.root, "job1-swarm-1")
        git(mirror, "worktree", "add", "-q", "-b", "feat/vps-job1-part-1", sub.absolutePath, "main")
        File(up, "A.kt").writeText("fun a() = 2\n")
        git(up, "commit", "-q", "-am", "v2")
        val upHead = git(up, "rev-parse", "HEAD")
        val tools = VpsLocalTools(File(tmp.root, "job2"), envProvider = { null })

        tools.fetchMirrorKeepingLiveBranches(mirror, up.absolutePath, "", emptyMap(), mustUpdate = setOf("main"))

        assertEquals(upHead, git(mirror, "rev-parse", "refs/heads/main"))
        assertTrue("feat/vps-job1-part-1" in git(mirror, "branch", "--format=%(refname:short)").lines())
    }

    @Test
    fun subBranchIsMergedByCommitEvenWhenItsRefWasDeleted() {
        val (_, mirror) = upstreamAndMirror()
        val integration = File(tmp.root, "integration")
        git(mirror, "worktree", "add", "-q", "-b", "feat/vps-job1", integration.absolutePath, "main")
        val sub = File(tmp.root, "job1-swarm-1")
        git(mirror, "worktree", "add", "-q", "-b", "feat/vps-job1-part-1", sub.absolutePath, "main")
        File(sub, "B.kt").writeText("fun b() = 2\n")
        git(sub, "add", "-A")
        git(sub, "-c", "user.email=t@t", "-c", "user.name=t", "commit", "-q", "-m", "b")
        val sha = git(sub, "rev-parse", "HEAD")
        git(sub, "checkout", "-q", "--detach")
        git(mirror, "update-ref", "-d", "refs/heads/feat/vps-job1-part-1")

        val tools = VpsLocalTools(integration, envProvider = { null })
        val result =
            tools.mergeSubBranchesIntoIntegration(
                integration,
                listOf("feat/vps-job1-part-1"),
                commitShas = mapOf("feat/vps-job1-part-1" to sha),
            )
        assertTrue(result.errorOutput, result.success)
        assertEquals(listOf("feat/vps-job1-part-1"), result.mergedBranches)
        assertTrue(File(integration, "B.kt").exists())
    }

    @Test
    fun ktlintCountsOnlyViolationsOnLinesTheJobChanged() {
        assertEquals(setOf(3, 10, 11), VpsLocalTools.parseAddedLineNumbers("@@ -3 +3 @@\n-x\n+y\n@@ -9,0 +10,2 @@\n+a\n+b\n"))
        assertNull(VpsLocalTools.parseAddedLineNumbers(""))
        val tools = VpsLocalTools(tmp.newFolder("k"), envProvider = { null })
        val out =
            """
            /work/app/src/Old.kt:3:1: Unexpected indentation (standard:indent)
            /work/app/src/Old.kt:40:1: Missing trailing comma (standard:trailing-comma)
            /work/app/src/New.kt:7:1: Unexpected blank line (standard:no-blank-line)
            """.trimIndent()
        val scope = mapOf("app/src/Old.kt" to setOf(3), "app/src/New.kt" to null)
        assertEquals(
            listOf(
                "/work/app/src/Old.kt:3:1: Unexpected indentation (standard:indent)",
                "/work/app/src/New.kt:7:1: Unexpected blank line (standard:no-blank-line)",
            ),
            tools.ktlintRelevantViolations(out, scope),
        )
        assertEquals(emptyList<String>(), tools.ktlintRelevantViolations(out.lines()[1], scope))
        assertNull("ayrıştırılamayan çıktı eski davranışa düşer", tools.ktlintRelevantViolations("ktlint crashed", scope))
    }

    @Test
    fun ktlintScopeOnRealGit_newFileIsWholeFile_modifiedFileIsItsChangedLines() {
        val (_, mirror) = upstreamAndMirror()
        val wt = File(tmp.root, "job")
        git(mirror, "worktree", "add", "-q", "-b", "feat/vps-job", wt.absolutePath, "main")
        File(wt, "A.kt").writeText("fun a() = 1\nfun added() = 2\n")
        File(wt, "N.kt").writeText("fun n() = 3\n")
        val tools = VpsLocalTools(wt, envProvider = { null })
        val scope = tools.ktlintChangeScope(listOf("A.kt", "N.kt"), "main")
        assertEquals(setOf(2), scope["A.kt"])
        assertTrue(scope.containsKey("N.kt"))
        assertNull(scope["N.kt"])
    }
}
