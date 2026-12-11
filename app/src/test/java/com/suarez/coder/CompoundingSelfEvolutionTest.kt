package com.suarez.coder

import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.ProactiveBriefingEngine
import com.suarez.coder.bots.ResearchReport
import com.suarez.coder.evolution.EvolutionGuard
import com.suarez.coder.evolution.GoldenEvalSuite
import com.suarez.coder.evolution.ParetoEvolutionGate
import com.suarez.coder.evolution.ResearchToEvolutionBridge
import com.suarez.coder.evolution.ScopedRuleStore
import com.suarez.coder.evolution.ToolAndSkillSynthesizer
import com.suarez.coder.evolution.TrajectoryGuidedOptimizer
import com.suarez.coder.execution.GitHubActionsBackend
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.execution.defaultSandboxHttp
import com.suarez.coder.harness.PreFlightValidator
import com.suarez.coder.memory.HybridMemoryStore
import com.suarez.coder.memory.MemoryEntry
import com.suarez.coder.memory.MemoryInjector
import com.suarez.coder.memory.MemoryKind
import com.suarez.coder.memory.MultimodalSemanticMemory
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.mesh.ConfidenceGatedRouter
import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import com.suarez.coder.mesh.SmartToolOutputCompressor
import com.suarez.coder.qa.VisualQaGate
import com.suarez.coder.skills.SkillRepository
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CompoundingSelfEvolutionTest {

    private var server: MockWebServer? = null

    @After
    fun tearDown() {
        server?.shutdown()
        ConfidenceGatedRouter.resetThresholds()
        SmartToolOutputCompressor.resetLineThreshold()
        PreFlightValidator.clearSynthesizedRules()
    }

    @Test
    fun `onDeviceEmbeddingManager downloads modularly, pauses, deletes, and obeys NPU to GPU to CPU priority`() = runBlocking {
        val dir = Files.createTempDirectory("emb-mgr").toFile()
        val mock = MockWebServer().also { server = it }
        mock.enqueue(MockResponse().setResponseCode(200).setBody("FAKE_270M_TFLITE_PAYLOAD"))
        mock.enqueue(MockResponse().setResponseCode(200).setBody("FAKE_170M_VISION_PAYLOAD"))
        mock.start()

        val attemptedOrder = ArrayList<OnDeviceEmbeddingManager.Accelerator>()
        val fakeRuntime = object : OnDeviceEmbeddingManager.LiteRtEmbeddingRuntime {
            override fun isEngineAvailable() = true
            override fun runTextEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                text: String,
                targetDim: Int,
            ): FloatArray? {
                attemptedOrder += accelerator
                return if (accelerator == OnDeviceEmbeddingManager.Accelerator.CPU) {
                    FloatArray(targetDim) { if (it == 0) 1f else 0.1f }
                } else null // NPU & GPU fail -> falls back to CPU
            }

            override fun runImageEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                imageBytes: ByteArray,
                targetDim: Int,
            ): FloatArray? {
                return FloatArray(targetDim) { if (it == 0) 1f else 0.1f }
            }
        }

        val mgr = OnDeviceEmbeddingManager(
            modelsDir = dir,
            runtime = fakeRuntime,
            availableMemoryMbProvider = { 512L },
        )

        val textState = mgr.downloadModuleNow(OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE, mock.url("/text.tflite").toString())
        assertEquals(OnDeviceEmbeddingManager.DownloadStatus.READY, textState.status)
        assertTrue(mgr.modelFile(OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE).isFile)

        val visionState = mgr.downloadModuleNow(OnDeviceEmbeddingManager.ModuleKind.VISION, mock.url("/vision.tflite").toString())
        assertEquals(OnDeviceEmbeddingManager.DownloadStatus.READY, visionState.status)

        val textEmb = mgr.embedText("SettingsScreen Compose layout")
        assertNotNull(textEmb)
        assertEquals(OnDeviceEmbeddingManager.NATIVE_DIMS, textEmb!!.vector.size)
        assertEquals(OnDeviceEmbeddingManager.Accelerator.CPU, textEmb.accelerator)
        assertEquals(
            listOf(
                OnDeviceEmbeddingManager.Accelerator.NPU,
                OnDeviceEmbeddingManager.Accelerator.GPU,
                OnDeviceEmbeddingManager.Accelerator.CPU,
            ),
            attemptedOrder,
        )

        // Optional 256-dim Matryoshka compression remains available
        mgr.setTargetDimension(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS)
        val compactEmb = mgr.embedText("SettingsScreen Compose layout")
        assertNotNull(compactEmb)
        assertEquals(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS, compactEmb!!.vector.size)
        mgr.setTargetDimension(OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS)

        // Vision toggle off keeps text index ready & functional
        mgr.setModuleEnabled(OnDeviceEmbeddingManager.ModuleKind.VISION, false)
        assertNull(mgr.embedImage(byteArrayOf(1, 2, 3, 4)))
        assertNotNull(mgr.embedText("still works"))

        // Pause & delete
        mgr.partFile(OnDeviceEmbeddingManager.ModuleKind.VISION).writeBytes(byteArrayOf(1, 2, 3))
        mgr.pauseDownload(OnDeviceEmbeddingManager.ModuleKind.VISION)
        mgr.deleteModule(OnDeviceEmbeddingManager.ModuleKind.VISION)
        assertFalse(mgr.modelFile(OnDeviceEmbeddingManager.ModuleKind.VISION).exists())
        assertFalse(mgr.partFile(OnDeviceEmbeddingManager.ModuleKind.VISION).exists())

        // Low-RAM memory guard prevents OOM without throwing
        val lowRamMgr = OnDeviceEmbeddingManager(
            modelsDir = dir,
            runtime = fakeRuntime,
            availableMemoryMbProvider = { 8L },
            minRequiredFreeMb = 64L,
        )
        assertNull(lowRamMgr.embedText("should safely skip on low RAM"))
    }

    @Test
    fun `multimodalSemanticMemory performs 256-dim cross-modal search with VPS and BM25 fallbacks`() = runBlocking {
        val dir = Files.createTempDirectory("mm-mem").toFile()
        val embDir = File(dir, "models/embeddinggemma2").apply { mkdirs() }
        File(embDir, OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE.fileName).writeBytes(byteArrayOf(1, 2, 3))
        File(embDir, OnDeviceEmbeddingManager.ModuleKind.VISION.fileName).writeBytes(byteArrayOf(4, 5, 6))

        val sharedRuntime = object : OnDeviceEmbeddingManager.LiteRtEmbeddingRuntime {
            override fun isEngineAvailable() = true
            override fun runTextEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                text: String,
                targetDim: Int,
            ): FloatArray = FloatArray(targetDim) { i ->
                when {
                    text.contains("SettingsScreen", true) && i == 0 -> 1.0f
                    text.contains("status bar", true) && i == 0 -> 0.9f
                    i == 1 -> 0.2f
                    else -> 0.0f
                }
            }

            override fun runImageEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                imageBytes: ByteArray,
                targetDim: Int,
            ): FloatArray = FloatArray(targetDim) { i -> if (i == 0) 0.98f else 0.05f }
        }

        val embMgr = OnDeviceEmbeddingManager(
            modelsDir = embDir,
            runtime = sharedRuntime,
            availableMemoryMbProvider = { 512L },
        )
        val mm = MultimodalSemanticMemory(File(dir, "mm.json"), embMgr)
        val hybridStore = HybridMemoryStore(File(dir, "hybrid.json"))
        hybridStore.upsertWithSupersede(
            MemoryEntry(
                id = "mem-ui-1",
                repoKey = "Suarez1907/coder",
                kind = MemoryKind.BUG_TRAP_ROOT_CAUSE,
                title = "SettingsScreen status bar overlap",
                summary = "consumeWindowInsets kullanılmazsa status bar metinle çakışır",
                relatedFiles = listOf("app/src/main/java/com/suarez/coder/ui/SettingsScreen.kt"),
            ),
        )

        // VisualQaGate records a visual regression in the same 256-dim space
        VisualQaGate.recordVisualMemory(
            memory = mm,
            repoKey = "Suarez1907/coder",
            probes = listOf(VisualQaGate.Probe("settings_preview.png", byteArrayOf(10, 20, 30, 40))),
            result = VisualQaGate.Result(VisualQaGate.VISUAL_DEFECT, listOf("Status bar metin çakışması")),
            relatedFiles = listOf("app/src/main/java/com/suarez/coder/ui/SettingsScreen.kt"),
        )

        // User uploads a screenshot -> Turn-0 finds the related Compose file and past UI bug at $0 API cost
        val (recalled, matchedFiles) = MemoryInjector.recallMultimodal(
            store = hybridStore,
            multimodal = mm,
            repoKey = "Suarez1907/coder",
            task = "bu ekrandaki taşmayı düzelt",
            imageBytesList = listOf(byteArrayOf(10, 20, 30, 40)),
        )
        assertTrue(matchedFiles.any { it.endsWith("SettingsScreen.kt") })
        assertTrue(recalled.any { it.contains("SettingsScreen") })

        // Test VPS fallback when local model is absent
        val mock = MockWebServer().also { server = it }
        mock.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        mock.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"upserted":1}"""))
        mock.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        mock.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"dim":256,"hits":[{"id":"vps-1","kind":"CODE","title":"Agent.kt","summary":"Turn0 packing","related_files":["Agent.kt"],"score":0.91}]}""",
            ),
        )
        mock.start()
        val hot = HotSandboxBackend(mock.url("/").toString().trimEnd('/'), "tok", defaultSandboxHttp(), GitHubActionsBackend())
        val vpsOnlyMm = MultimodalSemanticMemory(File(dir, "mm_vps.json"), embeddingManager = null, vpsBridge = hot.asVpsMemoryBridge())
        vpsOnlyMm.upsertText("v1", "Suarez1907/coder", MultimodalSemanticMemory.Modality.CODE, "Agent", "Turn0", listOf("Agent.kt"))
        val vpsSearch = vpsOnlyMm.searchCrossModal("Suarez1907/coder", "Turn0")
        assertEquals("VPS_EMBEDDING_GEMMA_2", vpsSearch.backendUsed)
        assertTrue(vpsSearch.matchedFiles.contains("Agent.kt"))

        // Test offline BM25 fallback when both local LiteRT and VPS are unavailable
        val bm25OnlyMm = MultimodalSemanticMemory(File(dir, "mm_bm25.json"), embeddingManager = null, vpsBridge = null)
        bm25OnlyMm.upsertText("b1", "Suarez1907/coder", MultimodalSemanticMemory.Modality.LESSON, "ProGuard kuralı", "R8 Reflection sınıfını koru", listOf("proguard-rules.pro"))
        val bm25Res = bm25OnlyMm.searchCrossModal("Suarez1907/coder", "ProGuard R8")
        assertEquals("LOCAL_BM25", bm25Res.backendUsed)
        assertEquals("b1", bm25Res.hits.first().item.id)
    }

    @Test
    fun `paretoEvolutionGate rejects regressions, cleans worktree, accepts strict improvements, and enforces allowAutoMerge false`() = runBlocking {
        val dir = Files.createTempDirectory("pareto-test").toFile()
        val recorder = DeterministicTrajectoryRecorder(File(dir, "traj.jsonl"))
        recorder.record(
            DeterministicTrajectoryRecorder.TrajectoryEntry(
                taskId = "t-fail-1",
                repo = "Suarez1907/coder",
                modelChain = listOf("qwen/qwen-2.5-coder:free"),
                riskScore = 25,
                microConsultUsed = false,
                costBreakerTripped = false,
                firstPassGreen = false,
                costUsd = 0.05,
                errorSignature = "ghp_secretToken123456789012345 unresolved_ref in Suarez1907/coder",
            ),
        )
        val suite = GoldenEvalSuite(File(dir, "golden.json"))
        val added = suite.ingestFromTrajectories(recorder)
        assertEquals(1, added.size)
        // Secrets and repo slugs must be anonymized
        assertFalse(added.first().errorSignature.contains("ghp_secretToken"))
        assertFalse(added.first().anonymizedSummary.contains("Suarez1907/coder"))

        val cleanedIds = ArrayList<String>()
        val driver = object : ParetoEvolutionGate.WorktreeDriver {
            override suspend fun create(repo: String, branch: String, worktreeId: String) = true
            override suspend fun cleanup(worktreeId: String): Boolean {
                cleanedIds += worktreeId
                return true
            }
        }
        val gate = ParetoEvolutionGate(File(dir, "pareto.json"), driver)
        val baseline = ParetoEvolutionGate.EvalMetrics(passAt1Rate = 0.78, avgCostToGreenUsd = 0.10, avgTurnsToGreen = 4.0)

        // 1. Regression in passAt1Rate MUST be rejected even if cost/turns dropped, and worktree cleaned
        val regressed = gate.evaluateCandidate(
            candidateId = "cand-bad",
            repo = "Suarez1907/coder",
            branchName = "evo/bad-mutation",
            title = "Regressing candidate",
            suite = suite,
            baselineMetrics = baseline,
        ) { _, sc ->
            GoldenEvalSuite.ScenarioOutcome(sc.id, passed = false, costUsd = 0.01, turns = 1)
        }
        assertEquals(ParetoEvolutionGate.Verdict.REJECTED, regressed.verdict)
        assertTrue(regressed.worktreeCleaned)
        assertFalse(regressed.allowAutoMerge)

        // 2. Strict Pareto improvement -> WINNER, allowAutoMerge == false
        val winner = gate.evaluateCandidate(
            candidateId = "cand-good",
            repo = "Suarez1907/coder",
            branchName = "evo/good-mutation",
            title = "Winning candidate",
            suite = suite,
            baselineMetrics = baseline,
        ) { _, sc ->
            GoldenEvalSuite.ScenarioOutcome(sc.id, passed = true, costUsd = 0.082, turns = 1)
        }
        assertEquals(ParetoEvolutionGate.Verdict.WINNER, winner.verdict)
        assertFalse(winner.allowAutoMerge)
        assertTrue(winner.formatEvidenceLine(1).startsWith("Evrim Adayı #1 — Pass@1: %78 → %100"))
        assertEquals(2, cleanedIds.size)
    }

    @Test
    fun `trajectoryGuidedOptimizer, toolAndSkillSynthesizer, researchToEvolutionBridge and briefing work end-to-end`() = runBlocking {
        val dir = Files.createTempDirectory("compounding-e2e").toFile()
        val suite = GoldenEvalSuite(File(dir, "golden.json"))
        val gate = ParetoEvolutionGate(File(dir, "pareto.json"))
        val ruleStore = ScopedRuleStore(File(dir, "rules.json"))

        val trajectories = listOf(
            DeterministicTrajectoryRecorder.TrajectoryEntry("1", "Suarez1907/coder", listOf("free"), 25, false, true, false, 0.30, errorSignature = "wildcard_import_lint"),
            DeterministicTrajectoryRecorder.TrajectoryEntry("2", "Suarez1907/coder", listOf("free"), 28, false, false, false, 0.12, errorSignature = "wildcard_import_lint"),
            DeterministicTrajectoryRecorder.TrajectoryEntry("3", "Suarez1907/coder", listOf("free"), 30, false, false, false, 0.11, errorSignature = "wildcard_import_lint"),
        )

        // 1. TrajectoryGuidedOptimizer proposes and applies Pareto-verified threshold & compressor changes
        val opt = TrajectoryGuidedOptimizer.optimizeWithGate(
            repo = "Suarez1907/coder",
            trajectories = trajectories,
            suite = suite,
            gate = gate,
            scopedRuleStore = ruleStore,
        )
        // Gerçek değerlendirici yoksa formül "kazananı" canlıya uygulanmaz; yalnızca SİMÜLASYON diye kaydedilir.
        assertTrue(opt.winners.isEmpty())
        assertTrue(opt.appliedSummary.isNotEmpty())
        assertTrue(opt.appliedSummary.all { it.startsWith("SİMÜLASYON") })
        assertEquals(ConfidenceGatedRouter.DEFAULT_FAST_CHEAP_MAX, ConfidenceGatedRouter.activeThresholds.fastCheapMax)

        // Ölçülmüş değerlendirici verildiğinde kazanan gerçekten uygulanır.
        val measured = TrajectoryGuidedOptimizer.optimizeWithGate(
            repo = "Suarez1907/coder",
            trajectories = trajectories,
            suite = suite,
            gate = ParetoEvolutionGate(File(dir, "pareto-measured.json")),
            scopedRuleStore = ruleStore,
            evaluator = { _, sc -> GoldenEvalSuite.ScenarioOutcome(sc.id, passed = true, costUsd = 0.01, turns = 1) },
        )
        assertTrue(measured.winners.isNotEmpty())
        assertTrue(measured.appliedSummary.none { it.startsWith("SİMÜLASYON") })
        assertTrue(ConfidenceGatedRouter.activeThresholds.fastCheapMax < ConfidenceGatedRouter.DEFAULT_FAST_CHEAP_MAX)
        assertTrue(SmartToolOutputCompressor.activeLineThreshold < SmartToolOutputCompressor.LINE_THRESHOLD)

        // 2. ToolAndSkillSynthesizer detects 3x error, synthesizes rule + draft skill, tests on GoldenEvalSuite, wires to PreFlight
        val skillsRepo = SkillRepository(File(dir, "skills"), { null }, { _, _ -> null })
        val synth = ToolAndSkillSynthesizer(File(dir, "synth_rules.json"))
        val synthResult = synth.synthesizeFromHistory(trajectories, emptyList(), suite, skillsRepo)
        assertEquals(1, synthResult.synthesizedRules.size)
        assertEquals(1, synthResult.synthesizedSkills.size)
        assertFalse(synthResult.synthesizedSkills.first().enabled) // draft only
        val findings = PreFlightValidator.check("Foo.kt", "package a", "package a\nimport java.util.*")
        assertTrue(findings.any { it.rule.startsWith("synth-rule-") })

        // 3. ResearchToEvolutionBridge queues proposal from ResearcherBot and evaluates via ParetoEvolutionGate
        val bridge = ResearchToEvolutionBridge(File(dir, "proposals.json"))
        val report = ResearchReport(
            title = "qwen/qwen-3-coder:free ile %30 maliyet düşüşü",
            query = "ucuz kodlama modeli ve harness tekniği",
            summary = "Yeni ücretsiz model ve Pareto eval tekniği doğrulandı.",
            findingsMarkdown = "Model: qwen/qwen-3-coder:free",
            sourceUrls = listOf("https://openrouter.ai/models/qwen/qwen-3-coder:free"),
            confidence = "YÜKSEK",
        )
        val proposal = bridge.enqueueFromReport(report)
        assertNotNull(proposal)
        assertFalse(proposal!!.allowAutoMerge)
        val evals = bridge.evaluateQueuedProposals("Suarez1907/coder", suite, gate)
        assertEquals(1, evals.size)
        assertFalse(evals.first().allowAutoMerge)

        // 4. Morning Briefing surfaces winning evolution candidate cards with allowAutoMerge == false
        val briefing = ProactiveBriefingEngine.buildBriefing(
            missions = emptyList<BotMission>(),
            researchReports = listOf(report),
            evolutionCandidates = gate.pendingWinnerCandidates(),
        )
        assertTrue(briefing.evolutionCards.isNotEmpty())
        assertTrue(briefing.evolutionCards.all { !it.allowAutoMerge })
        assertFalse(EvolutionGuard.ALLOW_AUTO_MERGE)
    }
}
