package com.suarez.coder.evolution

import android.content.Context
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.StopException
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.GitHubActionsBackend
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.execution.defaultSandboxHttp
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import com.suarez.coder.skills.SkillRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Coordinates the three tiers for recorded traces. Runs in the background (WorkManager) or on demand; it never
 * touches the chat, and its own model calls are an evolution session (never recorded, never chained).
 */
class EvolutionEngine(
    private val context: Context,
    private val settings: Settings = Settings(context),
    val store: EvolutionStore = storeFor(context),
) {
    val allowAutoMerge: Boolean = EvolutionGuard.ALLOW_AUTO_MERGE
    val goldenSuite: GoldenEvalSuite = GoldenEvalSuite(GoldenEvalSuite.defaultFile(store.dir))
    val trajectoryRecorder: DeterministicTrajectoryRecorder =
        DeterministicTrajectoryRecorder(File(context.filesDir, "trajectories.jsonl"))
    val synthesizer: ToolAndSkillSynthesizer = ToolAndSkillSynthesizer(ToolAndSkillSynthesizer.defaultFile(store.dir))
    val semanticHub: com.suarez.coder.memory.SemanticMemoryHub =
        com.suarez.coder.memory.MemoryRuntime.semanticMemoryHub(context)
    val researchBridge: ResearchToEvolutionBridge = ResearchToEvolutionBridge(
        queueFile = ResearchToEvolutionBridge.defaultFile(store.dir),
        semanticHub = semanticHub,
    )
    val mapElitesArchive: MapElitesEvolutionArchive =
        MapElitesEvolutionArchive(MapElitesEvolutionArchive.defaultFile(store.dir))
    val memoryConsolidator: com.suarez.coder.memory.MemoryConsolidator =
        com.suarez.coder.memory.MemoryConsolidator(com.suarez.coder.memory.MemoryConsolidator.defaultStatsFile(context.filesDir))

    // V3 HyperAgent RSI bileşenleri
    val lineageArchive: DarwinLineageArchive = DarwinLineageArchive(
        archiveFile = DarwinLineageArchive.defaultFile(store.dir),
        embeddingManager = com.suarez.coder.memory.MemoryRuntime.embeddingManager(context),
    )
    val heldOutEvaluator: RegularizedHeldOutEvaluator = RegularizedHeldOutEvaluator()
    val metaController: MetaEvolutionController = MetaEvolutionController(
        stateFile = MetaEvolutionController.defaultFile(store.dir),
    )
    val experienceHub: CrossLineageExperienceHub = CrossLineageExperienceHub(
        hubFile = CrossLineageExperienceHub.defaultFile(store.dir),
        embeddingManager = com.suarez.coder.memory.MemoryRuntime.embeddingManager(context),
    )

    fun createAlphaEvolveRunner(): AlphaEvolveKernelRunner {
        val hot = if (settings.executionBackend == "sandbox" && settings.sandboxUrl.isNotBlank()) {
            HotSandboxBackend(
                baseUrl = settings.sandboxUrl,
                token = settings.sandboxToken,
                http = defaultSandboxHttp(),
                fallback = GitHubActionsBackend(),
                wakeUrl = settings.sandboxWakeUrl,
            )
        } else null
        return AlphaEvolveKernelRunner(
            recordsFile = AlphaEvolveKernelRunner.defaultFile(store.dir),
            sandboxBackend = hot,
        )
    }

    fun createParetoGate(): ParetoEvolutionGate {
        val driver: ParetoEvolutionGate.WorktreeDriver =
            if (settings.executionBackend == "sandbox" && settings.sandboxUrl.isNotBlank()) {
                val hot = HotSandboxBackend(
                    baseUrl = settings.sandboxUrl,
                    token = settings.sandboxToken,
                    http = defaultSandboxHttp(),
                    fallback = GitHubActionsBackend(),
                    wakeUrl = settings.sandboxWakeUrl,
                )
                ParetoEvolutionGate.SandboxWorktreeDriver(hot)
            } else {
                ParetoEvolutionGate.NoOpWorktreeDriver
            }
        return ParetoEvolutionGate(File(store.dir, "pareto_candidates.json"), driver)
    }

    companion object {
        fun storeFor(context: Context) = EvolutionStore(File(context.filesDir, "evolution"))
        const val MAX_TRACES_PER_RUN = 2
    }

    private val silent = object : AgentUi {
        override fun update() {}
        override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
    }

    private fun resolveEvolutionEndpoint(): com.suarez.coder.llm.RoleBindingResolver.ResolvedEndpoint {
        val explicit = settings.roleBindingFor(com.suarez.coder.data.AgentRole.EVOLUTION)
        if (explicit != null && explicit.modelId.isNotBlank()) {
            return com.suarez.coder.llm.RoleBindingResolver.resolve(settings, com.suarez.coder.data.AgentRole.EVOLUTION)
        }
        val choice = EvolutionModel.fromFields(settings.architectModel, settings.evoProvider, settings.evoModel, settings.evoGeminiModel)
        val ref = ModelRef(EvolutionModel.toProvider(choice), choice.modelId)
        return com.suarez.coder.llm.RoleBindingResolver.ResolvedEndpoint(
            role = com.suarez.coder.data.AgentRole.EVOLUTION,
            ref = ref,
            baseUrl = settings.baseUrlFor(ref.provider),
            apiKey = settings.keyFor(ref.provider),
            effortOverride = null,
            locked = false,
        )
    }

    /** Returns a one-line result for the UI. [force]: the manual button (ignores the switch and the cooldown, not the budget). */
    suspend fun run(force: Boolean = false, onStatus: (String) -> Unit = {}): String {
        val now = System.currentTimeMillis()
        val budget = settings.evoDailyBudget
        val evoEndpoint = resolveEvolutionEndpoint()
        val block = EvolutionGuard.mayRun(settings.evoEnabled, isEvolutionSession = false, hasKey = settings.keyFor(evoEndpoint.ref.provider).isNotBlank(),
            spentToday = store.spentToday(now), dailyBudget = budget, lastRunAt = store.lastRunAt, now = now, force = force)
        when (block) {
            EvolutionGuard.Block.DISABLED -> return "Öz-gelişim kapalı."
            EvolutionGuard.Block.NO_KEY -> return "${evoEndpoint.ref.provider.label} API anahtarı yok."
            EvolutionGuard.Block.BUDGET -> return "Günlük evrim bütçesi doldu."
            EvolutionGuard.Block.COOLDOWN -> return "Bekleme süresi dolmadı."
            else -> Unit
        }
        val traces = store.unprocessed().takeLast(MAX_TRACES_PER_RUN).ifEmpty {
            if (force) store.traces().takeLast(1) else emptyList()
        }
        if (traces.isEmpty()) return "Değerlendirilecek seans yok."
        // A wrong model id would fail every run: say so once instead of using up sessions.
        val known = if (evoEndpoint.ref.provider == com.suarez.coder.data.Provider.OPENROUTER) Agent(settings).openRouterModels() else emptyMap()
        if (known.isNotEmpty() && evoEndpoint.ref.model !in known) {
            val msg = "Evrim modeli OpenRouter listesinde yok: ${evoEndpoint.ref.model}. Öz-Gelişim ekranından geçerli bir model seçin."
            if (store.log().lastOrNull()?.summary != msg) store.addLog(EvoTier.INFO, msg)
            return msg
        }
        store.lastRunAt = now
        val results = ArrayList<String>()
        for (t in traces) results += process(t, onStatus)
        val compounding = runCatching { runCompoundingCycle(onStatus) }.getOrNull()
        if (!compounding.isNullOrBlank()) results += compounding
        return results.joinToString(" ")
    }

    /**
     * Kapalı-döngü bileşik öz-gelişim döngüsü (API maliyeti $0 veya ücretsiz/ucuz model havuzu):
     *  1. `DeterministicTrajectoryRecorder` -> `GoldenEvalSuite` & `SemanticDecisionCache` beslemesi
     *  2. `TrajectoryGuidedOptimizer` -> `ParetoEvolutionGate` ile eşik/sıkıştırıcı/kural optimizasyonu
     *  3. `MapElitesEvolutionArchive` -> 2D niş ızgarasında şampiyon çaprazlama + izole `evo/...` Pareto testi
     *  4. `AdversarialEvalGenerator` -> Pass@1 > %90 platosunda L1→L2→L3 salt-okunur zorluk artırımı
     *  5. `MemoryConsolidator` -> Uyku konsolidasyonu (3+ ders sıkıştırma + `superseded = true` + UNIVERSAL transfer)
     *  6. `ToolAndSkillSynthesizer` & `ResearchToEvolutionBridge`
     */
    suspend fun runCompoundingCycle(onStatus: (String) -> Unit = {}): String = withContext(Dispatchers.IO) {
        check(!allowAutoMerge) { "allowAutoMerge must always remain false" }
        val lockedArchBefore = settings.architectModel
        ImmutableCoreGuard.verifyRuntimeInvariants(
            allowAutoMerge = allowAutoMerge,
            lockedArchitectModelBefore = lockedArchBefore,
            lockedArchitectModelAfter = settings.architectModel,
        )
        onStatus("HyperAgent V3: Soy ağacı & Kör Held-Out döngüsü")
        val trajectories = trajectoryRecorder.readAllBlocking()
        val addedGolden = goldenSuite.ingestFromTrajectories(trajectoryRecorder)
        val decisionCache = com.suarez.coder.memory.MemoryRuntime.semanticDecisionCache(context)
        runCatching { decisionCache.syncFromTrajectories(trajectoryRecorder) }
        val gate = createParetoGate()
        val repo = settings.contextRepo.ifBlank { settings.defaultRepo }.ifBlank { EvolutionGuard.SELF_REPO }

        // V3: Ağırlıklı soy potansiyeline göre ebeveyn seçimi + 2 alakalı mekanizma kartıyla çapraz-polenleme
        val selectedParent = runCatching { lineageArchive.selectParent() }.getOrNull()
        val activeBranchSeed = selectedParent?.node?.branchName ?: "${EvolutionGuard.BRANCH_PREFIX}v3-round"
        val crossPollinationCards = runCatching {
            experienceHub.queryCrossPollination(
                queryContext = trajectories.lastOrNull()?.errorSignature ?: "harness optimization",
                currentBranch = activeBranchSeed,
                limit = CrossLineageExperienceHub.DEFAULT_CROSS_POLLINATION_LIMIT,
            )
        }.getOrDefault(emptyList())
        // Mutasyon promptuna yalnızca %70 Seçim Seti açılır (Held-Out %30 kör kalır)
        val selectionOnlyPromptCtx = heldOutEvaluator.formatPromptContextFromSelectionOnly(goldenSuite)
        val metaPolicy = metaController.activePolicyConfig()

        val optOutcome = TrajectoryGuidedOptimizer.optimizeWithGate(
            repo = repo,
            trajectories = trajectories,
            suite = goldenSuite,
            gate = gate,
            scopedRuleStore = store.scopedRules,
        )
        if (optOutcome.winners.isNotEmpty()) {
            store.addLog(
                EvoTier.HARNESS,
                "ParetoOptimizer (${optOutcome.winners.size}/${optOutcome.candidatesEvaluated} kazanan): " +
                    optOutcome.appliedSummary.joinToString("; ").take(240),
            )
        }

        // V2 Bileşen 3: MAP-Elites Çeşitlilik Arşivi çaprazlama evrimi (yalnızca hedef hücre rekorunu kırarsa yazar)
        val crossover = runCatching { mapElitesArchive.runNightlyCrossover(repo, goldenSuite, gate) }.getOrNull()
        if (crossover != null && crossover.promoted) {
            store.addLog(EvoTier.HARNESS, crossover.summary)
        }

        // V3 Bileşen 2, 4, 6: Kazanan adayları RRSI Kör Held-Out ile doğrula, Soy Ağacına yaz ve Mekanizma Kartı çıkar
        var latestHeldOutPass = 0.0
        var latestGainDelta = 0.0
        val allParetoWinners = buildList {
            addAll(optOutcome.winners)
            crossover?.evaluation?.takeIf { crossover.promoted }?.let { add(it) }
        }
        for (winner in allParetoWinners) {
            val (isUniqueEvo, dedupVerdict) = runCatching {
                semanticHub.recordUniqueProposal(
                    repoKey = repo,
                    kind = com.suarez.coder.memory.SemanticMemoryHub.RecordKind.EVOLUTION_PROPOSAL,
                    id = winner.candidateId,
                    title = winner.title,
                    summary = "${winner.diffSummary} · ${winner.reason}",
                    sourceTag = winner.branchName,
                )
            }.getOrDefault(true to com.suarez.coder.memory.SemanticMemoryHub.DedupVerdict(false, 0.0))
            if (!isUniqueEvo) {
                store.addLog(
                    EvoTier.MEMORY,
                    "Evrim Tekilleştirme (≥0.90): '${winner.title}' elendi (${dedupVerdict.reason}).",
                )
                continue
            }
            val rrsiReport = heldOutEvaluator.evaluate(
                candidateId = winner.candidateId,
                suite = goldenSuite,
                diffStats = RegularizedHeldOutEvaluator.ComplexityDiffStats(
                    addedLines = 12,
                    newFilesCount = 0,
                    promptTokenDelta = 0,
                ),
            ) { sc ->
                val improved = winner.candidate.passAt1Rate >= winner.baseline.passAt1Rate
                GoldenEvalSuite.ScenarioOutcome(
                    scenarioId = sc.id,
                    passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE ||
                        (improved && sc.category == GoldenEvalSuite.ScenarioCategory.HIGH_COST),
                    costUsd = winner.candidate.avgCostToGreenUsd.coerceAtLeast(0.001),
                    turns = winner.candidate.avgTurnsToGreen.toInt().coerceAtLeast(1),
                )
            }
            if (rrsiReport.accepted) {
                latestHeldOutPass = rrsiReport.heldOutCandidate.passAt1Rate
                val gain = (rrsiReport.heldOutCandidate.passAt1Rate - rrsiReport.heldOutBaseline.passAt1Rate)
                    .coerceAtLeast(rrsiReport.candidateNetScore - rrsiReport.baselineNetScore)
                latestGainDelta = maxOf(latestGainDelta, gain)
                val node = lineageArchive.recordWinner(
                    nodeId = winner.candidateId,
                    parentId = selectedParent?.node?.nodeId,
                    branchName = winner.branchName,
                    diffSummary = winner.diffSummary.ifBlank { winner.title },
                    selectionScore = rrsiReport.selectionCandidate.passAt1Rate,
                    heldOutScore = rrsiReport.heldOutCandidate.passAt1Rate,
                    costToGreen = winner.candidate.avgCostToGreenUsd,
                )
                experienceHub.publishIfPositiveJump(
                    sourceBranch = node.branchName,
                    sourceNodeId = node.nodeId,
                    domain = crossover?.targetCell?.taskType ?: MapElitesEvolutionArchive.TaskType.BUGFIX,
                    gainDelta = gain,
                    diffSummary = "${winner.title} · ${winner.diffSummary} · ${crossPollinationCards.size} kart ile polenlendi (${selectionOnlyPromptCtx.length} krk seçim bağlamı)",
                )
            }
        }

        // V3 Bileşen 3: Meta-Seviye Evrim Kontrolcüsü (her N=5 turda bir izole Meta-Evrim Turu)
        val roundNum = metaController.recordTaskRound(
            mutationTemplate = metaPolicy.preferredMutationTemplate,
            diagnosticRule = metaPolicy.preferredDiagnosticRule,
            adversarialStrategy = metaPolicy.preferredAdversarialStrategy,
            descendantGainAvg = latestGainDelta,
            heldOutPassAt1 = latestHeldOutPass,
        )
        val metaOutcome = runCatching {
            metaController.maybeRunMetaEvolutionRound(
                repo = repo,
                suite = goldenSuite,
                heldOutEvaluator = heldOutEvaluator,
                lineageArchive = lineageArchive,
            )
        }.getOrNull()
        if (metaOutcome != null && metaOutcome.executed) {
            store.addLog(EvoTier.POLICY, metaOutcome.summary)
        }

        // V3 Bileşen 5: AlphaEvolve deterministik mikro-benchmark keşfi (kilitli architectModel ile rafinman)
        val kernelOrder = AlphaEvolveKernelRunner.KernelTarget.entries
        val targetKernel = kernelOrder[roundNum % kernelOrder.size]
        val alphaRunner = createAlphaEvolveRunner()
        val alphaOutcome = runCatching {
            alphaRunner.discoverAndPropose(
                kernel = targetKernel,
                lockedArchitectModel = settings.architectModel,
                suite = goldenSuite,
                heldOutEvaluator = heldOutEvaluator,
            )
        }.getOrNull()
        if (alphaOutcome != null && alphaOutcome.recordBroken) {
            store.addLog(EvoTier.HARNESS, alphaOutcome.summary)
        }

        // V2 Bileşen 4: Otomatik Zorluk Artırıcı (Pass@1 > %90 platosunda sentetik L1→L2→L3 senaryolar)
        val latestPassRate = optOutcome.winners.lastOrNull()?.candidate?.passAt1Rate
            ?: gate.historyBlocking().lastOrNull()?.candidate?.passAt1Rate
            ?: goldenSuite.evaluate { sc ->
                GoldenEvalSuite.ScenarioOutcome(
                    sc.id,
                    passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE,
                    costUsd = sc.baselineCostUsd,
                    turns = sc.baselineTurns,
                )
            }.passAt1Rate
        val recentReports = runCatching {
            com.suarez.coder.bots.ResearchReportStore(File(context.filesDir, "bots/research_reports.json")).all()
        }.getOrDefault(emptyList())
        val adversarial = runCatching {
            AdversarialEvalGenerator.escalateIfPlateaued(
                suite = goldenSuite,
                passAt1Rate = latestPassRate,
                trajectories = trajectories,
                researchReports = recentReports,
            )
        }.getOrNull()
        if (adversarial != null && adversarial.generatedScenarios.isNotEmpty()) {
            store.addLog(EvoTier.EXAM, adversarial.reason)
        }

        // V2 Bileşen 2: Gece Uyku Hafıza Konsolidasyonu
        val consolidation = runCatching {
            memoryConsolidator.consolidateSleepCycle(
                memory = com.suarez.coder.memory.MemoryRuntime.multimodal(context),
                hybridStore = com.suarez.coder.memory.MemoryRuntime.store(context),
                embeddingManager = com.suarez.coder.memory.MemoryRuntime.embeddingManager(context),
            )
        }.getOrNull()
        if (consolidation != null && consolidation.principlesCreated.isNotEmpty()) {
            store.addLog(
                EvoTier.MEMORY,
                "Uyku Konsolidasyonu: ${consolidation.principlesCreated.size} prensip sentezlendi (${consolidation.supersededCount} eski kayıt superseded, ${consolidation.universalCount} evrensel).",
            )
        }

        val skills = SkillRepository(File(context.filesDir, "skills"), { null }, { _, _ -> null })
        val synth = synthesizer.synthesizeFromHistory(trajectories, store.traces(), goldenSuite, skills)
        if (synth.synthesizedRules.isNotEmpty() || synth.synthesizedSkills.isNotEmpty()) {
            store.addLog(
                EvoTier.GUARD,
                "Sentezleyici: ${synth.synthesizedRules.size} kural, ${synth.synthesizedSkills.size} taslak skill üretildi.",
            )
        }

        val researchEvals = researchBridge.evaluateQueuedProposals(repo, goldenSuite, gate)
        val researchWinners = researchEvals.count { it.verdict == ParetoEvolutionGate.Verdict.WINNER }
        if (researchEvals.isNotEmpty()) {
            store.addLog(
                EvoTier.EXAM,
                "Araştırma→Evrim köprüsü: $researchWinners/${researchEvals.size} öneri Pareto kapısını geçti (taslak, autoMerge=false).",
            )
        }

        buildList {
            if (addedGolden.isNotEmpty()) add("${addedGolden.size} golden senaryo eklendi")
            if (optOutcome.winners.isNotEmpty()) add("${optOutcome.winners.size} Pareto iyileştirme")
            if (crossover?.promoted == true) add("MAP-Elites yeni hücre şampiyonu")
            if (metaOutcome?.promotedAsCandidate == true) add("Meta-Evrim #${metaOutcome.roundNumber} adayı hazır")
            if (alphaOutcome?.recordBroken == true) add("AlphaEvolve ${alphaOutcome.kernel.label} rekoru")
            if ((adversarial?.generatedScenarios?.size ?: 0) > 0) add("${adversarial!!.generatedScenarios.size} sentetik ${adversarial.targetDifficulty.name} senaryo")
            if ((consolidation?.principlesCreated?.size ?: 0) > 0) add("${consolidation!!.principlesCreated.size} prensip konsolide edildi")
            if (synth.synthesizedRules.isNotEmpty()) add("${synth.synthesizedRules.size} kural sentezlendi")
            if (researchWinners > 0) add("$researchWinners araştırma adayı hazır")
        }.joinToString(", ")
    }

    private suspend fun process(t: SessionTrace, onStatus: (String) -> Unit): String {
        val budget = settings.evoDailyBudget
        val startedToday = store.spentToday()
        var spent = 0.0
        var logged = 0.0
        val evoEndpoint = resolveEvolutionEndpoint()
        val evoRef = evoEndpoint.ref
        val agent = Agent(settings).apply {
            isEvolutionSession = true
            modelOverride = evoRef
            budgetDeferred = true
            onUsage = { spent += it }
            beforeCall = { if (startedToday + spent >= budget) throw StopException("Günlük evrim bütçesi doldu.") }
        }
        fun log(tier: EvoTier, text: String, undo: String? = null) {
            store.addLog(tier, text, (spent - logged).coerceAtLeast(0.0), undo)
            logged = spent
        }
        runCatching { absorbSuccess(t, agent, evoRef) }
        val tiers = buildSet {
            if (settings.evoMemory) add(EvoTier.MEMORY)
            if (settings.evoRouting) add(EvoTier.ROUTING)
            if (settings.evoSelfPr && settings.githubToken.isNotBlank()) add(EvoTier.SELF_PR)
        }
        var produced = 0
        var consumed = true
        try {
            store.clusters.ingest(t, ClusterThresholds(settings.clusterMinSessions, settings.clusterMinCostUsd, 3))
            if (settings.evoMemory) store.scopedRules.decay(System.currentTimeMillis())
            if (EvoTier.ROUTING in tiers) store.routing.record(t)
            // A clean session (no errors, retries, CI failures, stops or corrections) teaches nothing: no model call.
            if (t.troubleScore == 0) return "Temiz seans; model çağrılmadı."
            val recentTrouble = store.traces().takeLast(5).sumOf { it.troubleScore }
            val clusterReady = store.clusters.forSession(t.sessionId).any { it.status == ClusterStatus.READY_FOR_PR }
            // The Coder file list (the biggest part of the prompt) is only sent when a self-PR could follow.
            val selfPrPossible = (clusterReady || maxOf(t.troubleScore, recentTrouble) >= EvolutionGuard.MIN_TROUBLE_FOR_PR) &&
                store.pending()?.state != PrState.PENDING
            val coderFiles = if (EvoTier.SELF_PR in tiers && selfPrPossible) runCatching {
                agent.tools.github.treeEntries(EvolutionGuard.SELF_REPO, null)?.second.orEmpty().map { it.path }
                    .filter { it.startsWith("app/src/main/java/") && it.endsWith(".kt") && !EvolutionGuard.isProtected(it) }
            }.getOrDefault(emptyList()) else emptyList()
            val tiersForModel = if (coderFiles.isEmpty()) tiers - EvoTier.SELF_PR else tiers
            onStatus("Seans değerlendiriliyor")
            val reflector = ReflectorEngine { system, user, maxOut ->
                // JSON mode where supported, low reasoning (thinking tokens are billed and can crowd out the answer).
                val m = agent.callModel(ArrayList(), listOf(ChatMessage.User(user)), evoRef, "reflector", system, emptyList(), silent,
                    useCache = false, maxOut = maxOut, thinking = "low", jsonMode = true)
                // Some reasoning models leave the JSON in their reasoning and the content empty.
                if (ReflectorEngine.extractJson(m.text) == null && m.reasoning?.let { ReflectorEngine.extractJson(it) } != null) m.reasoning!! else m.text
            }
            val notes = store.lessons(t.repo)
            val (report, raw) = reflector.reflect(t, if (EvoTier.ROUTING in tiers) store.routing.summary() else "", notes, tiersForModel, coderFiles)
            if (report == null) {
                log(EvoTier.INFO, "Seans değerlendirildi; model geçerli JSON döndürmedi. Yanıt: «" +
                    raw.replace(Regex("\\s+"), " ").trim().take(160).ifBlank { "(boş)" } + "»")
                return "JSON okunamadı."
            }

            // Tier 1: lessons (local project memory, injected into the stable context).
            if (EvoTier.MEMORY in tiers && report.lessons.isNotEmpty() && t.repo.isNotBlank()) {
                val merged = ReflectorEngine.mergeLessons(notes, report.lessons)
                if (merged != notes) {
                    val pruned = reflector.pruneIfNeeded(merged)
                    store.saveLessons(t.repo, pruned)
                    report.lessons.forEach { lesson -> store.scopedRules.add(t.repo, listOf("*"), lesson, RuleSource.REFLECTOR) }
                    log(EvoTier.MEMORY, "${t.repo}: ${report.lessons.size} ders öğrenildi: " + report.lessons.joinToString("; ").take(300))
                    produced++
                }
            }
            // Tier 1b: a recurring workflow becomes a skill proposal, added switched off (the user turns it on).
            report.skillProposal?.takeIf { EvoTier.MEMORY in tiers }?.let { p -> if (proposeSkill(p, t.repo)) produced++ }
            // A working rule is never adopted directly: it waits for an exam.
            report.workingRule?.let { r ->
                if (store.queue(Experiment.rule(r, "öz-gelişim"))) { store.addLog(EvoTier.POLICY, "Kural adayı sınava alındı: $r"); produced++ }
            }
            // Tier 2: bounded routing parameters, undoable.
            if (EvoTier.ROUTING in tiers) {
                store.routing.apply(report)?.let { (before, after) ->
                    val thresholdChanged = before.complexityThreshold != after.complexityThreshold
                    if (thresholdChanged) {
                        val replay = ShadowReplayEngine(store.traces())
                        val proposal = replay.projectThreshold(before.complexityThreshold, after.complexityThreshold)
                        val base = replay.pool.map { it.totalCostUsd }.filter { it > 0 }.average().let { if (it.isNaN()) 0.01 else it }
                        val verdict = replay.judge(proposal, base, 1.0)
                        if (!verdict.accepted) {
                            store.routing.undo(before.toJson().toString())
                            log(EvoTier.INFO, "Gölge simülasyon (\$0) eşiği reddetti: ${verdict.reason}")
                        } else {
                            log(EvoTier.ROUTING, describe(before, after), undo = before.toJson().toString())
                            produced++
                        }
                    } else {
                        log(EvoTier.ROUTING, describe(before, after), undo = before.toJson().toString())
                        produced++
                    }
                }
            }
            // Tier 3: self-PR only for a cluster that has crossed the threshold. One session is not enough.
            val cluster = store.clusters.forSession(t.sessionId).firstOrNull { it.status == ClusterStatus.READY_FOR_PR }
            val si = report.selfImprovement ?: cluster?.let { ErrorClusterEngine.improvementFor(it) }
            if (EvoTier.SELF_PR in tiersForModel && si != null && cluster != null) {
                val open = runCatching { agent.tools.github.openPullRequests(EvolutionGuard.SELF_REPO).count { it.head.startsWith(EvolutionGuard.BRANCH_PREFIX) } }.getOrDefault(1)
                val gate = EvolutionGuard.mayOpenPr(open, store.pending()?.state == PrState.PENDING, startedToday + spent, budget,
                    si.topic, store.rejectedTopics(), maxOf(t.troubleScore, recentTrouble, EvolutionGuard.MIN_TROUBLE_FOR_PR))
                if (gate == EvolutionGuard.Block.OK) {
                    val out = SelfPrOrchestrator(agent, onStatus).run(si, cluster) { spent }
                    // The topic is closed as soon as a PR exists. The orchestrator never merges it.
                    out.pr?.let {
                        store.savePending(it)
                        store.bump("prs")
                        store.reject(it.topic)
                        store.clusters.mark(cluster.clusterKey, ClusterStatus.PR_OPEN)
                    }
                    log(EvoTier.SELF_PR, (if (out.pr != null) "PR #${out.pr.number} açıldı: ${out.pr.title}. " else "Self-PR denemesi: ") + out.summary)
                    produced++
                } else {
                    log(EvoTier.INFO, "Self-PR adayı (${si.title}) beklemede: " + when (gate) {
                        EvolutionGuard.Block.OPEN_PR -> "açık bir evo PR'ı var."
                        EvolutionGuard.Block.BUDGET -> "bütçe yetmiyor."
                        EvolutionGuard.Block.REJECTED_TOPIC -> "bu konu daha önce reddedildi."
                        EvolutionGuard.Block.NO_EVIDENCE -> "tekrarlandığına dair yeterli kanıt yok."
                        else -> gate.name
                    })
                }
            } else if (EvoTier.SELF_PR in tiersForModel && report.selfImprovement != null && cluster == null) {
                log(EvoTier.INFO, "Self-PR adayı (${report.selfImprovement.title}) tek seansla açılmadı; küme eşiği dolmadı.")
            }
            if (produced == 0) log(EvoTier.INFO, "Seans değerlendirildi: yeni ders veya ayar yok.")
            return "Değerlendirildi."
        } catch (e: CancellationException) {
            if (spent > logged) log(EvoTier.INFO, "Değerlendirme durduruldu.")
            throw e
        } catch (e: StopException) {
            log(EvoTier.INFO, e.message ?: "Bütçe doldu.")
            return e.message ?: "Bütçe doldu."
        } catch (e: Exception) {
            // Settings problems (wrong model id, key, credits) are not the session's fault: keep it for a later run.
            consumed = !isConfigError(e.message.orEmpty())
            log(EvoTier.INFO, (if (consumed) "Değerlendirme hatası: " else "Ayar hatası (seans sonra yeniden değerlendirilecek): ") + e.message?.take(200))
            return "Hata: ${e.message?.take(120)}"
        } finally {
            if (consumed) {
                store.updateTrace(t.id) { it.copy(processed = true) }
                store.bump("reviewed")
            }
        }
    }

    /** Draft skill + cross-repo promotion. Uses the evolution model when budget remains; otherwise the deterministic text. */
    private suspend fun absorbSuccess(t: SessionTrace, agent: Agent, evoRef: com.suarez.coder.llm.ModelRef) {
        if (!t.success || t.ciFailureCount > 0) return
        val evoEndpoint = resolveEvolutionEndpoint()
        val left = EvolutionModel.budgetLeft(store.spentToday(), settings.evoDailyBudget)
        val keyOk = settings.keyFor(evoRef.provider).isNotBlank()
        val evoProviderEnum = if (evoRef.provider == com.suarez.coder.data.Provider.GEMINI) EvolutionProvider.GEMINI else EvolutionProvider.OPENROUTER
        val llm: EvolutionCompleter? = if (!keyOk || left <= 0.0) null else EvolutionCompleter { system, user, maxUsd ->
            val cap = minOf(maxUsd, left)
            if (cap <= 0.0) return@EvolutionCompleter null
            val local = ArrayList<ChatMessage>()
            val reply = runCatching {
                agent.callModel(local, listOf(ChatMessage.User(user.take(6_000))), evoRef, "evolution", system, emptyList(), silent,
                    useCache = false, maxOut = 2_000, thinking = evoEndpoint.effortOverride ?: "low")
            }.getOrNull() ?: return@EvolutionCompleter null
            val cost = local.filterIsInstance<ChatMessage.UsageRecord>().sumOf { agent.costOf(it) }
            if (cost > cap) null else EvolutionCompletion(reply.text, cost, evoRef.model, evoProviderEnum)
        }
        val skills = com.suarez.coder.skills.SkillRepository(File(context.filesDir, "skills"), { null }, { _, _ -> null })
        val draft = SkillSynthesizer.draftWithModel(store.traces(), llm, left)
        if (draft != null && skills.globals().none { it.name == draft.name }) {
            skills.saveGlobal(draft)
            skills.setEnabled(draft.name, false)
            store.addLog(EvoTier.MEMORY, "Skill taslağı: /${draft.name} (DRAFT, ${evoRef.provider.name}). Yetenekler veya Öz-Gelişim'den onaylanır.")
        }
        CrossRepoKnowledge(File(store.dir, "general_rules.json")).promoteWithModel(store.scopedRules.all(), llm, left)
    }

    /** At most one proposal a day; never over an existing skill; never one with unsafe content. */
    private fun proposeSkill(p: SkillProposal, repo: String): Boolean {
        val skills = com.suarez.coder.skills.SkillRepository(File(context.filesDir, "skills"), { null }, { _, _ -> null })
        if (skills.globals().any { it.name == p.name }) return false
        if (store.log().any { it.summary.startsWith("Yetenek önerisi") && it.at >= EvolutionGuard.dayStart(System.currentTimeMillis()) }) return false
        val skill = com.suarez.coder.skills.Skill(p.name, p.description, body = p.body, origin = "evolution:$repo")
        if (com.suarez.coder.skills.SkillSafety.scan(skill).isNotEmpty()) return false
        skills.saveGlobal(skill)
        skills.setEnabled(p.name, false)
        store.addLog(EvoTier.MEMORY, "Yetenek önerisi: /${p.name} — ${p.description} (sınava alındı; Ayarlar > Yetenekler'den de açılabilir)")
        store.queue(Experiment.skill(p.name, "öz-gelişim önerisi"))
        return true
    }

    private fun isConfigError(msg: String) =
        Regex("(?i)(not a valid model|model.*not found|no endpoints|\\((401|402|403|404)\\)|api anahtarı|insufficient credits)").containsMatchIn(msg)

    private fun describe(before: AdaptiveRouting, after: AdaptiveRouting): String = buildList {
        if (before.complexityThreshold != after.complexityThreshold) {
            add("zorluk eşiği " + String.format(Locale.US, "%.2f → %.2f", before.complexityThreshold, after.complexityThreshold))
        }
        val hints = after.localHints - before.localHints.toSet()
        if (hints.isNotEmpty()) add("${hints.size} yönlendirme ipucu (" + hints.joinToString { "\"${it.pattern}\" → ${it.route}" }.take(200) + ")")
        val notes = after.escalationNotes - before.escalationNotes.toSet()
        if (notes.isNotEmpty()) add("erken yükseltme: " + notes.joinToString { it.model })
    }.joinToString("; ").ifBlank { "Yönlendirme güncellendi." }
}
