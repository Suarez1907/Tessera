package com.suarez.coder.vps

import com.suarez.coder.swarm.SwarmDagPlan
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** P33c: modül-sıralı (örtük bağımlılıklı) dalgalar arasında sıkı bariyer. job-ebe1151b54c3 regresyonu. */
class VpsSwarmWaveBarrierTest {
    @get:Rule val tmp = TemporaryFolder()

    // core-gh (core) → app-tools, ui-radar (app); dependsOn YOK, sıralama yalnızca modül kuralından gelir.
    private val planJson =
        """{"sharedInterfaceContract":"c","integrationVerifyCommand":"v","subtasks":[
          {"id":"core-gh","title":"Core","ownedPaths":["core/GH.kt"],"moduleScope":"core","instructions":"i","verifyCommand":"v"},
          {"id":"app-tools","title":"Tools","ownedPaths":["app/Tools.kt"],"moduleScope":"app","instructions":"i","verifyCommand":"v"},
          {"id":"ui-radar","title":"Radar","ownedPaths":["app/Radar.kt"],"moduleScope":"app","instructions":"i","verifyCommand":"v"}
        ]}"""

    private class Fixture(
        val dir: File,
        val integrationDir: File,
        val tools: VpsLocalTools,
        val runnerCmds: CopyOnWriteArrayList<List<String>>,
        val factory: (File) -> VpsLocalTools,
    )

    private fun fixture(name: String): Fixture {
        val dir = tmp.newFolder(name)
        val integrationDir = File(dir, "integration").apply { mkdirs() }
        val cmds = CopyOnWriteArrayList<List<String>>()
        lateinit var runner: VpsLocalTools.CommandRunner
        runner =
            VpsLocalTools.CommandRunner { args, wd ->
                cmds += args
                if (args.contains("worktree") && args.contains("add")) {
                    args.getOrNull(args.indexOf("add") + 3)?.let { File(it).mkdirs() }
                }
                // Sahte merge: core dalı entegrasyona girince dosyası entegrasyon dizininde belirir.
                if (args.contains("merge") && args.contains("--no-ff") && args.any { it.contains("part-1") }) {
                    File(integrationDir, "core").mkdirs()
                    File(integrationDir, "core/GH.kt").writeText("// merged\n")
                }
                val changed =
                    when {
                        wd.name.endsWith("swarm-1") -> " M core/GH.kt\n"
                        wd.name.endsWith("swarm-2") -> " M app/Tools.kt\n"
                        wd.name.endsWith("swarm-3") -> " M app/Radar.kt\n"
                        else -> ""
                    }
                when {
                    args.contains("status") -> VpsLocalTools.CommandResult(0, changed)
                    args.contains("--quiet") -> VpsLocalTools.CommandResult(1, "")
                    args.contains("rev-parse") -> VpsLocalTools.CommandResult(0, "abc1234\n")
                    else -> VpsLocalTools.CommandResult(0, "")
                }
            }
        val tools = VpsLocalTools(root = integrationDir, commandRunner = runner, envProvider = { null })
        return Fixture(dir, integrationDir, tools, cmds) { wd -> VpsLocalTools(wd, commandRunner = runner, envProvider = { null }) }
    }

    private fun spec(jobId: String): VpsJobSpec =
        VpsJobSpec.fromJson(
            org.json.JSONObject()
                .put("repo", "Suarez1907/Tessera")
                .put("baseBranch", "main")
                .put("newBranch", "feat/wave-barrier")
                .put("prompt", "görev")
                .put("parallelSwarmEnabled", true),
            jobId = jobId,
            envProvider = { null },
        )

    @Test
    fun effectiveDependenciesIncludeImplicitModuleOrder() {
        val plan = SwarmDagPlan.fromJsonOrNull(planJson)!!
        val deps = plan.effectiveDependencies()
        assertEquals(emptyList<String>(), deps.getValue("core-gh"))
        assertEquals(listOf("core-gh"), deps.getValue("app-tools"))
        assertEquals(listOf("core-gh"), deps.getValue("ui-radar"))
    }

    @Test
    fun wave2DoesNotStartUntilWave1FinishesAndSeesItsFiles() =
        runBlocking {
            val f = fixture("barrier")
            val spec = spec("job-barrier")
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-barrier")
            val ctx = VpsJobContext(job, registry)
            val coreDone = AtomicBoolean(false)
            val startedBeforeCoreDone = CopyOnWriteArrayList<String>()
            val sawCoreFile = CopyOnWriteArrayList<Pair<String, Boolean>>()
            val runner =
                VpsParallelSwarmRunner(workspacesRoot = f.dir, toolsFactory = { _, wd -> f.factory(wd) }) { sub ->
                    if (sub.subtask.id == "core-gh") {
                        delay(300) // yavaş dalga 1: bariyer yoksa wave 2 bu sürede başlardı
                        coreDone.set(true)
                    } else {
                        if (!coreDone.get()) startedBeforeCoreDone += sub.subtask.id
                        sawCoreFile += sub.subtask.id to File(f.integrationDir, "core/GH.kt").exists()
                    }
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "ok")
                }
            val result = runner.runSwarm(ctx, spec, planJson, f.tools)
            assertTrue("fallback=${result.fallbackReason}", result.success)
            assertTrue("wave 2 erken başladı: $startedBeforeCoreDone", startedBeforeCoreDone.isEmpty())
            assertEquals(setOf("app-tools", "ui-radar"), sawCoreFile.map { it.first }.toSet())
            assertTrue("wave 2 core dosyasını görmeli: $sawCoreFile", sawCoreFile.all { it.second })
            // swarm_subtask olayları: core-gh, wave 2'den önce; wave 2 olayları core merge'inden sonra.
            val types = job.events.map { it.type to org.json.JSONObject(it.data).optString("subtaskId") }
            val coreStart = types.indexOf("swarm_subtask" to "core-gh")
            val coreMerge = types.indexOf("swarm_merge" to "core-gh")
            val appStart = types.indexOf("swarm_subtask" to "app-tools")
            val radarStart = types.indexOf("swarm_subtask" to "ui-radar")
            assertTrue("events=$types", coreStart in 0 until coreMerge && coreMerge < appStart && coreMerge < radarStart)
            val mergeIdx = f.runnerCmds.indexOfFirst { it.contains("merge") && it.contains("--no-ff") }
            val wave2Add =
                f.runnerCmds.indexOfFirst { it.contains("worktree") && it.contains("add") && it.any { a -> a.endsWith("swarm-2") || a.endsWith("swarm-3") } }
            assertTrue("merge=$mergeIdx wave2Add=$wave2Add", mergeIdx in 0 until wave2Add)
        }

    @Test
    fun wave1FailureNeverLaunchesWave2AndFallsBack() =
        runBlocking {
            val f = fixture("barrier-fail")
            val spec = spec("job-barrier-fail")
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-barrier-fail")
            val ctx = VpsJobContext(job, registry)
            val started = CopyOnWriteArrayList<String>()
            val runner =
                VpsParallelSwarmRunner(workspacesRoot = f.dir, toolsFactory = { _, wd -> f.factory(wd) }) { sub ->
                    started += sub.subtask.id
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = false, summary = "boom", error = "boom")
                }
            val result = runner.runSwarm(ctx, spec, planJson, f.tools)
            assertFalse(result.success)
            assertTrue(result.fallbackToSingleBranch)
            assertEquals(listOf("core-gh"), started.toList())
            assertTrue(result.failedSubtasks.containsAll(listOf("core-gh", "app-tools", "ui-radar")))
        }
}
