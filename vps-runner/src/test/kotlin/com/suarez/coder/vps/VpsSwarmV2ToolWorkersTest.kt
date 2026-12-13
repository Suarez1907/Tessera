package com.suarez.coder.vps

import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.cost.FreePoolEndpoint
import com.suarez.coder.cost.FreeTierPoolRouter
import com.suarez.coder.swarm.SwarmSubtask
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Swarm v2 gerçek paralel tool worker testleri:
 *  - 3 alt işçi, ayrık ownedPaths içinde write_file, gerçek yerel git worktree'lerde commit,
 *    `runSwarm` 3 dalı temiz merge eder, alt worktree'ler finally'de temizlenir.
 *  - In-flight ownedPaths guard kapsam dışı yazımı anında engeller, işçi kapsam içinde toparlanır.
 *  - `resolveSwarmBranchBinding` 0/1/2 dallarını 3 ayrı free uca yayar; ücretli sağlayıcı asla seçilmez.
 */
class VpsSwarmV2ToolWorkersTest {
    @get:Rule val tmp = TemporaryFolder()

    companion object {
        private val GIT_LOCK = Any()

        private fun runGitOnce(
            args: List<String>,
            wd: File,
        ): VpsLocalTools.CommandResult {
            val pb = ProcessBuilder(args)
            pb.directory(wd)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val out = p.inputStream.readBytes().decodeToString()
            return VpsLocalTools.CommandResult(p.waitFor(), out)
        }
    }

    private fun specJson(extra: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject()
            .put("repo", "Suarez1907/Tessera")
            .put("baseBranch", "main")
            .put("newBranch", "feat/swarm-v2-test")
            .put("prompt", "swarm v2 görevi")
            .put("parallelSwarmEnabled", true)
            .apply(extra)

    private fun git(
        dir: File,
        vararg args: String,
    ): String {
        // CI'da 190 test paralel koşarken aynı mirror/worktree'lerde index.lock yarışı
        // oluşabilir; kilit hatalarında kısa beklemeyle yeniden dene (deterministik değil, yarışa dayanıklı).
        var lastOut = ""
        var lastCode = -1
        repeat(6) { attempt ->
            val pb = ProcessBuilder(listOf("git") + args.toList())
            pb.directory(dir)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val out = p.inputStream.readBytes().decodeToString()
            val code = p.waitFor()
            if (code == 0) return out.trim()
            lastOut = out
            lastCode = code
            val lockRace = out.contains("index.lock") || out.contains("Unable to create") || out.contains("another git process")
            if (!lockRace || attempt == 5) {
                check(code == 0) { "git ${args.joinToString(" ")} başarısız (exit=$code): $out" }
            }
            Thread.sleep(150L * (attempt + 1))
        }
        check(lastCode == 0) { "git ${args.joinToString(" ")} başarısız (exit=$lastCode): $lastOut" }
        return lastOut.trim()
    }

    /** Gerçek yerel repo: mirror + entegrasyon worktree (feat/swarm-v2-test dalında). */
    private class RealRepo(
        val root: File,
        val mirror: File,
        val integration: File,
    )

    private fun realRepo(): RealRepo {
        val root = tmp.newFolder("real-${System.nanoTime()}")
        val seed = File(root, "seed").apply { mkdirs() }
        git(seed, "init", "-b", "main")
        git(seed, "config", "user.email", "test@tessera.local")
        git(seed, "config", "user.name", "Tessera Test")
        File(seed, "README.md").writeText("seed\n")
        // Alt görev dosyaları önceden izlenir: `git status --porcelain` untracked dizini
        // (`core/`) tek satır özetler; izlenen dosyalar tam yol olarak görünür.
        File(seed, "core").mkdirs()
        File(seed, "core/A.kt").writeText("// A seed\n")
        File(seed, "core/B.kt").writeText("// B seed\n")
        File(seed, "core/C.kt").writeText("// C seed\n")
        git(seed, "add", "-A")
        git(seed, "commit", "-m", "seed")
        // prepareSubWorktree, mirror'u worktreeDir.parentFile altında `Tessera-mirror.git`
        // adıyla arar ve yoksa github.com'dan clone dener; bu yüzden mirror'u tam o ada koyarız.
        // Ayrıca mirror fetch'i `https://github.com/Suarez1907/Tessera.git`'den yapar; yerel
        // testte ağ yoksa fetch başarısız olur → sahte CommandRunner ile yalnızca fetch/clone
        // adımlarını no-op yapar, geri kalan tüm git işlemleri gerçektir (aşağıda bkz.).
        val mirror = File(root, "Suarez1907-Tessera-mirror.git")
        git(root, "clone", "--mirror", seed.absolutePath, mirror.absolutePath)
        git(mirror, "config", "user.email", "test@tessera.local")
        git(mirror, "config", "user.name", "Tessera Test")
        val integration = File(root, "integration")
        git(mirror, "worktree", "add", "-b", "feat/swarm-v2-test", integration.absolutePath, "main")
        return RealRepo(root, mirror, integration)
    }

    /** Gerçek git; yalnızca github.com clone/fetch adımlarını yerel mirror'a yönlendirir/no-op yapar. */
    private fun localGitRunner(mirror: File): VpsLocalTools.CommandRunner =
        VpsLocalTools.CommandRunner { args, wd ->
            val isNetwork =
                (args.contains("clone") && args.any { it.contains("github.com") }) ||
                    (args.contains("fetch") && args.any { it.contains("github.com") })
            if (isNetwork) {
                VpsLocalTools.CommandResult(0, "")
            } else {
                // Paralel alt worktree'ler aynı mirror'ı paylaşır; git index.lock yarışını
                // önlemek için tüm gerçek git çağrılarını tek kilit altında serileştir.
                // CI yükü altında kilit dosyası kalırsa kısa retry ile toparlan.
                synchronized(GIT_LOCK) {
                    var result = runGitOnce(args, wd)
                    var attempt = 0
                    while (result.exitCode != 0 && attempt < 5 &&
                        (
                            result.output.contains("index.lock") || result.output.contains("Unable to create") ||
                                result.output.contains("another git process")
                        )
                    ) {
                        attempt++
                        Thread.sleep(150L * attempt)
                        result = runGitOnce(args, wd)
                    }
                    result
                }
            }
        }

    private fun dagJson(): String =
        """{"sharedInterfaceContract":"ortak","integrationVerifyCommand":"true","subtasks":[
          {"id":"a","title":"A işi","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"A yaz","verifyCommand":"true"},
          {"id":"b","title":"B işi","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"B yaz","verifyCommand":"true"},
          {"id":"c","title":"C işi","ownedPaths":["core/C.kt"],"moduleScope":"core","instructions":"C yaz","verifyCommand":"true"}
        ]}"""

    @Test
    fun threeParallelToolWorkersWriteCommitAndMergeCleanly() =
        runBlocking {
            val repo = realRepo()
            // prepareSubWorktree mirror'ı worktreeDir.parentFile (= workspacesRoot) altında arar.
            val workspaces = repo.root
            val spec =
                VpsJobSpec.fromJson(specJson(), jobId = "job-swarmv2-1", envProvider = { null })
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-swarmv2-1")
            val ctx = VpsJobContext(job, registry)
            val localRunner = localGitRunner(repo.mirror)
            val integrationTools = VpsLocalTools(repo.integration, commandRunner = localRunner, envProvider = { null })
            val seenIndices = CopyOnWriteArrayList<Int>()
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = workspaces,
                    toolsFactory = { _, wd -> VpsLocalTools(wd, commandRunner = localRunner, envProvider = { null }) },
                ) { subCtx ->
                    seenIndices += subCtx.branchIndex
                    // Gerçek tool-calling mini-worker davranışı: guard'lı write_file + verify.
                    val target = subCtx.subtask.ownedPaths.first()
                    val watchdog = ExecutionWatchdog(clock = { System.currentTimeMillis() })
                    val wheel = VpsWheelJobRunner()
                    val (out, wrote) =
                        wheel.executeSwarmSubTool(
                            subCtx,
                            "write_file",
                            JSONObject().put("path", target).put("content", "// ${subCtx.subtask.id}\n"),
                            watchdog,
                        )
                    check(wrote) { "write_file başarısız: $out" }
                    val verify = subCtx.tools.runShell(subCtx.subtask.verifyCommand, timeoutSec = 30)
                    check(verify.exitCode == 0) { "verify başarısız: ${verify.output}" }
                    VpsParallelSwarmRunner.SubWorkerOutcome(
                        success = true,
                        summary = "yazdı: $target",
                        assignedModel = "model-${subCtx.branchIndex}",
                        assignedProvider = "provider-${subCtx.branchIndex}",
                    )
                }
            val result = runner.runSwarm(ctx, spec, dagJson(), integrationTools)
            assertTrue(
                "fallback=${result.fallbackReason} merge=${result.mergeResult} subs=${result.subtaskResults.map {
                    it.subtask.id to it.error
                }}",
                result.success,
            )
            assertEquals(
                "subs=${result.subtaskResults.map { it.subtask.id to (it.committed to it.changedFiles) }} merge=${result.mergeResult}",
                3,
                result.mergeResult?.mergedBranches?.size,
            )
            assertEquals(setOf(0, 1, 2), seenIndices.toSet())
            // Entegrasyon dalında üç dosya da var (merge commit'leri üzerinden doğrula).
            val mergedFiles =
                git(repo.integration, "ls-files") + "\nLOG:" + git(repo.integration, "log", "--oneline", "-8") + "\nSUBS:" +
                    result.subtaskResults.joinToString(";") { "${it.subtask.id}:${it.committed}:${it.changedFiles}:${it.commitSha}" }
            assertTrue("mergedFiles=$mergedFiles", mergedFiles.contains("core/A.kt"))
            assertTrue("mergedFiles=$mergedFiles", mergedFiles.contains("core/B.kt"))
            assertTrue(mergedFiles.contains("core/C.kt"))
            // Alt worktree'ler finally/cleanup ile kaldırıldı.
            for (i in 1..3) {
                assertFalse("alt worktree temizlenmeli: swarm-$i", File(workspaces, "job-swarmv2-1-swarm-$i").exists())
            }
            // SSE telemetrisi: assignedModel/Provider var, apiKey yok.
            val doneEvents = job.events.filter { it.type == "swarm_subtask_done" }
            assertEquals(3, doneEvents.size)
            assertTrue(doneEvents.all { JSONObject(it.data).optString("assignedModel").isNotBlank() })
            assertTrue(doneEvents.all { !JSONObject(it.data).has("apiKey") })
            assertTrue(job.events.any { it.type == "swarm_merge" })
        }

    @Test
    fun inFlightOwnedPathsGuardBlocksOutOfScopeWriteAndWorkerRecovers() {
        val dir = tmp.newFolder("guard").apply { mkdirs() }
        val tools = VpsLocalTools(dir, envProvider = { null })
        val subtask =
            SwarmSubtask(
                id = "a",
                title = "A",
                ownedPaths = listOf("core/A.kt"),
                moduleScope = "core",
                instructions = "i",
                verifyCommand = "true",
            )
        val subCtx =
            VpsParallelSwarmRunner.SubWorkerContext(
                jobId = "job-guard",
                spec = VpsJobSpec.fromJson(specJson(), jobId = "job-guard", envProvider = { null }),
                subtask = subtask,
                sharedInterfaceContract = "c",
                subBranch = "feat/swarm-v2-test-part-1",
                worktreeDir = dir,
                tools = tools,
                emit = { _, _ -> },
                branchIndex = 0,
            )
        val wheel = VpsWheelJobRunner()
        val watchdog = ExecutionWatchdog(clock = { System.currentTimeMillis() })
        // Kapsam dışı yazım anında engellenir, dosya oluşmaz.
        val (blocked, wroteBlocked) =
            wheel.executeSwarmSubTool(
                subCtx,
                "write_file",
                JSONObject().put("path", "core/B.kt").put("content", "x"),
                watchdog,
            )
        assertFalse(wroteBlocked)
        assertTrue(blocked.contains("ownedPaths"))
        assertTrue(blocked.contains("core/A.kt"))
        assertFalse(File(dir, "core/B.kt").exists())
        // İşçi kapsam içinde toparlanır.
        val (ok, wrote) =
            wheel.executeSwarmSubTool(
                subCtx,
                "write_file",
                JSONObject().put("path", "core/A.kt").put("content", "ok\n"),
                watchdog,
            )
        assertTrue("kapsam içi yazım başarılı olmalı: $ok", wrote)
        assertTrue(File(dir, "core/A.kt").isFile)
        // patch_file / delete_file de guard'a tabidir.
        val (blockedPatch, _) =
            wheel.executeSwarmSubTool(
                subCtx,
                "patch_file",
                JSONObject().put("path", "app/Main.kt").put("old_block", "a").put("new_block", "b"),
                watchdog,
            )
        assertTrue(blockedPatch.contains("ownedPaths"))
    }

    @Test
    fun resolveSwarmBranchBindingSpreadsAcrossThreeFreeEndpointsAndNeverPaid() {
        fun ep(
            id: String,
            provider: String,
            model: String,
            priority: Int,
        ) = FreePoolEndpoint(
            id = id,
            label = id,
            provider = provider,
            model = model,
            baseUrl = "https://example.invalid/v1",
            apiKey = "secret-$id",
            priority = priority,
        )
        val router =
            FreeTierPoolRouter(
                listOf(
                    ep("free-1", "nvidia_nim", "model-a:free", 0),
                    ep("free-2", "custom_free", "model-b", 1),
                    ep("free-3", "openrouter", "model-c:free", 2),
                    // Ücretli sağlayıcı havuza sızsa bile rotationOrder dışında kalmalı.
                    ep("paid-1", "openai", "gpt-paid", 3),
                ),
            )
        val spec = VpsJobSpec.fromJson(specJson(), jobId = "job-bind", envProvider = { null })
        val wheel = VpsWheelJobRunner()
        val bindings = (0..2).map { wheel.resolveSwarmBranchBinding(it, spec, router) }
        assertEquals(listOf("free-1", "free-2", "free-3"), bindings.map { it.endpointId })
        assertEquals(3, bindings.map { it.endpointId }.distinct().size)
        assertTrue(bindings.none { it.provider.equals("openai", ignoreCase = true) })
        assertTrue(bindings.none { it.model.contains("paid") })
        // Binding JSON'unda apiKey asla yok.
        assertTrue(bindings.all { !it.toJson().has("apiKey") })
        // Döngüsel yayılım: dal 3 → free-1.
        assertEquals("free-1", wheel.resolveSwarmBranchBinding(3, spec, router).endpointId)
    }

    @Test
    fun resolveSwarmBranchBindingNormalModeSpreadsWorkerBindings() {
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put(
                        "modelBindings",
                        org.json
                            .JSONArray()
                            .put(
                                JSONObject()
                                    .put(
                                        "role",
                                        "worker",
                                    ).put("provider", "p1")
                                    .put("model", "m1")
                                    .put("baseUrl", "https://a.invalid/v1")
                                    .put("apiKey", "k1"),
                            ).put(
                                JSONObject()
                                    .put(
                                        "role",
                                        "worker",
                                    ).put("provider", "p2")
                                    .put("model", "m2")
                                    .put("baseUrl", "https://b.invalid/v1")
                                    .put("apiKey", "k2"),
                            ).put(
                                JSONObject()
                                    .put(
                                        "role",
                                        "worker",
                                    ).put("provider", "p3")
                                    .put("model", "m3")
                                    .put("baseUrl", "https://c.invalid/v1")
                                    .put("apiKey", "k3"),
                            ),
                    )
                },
                jobId = "job-bind2",
                envProvider = { null },
            )
        val wheel = VpsWheelJobRunner()
        val roles = wheel.resolveRoles(spec)
        val models = (0..2).map { wheel.resolveSwarmBranchBinding(it, spec, null, roles).model }
        assertEquals(listOf("m1", "m2", "m3"), models)
        // Tek worker binding → roles.outer.
        val single =
            VpsJobSpec.fromJson(
                specJson {
                    put(
                        "modelBindings",
                        org.json
                            .JSONArray()
                            .put(
                                JSONObject()
                                    .put(
                                        "role",
                                        "worker",
                                    ).put("provider", "p1")
                                    .put("model", "only")
                                    .put("baseUrl", "https://a.invalid/v1")
                                    .put("apiKey", "k1"),
                            ),
                    )
                },
                jobId = "job-bind3",
                envProvider = { null },
            )
        assertEquals("only", wheel.resolveSwarmBranchBinding(2, single, null, wheel.resolveRoles(single)).model)
    }

    @Test
    fun resolveSwarmBranchBindingNormalModeSpreadsAcrossImplementerAgentPlanner() {
        fun binding(
            role: String,
            provider: String,
            model: String,
            baseUrl: String,
        ) = JSONObject()
            .put("role", role)
            .put("provider", provider)
            .put("model", model)
            .put("baseUrl", baseUrl)
            .put("apiKey", "k-$model")
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put(
                        "modelBindings",
                        org.json
                            .JSONArray()
                            .put(binding("implementer", "p1", "impl-model", "https://a.invalid/v1"))
                            .put(binding("agent", "p2", "agent-model", "https://b.invalid/v1"))
                            .put(binding("planner", "p3", "plan-model", "https://c.invalid/v1")),
                    )
                },
                jobId = "job-bind-role-spread",
                envProvider = { null },
            )
        val wheel = VpsWheelJobRunner()
        val roles = wheel.resolveRoles(spec)
        val resolvedRoles = (0..3).map { wheel.resolveSwarmBranchBinding(it, spec, null, roles).binding.role }
        assertEquals(listOf("implementer", "agent", "planner", "implementer"), resolvedRoles)
    }

    @Test
    fun freeRouterWithNoAvailableEndpointNeverFallsBackToPaid() {
        val router =
            FreeTierPoolRouter(
                listOf(
                    FreePoolEndpoint(
                        id = "paid-only",
                        label = "paid-only",
                        provider = "openai",
                        model = "gpt-paid",
                        baseUrl = "https://api.openai.com/v1",
                        apiKey = "secret",
                    ),
                ),
            )
        val spec = VpsJobSpec.fromJson(specJson(), jobId = "job-bind4", envProvider = { null })
        val wheel = VpsWheelJobRunner()
        val roles =
            VpsWheelJobRunner.ResolvedRoles(
                inner =
                    VpsModelBinding(
                        "planner",
                        provider = "openai",
                        model = "gpt-paid",
                        baseUrl = "https://api.openai.com/v1",
                        apiKey = "k",
                    ),
                outer =
                    VpsModelBinding(
                        "worker",
                        provider = "openai",
                        model = "gpt-paid",
                        baseUrl = "https://api.openai.com/v1",
                        apiKey = "k",
                    ),
                architect =
                    VpsModelBinding(
                        "architect",
                        provider = "openai",
                        model = "gpt-paid",
                        baseUrl = "https://api.openai.com/v1",
                        apiKey = "k",
                    ),
            )
        try {
            wheel.resolveSwarmBranchBinding(0, spec, router, roles)
            fail("ücretli fallback yapılmamalı; FreeTierPoolException beklenir")
        } catch (expected: com.suarez.coder.cost.FreeTierPoolException) {
            assertTrue(expected.message.orEmpty().contains("ücretli"))
        }
    }

    @Test
    fun integrationSummaryListsMergedBranchesFilesAndSummaries() {
        val wheel = VpsWheelJobRunner()
        val subtask =
            SwarmSubtask("a", "A", listOf("core/A.kt"), "core", "i", "true")
        val result =
            VpsParallelSwarmRunner.SwarmRunResult(
                attempted = true,
                fallbackToSingleBranch = false,
                subtaskResults =
                    listOf(
                        VpsParallelSwarmRunner.SubtaskRunResult(
                            subtask = subtask,
                            subBranch = "feat/swarm-v2-test-part-1",
                            worktreeDir = File("/tmp/x"),
                            success = true,
                            committed = true,
                            changedFiles = listOf("core/A.kt"),
                            summary = "A yazıldı",
                        ),
                    ),
                mergeResult = VpsLocalTools.SwarmMergeResult(success = true, mergedBranches = listOf("feat/swarm-v2-test-part-1")),
                integrationBranch = "feat/swarm-v2-test",
            )
        val summary = wheel.buildSwarmIntegrationSummary(result)
        assertTrue(summary.contains("feat/swarm-v2-test-part-1"))
        assertTrue(summary.contains("core/A.kt"))
        assertTrue(summary.contains("A yazıldı"))
        assertFalse(summary.contains("apiKey"))
    }

    private fun sub(
        id: String,
        vararg owned: String,
    ) = SwarmSubtask(id = id, title = id, ownedPaths = owned.toList(), moduleScope = "core", instructions = "", verifyCommand = "")

    @Test
    fun ownership_handsUnownedPathsToTheFirstClaimer_butNeverASiblingsOpenFile() {
        val own = VpsParallelSwarmRunner.SwarmOwnership(listOf(sub("a", "core/A.kt"), sub("b", "core/B.kt", "core/ui")))
        assertTrue(own.claim("a", "core/A.kt"))
        // Planlayıcının unuttuğu dosya: ilk isteyene devredilir, ikinciye verilmez.
        assertTrue(own.claim("a", "./core/Dao.kt"))
        assertFalse(own.claim("b", "core/Dao.kt"))
        assertTrue(own.claim("a", "core/Dao.kt"))
        // Kardeşin (henüz birleşmemiş) dosyası ve dizini yasak.
        assertFalse(own.claim("a", "core/B.kt"))
        assertFalse(own.claim("a", "core/ui/Screen.kt"))
        // Kırmızı çizgi asla devredilmez.
        assertFalse(own.claim("a", ".github/workflows/ci.yml"))
        // Kardeş birleştikten sonra dosyası devralınabilir.
        own.markMerged("b")
        assertTrue(own.claim("a", "core/B.kt"))
        assertEquals(listOf("core/B.kt", "core/Dao.kt"), own.claimedBy("a"))
        assertEquals(emptyList<String>(), own.violations(sub("a", "core/A.kt"), listOf("core/A.kt", "core/Dao.kt")))
    }

    @Test
    fun ownership_aSubtaskAlreadyRunningCannotTakeOverAFileMergedAfterItStarted() {
        val own = VpsParallelSwarmRunner.SwarmOwnership(listOf(sub("a", "core/A.kt"), sub("b", "core/B.kt"), sub("c", "core/C.kt")))
        own.markStarted("a")
        own.markStarted("b")
        own.markMerged("a")
        // b was cut before a merged: it holds the old core/A.kt and its merge would conflict.
        assertFalse(own.claim("b", "core/A.kt"))
        // c starts after the merge and sees a's version.
        own.markStarted("c")
        assertTrue(own.claim("c", "core/A.kt"))
    }

    @Test
    fun subWorkerGetsPlanRepoListingAndOwnedFiles_andMayWriteAFileThePlanForgot() =
        runBlocking {
            val repo = realRepo()
            val spec = VpsJobSpec.fromJson(specJson(), jobId = "job-swarm-ctx", envProvider = { null })
            val registry = VpsJobRegistry()
            val ctx = VpsJobContext(registry.create(spec, "job-swarm-ctx"), registry)
            val localRunner = localGitRunner(repo.mirror)
            val integrationTools = VpsLocalTools(repo.integration, commandRunner = localRunner, envProvider = { null })
            val prompts = java.util.concurrent.ConcurrentHashMap<String, String>()
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = repo.root,
                    toolsFactory = { _, wd -> VpsLocalTools(wd, commandRunner = localRunner, envProvider = { null }) },
                ) { subCtx ->
                    prompts[subCtx.subtask.id] = subCtx.workerPrompt()
                    val wheel = VpsWheelJobRunner()
                    val own = subCtx.subtask.ownedPaths.first()
                    check(wheel.executeSwarmSubTool(subCtx, "write_file", JSONObject().put("path", own).put("content", "// ${subCtx.subtask.id} yeni\n")).second)
                    if (subCtx.subtask.id == "a") {
                        // Plan core/Dao.kt'yi kimseye vermedi; a onu yazabilmeli.
                        val (out, wrote) =
                            wheel.executeSwarmSubTool(subCtx, "write_file", JSONObject().put("path", "core/Dao.kt").put("content", "// dao\n"))
                        check(wrote && !out.startsWith("ARAÇ HATASI")) { out }
                        // Kardeşin dosyası hâlâ yasak.
                        val (blocked, _) =
                            wheel.executeSwarmSubTool(subCtx, "write_file", JSONObject().put("path", "core/C.kt").put("content", "x"))
                        check(blocked.contains("ownedPaths guard")) { blocked }
                    }
                    VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "tamam")
                }
            val result = runner.runSwarm(ctx, spec, dagJson(), integrationTools, planContext = "PLAN: Dao ekle")
            assertTrue("fallback=${result.fallbackReason} subs=${result.subtaskResults.map { it.subtask.id to it.error }}", result.success)
            val a = prompts.getValue("a")
            assertTrue(a, a.contains("PLAN: Dao ekle"))
            assertTrue(a, a.contains("[REPO DOSYALARI]") && a.contains("core/B.kt") && a.contains("README.md"))
            assertTrue(a, a.contains("[SAHİPLENDİĞİN DOSYALARIN GÜNCEL İÇERİĞİ]") && a.contains("// A seed"))
            assertFalse("kardeşin içeriği a'ya verilmez", a.contains("// B seed"))
            assertTrue(git(repo.integration, "ls-files").contains("core/Dao.kt"))
        }

    @Test
    fun subWorkerThatRunsOutOfTurns_keepsItsInScopeWork_andHandsTheRestToTheSingleBranchWorker() =
        runBlocking {
            val repo = realRepo()
            val spec = VpsJobSpec.fromJson(specJson(), jobId = "job-swarm-partial", envProvider = { null })
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-swarm-partial")
            val ctx = VpsJobContext(job, registry)
            val localRunner = localGitRunner(repo.mirror)
            val integrationTools = VpsLocalTools(repo.integration, commandRunner = localRunner, envProvider = { null })
            val runner =
                VpsParallelSwarmRunner(
                    workspacesRoot = repo.root,
                    toolsFactory = { _, wd -> VpsLocalTools(wd, commandRunner = localRunner, envProvider = { null }) },
                ) { subCtx ->
                    val own = subCtx.subtask.ownedPaths.first()
                    VpsWheelJobRunner().executeSwarmSubTool(
                        subCtx,
                        "write_file",
                        JSONObject().put("path", own).put("content", "// ${subCtx.subtask.id} iş\n"),
                    )
                    if (subCtx.subtask.id == "b") {
                        VpsParallelSwarmRunner.SubWorkerOutcome(
                            success = false,
                            error = "alt işçi tur sınırı aşıldı (28 tur)",
                            notes = "Düzenlenen: core/B.kt · Okunan: README.md",
                        )
                    } else {
                        VpsParallelSwarmRunner.SubWorkerOutcome(success = true, summary = "tamam")
                    }
                }
            val result = runner.runSwarm(ctx, spec, dagJson(), integrationTools)
            assertTrue(result.fallbackToSingleBranch)
            val b = result.subtaskResults.first { it.subtask.id == "b" }
            assertTrue("b=$b", b.partial && b.committed)
            assertEquals(listOf("b"), result.failedSubtasks)
            assertTrue(result.rescuedBranches.toString(), result.rescuedBranches.contains(b.subBranch))
            // Yarım iş entegrasyon dalında: tek-dal işçisi sıfırdan başlamaz.
            assertEquals("// b iş", File(repo.integration, "core/B.kt").readText().trim())
            assertEquals("// a iş", File(repo.integration, "core/A.kt").readText().trim())
            assertTrue(job.events.any { it.type == "swarm_subtask_partial" })
            val summary = VpsWheelJobRunner().buildSwarmIntegrationSummary(result)
            assertTrue(summary, summary.contains("YARIM") && summary.contains("Okunan: README.md"))
        }
}

