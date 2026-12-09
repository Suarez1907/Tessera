package com.suarez.coder.vps

import com.suarez.coder.swarm.SwarmDagPlan
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Paralel Swarm DAG (Killer-1): tel sözleşmesi varsayılanları, DAG doğrulama köprüsü,
 * alt worktree yardımcıları (sahte CommandRunner) ve fallback davranışı.
 */
class VpsParallelSwarmTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun specJson(extra: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject()
            .put("repo", "Suarez1907/Tessera")
            .put("baseBranch", "main")
            .put("newBranch", "feat/killer1-parallel-swarm-dag")
            .put("prompt", "görev")
            .apply(extra)

    @Test
    fun swarmDefaultsOffForBackwardCompatibility() {
        val spec = VpsJobSpec.fromJson(specJson(), jobId = "job-1", envProvider = { null })
        assertFalse(spec.parallelSwarmEnabled)
        assertEquals(3, spec.swarmMaxBranches)
        assertFalse(spec.effectiveParallelSwarmEnabled())
        assertEquals(3, spec.clampedSwarmMaxBranches())
    }

    @Test
    fun swarmFieldsParsedAndClamped() {
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("parallelSwarmEnabled", true)
                    put("swarmMaxBranches", 99)
                },
                jobId = "job-2",
                envProvider = { null },
            )
        assertTrue(spec.parallelSwarmEnabled)
        assertEquals(3, spec.swarmMaxBranches)
        assertTrue(spec.effectiveParallelSwarmEnabled())

        val low =
            VpsJobSpec.fromJson(
                specJson {
                    put("parallelSwarmEnabled", true)
                    put("swarmMaxBranches", 1)
                },
                jobId = "job-3",
                envProvider = { null },
            )
        assertEquals(2, low.swarmMaxBranches)
    }

    @Test
    fun swarmForcedOffForReadOnlyJobs() {
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("parallelSwarmEnabled", true)
                    put("readOnly", true)
                },
                jobId = "job-4",
                envProvider = { null },
            )
        assertFalse(spec.parallelSwarmEnabled)
        assertFalse(spec.effectiveParallelSwarmEnabled())
    }

    @Test
    fun commitSubWorktreeChangesSkipsEmptyCommit() {
        val dir = tmp.newFolder("sub-empty")
        val log = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner = { args, _ ->
                    log += args
                    when {
                        args.contains("status") -> VpsLocalTools.CommandResult(0, "")
                        args.contains("--quiet") -> VpsLocalTools.CommandResult(0, "")
                        else -> VpsLocalTools.CommandResult(0, "")
                    }
                },
                envProvider = { null },
            )
        val result = tools.commitSubWorktreeChanges(dir, "swarm(a): boş")
        assertFalse(result.committed)
        assertTrue(log.any { it == listOf("git", "add", "-A") })
        assertTrue(log.any { it.contains("reset") && it.contains(".local") })
        assertTrue(log.any { it.contains("--quiet") })
        assertFalse("boş commit denenmemeli", log.any { it.contains("commit") && it.contains("-m") })
    }

    @Test
    fun commitSubWorktreeChangesCommitsWhenStaged() {
        val dir = tmp.newFolder("sub-staged")
        val log = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner = { args, _ ->
                    log += args
                    when {
                        args.contains("status") -> VpsLocalTools.CommandResult(0, " M core/A.kt\n")
                        args.contains("--quiet") -> VpsLocalTools.CommandResult(1, "")
                        args.contains("rev-parse") -> VpsLocalTools.CommandResult(0, "abc1234\n")
                        else -> VpsLocalTools.CommandResult(0, "")
                    }
                },
                envProvider = { null },
            )
        val result = tools.commitSubWorktreeChanges(dir, "swarm(a): iş")
        assertTrue(result.committed)
        assertEquals("abc1234", result.commitSha)
        assertEquals(listOf("core/A.kt"), result.changedFiles)
        assertTrue(log.any { it.contains("commit") })
    }

    @Test
    fun mergeSubBranchesAbortsCleanlyOnConflict() {
        val dir = tmp.newFolder("integration")
        val log = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner = { args, _ ->
                    log += args
                    when {
                        args.contains("merge") && args.contains("--no-ff") && args.contains("feat/x-part-2") -> {
                            VpsLocalTools.CommandResult(1, "CONFLICT (content): Merge conflict in core/A.kt")
                        }

                        args.contains("--diff-filter=U") -> {
                            VpsLocalTools.CommandResult(0, "core/A.kt\n")
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
                envProvider = { null },
            )
        val result = tools.mergeSubBranchesIntoIntegration(dir, listOf("feat/x-part-1", "feat/x-part-2"))
        assertFalse(result.success)
        assertEquals(listOf("feat/x-part-1"), result.mergedBranches)
        assertEquals(listOf("core/A.kt"), result.conflictFiles)
        assertTrue(log.any { it == listOf("git", "merge", "--abort") })
    }

    @Test
    fun mergeSubBranchesSucceedsInOrder() {
        val dir = tmp.newFolder("integration-ok")
        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") },
                envProvider = { null },
            )
        val result = tools.mergeSubBranchesIntoIntegration(dir, listOf("feat/x-part-1", "feat/x-part-2"))
        assertTrue(result.success)
        assertEquals(listOf("feat/x-part-1", "feat/x-part-2"), result.mergedBranches)
    }

    @Test
    fun prepareSubWorktreeRejectsMainBranch() {
        val dir = tmp.newFolder("sub-main")
        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") },
                envProvider = { null },
            )
        val thrown =
            runCatching {
                tools.prepareSubWorktree("Suarez1907/Tessera", "main", "", "main", File(dir, "sub"))
            }.exceptionOrNull()
        assertTrue(thrown is IllegalArgumentException)
    }

    @Test
    fun invalidDagFallsBackToSingleBranchWithoutSubWorkers() =
        runBlocking {
            val dir = tmp.newFolder("swarm-fallback")
            val tools =
                VpsLocalTools(
                    root = dir,
                    commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") },
                    envProvider = { null },
                )
            val spec =
                VpsJobSpec.fromJson(
                    specJson { put("parallelSwarmEnabled", true) },
                    jobId = "job-swarm-1",
                    envProvider = { null },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-swarm-1")
            val ctx = VpsJobContext(job, registry)
            var subWorkerCalls = 0
            val runner =
                VpsParallelSwarmRunner(workspacesRoot = dir) {
                    subWorkerCalls++
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true)
                }
            // Çakışan sahiplik → doğrulama düşer, alt işçi hiç koşmaz.
            val badJson =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"x","subtasks":[
              {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"b","title":"B","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"}
            ]}"""
            val result = runner.runSwarm(ctx, spec, badJson, tools)
            assertTrue(result.fallbackToSingleBranch)
            assertEquals(0, subWorkerCalls)
            assertTrue(job.events.any { it.type == "swarm_fallback" })

            // Tek alt görev → fallback gerekçesi.
            val singleJson =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"x","subtasks":[
              {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"}
            ]}"""
            val single = runner.runSwarm(ctx, spec, singleJson, tools)
            assertTrue(single.fallbackToSingleBranch)
            assertEquals(0, subWorkerCalls)
        }

    @Test
    fun validDagRunsSubWorkersAndMerges() =
        runBlocking {
            val dir = tmp.newFolder("swarm-valid")
            val integrationDir = File(dir, "integration").apply { mkdirs() }
            val log = CopyOnWriteArrayList<List<String>>()
            val fakeRunner =
                VpsLocalTools.CommandRunner { args, wd ->
                    log += args
                    if (args.contains("worktree") && args.contains("add")) {
                        // git worktree add -b <branch> <dir> <base> → dir, "add"dan sonra 3. argüman
                        val target = args.getOrNull(args.indexOf("add") + 3)
                        if (target != null) File(target).mkdirs()
                    }
                    val changedLine =
                        when {
                            wd.name.contains("swarm-1") -> " M core/A.kt\n"
                            wd.name.contains("swarm-2") -> " M core/B.kt\n"
                            else -> ""
                        }
                    when {
                        args.contains("status") -> VpsLocalTools.CommandResult(0, changedLine)
                        args.contains("--quiet") -> VpsLocalTools.CommandResult(1, "")
                        args.contains("rev-parse") -> VpsLocalTools.CommandResult(0, "abc1234\n")
                        else -> VpsLocalTools.CommandResult(0, "")
                    }
                }
            val tools =
                VpsLocalTools(
                    root = integrationDir,
                    commandRunner = fakeRunner,
                    envProvider = { null },
                )
            val spec =
                VpsJobSpec.fromJson(
                    specJson { put("parallelSwarmEnabled", true) },
                    jobId = "job-swarm-2",
                    envProvider = { null },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-swarm-2")
            val ctx = VpsJobContext(job, registry)
            val seenPrompts = CopyOnWriteArrayList<String>()
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = dir,
                    toolsFactory = { _, wd -> VpsLocalTools(wd, commandRunner = fakeRunner, envProvider = { null }) },
                ) { subCtx ->
                    seenPrompts += subCtx.workerPrompt()
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                }
            val goodJson =
                """{"sharedInterfaceContract":"ortak sözleşme","integrationVerifyCommand":"./gradlew test","subtasks":[
              {"id":"a","title":"A işi","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"A yap","verifyCommand":"v"},
              {"id":"b","title":"B işi","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"B yap","verifyCommand":"v","dependsOn":["a"]}
            ]}"""
            val result = runner.runSwarm(ctx, spec, goodJson, tools)
            assertTrue("fallback=${result.fallbackReason} subs=${result.subtaskResults.map { it.subtask.id to it.error }}", result.success)
            assertFalse(result.fallbackToSingleBranch)
            assertEquals(2, seenPrompts.size)
            assertTrue(seenPrompts.all { it.contains("ortak sözleşme") })
            assertTrue(seenPrompts.any { it.contains("A yap") })
            assertTrue(seenPrompts.any { it.contains("B yap") })
            // Alt dallar topolojik sırada merge edildi; remote push yok.
            assertEquals(
                listOf("feat/killer1-parallel-swarm-dag-part-1", "feat/killer1-parallel-swarm-dag-part-2"),
                result.mergeResult?.mergedBranches,
            )
            assertFalse(log.any { it.contains("push") })
            assertTrue(job.events.any { it.type == "swarm_plan" })
            assertTrue(job.events.any { it.type == "swarm_merge" })
        }

    @Test
    fun dagPlanJsonRoundTripThroughCoreParser() {
        val plan =
            SwarmDagPlan.fromJson(
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
                  {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
                  {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"}
                ]}""",
            )
        assertTrue(plan.validate(specMax()).ok)
    }

    private fun specMax(): Int = 3
}
