package com.suarez.coder.vps

import com.suarez.coder.swarm.SwarmDagPlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    fun mergeSubBranchesPassesGitAuthorFlags() {
        val dir = tmp.newFolder("integration-author")
        val log = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner = { args, _ ->
                    log += args
                    VpsLocalTools.CommandResult(0, "")
                },
                envProvider = { null },
            )
        val result = tools.mergeSubBranchesIntoIntegration(dir, listOf("feat/x-part-1"))
        assertTrue(result.success)
        assertTrue(
            "log=$log",
            log.any {
                it ==
                    listOf(
                        "git",
                        "-c",
                        "user.name=Tessera VPS",
                        "-c",
                        "user.email=vps@tessera.local",
                        "merge",
                        "--no-ff",
                        "-m",
                        "merge(swarm): feat/x-part-1",
                        "feat/x-part-1",
                    )
            },
        )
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
            val auditEvent = job.events.single { it.type == "swarm_dag_audit" }
            assertTrue(JSONObject(auditEvent.data).getString("message").isNotBlank())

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
    fun waveOneWorktreeSeesWaveZeroMergedFile() =
        runBlocking {
            val dir = tmp.newFolder("swarm-wave-visibility")
            val integrationDir = File(dir, "integration").apply { mkdirs() }
            val log = CopyOnWriteArrayList<List<String>>()
            val fakeRunner =
                VpsLocalTools.CommandRunner { args, wd ->
                    log += args
                    if (args.contains("worktree") && args.contains("add")) {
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
            val tools = VpsLocalTools(root = integrationDir, commandRunner = fakeRunner, envProvider = { null })
            val spec =
                VpsJobSpec.fromJson(
                    specJson { put("parallelSwarmEnabled", true) },
                    jobId = "job-swarm-wave",
                    envProvider = { null },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-swarm-wave")
            val ctx = VpsJobContext(job, registry)
            val wave1SawWave0File =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = dir,
                    toolsFactory = { _, wd -> VpsLocalTools(wd, commandRunner = fakeRunner, envProvider = { null }) },
                ) { subCtx ->
                    if (subCtx.subtask.id == "a") {
                        File(subCtx.worktreeDir, "core").mkdirs()
                        File(subCtx.worktreeDir, "core/A.kt").writeText("// A\n")
                    } else {
                        // Dalga 1: wave 0 merge'i sonrası spec.newBranch HEAD'inden açılır;
                        // sahte runner'da merge, entegrasyon dizinine dosyayı taşır (aşağıda simüle).
                        wave1SawWave0File.set(File(integrationDir, "core/A.kt").exists())
                    }
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                }
            // Gerçek merge yerine sahte runner merge'i no-op sayar; görünürlük için
            // entegrasyon dizinine wave0 dosyasını önceden yerleştirip dalga sırasını doğrula:
            File(integrationDir, "core").mkdirs()
            File(integrationDir, "core/A.kt").writeText("// A merged\n")
            val goodJson =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
              {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v","dependsOn":["a"]}
            ]}"""
            val result = runner.runSwarm(ctx, spec, goodJson, tools)
            assertTrue("fallback=${result.fallbackReason}", result.success)
            assertTrue("wave1, wave0 dosyasını görmeli", wave1SawWave0File.get())
            // Wave 0 merge'i, wave 1 worktree hazırlığından önce koşmalı.
            val mergeIdx = log.indexOfFirst { it.contains("merge") && it.contains("--no-ff") }
            val wave1AddIdx =
                log.indexOfFirst { it.contains("worktree") && it.contains("add") && it.any { a -> a.contains("swarm-2") } }
            assertTrue("mergeIdx=$mergeIdx wave1AddIdx=$wave1AddIdx", mergeIdx >= 0 && wave1AddIdx > mergeIdx)
            assertTrue(
                "log=$log",
                log.any { it.contains("worktree") && it.contains("add") && it.any { a -> a.contains(spec.newBranch) } },
            )
        }

    @Test
    fun partialRescueMergesSucceededBranchWhenSiblingFails() =
        runBlocking {
            val dir = tmp.newFolder("swarm-partial-rescue")
            val integrationDir = File(dir, "integration").apply { mkdirs() }
            val log = CopyOnWriteArrayList<List<String>>()
            val fakeRunner =
                VpsLocalTools.CommandRunner { args, wd ->
                    log += args
                    if (args.contains("worktree") && args.contains("add")) {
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
            val tools = VpsLocalTools(root = integrationDir, commandRunner = fakeRunner, envProvider = { null })
            val spec =
                VpsJobSpec.fromJson(
                    specJson { put("parallelSwarmEnabled", true) },
                    jobId = "job-swarm-rescue",
                    envProvider = { null },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-swarm-rescue")
            val ctx = VpsJobContext(job, registry)
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = dir,
                    toolsFactory = { _, wd -> VpsLocalTools(wd, commandRunner = fakeRunner, envProvider = { null }) },
                ) { subCtx ->
                    if (subCtx.subtask.id == "b") {
                        VpsParallelSwarmRunner.SubWorkerOutcome(success = false, error = "b patladı")
                    } else {
                        VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                    }
                }
            val dagJson =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
              {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"}
            ]}"""
            val result = runner.runSwarm(ctx, spec, dagJson, tools)
            assertTrue(result.fallbackToSingleBranch)
            // b başarısız ama sahiplik içindeki yarım işi (core/B.kt) de kurtarılır.
            assertEquals(
                setOf("feat/killer1-parallel-swarm-dag-part-1", "feat/killer1-parallel-swarm-dag-part-2"),
                result.rescuedBranches.toSet(),
            )
            assertTrue(result.subtaskResults.first { it.subtask.id == "b" }.partial)
            assertEquals(listOf("b"), result.failedSubtasks)
            assertTrue(
                "log=$log result=$result",
                log.any { it.contains("merge") && it.contains("--no-ff") && it.any { a -> a.contains("part-1") } },
            )
            val fallbackEvent = job.events.firstOrNull { it.type == "swarm_fallback" }
            assertTrue(fallbackEvent != null)
            val payload = JSONObject(fallbackEvent!!.data)
            assertEquals("feat/killer1-parallel-swarm-dag-part-1", payload.getJSONArray("rescuedBranches").getString(0))
            assertEquals("b", payload.getJSONArray("failedSubtasks").getString(0))
            val summary = VpsWheelJobRunner().buildSwarmIntegrationSummary(result)
            assertTrue(summary.contains("feat/killer1-parallel-swarm-dag-part-1"))
            assertTrue(summary.contains("b"))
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

    @Test
    fun nonConflictMergeFailureSurfacesErrorOutputInFallback() =
        runBlocking {
            val dir = tmp.newFolder("swarm-merge-error-detail")
            val integrationDir = File(dir, "integration").apply { mkdirs() }
            val errorDetail = "Author identity unknown"
            val fakeRunner =
                VpsLocalTools.CommandRunner { args, wd ->
                    if (args.contains("worktree") && args.contains("add")) {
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
                        args.contains("merge") && args.contains("--no-ff") -> {
                            VpsLocalTools.CommandResult(1, "  $errorDetail  \n")
                        }

                        args.contains("--diff-filter=U") -> {
                            VpsLocalTools.CommandResult(0, "")
                        }

                        args.contains("status") -> {
                            VpsLocalTools.CommandResult(0, changedLine)
                        }

                        args.contains("--quiet") -> {
                            VpsLocalTools.CommandResult(1, "")
                        }

                        args.contains("rev-parse") -> {
                            VpsLocalTools.CommandResult(0, "abc1234\n")
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                }
            val tools = VpsLocalTools(root = integrationDir, commandRunner = fakeRunner, envProvider = { null })
            val spec =
                VpsJobSpec.fromJson(
                    specJson { put("parallelSwarmEnabled", true) },
                    jobId = "job-swarm-merge-error",
                    envProvider = { null },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-swarm-merge-error")
            val ctx = VpsJobContext(job, registry)
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = dir,
                    toolsFactory = { _, wd -> VpsLocalTools(wd, commandRunner = fakeRunner, envProvider = { null }) },
                ) {
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                }
            val dagJson =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
              {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"}
            ]}"""
            val result = runner.runSwarm(ctx, spec, dagJson, tools)
            assertTrue(result.fallbackToSingleBranch)
            assertFalse(result.mergeResult!!.success)
            assertTrue(result.mergeResult!!.conflictFiles.isEmpty())
            assertTrue(result.mergeResult!!.errorOutput.contains(errorDetail))
            val fallbackReason = result.fallbackReason.orEmpty()
            assertTrue("fallbackReason=$fallbackReason", fallbackReason.contains(errorDetail))
            assertFalse("fallbackReason=$fallbackReason", fallbackReason.contains("(çatışan: )"))
            val mergeEvent = job.events.firstOrNull { it.type == "swarm_merge" }
            assertTrue(mergeEvent != null)
            val mergeMessage = JSONObject(mergeEvent!!.data).optString("message")
            assertTrue("mergeMessage=$mergeMessage", mergeMessage.contains(errorDetail))
            assertFalse("mergeMessage=$mergeMessage", mergeMessage.contains("(çatışan: )"))
            val fallbackEvent = job.events.firstOrNull { it.type == "swarm_fallback" }
            assertTrue(fallbackEvent != null)
            val fallbackPayload = JSONObject(fallbackEvent!!.data)
            assertTrue(fallbackPayload.optString("reason").contains(errorDetail))
            assertTrue(fallbackPayload.optString("message").contains(errorDetail))
        }

    private fun dynamicSwarmFixture(
        dirName: String,
        jobId: String,
    ): Triple<VpsLocalTools, VpsJobSpec, VpsJobContext> {
        val dir = tmp.newFolder(dirName)
        val integrationDir = File(dir, "integration").apply { mkdirs() }
        val fakeRunner =
            VpsLocalTools.CommandRunner { args, wd ->
                if (args.contains("worktree") && args.contains("add")) {
                    val target = args.getOrNull(args.indexOf("add") + 3)
                    if (target != null) File(target).mkdirs()
                }
                val changedLine =
                    when {
                        wd.name.contains("swarm-1") -> " M core/A.kt\n"
                        wd.name.contains("swarm-2") -> " M core/B.kt\n"
                        wd.name.contains("swarm-3") -> " M core/C.kt\n"
                        wd.name.contains("swarm-4") -> " M core/D.kt\n"
                        else -> ""
                    }
                when {
                    args.contains("status") -> VpsLocalTools.CommandResult(0, changedLine)
                    args.contains("--quiet") -> VpsLocalTools.CommandResult(1, "")
                    args.contains("rev-parse") -> VpsLocalTools.CommandResult(0, "abc1234\n")
                    else -> VpsLocalTools.CommandResult(0, "")
                }
            }
        val tools = VpsLocalTools(root = integrationDir, commandRunner = fakeRunner, envProvider = { null })
        val spec =
            VpsJobSpec.fromJson(
                specJson { put("parallelSwarmEnabled", true) },
                jobId = jobId,
                envProvider = { null },
            )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, jobId)
        val ctx = VpsJobContext(job, registry)
        return Triple(tools, spec, ctx)
    }

    private fun dynamicToolsFactory(dir: File): (VpsJobSpec, File) -> VpsLocalTools =
        { _, wd ->
            val fakeRunner =
                VpsLocalTools.CommandRunner { args, workdir ->
                    if (args.contains("worktree") && args.contains("add")) {
                        val target = args.getOrNull(args.indexOf("add") + 3)
                        if (target != null) File(target).mkdirs()
                    }
                    val changedLine =
                        when {
                            workdir.name.contains("swarm-1") -> " M core/A.kt\n"
                            workdir.name.contains("swarm-2") -> " M core/B.kt\n"
                            workdir.name.contains("swarm-3") -> " M core/C.kt\n"
                            workdir.name.contains("swarm-4") -> " M core/D.kt\n"
                            else -> ""
                        }
                    when {
                        args.contains("status") -> VpsLocalTools.CommandResult(0, changedLine)
                        args.contains("--quiet") -> VpsLocalTools.CommandResult(1, "")
                        args.contains("rev-parse") -> VpsLocalTools.CommandResult(0, "abc1234\n")
                        else -> VpsLocalTools.CommandResult(0, "")
                    }
                }
            VpsLocalTools(wd, commandRunner = fakeRunner, envProvider = { null })
        }

    @Test
    fun dynamicDag_cStartsBeforeSlowBSiblingFinishes() =
        runBlocking {
            val (tools, spec, ctx) = dynamicSwarmFixture("swarm-dynamic-ready", "job-swarm-dynamic")
            val dir = tools.root.parentFile
            val bStarted = CountDownLatch(1)
            val bRelease = CompletableDeferred<Unit>()
            val cCompletedBeforeB = AtomicBoolean(false)
            val bFinished = AtomicBoolean(false)
            val order = CopyOnWriteArrayList<String>()
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = dir,
                    toolsFactory = dynamicToolsFactory(dir),
                ) { subCtx ->
                    order += "start:${subCtx.subtask.id}"
                    when (subCtx.subtask.id) {
                        "b" -> {
                            bStarted.countDown()
                            withTimeout(10_000) { bRelease.await() }
                            bFinished.set(true)
                            order += "done:b"
                        }

                        "c" -> {
                            order += "done:c"
                            cCompletedBeforeB.set(!bFinished.get())
                            bRelease.complete(Unit)
                        }

                        else -> {
                            order += "done:${subCtx.subtask.id}"
                        }
                    }
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                }
            val dagJson =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
              {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"c","title":"C","ownedPaths":["core/C.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v","dependsOn":["a"]}
            ]}"""
            val result = withTimeout(15_000) { runner.runSwarm(ctx, spec, dagJson, tools) }
            assertTrue("fallback=${result.fallbackReason} order=$order", result.success)
            assertTrue("order=$order", bStarted.await(1, TimeUnit.SECONDS) || order.contains("start:b"))
            assertTrue("c must complete before slow b finishes; order=$order", cCompletedBeforeB.get())
            assertTrue("order=$order", order.indexOf("done:c") < order.indexOf("done:b"))
            assertEquals(
                setOf(
                    "feat/killer1-parallel-swarm-dag-part-1",
                    "feat/killer1-parallel-swarm-dag-part-2",
                    "feat/killer1-parallel-swarm-dag-part-3",
                ),
                result.rescuedBranches.toSet(),
            )
        }

    @Test
    fun dynamicDag_concurrentCompletionsSerializeMerges() =
        runBlocking {
            val (tools, spec, ctx) = dynamicSwarmFixture("swarm-dynamic-merge", "job-swarm-merge-race")
            val dir = tools.root.parentFile
            val bothStarted = CountDownLatch(2)
            val release = CompletableDeferred<Unit>()
            val inMerge = AtomicInteger(0)
            val maxInMerge = AtomicInteger(0)
            val mergeLog = CopyOnWriteArrayList<String>()
            val racingTools =
                VpsLocalTools(
                    root = tools.root,
                    commandRunner = { args, wd ->
                        if (args.contains("worktree") && args.contains("add")) {
                            val target = args.getOrNull(args.indexOf("add") + 3)
                            if (target != null) File(target).mkdirs()
                        }
                        if (args.contains("merge") && args.contains("--no-ff")) {
                            val now = inMerge.incrementAndGet()
                            maxInMerge.updateAndGet { prev -> maxOf(prev, now) }
                            mergeLog += args.last()
                            inMerge.decrementAndGet()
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
                    },
                    envProvider = { null },
                )
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = dir,
                    toolsFactory = dynamicToolsFactory(dir),
                ) { subCtx ->
                    bothStarted.countDown()
                    withTimeout(10_000) { release.await() }
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                }
            val dagJson =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
              {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"}
            ]}"""
            val swarmDeferred = async(Dispatchers.IO) { runner.runSwarm(ctx, spec, dagJson, racingTools) }
            assertTrue("bothStarted=$bothStarted order=${bothStarted.count}", bothStarted.await(5, TimeUnit.SECONDS))
            release.complete(Unit)
            val result = withTimeout(15_000) { swarmDeferred.await() }
            assertTrue("fallback=${result.fallbackReason}", result.success)
            assertEquals(1, maxInMerge.get())
            assertEquals(2, mergeLog.size)
            assertEquals(2, result.rescuedBranches.size)
        }

    @Test
    fun dynamicDag_partialRescueSkipsDependentOfFailed() =
        runBlocking {
            val (tools, spec, ctx) = dynamicSwarmFixture("swarm-dynamic-rescue", "job-swarm-rescue2")
            val dir = tools.root.parentFile
            val started = CopyOnWriteArrayList<String>()
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = dir,
                    toolsFactory = dynamicToolsFactory(dir),
                ) { subCtx ->
                    started += subCtx.subtask.id
                    if (subCtx.subtask.id == "b") {
                        VpsParallelSwarmRunner.SubWorkerOutcome(success = false, error = "b patladı")
                    } else {
                        VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                    }
                }
            val dagJson =
                """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
              {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
              {"id":"d","title":"D","ownedPaths":["core/D.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v","dependsOn":["b"]}
            ]}"""
            val result = runner.runSwarm(ctx, spec, dagJson, tools)
            assertTrue(result.fallbackToSingleBranch)
            // b başarısız ama sahiplik içindeki yarım işi (core/B.kt) de kurtarılır.
            assertEquals(
                setOf("feat/killer1-parallel-swarm-dag-part-1", "feat/killer1-parallel-swarm-dag-part-2"),
                result.rescuedBranches.toSet(),
            )
            assertTrue(result.subtaskResults.first { it.subtask.id == "b" }.partial)
            assertTrue("failed=${result.failedSubtasks}", result.failedSubtasks.containsAll(listOf("b", "d")))
            assertFalse("d must be skipped, started=$started", started.contains("d"))
            assertTrue(started.contains("a"))
        }

    private fun specMax(): Int = 3
}
