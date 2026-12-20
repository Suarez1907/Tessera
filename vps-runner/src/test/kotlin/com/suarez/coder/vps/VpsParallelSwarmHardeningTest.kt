package com.suarez.coder.vps

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Real local-Git E2E hardening tests for the Parallel Swarm DAG pipeline.
 * No network: seed repo -> bare mirror -> integration worktree -> sub-worktrees.
 */
class VpsParallelSwarmHardeningTest {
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

    private data class Fixture(
        val parent: File,
        val mirror: File,
        val integration: File,
        val tools: VpsLocalTools,
    )

    private fun setup(parent: File): Fixture {
        val seed = File(parent, "seed").apply { mkdirs() }
        gitOk("init", "-b", "main", workdir = seed)
        File(seed, "README.md").writeText("base\n")
        File(seed, "core").mkdirs()
        File(seed, "core/A.kt").writeText("// A base\n")
        gitOk("add", "-A", workdir = seed)
        gitOk("-c", "user.name=T", "-c", "user.email=t@t.local", "commit", "-m", "base", workdir = seed)
        val mirror = File(parent, "Tessera-mirror.git")
        gitOk("clone", "--mirror", seed.absolutePath, mirror.absolutePath, workdir = parent)
        val integration = File(parent, "job-integration")
        gitOk("-C", mirror.absolutePath, "worktree", "add", "--detach", integration.absolutePath, "main", workdir = parent)
        // Integration branch feat/vps-hardening exists in mirror (like prepareWorktree detached + local branch).
        gitOk("-C", mirror.absolutePath, "branch", "feat/vps-hardening", "main", workdir = parent)
        val tools = VpsLocalTools(root = integration, envProvider = { null })
        return Fixture(parent, mirror, integration, tools)
    }

    private fun specJson(jobId: String): VpsJobSpec =
        VpsJobSpec.fromJson(
            JSONObject()
                .put("repo", "Suarez1907/Tessera")
                .put("baseBranch", "main")
                .put("newBranch", "feat/vps-hardening")
                .put("prompt", "hardening e2e")
                .put("parallelSwarmEnabled", true),
            jobId = jobId,
            envProvider = { null },
        )

    @Test
    fun multiWaveDependentDagSeesWaveZeroMergedFile() =
        runBlocking {
            assumeGitAvailable()
            val parent = tmp.newFolder("hardening-wave")
            val fx = setup(parent)
            val spec = specJson("job-hardening-1")
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-hardening-1")
            val ctx = VpsJobContext(job, registry)
            var wave1SawWave0 = false
            val runner =
                VpsParallelSwarmRunner(workspacesRoot = parent) { subCtx ->
                    when (subCtx.subtask.id) {
                        "a" -> {
                            File(subCtx.worktreeDir, "core/A.kt").writeText("// A wave0\n")
                        }

                        "b" -> {
                            wave1SawWave0 = File(subCtx.worktreeDir, "core/A.kt").readText().contains("wave0")
                            File(subCtx.worktreeDir, "core/B.kt").writeText("// B wave1\n")
                        }
                    }
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                }
            val dag =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
                  {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
                  {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v","dependsOn":["a"]}
                ]}"""
            val result = runner.runSwarm(ctx, spec, dag, fx.tools)
            assertTrue("fallback=${result.fallbackReason} subs=${result.subtaskResults.map { it.subtask.id to it.error }}", result.success)
            assertTrue("wave1 must see wave0 merged file", wave1SawWave0)
            assertTrue(File(fx.integration, "core/A.kt").readText().contains("wave0"))
            assertTrue(File(fx.integration, "core/B.kt").exists())
        }

    @Test
    fun alreadyCommittedSubWorkerBranchIsDetected() {
        assumeGitAvailable()
        val parent = tmp.newFolder("hardening-committed")
        val fx = setup(parent)
        val subDir = File(parent, "sub-committed")
        fx.tools.prepareSubWorktree("Suarez1907/Tessera", "main", "", "feat/vps-hardening-part-1", subDir, startRef = "feat/vps-hardening")
        val baseSha = fx.tools.resolveHeadSha(subDir)
        assertTrue("baseSha 40 hex: $baseSha", baseSha.matches(Regex("^[0-9a-fA-F]{40}$")))
        // Sub-worker commits itself (simulating LLM run_shell git commit).
        File(subDir, "core/C.kt").writeText("// C committed by worker\n")
        gitOk("add", "-A", workdir = subDir)
        gitOk("-c", "user.name=W", "-c", "user.email=w@t.local", "commit", "-m", "worker commit", workdir = subDir)
        val result = fx.tools.commitSubWorktreeChanges(subDir, "swarm(c): C", baseCommitSha = baseSha)
        assertTrue("already-committed must be committed=true: $result", result.committed)
        assertEquals(listOf("core/C.kt"), result.changedFiles)
        assertTrue(result.commitSha.isNotBlank())
        val merge = fx.tools.mergeSubBranchesIntoIntegration(fx.integration, listOf("feat/vps-hardening-part-1"))
        assertTrue("merge: ${merge.errorOutput}", merge.success)
        assertTrue(File(fx.integration, "core/C.kt").exists())
    }

    @Test
    fun commitSubWorktreeChangesReturnsFalseOnlyWhenNoStagedAndNoAhead() {
        assumeGitAvailable()
        val parent = tmp.newFolder("hardening-empty")
        val fx = setup(parent)
        val subDir = File(parent, "sub-empty2")
        fx.tools.prepareSubWorktree("Suarez1907/Tessera", "main", "", "feat/vps-hardening-part-9", subDir, startRef = "feat/vps-hardening")
        val baseSha = fx.tools.resolveHeadSha(subDir)
        val result = fx.tools.commitSubWorktreeChanges(subDir, "swarm(x): empty", baseCommitSha = baseSha)
        assertFalse(result.committed)
    }

    @Test
    fun prepareSubWorktreeWithShaStartRefAndStaleCleanup() {
        assumeGitAvailable()
        val parent = tmp.newFolder("hardening-sha")
        val fx = setup(parent)
        val headSha = fx.tools.resolveHeadSha(fx.integration)
        assertTrue(headSha.matches(Regex("^[0-9a-fA-F]{40}$")))
        // Stale dir pre-existing.
        val subDir = File(parent, "sub-stale").apply { mkdirs() }
        File(subDir, "stale.txt").writeText("stale\n")
        fx.tools.prepareSubWorktree("Suarez1907/Tessera", "main", "", "feat/vps-hardening-part-2", subDir, startRef = headSha)
        assertTrue(subDir.isDirectory)
        assertFalse("stale file must be gone after cleanup+fresh worktree", File(subDir, "stale.txt").exists())
        assertEquals(headSha, fx.tools.resolveHeadSha(subDir))
        // resolveSubWorktreeStartRef returns SHA directly when valid.
        assertEquals(headSha, fx.tools.resolveSubWorktreeStartRef(fx.mirror, headSha, "main"))
    }

    @Test
    fun hasCommitsAheadOfIsCallableFromRunner() {
        assumeGitAvailable()
        val parent = tmp.newFolder("hardening-ahead")
        val fx = setup(parent)
        assertFalse(fx.tools.hasCommitsAheadOf("main"))
        File(fx.integration, "core/A.kt").writeText("// ahead\n")
        gitOk("add", "-A", workdir = fx.integration)
        gitOk("-c", "user.name=T", "-c", "user.email=t@t.local", "commit", "-m", "ahead", workdir = fx.integration)
        assertTrue(fx.tools.hasCommitsAheadOf("main"))
    }

    @Test
    fun cancelledSwarmCleansUpSubWorktrees() {
        assumeGitAvailable()
        val parent = tmp.newFolder("hardening-cancel")
        val fx = setup(parent)
        val spec = specJson("job-hardening-cancel")
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-hardening-cancel")
        val ctx = VpsJobContext(job, registry)
        val dirs = java.util.concurrent.ConcurrentHashMap.newKeySet<File>()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val runner =
            VpsParallelSwarmRunner(workspacesRoot = parent) { subCtx ->
                dirs += subCtx.worktreeDir
                if (dirs.size == 2) started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        val dag =
            """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
              {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"}
            ]}"""
        val worktree =
            runBlocking {
                kotlinx.coroutines.withTimeout(60_000) {
                    val deferred = async(kotlinx.coroutines.Dispatchers.Default) { runner.runSwarm(ctx, spec, dag, fx.tools) }
                    val ok =
                        kotlinx.coroutines.selects.select<Boolean> {
                            started.onAwait { true }
                            deferred.onAwait { false }
                        }
                    assertTrue("sub-workers never started: ${if (!ok) deferred.await() else ""}", ok)
                    assertTrue("worktrees must exist while running", dirs.all { it.exists() })
                    deferred.cancel()
                    deferred.join()
                    dirs.toList()
                }
            }
        assertEquals(2, worktree.size)
        for (dir in worktree) assertFalse("worktree must be removed after cancellation: $dir", dir.exists())
        val list = git("-C", fx.mirror.absolutePath, "worktree", "list", workdir = parent).output
        assertFalse("no leaked sub worktree: $list", list.contains("-swarm-"))
        val branches = git("-C", fx.mirror.absolutePath, "branch", "--list", "feat/vps-hardening-part-*", workdir = parent).output
        assertTrue("no leaked sub branch: $branches", branches.isBlank())
    }

    @Test
    fun mergeExceptionFallsBackAndCleansRunningWorktrees() =
        runBlocking {
            assumeGitAvailable()
            val parent = tmp.newFolder("hardening-merge-exception")
            val fx = setup(parent)
            val spec = specJson("job-hardening-merge")
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-hardening-merge")
            val ctx = VpsJobContext(job, registry)
            val calls = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
            val tools =
                VpsLocalTools(
                    root = fx.integration,
                    envProvider = { null },
                    commandRunner = { args, dir ->
                        calls += args
                        when {
                            args.contains("--no-ff") -> throw IllegalStateException("git merge failed")
                            args.contains("worktree") && args.contains("remove") -> throw IllegalStateException("remove failed")
                            else -> VpsLocalTools.DefaultCommandRunner.run(args, dir)
                        }
                    },
                )
            val bothStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val starts = java.util.concurrent.atomic.AtomicInteger()
            val runner =
                VpsParallelSwarmRunner(workspacesRoot = parent) { sub ->
                    if (starts.incrementAndGet() == 2) bothStarted.complete(Unit)
                    bothStarted.await()
                    if (sub.subtask.id == "b") kotlinx.coroutines.awaitCancellation()
                    File(sub.worktreeDir, "core/A.kt").writeText("// changed\n")
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true)
                }
            val dag =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
                  {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
                  {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"}
                ]}"""
            val result = kotlinx.coroutines.withTimeout(60_000) { runner.runSwarm(ctx, spec, dag, tools) }
            assertTrue(result.fallbackToSingleBranch)
            assertTrue(result.fallbackReason.orEmpty().contains("git merge failed"))
            assertTrue(job.events.any { it.type == "swarm_fallback" })
            assertTrue(calls.any { it == listOf("git", "merge", "--abort") })
            assertFalse(File(parent, "job-hardening-merge-swarm-1").exists())
            assertFalse(File(parent, "job-hardening-merge-swarm-2").exists())
            val worktrees = git("-C", fx.mirror.absolutePath, "worktree", "list", workdir = parent).output
            assertFalse(worktrees.contains("-swarm-"))
            val branches = git("-C", fx.mirror.absolutePath, "branch", "--list", "feat/vps-hardening-part-*", workdir = parent).output
            assertTrue(branches.isBlank())
        }

    @Test
    fun outOfScopeWorkerEditsAreNeverMerged() =
        runBlocking {
            assumeGitAvailable()
            val parent = tmp.newFolder("hardening-oos")
            val fx = setup(parent)
            val spec = specJson("job-hardening-oos")
            val registry = VpsJobRegistry()
            val ctx = VpsJobContext(registry.create(spec, "job-hardening-oos"), registry)
            val runner =
                VpsParallelSwarmRunner(workspacesRoot = parent) { subCtx ->
                    if (subCtx.subtask.id == "a") {
                        File(subCtx.worktreeDir, "core/A.kt").writeText("// A edited\n")
                        File(subCtx.worktreeDir, "core/Shared.kt").writeText("// stolen by a\n")
                        VpsParallelSwarmRunner.SubWorkerOutcome(success = false, error = "boom")
                    } else {
                        File(subCtx.worktreeDir, "core/B.kt").writeText("// B\n")
                        VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                    }
                }
            val dag =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
                  {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
                  {"id":"b","title":"B","ownedPaths":["core/B.kt","core/Shared.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v","dependsOn":["a"]}
                ]}"""
            val result = runner.runSwarm(ctx, spec, dag, fx.tools)
            assertTrue("swarm must actually run subtask a: $result", result.subtaskResults.any { it.subtask.id == "a" })
            assertFalse("sibling-owned file must not be merged", File(fx.integration, "core/Shared.kt").exists())
            assertFalse(File(fx.integration, "core/A.kt").readText().contains("edited"))
        }
}
