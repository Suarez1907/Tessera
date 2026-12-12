package com.suarez.coder.evolution

import com.suarez.coder.agent.attemptDeterministicKotlinAutoFix
import com.suarez.coder.agent.smallModelExemplarBlock
import com.suarez.coder.agent.smallModelSkeletonGuidance
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentPrompts
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.agent.CiController
import com.suarez.coder.agent.CommitGuards
import com.suarez.coder.agent.ParsedPlan
import com.suarez.coder.agent.PlanFile
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.e2e.FakeWorld
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EvolutionWiringAndMainBranchTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun baseSettings(ctx: Context): Settings =
        Settings(ctx).apply {
            githubToken = "ghp_test"
            openrouterKey = "or_test"
            deepseekKey = "ds_test"
            anthropicKey = "ant_test"
            geminiKey = "gem_test"
            defaultRepo = "Suarez1907/Tessera"
            defaultBranch = "main"
            provider = Provider.OPENROUTER
            openrouterModel = "deepseek/deepseek-v4-pro"
            editorModel = "deepseek/deepseek-v4-pro"
            architectModel = "gemini-4-neon"
            freeOnlyMode = false
            sandboxUrl = ""
            executionBackend = "github"
            quickCheck = false
            selfReview = false
            supplyChainCheck = false
            architecturalImmunityEnabled = false
            differentialVerifyEnabled = false
            autoRetryFailedSubtask = false
            failover = false
            tournamentEnabled = false
            modelPresetsEnabled = false
            adaptiveBudget = false
            checkpoints = false
            autoApprove = true
            tier0RepairHook = false
            fixMemory = false
            untilGreen = false
            crossModelFreeAudit = true
            freeBestOfN = 1
        }

    private val silentUi =
        object : AgentUi {
            override fun update() {}

            override suspend fun confirm(
                title: String,
                body: String,
                okText: String,
                cancelText: String,
            ) = true
        }

    @Test
    fun legacyBranchDefaultsAreUpdatedToMainAcrossPublisherAndStore() {
        assertEquals("main", EvolutionPrPublisher.DEFAULT_TARGET_BRANCH)
        assertEquals("main", EvolutionPrPublisher.resolveTargetBaseBranch(EvolutionGuard.SELF_REPO, null))
        assertEquals("main", EvolutionPrPublisher.resolveTargetBaseBranch(EvolutionGuard.SELF_REPO, ""))
        assertEquals("main", EvolutionPrPublisher.resolveTargetBaseBranch(EvolutionGuard.SELF_REPO, "main"))
        assertEquals("main", EvolutionPrPublisher.resolveTargetBaseBranch(EvolutionGuard.SELF_REPO, "master"))

        val jsonMissingBase =
            JSONObject()
                .put("proposalId", "v1:test")
                .put("prUrl", "https://github.com/Suarez1907/Tessera/pull/42")
                .put("prNumber", 42)
                .put("headBranch", "evo/test-main")
        val parsed = EvolutionProposalStore.OpenedEvolutionPr.fromJson(jsonMissingBase)
        assertNotNull(parsed)
        assertEquals("main", parsed!!.baseBranch)
        assertFalse(parsed.allowAutoMerge)
    }

    @Test
    fun isFreeOrSmallModelStrictlySeparatesFreeAndLocalFromPaidFrontierModels() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings =
            baseSettings(ctx).apply {
                nvidiaNimKey = "nvapi_test"
            }

        val freeAndSmall =
            listOf(
                ModelRef(Provider.OPENROUTER, "qwen/qwen3-coder:free"),
                ModelRef(Provider.OPENROUTER, "google/gemma-3-27b-it:free"),
                ModelRef(Provider.OPENROUTER, "openrouter/free"),
                ModelRef(Provider.NVIDIA_NIM, "qwen/qwen3.5-397b-a17b"),
                ModelRef(Provider.OPENROUTER, "local/gemma-3-4b"),
                ModelRef(Provider.OPENROUTER, "ollama/qwen2.5-coder:7b"),
                ModelRef(Provider.OPENROUTER, "litert/gemma-3n"),
                ModelRef(Provider.OPENROUTER, "npu/embedding-coder"),
            )
        freeAndSmall.forEach { ref ->
            assertTrue("Expected free/small for ${ref.key}", Agent.isFreeOrSmallModel(ref, settings))
        }

        val paidFrontier =
            listOf(
                ModelRef(Provider.OPENROUTER, "moonshotai/kimi-k3.1-pro"),
                ModelRef(Provider.OPENROUTER, "deepseek/deepseek-v4-pro"),
                ModelRef(Provider.DEEPSEEK, "deepseek-reasoner"),
                ModelRef(Provider.ANTHROPIC, "claude-opus-4-6"),
                ModelRef(Provider.ANTHROPIC, "claude-sonnet-4-6"),
                ModelRef(Provider.OPENROUTER, "openai/gpt-5.4"),
                ModelRef(Provider.OPENROUTER, "openai/gpt-5-mini"),
                ModelRef(Provider.GEMINI, "gemini-4-neon"),
                ModelRef(Provider.GEMINI, "gemini-4-carbon"),
                ModelRef(Provider.AWS_BEDROCK, "global.amazon.ergo-1.0"),
            )
        paidFrontier.forEach { ref ->
            assertFalse("Paid/frontier model must return false: ${ref.key}", Agent.isFreeOrSmallModel(ref, settings))
        }
    }

    @Test
    fun errorScopedContextSlicerSlicesRedCiCompileLogsWithoutMutatingStaticPrefix() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val settings = baseSettings(ctx)
            val agent = Agent(settings, tmp.newFolder("slicer-agent"))
            val prefixBefore = AgentPrompts(agent).agentSystem()

            val targetPath = "app/src/main/java/com/suarez/coder/demo/SampleService.kt"
            val sourceLines =
                (1..50).joinToString("\n") { ln ->
                    when (ln) {
                        20 -> "class SampleService {"
                        21 -> "    fun computeValue(input: Int): Int {"
                        25 -> "        return missingSymbol + input"
                        26 -> "    }"
                        27 -> "}"
                        else -> "    // line $ln"
                    }
                }
            agent.tools.dependencyGraph.update(targetPath, "sha-sample", sourceLines)

            val noisyLog =
                buildString {
                    appendLine("CI başarısız: testDebugUnitTest")
                    appendLine("\nHatalar (1):")
                    (1..55).forEach { appendLine("> Task :app:noise$it UP-TO-DATE") }
                    appendLine("e: file:///workspace/$targetPath:25:16: error: Unresolved reference: missingSymbol")
                }
            val ciCtrl = CiController(agent)
            val state = CiController.CiState()
            val history = ArrayList<ChatMessage>()
            val call = ToolCall("c1", "ci_wait", JSONObject().put("repo", "Suarez1907/Tessera"))
            val rawResult = ChatMessage.ToolResult("c1", "ci_wait", noisyLog, isError = false)

            val (updated, _) =
                ciCtrl.afterCi(
                    call,
                    rawResult,
                    state,
                    ModelRef(Provider.OPENROUTER, "deepseek/deepseek-v4-pro"),
                    history,
                    silentUi,
                )

            assertTrue(updated.content.contains("[ErrorScopedContextSlicer"))
            assertTrue(updated.content.contains("Hata: Unresolved reference: missingSymbol"))
            assertTrue(updated.content.contains("Sembol: fun computeValue(input: Int): Int"))
            assertTrue(updated.content.contains("25:         return missingSymbol + input"))
            assertFalse(updated.content.contains("> Task :app:noise50 UP-TO-DATE"))
            assertEquals(prefixBefore, AgentPrompts(agent).agentSystem())
        }

    @Test
    fun deterministicKotlinAutoFixerFixesPackageAndUnambiguousImportBeforeLlmRetry() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val settings = baseSettings(ctx)
            val agent = Agent(settings, tmp.newFolder("autofix-unit"))
            val prefixBefore = AgentPrompts(agent).agentSystem()

            agent.tools.symbolIndex.update(
                "app/src/main/java/com/suarez/coder/helper/UniqueHelper.kt",
                "sha-u",
                "package com.suarez.coder.helper\nclass UniqueHelper\n",
            )
            agent.tools.symbolIndex.update(
                "app/src/main/java/com/suarez/coder/a/DupType.kt",
                "sha-d1",
                "package com.suarez.coder.a\nclass DupType\n",
            )
            agent.tools.symbolIndex.update(
                "app/src/main/java/com/suarez/coder/b/DupType.kt",
                "sha-d2",
                "package com.suarez.coder.b\nclass DupType\n",
            )

            val ktPath = "app/src/main/java/com/suarez/coder/feature/TargetScreen.kt"
            val files =
                linkedMapOf(
                    ktPath to "package com.wrong.pkg\nclass TargetScreen { val h = UniqueHelper(); val d = DupType() }\n",
                )
            val compileErr =
                buildString {
                    appendLine("$ktPath:2:32: error: Unresolved reference: UniqueHelper")
                    appendLine("$ktPath:2:56: error: Unresolved reference: DupType")
                }

            val fixes = agent.attemptDeterministicKotlinAutoFix(compileErr, files)
            assertEquals(2, fixes.size)
            val fixedText = files[ktPath]!!
            assertTrue(fixedText.contains("package com.suarez.coder.feature"))
            assertTrue(fixedText.contains("import com.suarez.coder.helper.UniqueHelper"))
            assertFalse(fixedText.contains("import com.suarez.coder.a.DupType"))
            assertFalse(fixedText.contains("import com.suarez.coder.b.DupType"))
            assertEquals(prefixBefore, AgentPrompts(agent).agentSystem())

            val savedApi = GitHub.API
            val initialContent = "package com.wrong.pkg\nclass Sample\n"
            val world =
                FakeWorld(
                    repo = "Suarez1907/Tessera",
                    files = mapOf("app/src/main/java/com/suarez/coder/demo/Sample.kt" to initialContent),
                ).start()
            try {
                GitHub.API = world.url()
                GitHub.ReadCache.clear()
                val editorSettings =
                    baseSettings(ctx).apply {
                        deepseekBaseUrl = world.url()
                        provider = Provider.DEEPSEEK
                        editorModel = "deepseek/deepseek-chat"
                        defaultRepo = world.repo
                    }
                val editorAgent = Agent(editorSettings, tmp.newFolder("autofix-editor"))
                val llmCalls = AtomicInteger(0)
                world.fallback = {
                    llmCalls.incrementAndGet()
                    FakeWorld.reply(
                        FakeWorld.diff(
                            "app/src/main/java/com/suarez/coder/demo/Sample.kt",
                            "class Sample",
                            "class Sample { val ok = 1 }",
                        ),
                    )
                }
                val preCommitAttempts = AtomicInteger(0)
                editorAgent.tools.preCommit = { _, _, changes ->
                    val attempt = preCommitAttempts.incrementAndGet()
                    val text = changes.first().third.orEmpty()
                    if (text.contains("package com.wrong.pkg")) {
                        throw ToolException("e: Sample.kt:1:1: error: package directive mismatch ($attempt)")
                    }
                }
                val outcome =
                    ArchitectEditor(editorAgent).implement(
                        history = ArrayList(),
                        ui = silentUi,
                        plan =
                            ParsedPlan(
                                repo = world.repo,
                                branch = "feat/autofix",
                                base = "main",
                                message = "Sample update",
                                notes = "",
                                files =
                                    listOf(
                                        PlanFile(
                                            "app/src/main/java/com/suarez/coder/demo/Sample.kt",
                                            "modify",
                                            "ok alanı ekle",
                                        ),
                                    ),
                            ),
                    )
                assertTrue("Expected implement success after $0 auto-fix: ${outcome.text}", outcome.ok)
                assertEquals("Deterministic fix should avoid a second LLM turn", 1, llmCalls.get())
                assertEquals("preCommit should run twice (fail then $0 auto-fixed pass)", 2, preCommitAttempts.get())
            } finally {
                GitHub.API = savedApi
                GitHub.ReadCache.clear()
                world.shutdown()
            }
        }

    @Test
    fun freeAndSmallModelHelpersAreBypassedForPaidModelsAndActiveForFreeModels() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val paidModel = ModelRef(Provider.OPENROUTER, "deepseek/deepseek-v4-pro")
            val freeWriter = ModelRef(Provider.OPENROUTER, "qwen/qwen3-coder:free")
            val freeAlt = ModelRef(Provider.OPENROUTER, "google/gemma-3-27b-it:free")

            val settings =
                baseSettings(ctx).apply {
                    openrouterModel = freeWriter.model
                    editorModel = freeWriter.model
                    crossModelFreeAudit = true
                    freeBestOfN = 1
                }
            val agent = Agent(settings, tmp.newFolder("gated-helpers"))
            val prefixBefore = AgentPrompts(agent).agentSystem()

            val siblingBody = (1..40).joinToString("\n") { "// sibling line $it" }
            val repoFiles =
                mapOf(
                    "app/src/main/java/com/suarez/coder/demo/Sibling.kt" to siblingBody,
                )
            val targetPath = "app/src/main/java/com/suarez/coder/demo/NewFeature.kt"

            // Paid/frontier model: RepoExemplarInjector & SkeletonFirstWriter are bypassed.
            assertNull(agent.smallModelExemplarBlock(paidModel, listOf(targetPath), repoFiles))
            assertNull(agent.smallModelSkeletonGuidance(paidModel, targetPath, estimatedBodyLines = 150))

            // Free/small model: RepoExemplarInjector injects <= 25 lines; SkeletonFirstWriter activates > 100 lines only.
            val exemplar = agent.smallModelExemplarBlock(freeWriter, listOf(targetPath), repoFiles)
            assertNotNull(exemplar)
            assertTrue(exemplar!!.contains("Ornek (app/src/main/java/com/suarez/coder/demo/Sibling.kt):"))
            assertTrue(exemplar.lines().size <= RepoExemplarInjector.MAX_LINES + 1)

            assertNull(agent.smallModelSkeletonGuidance(freeWriter, targetPath, estimatedBodyLines = 80))
            val skeleton = agent.smallModelSkeletonGuidance(freeWriter, targetPath, estimatedBodyLines = 140)
            assertNotNull(skeleton)
            assertTrue(skeleton!!.contains("[SkeletonFirstWriter"))
            assertTrue(skeleton.contains("class NewFeature"))
            assertEquals(prefixBefore, AgentPrompts(agent).agentSystem())

            // CrossModelFreeVerifier & FreeBestOfNVerifier: bypassed on paid/frontier models (0 calls, 0ms delay).
            val guards = CommitGuards(agent)
            val sampleChanges = listOf(Triple(targetPath, null, "package com.suarez.coder.demo\nclass NewFeature\n"))
            val paidAuditCalls = AtomicInteger(0)
            val paidBestOfNCalls = AtomicInteger(0)

            assertNull(
                guards.freeCrossModelAudit(
                    repo = "Suarez1907/Tessera",
                    branch = "feat/x",
                    changes = sampleChanges,
                    writerRef = paidModel,
                    freeCandidatesProvider = { listOf(freeWriter, freeAlt) },
                    askAuditorOverride = { _, _ ->
                        paidAuditCalls.incrementAndGet()
                        "OK: good"
                    },
                ),
            )
            assertNull(
                guards.freeBestOfNVerify(
                    repo = "Suarez1907/Tessera",
                    branch = "feat/x",
                    changes = sampleChanges,
                    writerRef = paidModel,
                    freeCandidatesProvider = { listOf(freeWriter, freeAlt) },
                    guardEngineCheckOverride = { _, _ ->
                        paidBestOfNCalls.incrementAndGet()
                        true
                    },
                ),
            )
            assertEquals(0, paidAuditCalls.get())
            assertEquals(0, paidBestOfNCalls.get())

            // Also bypassed when free model has NO alternate free family.
            assertNull(
                guards.freeCrossModelAudit(
                    repo = "Suarez1907/Tessera",
                    branch = "feat/x",
                    changes = sampleChanges,
                    writerRef = freeWriter,
                    freeCandidatesProvider = { listOf(freeWriter) },
                    askAuditorOverride = { _, _ ->
                        paidAuditCalls.incrementAndGet()
                        "OK: good"
                    },
                ),
            )
            assertEquals(0, paidAuditCalls.get())

            // Active on free model when an alternate free family exists.
            val freeAuditCalls = AtomicInteger(0)
            val auditReport =
                guards.freeCrossModelAudit(
                    repo = "Suarez1907/Tessera",
                    branch = "feat/x",
                    changes = sampleChanges,
                    writerRef = freeWriter,
                    freeCandidatesProvider = { listOf(freeWriter, freeAlt) },
                    askAuditorOverride = { auditor, _ ->
                        freeAuditCalls.incrementAndGet()
                        assertEquals("google", auditor.family)
                        "OK: imports valid\nOK: types sound\nOK: safe"
                    },
                )
            assertNotNull(auditReport)
            assertTrue(auditReport!!.overallOk)
            assertEquals(1, freeAuditCalls.get())

            val guardCalls = AtomicInteger(0)
            val verdict =
                guards.freeBestOfNVerify(
                    repo = "Suarez1907/Tessera",
                    branch = "feat/x",
                    changes = sampleChanges,
                    writerRef = freeWriter,
                    freeCandidatesProvider = { listOf(freeWriter, freeAlt) },
                    guardEngineCheckOverride = { _, _ ->
                        guardCalls.incrementAndGet()
                        true
                    },
                    vpsCompileOverride = { _, _, _ -> true },
                )
            assertNotNull(verdict?.winner)
            assertEquals(1, guardCalls.get())
        }

    @Test
    fun adversarialCoEvolutionAndShapleyRunInOfflineWeeklyAndRemCyclesOnly() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val evoDir = tmp.newFolder("offline-evo")
            val store = EvolutionStore(evoDir)
            val settings =
                baseSettings(ctx).apply {
                    remDreamModeEnabled = true
                    coEvolutionEnabled = true
                    coEvolutionDailyBudgetUsd = 0.05
                    architectModel = "gemini-4-neon"
                }

            // Record 6 traces where a scoped auto rule appears in failing runs and manual rule appears across all runs.
            store.scopedRules.add(
                repo = "Suarez1907/Tessera",
                scopeGlobs = listOf("*.kt"),
                ruleText = "Noisy bad auto rule",
                source = RuleSource.REFLECTOR,
            )
            store.setPolicyRules(listOf("Always verify allowAutoMerge=false"))
            for (i in 1..6) {
                store.addTrace(
                    SessionTrace(
                        id = "fail-$i",
                        sessionId = "s-fail-$i",
                        repo = "Suarez1907/Tessera",
                        at = 1_700_000_000_000L + i,
                        request = "fix bug $i",
                        modelsUsed = listOf("deepseek/deepseek-v4-pro"),
                        turnCount = 3,
                        cacheHitPercent = 80,
                        totalCostUsd = 0.20,
                        diffErrorCount = 1,
                        diffErrorSamples = listOf("err"),
                        ciFailureCount = 1,
                        ciSignatures = listOf("sig-$i"),
                        escalations = emptyList(),
                        routing = null,
                        upgradedToArchitect = false,
                        stopped = false,
                        route = "SIMPLE_EDIT",
                        turn0PackUsed = true,
                        turn0CharsPacked = 800,
                    ),
                )
            }
            for (i in 1..4) {
                store.addTrace(
                    SessionTrace(
                        id = "ok-$i",
                        sessionId = "s-ok-$i",
                        repo = "other/repo",
                        at = 1_700_000_001_000L + i,
                        request = "clean task $i",
                        modelsUsed = listOf("deepseek/deepseek-v4-pro"),
                        turnCount = 2,
                        cacheHitPercent = 90,
                        totalCostUsd = 0.02,
                        diffErrorCount = 0,
                        diffErrorSamples = emptyList(),
                        ciFailureCount = 0,
                        ciSignatures = emptyList(),
                        escalations = emptyList(),
                        routing = null,
                        upgradedToArchitect = false,
                        stopped = false,
                        route = "COMPLEX_ARCHITECT",
                        turn0PackUsed = false,
                    ),
                )
            }

            // Offline Co-Evolution: draft-only, allowAutoMerge=false, zero LLM calls.
            val coReport =
                WeeklyCycle.runOfflineCoEvolution(
                    store = store,
                    settings = settings,
                    nowMs = 1_700_000_002_000L,
                    shieldEvaluator = { probe -> probe.id != "rt_json_broken" },
                )
            assertTrue(coReport.executed)
            assertFalse(coReport.autoMerged)
            assertEquals(0.0, coReport.spentUsd, 1e-9)
            assertEquals(1, coReport.findings.size)
            assertTrue(coReport.vaccineDrafts.all { !it.autoMerge && it.lockedArchitectModelId == "gemini-4-neon" })
            val draftsFile = File(evoDir, "co_evolution_drafts.json")
            assertTrue(draftsFile.isFile)
            val draftsJson = JSONArray(draftsFile.readText())
            assertEquals(1, draftsJson.length())
            assertFalse(draftsJson.getJSONObject(0).getBoolean("allowAutoMerge"))
            assertTrue(draftsJson.getJSONObject(0).getBoolean("draft"))

            // Offline REM Dream maintenance invokes both Co-Evolution and Shapley attribution cleanly.
            val remSummary =
                RemDreamWorker.runOfflineMaintenance(
                    ctx = ctx,
                    settings = settings,
                    store = store,
                    nowMs = 1_700_000_003_000L,
                )
            assertTrue(remSummary.ran)
            assertNotNull(remSummary.coEvolutionReport)
            assertFalse(remSummary.coEvolutionReport!!.autoMerged)
            assertTrue(remSummary.shapleyValuations.isNotEmpty())
            val autoVal = remSummary.shapleyValuations.first { it.itemId.startsWith("scoped:") }
            assertEquals(ShapleyContextEconomist.Status.QUARANTINED, autoVal.status)
            val manualVal = remSummary.shapleyValuations.first { it.itemId == "policy:0" }
            assertFalse(manualVal.status == ShapleyContextEconomist.Status.QUARANTINED)
            assertTrue(File(evoDir, "shapley_context_audit.json").isFile)
        }
}
