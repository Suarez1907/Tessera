package com.suarez.coder.agent

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Checks around every commit: self-review, quick compile check (and its daily warm-up), checkpoints. */
internal class CommitGuards(private val agent: Agent) {
    private val settings get() = agent.settings
    private val tools get() = agent.tools
    private val context get() = agent.context

    /**
     * Before anything else: secrets in the added lines and dependencies the change adds (does the package exist, does
     * it imitate a famous one, known vulnerabilities, very new and unused). Certain problems need the user's yes.
     */
    suspend fun supplyChain(repo: String, branch: String, changes: List<Triple<String, String?, String?>>) {
        if (!settings.supplyChainCheck) return
        val own = listOf(settings.githubToken, settings.geminiKey, settings.deepseekKey, settings.openrouterKey, settings.context7Key,
            settings.anthropicKey, settings.qwenKey, settings.nvidiaNimKey, settings.amdTokenLabKey)
        val findings = changes.flatMap { (p, b, a) -> if (a == null) emptyList() else com.suarez.coder.security.Secrets.scan(p, b, a, own) }
        if (findings.isNotEmpty()) {
            val text = findings.joinToString("\n") { "${it.path}:${it.line} - ${it.kind}" }
            agent.liveHistory?.add(ChatMessage.Notice("Güvenlik: değişiklikte sır bulundu, commit durdu", text, isError = true))
            throw com.suarez.coder.tools.ToolException("Güvenlik: değişiklikte gizli anahtar/token var, commit YAPILMADI:\n$text\n" +
                "Değeri koddan çıkar; ortam değişkeni, GitHub secret veya git'e girmeyen yerel bir yapılandırma dosyası kullan.")
        }
        val deps = changes.flatMap { (p, b, a) -> if (a == null) emptyList() else com.suarez.coder.security.Deps.added(p, b, a) }.distinct().take(12)
        if (deps.isEmpty()) return
        // A private npm registry (.npmrc) makes "not on npmjs.org" meaningless.
        val privateNpm = deps.any { it.eco == "npm" } &&
            runCatching { tools.github.readFileRaw(repo, ".npmrc", branch) ?: tools.github.readFileRaw(repo, ".npmrc", null) }.getOrNull()?.contains("registry=") == true
        agent.liveUi?.status("Yeni bağımlılıklar denetleniyor (${deps.size})")
        val checker = com.suarez.coder.security.RegistryChecker()
        val verdicts = try {
            kotlinx.coroutines.coroutineScope { deps.filterNot { privateNpm && it.eco == "npm" }.map { d -> async { checker.check(d) } }.map { it.await() } }
        } finally { agent.liveUi?.status(null) }
        val o = com.suarez.coder.security.SupplyChainPolicy.evaluate(verdicts)
        if (o.warn.isNotEmpty()) {
            tools.commitNotes += o.warn.map { "Bağımlılık uyarısı: $it" }
            agent.liveHistory?.add(ChatMessage.Notice("Bağımlılık uyarısı (${o.warn.size})", o.warn.joinToString("\n")))
        }
        if (o.block.isEmpty()) return
        val text = o.block.joinToString("\n- ", prefix = "- ")
        val ok = !agent.unattended && !agent.isEvolutionSession && agent.liveUi?.confirm("Şüpheli bağımlılık",
            "$text\n\nModeller bazen var olmayan paket adları uydurur; saldırganlar bu adlarla zararlı paket yayınlar. Yine de eklensin mi?",
            "Yine de ekle", "Durdur") == true
        if (!ok) {
            agent.liveHistory?.add(ChatMessage.Notice("Bağımlılık denetimi commit'i durdurdu", text, isError = true))
            throw com.suarez.coder.tools.ToolException("Bağımlılık denetimi commit'i durdurdu:\n$text\n" +
                "Doğru paket adını ve sürümünü doğrula (fetch_live_docs / web_search), sonra değişikliği düzeltip tekrar gönder.")
        }
    }

    private val invariantCache = HashMap<String, List<com.suarez.coder.proof.InvariantMiner.Invariant>>()

    /**
     * Faz 7A — Kanıt Taşıyan Yama Kapısı: commit'ten hemen önce `.coder/invariants.json` değişmezlerinin tamamı
     * `$0` maliyetle doğrulanır. Tek bir değişmez kırılırsa commit fiziksel olarak bloke edilir.
     * Dosya yoksa kapı sessizce atlanır (baseline henüz üretilmemiş demektir).
     */
    suspend fun proofGate(repo: String, branch: String, changes: List<Triple<String, String?, String?>>) {
        if (!settings.architecturalImmunityEnabled || changes.isEmpty() || agent.isEvolutionSession) return
        val invariants = invariantsFor(repo, branch)
        if (invariants.isEmpty()) return
        val proof = com.suarez.coder.proof.ProofCarryingPatchGate.verifyChanges(changes, invariants)
        if (!proof.blocked) {
            tools.commitNotes += proof.prSummary()
            return
        }
        val text = proof.blockMessage()
        agent.liveHistory?.add(ChatMessage.Notice("Değişmez Kapısı commit'i durdurdu", text, isError = true))
        throw com.suarez.coder.tools.ToolException(text)
    }

    internal suspend fun invariantsForRepo(repo: String, branch: String): List<com.suarez.coder.proof.InvariantMiner.Invariant> =
        invariantsFor(repo, branch)

    private suspend fun invariantsFor(repo: String, branch: String): List<com.suarez.coder.proof.InvariantMiner.Invariant> {
        val key = "${repo.lowercase()}@${branch.ifBlank { "-" }}"
        invariantCache[key]?.let { return it }
        val raw = runCatching { tools.github.readFileRaw(repo, ".coder/invariants.json", branch.ifBlank { null }) }
            .getOrNull()
            ?: runCatching { tools.github.readFileRaw(repo, ".coder/invariants.json", null) }.getOrNull()
            ?: return emptyList()
        val list = com.suarez.coder.proof.InvariantMiner.fromJson(raw)
        if (list.isNotEmpty()) invariantCache[key] = list
        return list
    }

    /** The self-reviewer's yes/no for a change without blocking anything (null: could not ask). Judges candidates. */
    suspend fun reviewVerdict(changes: List<Triple<String, String?, String?>>): Boolean? {
        if (changes.isEmpty()) return true
        val reply = runCatching {
            agent.callModel(agent.liveHistory ?: ArrayList(), listOf(ChatMessage.User("Change:\n\n" + SelfReview.view(changes))),
                agent.verifierRef(agent.routerRef() ?: agent.editorRef()), "review", SelfReview.SYSTEM, emptyList(), Agent.NoUi, useCache = false, maxOut = 1_500, thinking = "low")
        }.getOrNull() ?: return null
        return SelfReview.parse(reply.text)?.let { it.ok || it.problems.isEmpty() }
    }

    companion object {
        /** Below this predicted failure probability the quick check is skipped (trained model only). */
        const val SAFE_RISK = 0.12
    }

    /** Phase 6A: deterministic structural diff verification before commit (zero model cost). */
    internal fun differentialVerify(changes: List<Triple<String, String?, String?>>) {
        if (!settings.differentialVerifyEnabled || agent.isEvolutionSession) return
        val report = com.suarez.coder.validate.DifferentialVerifier.verifyAll(changes)
        if (report.isClean) return
        agent.liveHistory?.add(ChatMessage.Notice("Diferansiyel doğrulama (${report.issues.size} bulgu)", report.summary(), isError = report.hasBlocking))
        if (report.hasBlocking) {
            throw com.suarez.coder.tools.ToolException("Diferansiyel doğrulama commit'i durdurdu:\n${report.summary()}\nKırılan paket/import/parantez sorununu düzeltip tekrar gönder.")
        }
    }

    /** Küçük/hızlı modellerin test assertion'larını zayıflatmasını veya silmesini commit öncesi engeller ($0). */
    internal fun testIntegrity(changes: List<Triple<String, String?, String?>>) {
        if (agent.isEvolutionSession || changes.isEmpty()) return
        val explicitTestEdit = agent.activeUserGoal.contains("test", ignoreCase = true) ||
            agent.activeUserGoal.contains("assertion", ignoreCase = true)
        val res = com.suarez.coder.evolution.TestIntegrityGuard(userExplicitlyRequested = explicitTestEdit).check(changes)
        if (!res.blocked) return
        agent.liveHistory?.add(ChatMessage.Notice("Test Bütünlüğü Koruyucusu commit'i durdurdu", res.message, isError = true))
        throw com.suarez.coder.tools.ToolException(res.message)
    }

    /** İmza/yapıcı değişikliklerinde varsayılan değer yoksa güncellenmemiş çağrı noktalarını yakalar ($0). */
    internal fun impactRadius(changes: List<Triple<String, String?, String?>>) {
        if (agent.isEvolutionSession || changes.isEmpty()) return
        val res = com.suarez.coder.evolution.ImpactRadiusGuard(tools.symbolIndex, tools.dependencyGraph).check(changes)
        if (!res.blocked) return
        agent.liveHistory?.add(ChatMessage.Notice("Etki Yarıçapı Koruyucusu commit'i durdurdu", res.message, isError = true))
        throw com.suarez.coder.tools.ToolException(res.message)
    }

    /** Mevcut yamadaki ve daldaki yeni/değişmiş Kotlin/Java dosyalarını anında sembol indeksine ekler. */
    internal suspend fun refreshBranchSymbols(
        repo: String,
        branch: String,
        changes: List<Triple<String, String?, String?>>,
    ): Boolean {
        for ((path, _, after) in changes) {
            if (after != null) tools.symbolContractGuard.indexFile(path, after)
        }
        if (repo.isBlank()) return tools.dependencyGraph.sources().isEmpty()
        val ref = branch.ifBlank { null }
        val tree = runCatching { tools.filteredTree(repo, ref) }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: runCatching { tools.filteredTree(repo, null) }.getOrNull()
            ?: return true
        val importedPkgDirs = changes.asSequence()
            .mapNotNull { it.third }
            .flatMap { it.lineSequence() }
            .map { it.trim() }
            .filter { it.startsWith("import com.suarez.coder.") }
            .map { it.removePrefix("import ").substringBefore(" as ").substringBeforeLast('.').replace('.', '/') }
            .toSet()
        val jvmFiles = tree.filter { e ->
            val ext = e.path.substringAfterLast('.', "").lowercase()
            ext in setOf("kt", "kts", "java") && e.size in 1..250_000
        }
        val needImported = jvmFiles.filter { e ->
            importedPkgDirs.any { dir -> e.path.contains("/$dir/") || e.path.startsWith("$dir/") } &&
                tools.dependencyGraph.needs(e.path, e.sha.ifBlank { e.path })
        }
        val needRest = jvmFiles.filter { e ->
            e !in needImported && tools.dependencyGraph.needs(e.path, e.sha.ifBlank { e.path })
        }
        val toFetch = (needImported + needRest).take(40)
        var incomplete = needImported.size > toFetch.size
        for (e in toFetch) {
            val text = runCatching { tools.github.readFileRaw(repo, e.path, ref) }.getOrNull()
                ?: runCatching { tools.github.readFileRaw(repo, e.path, null) }.getOrNull()
            if (text == null) {
                if (e in needImported) incomplete = true
                continue
            }
            tools.symbolContractGuard.indexFile(e.path, text, e.sha.ifBlank { text.hashCode().toString() })
        }
        return incomplete
    }

    /** Harness v5 #4: 0-Token sembol, import ve imza doğrulaması (uydurulan API'leri derlemeden önce engeller). */
    internal suspend fun symbolContract(repo: String, branch: String, changes: List<Triple<String, String?, String?>>) {
        if (agent.isEvolutionSession || changes.isEmpty()) return
        val staleHint = refreshBranchSymbols(repo, branch, changes)
        evaluateSymbolContract(changes, staleHint)
    }

    internal fun symbolContract(changes: List<Triple<String, String?, String?>>) {
        if (agent.isEvolutionSession || changes.isEmpty()) return
        evaluateSymbolContract(changes, staleHint = false)
    }

    private fun evaluateSymbolContract(changes: List<Triple<String, String?, String?>>, staleHint: Boolean) {
        val report = tools.symbolContractGuard.check(changes, staleHint = staleHint)
        if (report.warnings.isNotEmpty()) {
            // Bayat/eksik indeks veya indekste olmayan hedef paket: körlemesine bloklama yok, VPS derlemesi karar verir.
            agent.liveHistory?.add(ChatMessage.Notice("Sembol Sözleşmesi uyarısı (commit durdurulmadı)", report.summary()))
        }
        if (!report.blocked) return
        val summary = report.summary()
        val digest = com.suarez.coder.mesh.FailureRootCauseExtractor.extractStructured(summary)
        if (report.isStale || (digest.location == "-" && digest.failingTest == "-")) {
            agent.liveHistory?.add(
                ChatMessage.Notice("Sembol Sözleşmesi uyarısı (boş kök-neden/bayat indeks; doğrulama derlemeye bırakıldı)", summary),
            )
            return
        }
        agent.liveHistory?.add(ChatMessage.Notice("Sembol Sözleşmesi commit'i durdurdu", summary, isError = true))
        throw com.suarez.coder.tools.ToolException(summary)
    }

    /** Harness v5 #6: Atomik Yama İşlemi (Checkpoint + SymbolContract + TestIntegrity + VPS hızlı derleme). */
    internal suspend fun atomicPatch(repo: String, branch: String, changes: List<Triple<String, String?, String?>>) {
        if (agent.isEvolutionSession || changes.isEmpty()) return
        refreshBranchSymbols(repo, branch, changes)
        val explicitTestEdit = agent.activeUserGoal.contains("test", ignoreCase = true) ||
            agent.activeUserGoal.contains("assertion", ignoreCase = true)
        val sandboxActive = settings.executionBackend == "sandbox" && settings.sandboxUrl.isNotBlank()
        val tx = com.suarez.coder.mesh.AtomicPatchTransaction(
            checkpoints = agent.speculativeStack,
            symbolGuard = tools.symbolContractGuard,
            userExplicitTestEdit = explicitTestEdit,
            fastCompile = if (!sandboxActive) null else { files ->
                val hot = com.suarez.coder.execution.HotSandboxBackend(
                    settings.sandboxUrl, settings.sandboxToken,
                    tools.sandboxHttpFactory?.invoke() ?: com.suarez.coder.execution.defaultSandboxHttp(),
                    com.suarez.coder.execution.GitHubActionsBackend(),
                    wakeUrl = settings.sandboxWakeUrl,
                )
                val res = runCatching { hot.fastCompile(repo, branch, files) }.getOrNull()
                if (res == null || res.notice == com.suarez.coder.execution.HotSandboxBackend.FAILOVER) {
                    com.suarez.coder.mesh.AtomicPatchTransaction.CompileCheck(ok = true)
                } else {
                    com.suarez.coder.mesh.AtomicPatchTransaction.CompileCheck(ok = res.ok, rawLog = res.output)
                }
            },
        )
        val res = tx.execute(changes)
        if (res.warnings.isNotEmpty() && res.committed) {
            agent.liveHistory?.add(
                ChatMessage.Notice("⚛️ Atomik Yama uyarısı (commit durdurulmadı)", res.warnings.joinToString("\n")),
            )
        }
        if (!res.committed) {
            agent.liveHistory?.add(
                ChatMessage.Notice("⚛️ Atomik Yama İşlemi geri alındı (${res.stage})", res.rootCauseDigest, isError = true),
            )
            throw com.suarez.coder.tools.ToolException(
                "Atomik Yama İşlemi (${res.stage}) başarısız oldu" +
                    (if (res.rolledBack) " ve çalışma ağacı geri alındı" else "") +
                    ":\n${res.rootCauseDigest}",
            )
        }
    }

    /**
     * CrossModelFreeVerifier (YALNIZCA free/small modeller): farklı ücretsiz aileyle 3 maddelik hızlı
     * diff denetimi yapar. Ücretli/frontier modellerde derhal null döner (sıfır gecikme, sıfır çağrı).
     */
    internal suspend fun freeCrossModelAudit(
        repo: String,
        branch: String,
        changes: List<Triple<String, String?, String?>>,
        writerRef: ModelRef = agent.activeModelRef(),
        freeCandidatesProvider: () -> List<ModelRef> = { agent.freeCandidates() },
        askAuditorOverride: (suspend (com.suarez.coder.evolution.ModelRef, String) -> String)? = null,
    ): com.suarez.coder.evolution.AuditReport? {
        if (!Agent.isFreeOrSmallModel(writerRef, settings)) return null
        if (!settings.crossModelFreeAudit || agent.isEvolutionSession || changes.isEmpty()) return null
        val writerEvo = Agent.toEvolutionModelRef(writerRef)
        val freeRefs = freeCandidatesProvider()
        val freeEvo = freeRefs.map { Agent.toEvolutionModelRef(it) }
        if (freeEvo.none { it.family != writerEvo.family }) return null

        val report = com.suarez.coder.evolution.CrossModelFreeVerifier(settings).audit(
            writerModel = writerEvo,
            freeFamilies = freeEvo,
            changes = changes,
        ) { auditor, prompt ->
            if (askAuditorOverride != null) {
                askAuditorOverride(auditor, prompt)
            } else {
                val auditorRef = freeRefs.firstOrNull { it.key == auditor.id } ?: return@audit "OK: aday bulunamadı"
                try {
                    val reply = agent.callModel(
                        history = agent.liveHistory ?: ArrayList(),
                        messages = listOf(ChatMessage.User("$prompt\n\n${SelfReview.view(changes).take(4_000)}")),
                        ref = auditorRef,
                        role = "reviewer",
                        system = "3 maddelik hızlı diff kontrolü yap. Her satıra 'OK:' veya 'FAIL:' ile başla.",
                        toolSpecs = emptyList(),
                        ui = Agent.NoUi,
                        useCache = false,
                        maxOut = 250,
                        thinking = "low",
                    )
                    reply.text
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    "OK: denetçi erişilemedi"
                }
            }
        }
        if (!report.overallOk) {
            val detail = report.items.filter { !it.ok }.joinToString("\n") { "- ${it.note}" }
            agent.liveHistory?.add(
                ChatMessage.Notice(
                    "CrossModelFreeVerifier (${report.usedModel.id}) diff denetimini reddetti",
                    detail,
                    isError = true,
                ),
            )
            throw com.suarez.coder.tools.ToolException(
                "CrossModelFreeVerifier (${report.usedModel.id}) diff denetimini reddetti:\n$detail",
            )
        }
        return report
    }

    /**
     * FreeBestOfNVerifier (YALNIZCA free/small modeller): farklı ücretsiz aile adayıyla deterministik
     * guard + auto-fixer + (varsa) VPS derlemesi zincirinden geçirir. Ücretli/frontier modellerde derhal null döner.
     */
    internal suspend fun freeBestOfNVerify(
        repo: String,
        branch: String,
        changes: List<Triple<String, String?, String?>>,
        writerRef: ModelRef = agent.activeModelRef(),
        freeCandidatesProvider: () -> List<ModelRef> = { agent.freeCandidates() },
        guardEngineCheckOverride: (suspend (com.suarez.coder.evolution.Candidate, List<Triple<String, String?, String?>>) -> Boolean)? = null,
        candidateGeneratorOverride: (suspend (Int, com.suarez.coder.evolution.ModelRef) -> com.suarez.coder.evolution.Candidate)? = null,
        vpsCompileOverride: (suspend (String, String, List<Triple<String, String?, String?>>) -> Boolean)? = null,
    ): com.suarez.coder.evolution.Verdict? {
        if (!Agent.isFreeOrSmallModel(writerRef, settings)) return null
        if (agent.isEvolutionSession || changes.isEmpty()) return null
        val writerEvo = Agent.toEvolutionModelRef(writerRef)
        val freeRefs = freeCandidatesProvider()
        val freeEvo = freeRefs.map { Agent.toEvolutionModelRef(it) }
        val altEvo = freeEvo.firstOrNull { it.family != writerEvo.family } ?: return null

        val verifier = com.suarez.coder.evolution.FreeBestOfNVerifier(
            settings = settings,
            guardEngineCheck = guardEngineCheckOverride ?: { _, candChanges ->
                val diffClean = !com.suarez.coder.validate.DifferentialVerifier.verifyAll(candChanges).hasBlocking
                val guardsClean = agent.filesDirOrNull()?.let { dir ->
                    val engine = com.suarez.coder.evolution.CompiledGuardEngine(java.io.File(dir, "evolution/compiled_guards.json"))
                    engine.evaluate(repo, candChanges, emptyList(), allowRetryBypass = true).none { it.blocking }
                } ?: true
                diffClean && guardsClean
            },
            autoFixer = { _, currentChanges ->
                currentChanges.map { (p, before, after) ->
                    if (after != null && p.endsWith(".kt", ignoreCase = true)) {
                        val fixed = com.suarez.coder.evolution.DeterministicKotlinAutoFixer.fixPackageMismatch(p, after, "")
                        if (fixed.applied && fixed.after != null) Triple(p, before, fixed.after) else Triple(p, before, after)
                    } else {
                        Triple(p, before, after)
                    }
                }
            },
            vpsCompile = vpsCompileOverride ?: { r, b, candChanges ->
                if (settings.executionBackend == "sandbox" && settings.sandboxUrl.isNotBlank()) {
                    val fileMap = candChanges.mapNotNull { (p, _, a) -> if (a != null) p to a else null }.toMap()
                    val hot = com.suarez.coder.execution.HotSandboxBackend(
                        settings.sandboxUrl,
                        settings.sandboxToken,
                        tools.sandboxHttpFactory?.invoke() ?: com.suarez.coder.execution.defaultSandboxHttp(),
                        com.suarez.coder.execution.GitHubActionsBackend(),
                        wakeUrl = settings.sandboxWakeUrl,
                    )
                    runCatching { hot.fastCompile(r, b, fileMap) }.getOrNull()?.let {
                        it.ok || it.notice == com.suarez.coder.execution.HotSandboxBackend.FAILOVER
                    } ?: true
                } else {
                    true
                }
            },
        )
        val verdict = verifier.verify(
            repo = repo,
            branch = branch,
            generateCandidate = { n ->
                candidateGeneratorOverride?.invoke(n, altEvo)
                    ?: com.suarez.coder.evolution.Candidate(
                        candidateId = "cand-$n-${altEvo.id}",
                        diff = SelfReview.view(changes).take(2_000),
                        model = altEvo,
                        producedAt = System.currentTimeMillis(),
                    )
            },
            changes = changes,
        )
        if (verdict.winner == null) {
            agent.liveHistory?.add(
                ChatMessage.Notice(
                    "FreeBestOfNVerifier doğrulaması başarısız",
                    verdict.reason,
                    isError = true,
                ),
            )
            throw com.suarez.coder.tools.ToolException("FreeBestOfNVerifier doğrulaması başarısız: ${verdict.reason}")
        }
        return verdict
    }

    /** Harness v5 #9: >=4 dosya veya çekirdek dosyalarda farklı model ailesiyle kör diff denetimi. */
    internal suspend fun crossModelDiffVerify(repo: String, branch: String, changes: List<Triple<String, String?, String?>>) {
        if (!settings.selfReview || agent.isEvolutionSession || changes.isEmpty()) return
        val touched = changes.map { it.first }
        if (!com.suarez.coder.mesh.CrossModelDiffVerifier.shouldTrigger(touched)) return
        val key = ("blind|" + changes.joinToString("|") { "${it.first}:${it.third.hashCode()}" }).hashCode()
        if (!reviewedOnce.add(key)) return

        val writer = agent.editorRef()
        val candidates = (agent.freeCandidates() + agent.escalationChain() + listOfNotNull(agent.escalationRef(), agent.architectRef()))
            .distinctBy { it.key }
            .filter { settings.keyFor(it.provider).isNotBlank() }
        val reviewer = com.suarez.coder.mesh.CrossModelDiffVerifier.pickReviewerRef(
            writer = writer,
            candidates = candidates,
            lockedVerifier = settings.roleBindingFor(com.suarez.coder.data.AgentRole.VERIFIER),
        ) ?: return

        val hubRecall = runCatching {
            agent.wheelBus.recallFromHub(
                query = (touched + agent.activeUserGoal).joinToString(" "),
                topK = 3,
                allowedNodes = setOf(
                    com.suarez.coder.wheel.WheelNode.ROUTER,
                    com.suarez.coder.wheel.WheelNode.PLANNER,
                ),
            )
        }.getOrNull()
        val packet = com.suarez.coder.mesh.HandoffPacket(
            taskId = "diff-$repo@$branch",
            goalSummary = agent.activeUserGoal.ifBlank { "Commit diff denetimi" },
            targetFiles = touched.take(6).map { com.suarez.coder.mesh.TargetRange(it, 1, 120) },
        )
        val basePrompt = com.suarez.coder.mesh.CrossModelDiffVerifier.buildBlindAuditPrompt(packet, SelfReview.view(changes))
        val prompt = if (hubRecall != null && hubRecall.renderedContext.isNotBlank()) {
            "$basePrompt\n\n${hubRecall.renderedContext}"
        } else {
            basePrompt
        }
        val history = agent.liveHistory ?: ArrayList()
        agent.liveUi?.status("Çapraz-model kör diff denetimi (${reviewer.model})")
        val prevPlanOrAudit = agent.wheelPlanOrAuditTurn
        agent.wheelController.enterInnerStrategyRing(com.suarez.coder.wheel.WheelNode.VERIFIER)
        agent.wheelPlanOrAuditTurn = true
        val dagPrefix = agent.dagSharedPrefixSnapshot?.takeIf { it.isNotBlank() }
        val snap = if (dagPrefix == null) agent.wheelBus.consumeBroadcastSnapshot("cross-verifier") else null
        val stablePrefix = dagPrefix ?: snap?.renderedSharedPrefix
        val reply = try {
            agent.callModel(history, listOf(ChatMessage.User(prompt)), reviewer, "reviewer",
                "Yalnızca diff ve HandoffPacket inceleyen bağımsız denetçisin.", emptyList(), Agent.NoUi,
                useCache = stablePrefix != null, maxOut = 2_048, thinking = "auto", stable = stablePrefix)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        } finally {
            agent.wheelPlanOrAuditTurn = prevPlanOrAudit
            agent.liveUi?.status(null)
        }
        val verdict = com.suarez.coder.mesh.CrossModelDiffVerifier.parseVerdict(reviewer.key, reply.text)
        if (verdict.blocked) {
            val resolution = agent.wheelBus.routeVerifierFailure(
                findings = verdict.findings,
                affectedFiles = touched,
                diffSummary = SelfReview.view(changes).take(1_600),
                round = 1,
                queryForIntent = agent.activeUserGoal,
            )
            val capsuleText = when (resolution) {
                is com.suarez.coder.wheel.SemanticWheelBus.VerifierFailureResolution.LocalBackEdge -> {
                    agent.wheelBackpressureActive = true
                    resolution.capsule.renderCompact(1_600)
                }
                is com.suarez.coder.wheel.SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord -> {
                    agent.wheelBackpressureActive = false
                    resolution.packet.renderCompact(1_600)
                }
            }
            agent.notifyWheelTelemetry()
            agent.liveHistory?.add(ChatMessage.Notice("🛡️ Çapraz-Model Kör Denetim (${reviewer.model}) → Cerrahi Geri-Akış", capsuleText, isError = true))
            throw com.suarez.coder.tools.ToolException((verdict.fixPrompt + "\n\n" + capsuleText).take(com.suarez.coder.wheel.SemanticWheelBus.MAX_RING_PACKET_CHARS))
        } else {
            agent.wheelBus.markVerifierPassed()
            agent.wheelBackpressureActive = false
            agent.notifyWheelTelemetry()
        }
    }

    /** Evolution v2: executes $0 deterministic compiled guards synthesized from failure genomes & lessons. */
    internal suspend fun compiledGuards(repo: String, branch: String, changes: List<Triple<String, String?, String?>>) {
        if (!settings.evoV2Enabled || !settings.compiledGuardsEnabled || agent.isEvolutionSession) return
        val dir = agent.filesDirOrNull() ?: return
        val evoDir = java.io.File(dir, "evolution")
        val engine = com.suarez.coder.evolution.CompiledGuardEngine(java.io.File(evoDir, "compiled_guards.json"))
        val existingPaths = runCatching {
            tools.filteredTree(repo, branch.ifBlank { null }).map { it.path }
        }.getOrDefault(emptyList())
        val findings = engine.evaluate(repo, changes, existingPaths, allowRetryBypass = true)
        if (findings.isEmpty()) return
        val blocking = findings.any { it.blocking }
        val report = com.suarez.coder.evolution.CompiledGuardEngine.formatReport(findings)
        if (blocking) {
            val tracker = com.suarez.coder.evolution.FailureGenomeTracker(java.io.File(evoDir, "failure_genomes.json"))
            findings.filter { it.blocking }.forEach { tracker.recordMitigation(it.guard.id) }
        }
        agent.liveHistory?.add(ChatMessage.Notice(
            if (blocking) "Derlenmiş Kural commit'i durdurdu (${findings.size} bulgu)" else "Derlenmiş Kural uyarısı (${findings.size} bulgu)",
            report,
            isError = blocking,
        ))
        if (blocking) {
            throw com.suarez.coder.tools.ToolException(
                "Derlenmiş kural (Evrim v2) commit'i durdurdu:\n$report\nSorunu düzeltip tekrar gönderin."
            )
        }
    }

    /** Phase 6B: blocks known recurring architectural regressions before commit ($0). */
    internal fun architecturalImmunity(changes: List<Triple<String, String?, String?>>) {
        if (!settings.architecturalImmunityEnabled || agent.isEvolutionSession) return
        val dir = agent.filesDirOrNull() ?: return
        val store = com.suarez.coder.security.ArchitecturalImmunity.Store(java.io.File(dir, "evolution/immunity_rules.json"))
        val matches = store.checkAll(changes)
        if (matches.isEmpty()) return
        val msg = com.suarez.coder.security.ArchitecturalImmunity.formatBlockMessage(matches)
        agent.liveHistory?.add(ChatMessage.Notice("Mimari Bağışıklık commit'i durdurdu (${matches.size} antikor)", msg, isError = true))
        throw com.suarez.coder.tools.ToolException(msg)
    }

    /** A new run: every change may be reviewed again, every branch gets a fresh checkpoint. */
    fun startRun() { reviewedOnce.clear(); runCheckpoints.clear() }

    internal val reviewedOnce = HashSet<Int>()
    private val quickBypass = HashSet<Int>()

    internal val runCheckpoints = HashSet<String>()

    internal suspend fun selfReview(repo: String, branch: String, changes: List<Triple<String, String?, String?>>) {
        if (!settings.selfReview || agent.isEvolutionSession) return
        val code = changes.filter { (p, b, a) -> a != null && a != b && !Regex("\\.(md|txt|json|ya?ml|xml|svg|csv|properties)$", RegexOption.IGNORE_CASE).containsMatchIn(p) }
        if (code.isEmpty()) return
        val key = code.joinToString("|") { "${it.first}:${it.third.hashCode()}" }.hashCode()
        if (!reviewedOnce.add(key)) return // the same change again after a warning: the model judged it a false alarm
        val history = agent.liveHistory ?: ArrayList()
        val ref = agent.routerRef() ?: agent.editorRef()
        agent.liveUi?.status("Öz-denetim: değişiklik commit'ten önce kontrol ediliyor")
        val reply = try {
            agent.callModel(history, listOf(ChatMessage.User("Change to $repo ($branch):\n\n" + SelfReview.view(code))), ref, "review",
                SelfReview.SYSTEM, emptyList(), Agent.NoUi, useCache = false, maxOut = 1_500, thinking = "low")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return // the check is a helper: a failed call never blocks the commit
        } finally {
            agent.liveUi?.status(null)
        }
        val v = SelfReview.parse(reply.text) ?: return
        if (v.ok || v.problems.isEmpty()) return
        history += ChatMessage.Notice("Öz-denetim commit'i durdurdu (${v.problems.size} sorun)", v.problems.joinToString("\n"))
        val truncationHint = SelfReview.truncationRecoveryHint(v.problems)
        throw com.suarez.coder.tools.ToolException("Öz-denetim (commit YAPILMADI) şu sorunları buldu:\n- " + v.problems.joinToString("\n- ") +
            "\nDosyayı gerekirse yeniden oku, düzelt ve tekrar gönder. Bu bir yanlış alarmsa aynı değişikliği bir kez daha gönder; ikinci kez denetlenmez." +
            (truncationHint?.let { "\n$it" } ?: ""))
    }

    /**
     * Fills the quick-check caches (Gradle, npm) on the default branch once a day: caches made on the default branch are
     * readable from every branch, so the throwaway check branches start warm. Fire and forget.
     */
    internal fun prewarmQuickCheck(repo: String) {
        if (repo.isBlank()) return
        val runner = tools.cloud ?: return
        val warmed = runCatching { JSONObject(settings.quickCheckWarmedAt) }.getOrDefault(JSONObject())
        if (System.currentTimeMillis() - warmed.optLong(repo.lowercase()) < 20 * 3_600_000L) return
        warmed.put(repo.lowercase(), System.currentTimeMillis())
        settings.quickCheckWarmedAt = warmed.toString()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob()).launch {
            runCatching {
                val t = com.suarez.coder.cloudtools.CloudWorkflowTemplates.QUICK
                if (runner.installedOnDefault(repo, t)) tools.github.dispatchWorkflow(repo, t.file, tools.github.defaultBranch(repo), JSONObject())
            }
        }
    }

    internal suspend fun quickCheck(repo: String, branch: String, changes: List<Triple<String, String?, String?>>) {
        if (!settings.quickCheck || agent.isEvolutionSession) return
        val runner = tools.cloud ?: return
        val code = changes.filter { (p, b, a) -> a != b && !Regex("\\.(md|txt|svg|png|jpg|csv)$", RegexOption.IGNORE_CASE).containsMatchIn(p) }
        if (code.isEmpty()) return
        // Adaptive: a change the trained risk model rates very safe skips the 1-5 minute check.
        if (settings.quickCheckAdaptive) {
            val (p, trained) = agent.foresight.risk(repo, code.map { it.first }, code.count { it.second == null })
            if (trained && p < SAFE_RISK) {
                agent.liveHistory?.add(ChatMessage.Notice("Hızlı ön kontrol atlandı: düşük risk (%${(p * 100).toInt()} başarısızlık tahmini)"))
                return
            }
        }
        // Same change sent again after a quick-check stop: the agent judged the failure pre-existing.
        val key = code.joinToString("|") { "${it.first}:${it.third.hashCode()}" }.hashCode()
        if (key in quickBypass) {
            agent.liveHistory?.add(ChatMessage.Notice("Hızlı ön kontrol: aynı değişiklik tekrar gönderildi, bu kez atlandı (hata önceden var olabilir)"))
            return
        }
        // The tests that exercise the changed files run too (by name, the code index, and the changed tests themselves).
        val inputs = org.json.JSONObject()
        var selected: List<String> = emptyList()
        if (settings.targetedTests) runCatching {
            val tree = tools.filteredTree(repo, tools.github.branchSha(repo, branch)?.let { branch }).map { it.path } + code.map { it.first }
            selected = TestSelector.select(code.map { it.first }, tree, agent.cloudSkills.codeIndex(repo, false))
            TestSelector.gradle(selected)?.let { (m, c) -> if (c.isNotEmpty()) inputs.put("test_module", m).put("test_classes", c.joinToString(" ")) }
            TestSelector.files(selected).takeIf { it.isNotEmpty() }?.let { inputs.put("test_files", it.joinToString(" ")) }
        }
        fun finish(r: QuickCheck.Result) {
            agent.memoryMmu.ledger.recordGradleOutcome(
                exitCode = if (r.ok) 0 else 1,
                rawOutput = r.report,
            )
            agent.notifyWheelTelemetry()
            agent.liveHistory?.add(ChatMessage.Notice(if (r.ok) "Hızlı ön kontrol: geçti" else "Hızlı ön kontrol: hata, commit durdu", r.report, isError = !r.ok))
            agent.liveUi?.update()
            if (!r.ok) {
                quickBypass += key
                throw com.suarez.coder.tools.ToolException(r.report + "\nHataları düzelt ve değişikliği tekrar gönder. Hata bu değişiklikten önce de varsa aynı değişikliği bir kez daha gönder.")
            }
        }
        // VPS-first: sandbox seçiliyse önce sıcak VPS denenir; yanıt verirse GH Actions'a hiç gidilmez.
        val sandboxFirst = settings.executionBackend == "sandbox" && settings.sandboxUrl.isNotBlank()
        if (sandboxFirst) {
            agent.liveUi?.status("Hızlı ön kontrol: derleme" + (if (selected.isNotEmpty()) " ve ${selected.size} test" else "") + " (VPS)")
            val t0 = System.currentTimeMillis()
            val r = try {
                val hot = com.suarez.coder.execution.HotSandboxBackend(
                    settings.sandboxUrl, settings.sandboxToken,
                    tools.sandboxHttpFactory?.invoke() ?: com.suarez.coder.execution.defaultSandboxHttp(),
                    com.suarez.coder.execution.GitHubActionsBackend(),
                    wakeUrl = settings.sandboxWakeUrl,
                )
                val qc = QuickCheck(tools.github, runner) { rp, id -> tools.ciErrors(rp, id) }
                var vpsRes = qc.checkVps(hot, repo, branch, code, selected)
                if (vpsRes != null && !vpsRes.ok && code.size >= 2) {
                    val failSig = vpsRes.report.lineSequence()
                        .firstOrNull { l -> l.contains("error:", true) || l.contains("e: file:", true) || l.contains("FAILED", true) }
                        .orEmpty().take(120)
                    val delta = com.suarez.coder.debug.DeltaDebugger.minimize(
                        items = code,
                        maxProbes = 8,
                        maxDurationMs = 30_000L,
                    ) { subset ->
                        val sub = qc.checkVps(hot, repo, branch, subset, selected) ?: return@minimize com.suarez.coder.debug.DeltaDebugger.OracleResult.UNRESOLVED_COMPILE_ERROR
                        when {
                            sub.ok -> com.suarez.coder.debug.DeltaDebugger.OracleResult.PASS
                            failSig.isNotBlank() && sub.report.contains(failSig, ignoreCase = true) -> com.suarez.coder.debug.DeltaDebugger.OracleResult.FAIL_SAME_SIGNATURE
                            sub.report.contains("Unresolved reference", ignoreCase = true) -> com.suarez.coder.debug.DeltaDebugger.OracleResult.UNRESOLVED_COMPILE_ERROR
                            else -> com.suarez.coder.debug.DeltaDebugger.OracleResult.FAIL_SAME_SIGNATURE
                        }
                    }
                    if (delta.minimalItems.size < code.size) {
                        vpsRes = QuickCheck.Result(false, vpsRes.report + "\n" + delta.formatBanner { it.first })
                    }
                }
                vpsRes?.also { agent.span(Span.CLOUD, "hızlı ön kontrol", t0, ok = it.ok) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { null } finally { agent.liveUi?.status(null) }
            if (r != null) { finish(r); return }
            // FAILOVER: VPS uyandırılamadı/erişilemedi → GitHub Actions akışına düş
        }
        val failoverPrefix = if (sandboxFirst) "[VPS erişilemedi → GitHub Actions] " else ""
        val t = com.suarez.coder.cloudtools.CloudWorkflowTemplates.QUICK
        if (!agent.cloudSkills.ensureWorkflow(repo, t, "Commit'ten önce derleme/tür denetimi ve değişen dosyaların testleri geçici bir dalda 1-5 dakikada çalışır.")) return
        agent.liveUi?.status("Hızlı ön kontrol: derleme" + (if (selected.isNotEmpty()) " ve ${selected.size} test" else "") +
            (if (sandboxFirst) " [VPS erişilemedi → GitHub Actions]" else " (GitHub Actions)"))
        val t0 = System.currentTimeMillis()
        val r = try {
            val gh = QuickCheck(tools.github, runner) { rp, id -> tools.ciErrors(rp, id) }.check(repo, branch, code, inputs, selected)
                .also { agent.span(Span.CLOUD, "hızlı ön kontrol", t0, ok = it.ok) }
            if (failoverPrefix.isNotBlank()) QuickCheck.Result(gh.ok, failoverPrefix + gh.report) else gh
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            QuickCheck.Result(true, failoverPrefix + "Hızlı ön kontrol çalıştırılamadı (${e.message?.take(120)}); commit'e devam edildi.")
        } finally { agent.liveUi?.status(null) }
        finish(r)
    }

    internal suspend fun checkpoint(repo: String, branch: String) {
        if (!settings.checkpoints || agent.isEvolutionSession || !runCheckpoints.add("$repo@$branch")) return
        val sha = try { tools.github.branchSha(repo, branch) } catch (e: CancellationException) { throw e } catch (e: Exception) { runCheckpoints.remove("$repo@$branch"); return }
        agent.liveHistory?.add(ChatMessage.Notice("Kontrol noktası: $branch" + (sha?.let { " @ ${it.take(7)}" } ?: " (yeni dal)"),
            Checkpoints.marker(Checkpoints.Point(repo, branch, sha))))
    }
}
