package com.suarez.coder.agent

import com.suarez.coder.context.ContextProvider
import com.suarez.coder.context.HistoryPruner
import com.suarez.coder.cost.Price
import com.suarez.coder.cost.Pricing
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.orchestrator.ContractDagRunner
import com.suarez.coder.orchestrator.MultiAgentOrchestrator
import com.suarez.coder.orchestrator.OrchestratorHooks
import com.suarez.coder.orchestrator.OrchestratorBase
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.OrchestratorPlanner
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.orchestrator.SequentialOrchestrator
import com.suarez.coder.orchestrator.TaskStatus
import com.suarez.coder.decision.DecisionChain
import com.suarez.coder.decision.DecisionClient
import com.suarez.coder.decision.DecisionProvider
import com.suarez.coder.decision.LocalRouter
import com.suarez.coder.decision.Route
import com.suarez.coder.decision.RoutingDecision
import com.suarez.coder.decision.SmartRouter
import com.suarez.coder.llm.AnthropicClient
import com.suarez.coder.llm.CacheRejectedException
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.OpenRouterCatalog
import com.suarez.coder.llm.OpenRouterModel
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.llm.Usage
import com.suarez.coder.tools.ToolRegistry
import com.suarez.coder.wheel.NpuImpactTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONObject

// The agent turn: routing, the tool loop, healing and parallel work. State stays in the class; these are its methods, kept in their own file.

internal fun Agent.knownRepos(): Set<String> = listOf(context.repo, settings.defaultRepo, settings.contextRepo)
    .map { tools.normalizeRepo(it).lowercase() }.filter { it.isNotBlank() }.toSet()

/**
 * Every commit, from every path: a repository the user did not select, or the repository's default branch
 * (main/master), needs a yes for this run. Unattended runs (queue, bots, evolution) are refused instead of asked.
 */
internal suspend fun Agent.commitGateCheck(repo: String, branch: String) {
    val key = "${repo.lowercase()}@$branch"
    if (key in approvedWrites) return
    val background = unattended || isEvolutionSession
    // Background jobs (queue, issue watch, exams) legitimately work in other repos, on their own prefixed
    // branches (their writeGuard enforces the prefix); for them only the default branch is closed.
    val unknown = !background && repo.lowercase() !in knownRepos()
    val default = branch.equals("main", true) || branch.equals("master", true) ||
        runCatching { tools.github.defaultBranch(repo) }.getOrNull()?.equals(branch, true) == true
    if (!unknown && !default) return
    val why = buildString {
        if (unknown) append("$repo seçili proje değil. ")
        if (default) append("$branch bu deponun varsayılan dalı. ")
    }
    if (background) {
        throw com.suarez.coder.tools.ToolException("Yazma reddedildi: ${why}Gözetimsiz işler yalnızca kendi coder/* dallarına yazar.")
    }
    if (!unknown && settings.autoApprove) { approvedWrites += key; return }
    // No run in progress (liveUi unset): the caller is app code acting on an explicit user action, not a model.
    val ui = liveUi ?: return
    val ok = ui.confirmKind(ConfirmKind.COMMIT, "Commit onayı", "${why}\nDepo: $repo\nDal: $branch\n\nBu çalıştırmada bu dala yazılsın mı?", "Yaz", "Vazgeç")
    if (!ok) throw com.suarez.coder.tools.ToolException("Kullanıcı $repo@$branch dalına yazmayı onaylamadı; yeni bir coder/* dalı kullan.")
    approvedWrites += key
}

internal suspend fun Agent.mergeGateCheck(repo: String, number: Int) {
    if (unattended || isEvolutionSession) {
        throw com.suarez.coder.tools.ToolException("Gözetimsiz işler PR birleştiremez (#$number).")
    }
    val ui = liveUi ?: return
    val title = runCatching {
        org.json.JSONObject(tools.github.raw("GET", "/repos/$repo/pulls/$number", null).substringAfter('\n')).optString("title")
    }.getOrDefault("")
    val ok = ui.confirmKind(ConfirmKind.MERGE, "PR birleştirilsin mi?", "Depo: $repo\nPR #$number" + (if (title.isNotBlank()) ": $title" else "") +
        "\n\nBu işlem geri alınamaz.", "Birleştir", "Vazgeç")
    if (!ok) throw com.suarez.coder.tools.ToolException("Kullanıcı PR #$number birleştirmesini onaylamadı.")
}

/**
 * Faz 7A/8B — Sıfır-maliyetli ön geçiş: ana LLM çağrısından önce aktif Refleks kataloğunu ve
 * Merkle-AST semantik önbelleğini dener. Kesin eşleşme + tüm önkoşul/kanıt kapıları geçerse
 * $0.0000 LLM maliyetiyle commit atar; aksi halde sessizce normal LLM döngüsüne devreder.
 */
internal suspend fun Agent.tryZeroCostPreflight(
    history: MutableList<ChatMessage>,
    ui: AgentUi,
    requestText: String,
): Boolean {
    // A patch replayed from a cache without a model is never committed unattended.
    if (unattended || isEvolutionSession) return false
    val rawRepo = context.repo.takeIf { it.isNotBlank() } ?: return false
    val repo = tools.normalizeRepo(rawRepo)
    val activeCatalog = loadReflexCatalog().filter { it.status == com.suarez.coder.reflex.ReflexCompiler.Status.ACTIVE }
    val mentioned = Regex("[\\w./-]+\\.[A-Za-z0-9]{1,8}").findAll(requestText).map { it.value }.toList()
    val candidatePaths = (settings.contextFiles + mentioned)
        .map { it.trim().removePrefix("./") }
        .filter { it.isNotBlank() }
        .distinct()
        .take(5)
    if (activeCatalog.isEmpty() && (merkleAstCache.size() == 0 || candidatePaths.isEmpty())) return false

    val branch = context.ref?.takeIf { it.isNotBlank() } ?: "coder/reflex-${System.currentTimeMillis() / 1000}"
    val base = context.ref?.takeIf { it.isNotBlank() }
    val files = LinkedHashMap<String, String>()
    val targetPaths = (candidatePaths + activeCatalog.flatMap { p -> p.operations.map { it.targetPath } })
        .filter { !it.contains("{{") && it.isNotBlank() }
        .distinct()
        .take(8)
    for (p in targetPaths) {
        runCatching { tools.readForEdit(repo, branch, base, p) }.getOrNull()?.let { files[p] = it }
    }
    val invariants = runCatching { guards.invariantsForRepo(repo, branch) }.getOrDefault(emptyList())

    // 1) Declarative Reflex IR execution
    if (activeCatalog.isNotEmpty()) {
        val res = com.suarez.coder.reflex.ReflexExecutor.tryExecute(requestText, activeCatalog, files, invariants)
        if (res.matched && res.succeeded && res.staged.edits().isNotEmpty()) {
            val edits = res.staged.edits()
            val staged = edits.map { Triple(it.path, it.before, it.after) }
            val fc = edits.map { com.suarez.coder.tools.GitHub.FileChange(it.path, it.after, it.after == null) }
            val msg = "reflex(${res.reflexId ?: "auto"}): ${res.reflexName ?: "zero-cost"}"
            if (commitZeroCostPatch(history, ui, repo, branch, base, msg, staged, fc, res.statusLine(), "reflex")) {
                return true
            }
        }
    }

    // 2) Merkle-AST zero-cost isomorphic adaptation on targeted files
    if (merkleAstCache.size() > 0 && candidatePaths.isNotEmpty()) {
        val adapted = ArrayList<Triple<String, String, com.suarez.coder.cache.MerkleAstCache.AdaptResult>>()
        for (p in candidatePaths) {
            val before = files[p] ?: continue
            val res = merkleAstCache.tryAdapt(p, before, invariants)
            if (res.hit && res.applied && res.adaptedCode != null && res.adaptedCode != before) {
                adapted += Triple(p, before, res)
            }
        }
        if (adapted.isNotEmpty()) {
            val staged = adapted.map { (p, before, r) -> Triple(p, before, r.adaptedCode) }
            val fc = adapted.map { (p, _, r) -> com.suarez.coder.tools.GitHub.FileChange(p, r.adaptedCode, false) }
            val banner = adapted.first().third.statusLine()
            if (commitZeroCostPatch(history, ui, repo, branch, base, "merkle-ast: isomorphic zero-cost patch", staged, fc, banner, "merkle-ast")) {
                return true
            }
        }
    }
    return false
}

internal suspend fun Agent.commitZeroCostPatch(
    history: MutableList<ChatMessage>,
    ui: AgentUi,
    repo: String,
    branch: String,
    base: String?,
    commitMessage: String,
    staged: List<Triple<String, String?, String?>>,
    changes: List<com.suarez.coder.tools.GitHub.FileChange>,
    banner: String,
    modelTag: String,
): Boolean {
    // The cache can match a file that only looks like an earlier one: show what would change and ask.
    val summary = staged.joinToString("\n") { (p, b, a) -> "- $p (${b?.lines()?.size ?: 0} → ${a?.lines()?.size ?: 0} satır)" }
    if (!ui.confirm("Önbellekten yama uygulansın mı?", "$banner\n\nModel çağrılmadan, daha önce görülmüş bir değişiklik uygulanacak:\n$summary\n\nDal: $branch",
            "Uygula", "Normal çalıştır")) return false
    val committed = runCatching {
        tools.preCommit?.invoke(repo, branch, staged)
        tools.beforeWrite?.invoke(repo, branch)
        tools.github.commitFiles(repo, branch, commitMessage, changes, base).also { out ->
            changes.forEach { if (!it.delete) tools.readGate.markRead(it.path) }
            val newCount = staged.count { it.first.isNotBlank() && it.second == null && it.third != null }
            tools.afterCommit?.invoke(repo, out, changes.map { it.path }, newCount)
            tools.onCommittedDiffs?.invoke(repo, branch, staged)
            tools.onRepoChanged()
        }
    }.getOrNull() ?: return false
    history += ChatMessage.Notice(banner, committed)
    history += ChatMessage.Assistant("$banner — ${changes.joinToString { it.path }} ($branch) üzerine önbellekten uygulandı; CI sonucu henüz yok.", model = modelTag)
    ui.update()
    return true
}

/** Runs local NPU retrieval plus repo-scoped episodic FixMemory before any Zero-VPS cloud/model work. */
internal suspend fun Agent.prepareZeroVpsNpuContext(history: MutableList<ChatMessage>, repoInput: String, requestText: String) {
    val zeroVps = settings.executionMode == com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS ||
        settings.sandboxUrl.isBlank()
    if (!zeroVps || isEvolutionSession || forcedReadOnly || botProfile?.readOnly == true ||
        requestText.isBlank() || !ReadOnlyMismatchRecovery.hasWriteIntent(requestText)) return
    val repoRaw = repoInput.ifBlank { tools.activeRepo() }
    if (repoRaw.isBlank()) return
    val repo = tools.normalizeRepo(repoRaw)
    val key = "${repo.lowercase()}|${requestText.trim()}"
    if (lastZeroVpsPrefetchKey == key) return
    lastZeroVpsPrefetchKey = key

    val fixHint = runCatching {
        val signature = com.suarez.coder.ci.AutoHealer.signature(requestText)
        fixMemory?.hint(fixMemory.lookup(repo, signature))
    }.getOrNull()

    val brief = try {
        kotlinx.coroutines.withTimeout(8_000L) {
            com.suarez.coder.context.NpuSemanticBriefBuilder(
                retriever = hybridCodeRetriever,
                wheelBus = wheelBus,
                similarTasksHint = { similarFor?.invoke(repo, requestText) },
                impactTelemetry = npuImpact,
            ).build(repoKey = repo, request = requestText)
        }
    } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
        null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    prefetchedPaths = brief?.topFiles?.map { it.path }.orEmpty()
    val context = buildString {
        if (!fixHint.isNullOrBlank()) append("EPISODIC FIX MEMORY (verify relevance before reuse):\n").append(fixHint).append("\n\n")
        if (brief != null) {
            append("DEVICE-LOCAL ZERO-VPS NPU PREFETCH (0 cloud search calls):\n")
            if (brief.topFiles.isNotEmpty()) append("Likely files: ").append(brief.topFiles.joinToString { it.path }).append('\n')
            if (brief.semanticCapsule.isNotBlank()) append(brief.semanticCapsule)
        }
    }.trim().take(3_200)
    if (context.isNotBlank()) {
        val label = "Zero-VPS NPU prefetch · ${Integer.toHexString(key.hashCode())}"
        val alreadyPresent = history.filterIsInstance<ChatMessage.ContextBlock>().any { it.label == label }
        if (!alreadyPresent) {
            val requestIndex = history.indexOfLast { it is ChatMessage.User && it.text == requestText }
            val insertAt = if (requestIndex >= 0) requestIndex + 1 else history.size
            history.add(insertAt.coerceIn(0, history.size), ChatMessage.ContextBlock(context, label))
        }
    }
}

/**
 * Builds a Turn-0 pack from the local graph (and a short GitHub read) and appends it as a context block
 * on the first task message. Returns false for questions, a blank repo, or when nothing relevant was indexed.
 * The system prompt is not touched.
 */
internal suspend fun Agent.prepareTurn0(
    history: MutableList<ChatMessage>,
    requestIndex: Int,
    request: ChatMessage.User,
    route: Route?,
    ranked: List<String>,
    rules: String?,
): Boolean {
    if (!settings.turn0Pack || isEvolutionSession || route == Route.QUESTION_ONLY || request.isHarnessInternal) return false
    val repo = context.repo.takeIf { it.isNotBlank() }?.let { tools.normalizeRepo(it) } ?: return false
    try {
        kotlinx.coroutines.withTimeout(8_000) {
            val tree = runCatching { tools.filteredTree(repo, context.ref) }.getOrDefault(emptyList())
            val code = tree.filter { e ->
                val ext = e.path.substringAfterLast('.', "").lowercase()
                ext in setOf("kt", "kts", "java", "py", "gd") && e.size in 1..250_000
            }
            val paths = code.map { it.path }
            val order = (ranked + prefetchedPaths + com.suarez.coder.decision.RouterLogic.rank(request.text, paths))
                .map { it.trim().removePrefix("./") }.distinct()
            val targets = order.filter { p ->
                val ext = p.substringAfterLast('.', "").lowercase()
                ext in setOf("kt", "kts", "java", "py", "gd") && !com.suarez.coder.context.Turn0ContextPacker.isTestPath(p)
            }.take(com.suarez.coder.context.Turn0ContextPacker.MAX_FILES)
            val tests = targets.flatMap { t ->
                val base = t.substringAfterLast('/').substringBeforeLast('.')
                paths.filter { p ->
                    com.suarez.coder.context.Turn0ContextPacker.isTestPath(p) &&
                        p.substringAfterLast('/').contains(base, ignoreCase = true)
                }
            }.distinct()
            for (path in (targets + tests).distinct()) {
                val sha = code.firstOrNull { it.path == path }?.sha?.ifBlank { null } ?: path
                if (!tools.dependencyGraph.needs(path, sha)) continue
                val text = runCatching { tools.github.readFileRaw(repo, path, context.ref) }.getOrNull() ?: continue
                tools.symbolIndex.update(path, sha, text)
                tools.readGate.markRead(path)
            }
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        // The pack is optional.
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // A missing tree must not block the task.
    }
    val sources = tools.dependencyGraph.sources().map { com.suarez.coder.context.Turn0ContextPacker.Source(it.key, it.value) }
    val retriever = hybridCodeRetriever
    val indexedCodeFiles = sources.map { s ->
        com.suarez.coder.context.HybridCodeRetriever.CodeFile(s.path, s.text)
    }
    if (retriever != null && indexedCodeFiles.isNotEmpty()) {
        runCatching { retriever.indexFilesIncremental(repo, indexedCodeFiles, pruneMissing = false) }
    }
    val imageBytesList = if (request.images.isNotEmpty()) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            request.images.mapNotNull { path ->
                runCatching { java.io.File(path).takeIf { it.isFile }?.readBytes() }.getOrNull()
            }
        }
    } else emptyList()
    val npuVisual = if (imageBytesList.isNotEmpty() && npuVisualCodeMatcher != null) {
        try {
            npuVisualCodeMatcher!!.match(repo, imageBytesList, request.text)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    } else null
    val visualMatch = if (npuVisual == null && imageBytesList.isNotEmpty() && visionEmbedder != null && retriever != null) {
        runCatching {
            visionEmbedder!!.matchUiFilesForImages(repo, imageBytesList, retriever)
        }.getOrNull()
    } else null
    val hybridCodeMap = if (retriever != null && request.text.isNotBlank()) {
        runCatching {
            retriever.retrieveTopCodeMap(
                repoKey = repo,
                query = request.text,
                topK = com.suarez.coder.context.HybridCodeRetriever.DEFAULT_TOP_K,
                attributeToTurnZero = true,
                impactTelemetry = npuImpact,
            )
        }.getOrNull()
    } else null
    val visualPaths = npuVisual?.matches?.map { it.path }.orEmpty()
    if (visualPaths.isNotEmpty()) {
        val combined = (visualPaths + hybridCodeMap?.hits?.map { it.path }.orEmpty()).distinct()
        npuImpact.recordTurn0PreFetch(
            fileCount = combined.size,
            lineRangeCount = npuVisual?.matches.orEmpty().sumOf { it.matchedLineRanges.size } +
                hybridCodeMap?.hits.orEmpty().sumOf { it.matchedLineRanges.size },
            paths = combined,
            latencyMs = hybridCodeMap?.latencyMs ?: 0L,
            recordLatencySample = hybridCodeMap == null,
        )
    }
    val offlineHubHits = if (semanticMemoryHub != null && request.text.isNotBlank()) {
        runCatching {
            semanticMemoryHub!!.searchOffline(request.text, repoKey = repo, topK = 3)
        }.getOrDefault(emptyList())
    } else emptyList()
    val (memories, crossModalPaths) = if (settings.autoInjectMemoryOnTurn0) {
        memoryStore?.let { store ->
            com.suarez.coder.memory.MemoryInjector.recallMultimodal(
                store = store,
                multimodal = multimodalMemory,
                repoKey = repo,
                task = request.text,
                imageBytesList = imageBytesList,
                graph = tools.dependencyGraph,
                activePaths = ranked,
                maxChars = com.suarez.coder.context.Turn0ContextPacker.MEMORY_CHAR_CAP,
            )
        } ?: (emptyList<String>() to emptyList<String>())
    } else (emptyList<String>() to emptyList<String>())
    val offlineMemories = offlineHubHits.map { h ->
        "- [ARŞİV|${h.record.kind.name}] ${h.record.title} — ${h.record.summary.take(150)}"
    }
    val combinedMemories = (memories + offlineMemories).distinct()
        .take(com.suarez.coder.memory.MemoryInjector.MAX_ITEMS)
    val effectiveRanked = (
        npuVisual?.matches?.map { it.path }.orEmpty() +
            visualMatch?.matchedFiles?.map { it.path }.orEmpty() +
            hybridCodeMap?.hits?.map { it.path }.orEmpty() +
            crossModalPaths +
            ranked
        ).distinct()
    val hybridBlock = hybridCodeMap?.let {
        com.suarez.coder.context.HybridCodeRetriever.formatStartingMapBlock(it)
    }.orEmpty()
    val visualBlock = visualMatch?.hintBlock.orEmpty()
    val npuVisualSection = com.suarez.coder.context.NpuVisualCodeMatcher.formatContextSection(
        npuVisual?.matches.orEmpty(),
    )
    if (sources.isEmpty() && combinedMemories.isEmpty() && hybridBlock.isBlank() && visualBlock.isBlank() && npuVisualSection.isBlank()) return false
    val ruleLines = rules?.lines()?.map { it.removePrefix("-").trim() }?.filter { line ->
        line.isNotBlank() && !line.startsWith("[")
    }.orEmpty()
    val pack = com.suarez.coder.context.Turn0ContextPacker.pack(
        com.suarez.coder.context.Turn0ContextPacker.Request(
            task = request.text,
            taskKind = com.suarez.coder.context.Turn0ContextPacker.TaskKind.WRITE,
            sources = sources,
            graph = tools.dependencyGraph,
            ranked = effectiveRanked,
            rules = ruleLines,
            memories = combinedMemories,
            visualMatches = npuVisual?.matches.orEmpty(),
            charCap = settings.turn0CharCap,
        ),
    )
    val extraHints = listOf(hybridBlock, visualBlock).filter { it.isNotBlank() }.joinToString("\n\n")
    val finalBlock = when {
        pack.used && extraHints.isNotBlank() -> "${pack.block.trimEnd()}\n\n$extraHints"
        pack.used -> pack.block
        extraHints.isNotBlank() -> "${com.suarez.coder.context.Turn0ContextPacker.HEADER}\n$extraHints"
        else -> return false
    }
    val at = (requestIndex + 1 until history.size).lastOrNull { history[it] is ChatMessage.ContextBlock } ?: requestIndex
    history.add(at + 1, ChatMessage.ContextBlock(finalBlock, "TURN-0 BAĞLAM PAKETİ"))
    val visualNotice = npuVisual?.noticeLine().orEmpty()
    if (visualNotice.isNotBlank()) {
        history.add(at + 2, ChatMessage.Notice(visualNotice))
    }
    return true
}

/** True for a vague change request when the user has not just answered our questions. */
fun Agent.needsClarification(d: RoutingDecision, history: List<ChatMessage>): Boolean {
    if (suppressClarificationForTurn || !settings.clarifyFirst || isEvolutionSession || d.route == Route.QUESTION_ONLY) return false
    val clarity = d.clarity ?: return false
    if (clarity >= com.suarez.coder.decision.RouterLogic.CLARITY_MIN) return false
    val lastUser = history.indexOfLast { it is ChatMessage.User }
    val prev = history.subList(0, maxOf(lastUser, 0)).lastOrNull { it is ChatMessage.Assistant } as? ChatMessage.Assistant
    return prev?.text?.startsWith(Agent.CLARIFY_MARK) != true
}

/** One short, cheap call (the executor model): at most 3 questions, each with a sensible default. */
internal suspend fun Agent.askClarification(history: MutableList<ChatMessage>, ui: AgentUi, request: String, clarity: Double) {
    val system = "You are an autonomous coding agent with full read, edit, compile, and PR access to the user's connected GitHub repository. NEVER claim you lack repo access and NEVER ask how to deliver code or diffs. The user's request to a coding assistant is too vague to implement well. Ask at most 3 short, numbered questions " +
        "in the user's language whose answers would change what gets built (what, where, how it should behave). For each, offer a " +
        "sensible default in parentheses so the user can just say \"varsayılanlarla devam\". No preamble."
    val reply = callModel(history, listOf(ChatMessage.User(request.take(16_000) + (recentContext(history)?.let { "\n\nPrevious exchange:\n$it" } ?: ""))),
        editorRef(), "agent", system, emptyList(), ui, useCache = false, maxOut = 1_500, thinking = "low")
    history += ChatMessage.Assistant("${Agent.CLARIFY_MARK} Başlamadan önce netleştirelim (istek netliği %${(clarity * 100).toInt()}):\n\n" + reply.text.trim(), model = reply.model)
    ui.update()
}

/** The previous exchange as plain text, so follow-ups like "devam et" can be classified. */
internal fun Agent.recentContext(history: List<ChatMessage>): String? {
    val lastUser = history.indexOfLast { it is ChatMessage.User }
    if (lastUser <= 0) return null
    val prevAnswer = history.subList(0, lastUser).lastOrNull { it is ChatMessage.Assistant && it.text.isNotBlank() } as? ChatMessage.Assistant
    val prevUser = history.subList(0, lastUser).lastOrNull { it is ChatMessage.User } as? ChatMessage.User
    if (prevAnswer == null && prevUser == null) return null
    return buildString {
        prevUser?.let { append("User: ").append(it.text.take(300)).append('\n') }
        prevAnswer?.let { append("Assistant: ").append(HistoryPruner.stripCodeBlocks(it.text).take(500)) }
    }
}

internal fun Agent.modeName(r: Route) = when (r) {
    Route.SIMPLE_EDIT -> "Hızlı Mod (${editorRef().model})"
    Route.QUESTION_ONLY -> "Soru Modu (${editorRef().model})"
    Route.COMPLEX_ARCHITECT -> "Mimar Modu (${architectRef().model} + ${editorRef().model})"
}

/**
 * Middle rung of the editor ladder: the configured model, or the cheapest known model priced between the editor and
 * the architect (e.g. a Flash model between Flash-Lite and Neon). Null when none fits or set to "none".
 */
fun Agent.escalationRef(): ModelRef? {
    if (modelOverride != null) return null
    if (settings.escalationModel.equals("none", true)) return null
    ModelRef.parse(settings.escalationModel.substringBefore(',').trim())?.let { parsed ->
        if (!settings.freeOnlyMode || isFreeModel(parsed)) return parsed
    }
    val skip = Regex("tts|image|live|decision|embedding|transcribe|robotics|omni|banana", RegexOption.IGNORE_CASE)
    if (settings.freeOnlyMode) {
        return freeCandidates()
            .filter { !skip.containsMatchIn(it.model) }
            .firstOrNull { it.key != editorRef().key && it.key != architectRef().key }
    }
    val lo = Pricing.blended(price(editorRef().model))
    val hi = Pricing.blended(price(architectRef().model))
    val candidates = (settings.modelCatalog + listOf("gemini/gemini-3.8-flash", "gemini/gemini-2.5-flash"))
        .distinct().mapNotNull { ModelRef.parse(it) }
        .filter { !skip.containsMatchIn(it.model) }
        .filter { settings.keyFor(it.provider).isNotBlank() }
        .filter { it.key != editorRef().key && it.key != architectRef().key }
        .filter { Pricing.blended(price(it.model)) in (lo * 1.2)..(hi * 0.8) }
    val catalog = settings.modelCatalog.toSet()
    val pool = candidates.filter { it.key in catalog }.ifEmpty { candidates }
    return pool.minByOrNull { Pricing.blended(price(it.model)) }
}

/** Model for tier-2 routing: the configured one, else the cheapest catalog model whose thinking can be turned (nearly) off. */
fun Agent.routerRef(): ModelRef? {
    ModelRef.parse(settings.routerModel)?.let { parsed ->
        if (!settings.freeOnlyMode || isFreeModel(parsed)) return parsed
    }
    if (settings.freeOnlyMode) {
        return freeCandidates().firstOrNull()
    }
    val candidates = (settings.modelCatalog + listOf("gemini/gemini-2.5-flash-lite", "gemini/gemini-3.1-flash-lite", "deepseek/deepseek-chat"))
        .distinct().mapNotNull { ModelRef.parse(it) }
        .filter { settings.keyFor(it.provider).isNotBlank() }
        .filter { Pricing.canNearlyDisableThinking(it.model) }
    val catalog = settings.modelCatalog.toSet()
    // Prefer models the account actually listed; fall back to the built-in candidates.
    val pool = candidates.filter { it.key in catalog }.ifEmpty { candidates }
    return pool.minByOrNull { Pricing.blended(price(it.model)) }
}

/** Returns (route, model, cost) or null when the classifier is unavailable or unsure. */
internal suspend fun Agent.cheapRoute(history: MutableList<ChatMessage>, request: String, ui: AgentUi): Triple<Route, ModelRef, Double>? {
    val ref = routerRef() ?: return null
    val system = "You classify requests sent to a coding assistant that edits a GitHub repository. Reply with exactly one word: " +
        "SIMPLE (single-file bug fix, UI/style/text change, small refactor, clearly scoped change, debugging a reported error, " +
        "or a GitHub operation), COMPLEX (only a new feature or structural change across several files that needs design) " +
        "or QUESTION (no code change needed). When unsure between SIMPLE and COMPLEX, answer SIMPLE."
    val prompt = (recentContext(history)?.let { "Previous exchange:\n$it\n\n" } ?: "") + "Request:\n" + request.take(2_000)
    val scratch = ArrayList<ChatMessage>()
    return try {
        val reply = kotlinx.coroutines.withTimeout(8_000) {
            callModel(scratch, listOf(ChatMessage.User(prompt)), ref, "router", system, emptyList(), ui,
                useCache = false, maxOut = 10, thinking = "minimal")
        }
        val recs = scratch.filterIsInstance<ChatMessage.UsageRecord>()
        history.addAll(recs)
        LocalRouter.parseOneWord(reply.text)?.let { Triple(it, ref, recs.sumOf { r -> costOf(r) }) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        null
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: StopException) {
        throw e
    } catch (e: Exception) {
        null
    }
}

internal fun Agent.pct(v: Double) = "%${(v * 100).roundToInt()}"

internal fun Agent.manualModeLabel() =
    if (settings.architectMode) "Mimar Modu (${architectRef().model} + ${editorRef().model})" else singleRef().model

fun Agent.routeInfo(d: RoutingDecision): ChatMessage.RouteInfo {
    if (d.fallbackReason != null) {
        return ChatMessage.RouteInfo(
            "Decision 1 kullanılamadı (${d.fallbackReason.take(80)}) → manuel seçim: ${manualModeLabel()}",
            null, "MANUAL", !settings.architectMode,
        )
    }
    val mode = when (d.route) {
        Route.SIMPLE_EDIT -> "Hızlı Mod (${editorRef().model}, ${pct(d.confidence)} güven)"
        Route.QUESTION_ONLY -> "Soru Modu (${editorRef().model}, ${pct(d.confidence)} güven)"
        Route.COMPLEX_ARCHITECT ->
            if (d.upgraded && d.rawRoute == Route.SIMPLE_EDIT) "Mimar Modu (basit düzenleme ${pct(d.confidence)} < %75, yükseltildi)"
            else if (d.upgraded) "Mimar Modu (karar okunamadı, güvenli seçim)"
            else "Mimar Modu (${architectRef().model} + ${editorRef().model}, ${pct(d.confidence)} güven" +
                (d.complexity?.let { c -> ", zorluk ${"%.1f".format(c)}/3" } ?: "") + ")"
    }
    val files = when {
        d.manualFiles -> "📎 manuel dosyalar korundu"
        d.totalFiles > 0 -> "${d.selected.size}/${d.totalFiles} dosya seçildi"
        else -> null
    }
    val who = if (d.decisionModel?.contains('/') == true) d.decisionModel.substringAfterLast('/') else "Decision 1"
    val text = listOfNotNull("$who → $mode", files, "${d.latencyMs} ms").joinToString(" • ")
    val detail = buildString {
        if (d.routeProbabilities.isNotEmpty()) {
            append("Sınıflandırma olasılıkları:\n")
            d.routeProbabilities.entries.sortedByDescending { it.value }.forEach { append("  ${it.key}: ${pct(it.value)}\n") }
        }
        if (d.selected.isNotEmpty()) {
            append("\nBağlama eklenen dosyalar (evet olasılığı):\n")
            d.selected.forEach { append("  ${it.path}: ${pct(it.yes)}\n") }
        } else if (!d.manualFiles && d.totalFiles > 0) append("\nEşik (%60) üzerinde dosya yok; otomatik bağlam eklenmedi.\n")
        d.complexity?.let { c ->
            append("\nZorluk: ${"%.1f".format(c)} / 3")
            if (architectOverride != null) append(" → orta Mimar: ${architectOverride!!.model}, düşünme low")
            append('\n')
        }
        append("\nKarar çağrısı: ${d.inputTokens} giriş token, 0 çıkış token.")
    }
    return ChatMessage.RouteInfo(text, detail, d.route.name, d.route != Route.COMPLEX_ARCHITECT)
}

internal fun Agent.usageSummary(history: List<ChatMessage>, from: Int, durationMs: Long = 0L): ChatMessage.Notice? {
    val recs = history.drop(from).filterIsInstance<ChatMessage.UsageRecord>()
    val durLabel = if (durationMs >= 1_000L) DurationFormatter.formatDurationTr(durationMs) else null
    if (recs.isEmpty()) {
        return durLabel?.let { ChatMessage.Notice("⏱ Süre $it") }
    }
    val overrides = Pricing.parseOverrides(settings.priceOverrides)
    fun estimated(model: String) = !Pricing.isKnown(model) && model !in openRouterModels() && overrides.keys.none { model.lowercase().contains(it) } &&
        recs.any { it.model == model && it.actualUsd == null }
    val parts = recs.groupBy { it.role to it.model }.map { (k, list) ->
        val (role, model) = k
        val u = list.fold(Usage()) { acc, r -> acc + r.usage }
        val c = list.sumOf { costOf(it) }
        val name = if (role in setOf("architect", "editor", "router", "planner", "reviewer")) "${Agent.roleLabel(role)} ($model)" else Agent.roleLabel(role)
        if (role == "cache") "$name ${Pricing.formatUsd(c)}"
        else "$name ${Pricing.formatTokens(u.input)}→${Pricing.formatTokens(u.output + u.thoughts)} ${Pricing.formatUsd(c)}" +
            if (estimated(model)) "*" else ""
    }
    val total = recs.sumOf { costOf(it) }
    val callRecs = recs.filter { it.role != "cache" && it.role != "decision" }
    val hit = cacheHitRate(callRecs)
    val flexCalls = recs.count { it.label == "flex" }
    val detail = (lastAnatomy?.let { "İstek anatomisi (son ana çağrı, yaklaşık): $it\n" } ?: "") +
        (durLabel?.let { "Toplam süre: $it\n" } ?: "") +
        (hit?.let { "Önbellekten okunan giriş: %${(it * 100).roundToInt()} (${callRecs.sumOf { r -> r.usage.cached }} / ${callRecs.sumOf { r -> r.usage.input }} token)\n" } ?: "") +
        (if (flexCalls > 0) "Flex (%50 indirimli) çağrı: $flexCalls\n" else "") +
        "Önbellek durumu: ${cache.describe()}\n" + recs.groupBy { it.role to it.model }.entries.joinToString("\n") { (k, list) ->
        val u = list.fold(Usage()) { acc, r -> acc + r.usage }
        "${Agent.roleLabel(k.first)} (${k.second}), ${list.size} çağrı: giriş ${u.input} (önbellekten ${u.cached}), " +
            "çıkış ${u.output}, düşünme ${u.thoughts}, maliyet ${money(list.sumOf { costOf(it) })}"
    } + "\n" + recs.groupBy {
        when {
            it.model.startsWith("gemini") -> "Gemini"
            it.model.startsWith("deepseek") && !it.model.contains('/') -> "DeepSeek"
            it.model.startsWith("claude") -> "Claude"
            it.model.startsWith("qwen") && !it.model.contains('/') -> "Qwen"
            it.model.startsWith("nvidia/") || it.model.startsWith("meta/") || it.model.startsWith("deepseek-ai/") -> "NVIDIA NIM"
            it.model.startsWith("amd_tokenlab/", ignoreCase = true) ||
                it.model.startsWith("amd-tokenlab/", ignoreCase = true) ||
                it.model.startsWith("tokenlab/", ignoreCase = true) -> "AMD Token Lab"
            it.model.contains('/') -> "OpenRouter"
            else -> "Gemini"
        }
    }.entries.joinToString("\n") { (p, l) ->
        "$p toplamı: ${money(l.sumOf { costOf(it) })}"
    } + "\nOturum toplamı: ${money(sessionCost(history))}" +
        (if (recs.any { estimated(it.model) }) "\n* Tahmini fiyat: bu model fiyat tablosunda yok; Ayarlar > Fiyat düzeltmeleri'nden girin." else "")
    val durPart = durLabel?.let { " · Süre $it" } ?: ""
    val hitText = hit?.let { " · KV %${(it * 100).roundToInt()}" } ?: ""
    val wt = wheelTelemetrySnapshot()
    val wheelHeadPart = " · ${wt.activeGear.shortLabel}" +
        (if (wt.l2PagedCount > 0) " · L2 Sayfa: ${wt.l2PagedCount}" else "")
    val wheelDetailBlock = "\nTekerlek: ${wt.activeGear.badgeLabel} (${wt.activeRing.shortLabel}, İşçi:${wt.parallelWorkerCount})" +
        " · L2 Sayfa: ${wt.l2PagedCount} (~${Pricing.formatTokens(wt.l2SavedTokensEstimate.toLong())} token tasarrufu)" +
        " · Efor: ${wt.effortSummaryLabel} · Hub: ${wt.hubEntriesCount} kayıt/${wt.hubRecallCount} hatırlama" +
        (if (wt.backpressureCount > 0) " · Geri-Akış: ${wt.backpressureCount}" else "") +
        (if (wt.failureChordCount > 0) " · FailureChord: ${wt.failureChordCount}" else "") +
        (if (wt.activePrefixHash.isNotBlank()) " · Önek #${wt.activePrefixHash.take(6)} (%${wt.prefixCacheReusePercent})" else "") +
        (if (wt.shortCircuitBypassCount > 0) " · Kısa Devre: ${wt.shortCircuitBypassCount}" else "")
    val counters = HashMap<String, Int>()
    val steps = recs.filter { it.role in setOf("architect", "agent", "editor", "escalation", "planner", "reviewer") }.joinToString("\n") { r ->
        val n = counters.merge(r.role, 1, Int::plus)
        val u = r.usage
        val cachePct = if (u.input > 0) (u.cached * 100 / u.input) else 0
        "  ${Agent.roleLabel(r.role)} adım $n (${r.model}): ${Pricing.formatTokens(u.input)} giriş (önbellek %$cachePct) → " +
            "${Pricing.formatTokens(u.output)} çıkış + ${Pricing.formatTokens(u.thoughts)} düşünme · ${Pricing.formatUsd(costOf(r))}" +
            if (r.label == "flex") " (Flex)" else ""
    }
    val detailWithWheel = detail + wheelDetailBlock
    val detailWithSteps = if (steps.isBlank()) detailWithWheel else "Adım adım:\n$steps\n\n$detailWithWheel"
    return ChatMessage.Notice("💰 " + parts.joinToString(" · ") + " · Toplam ${money(total)}$durPart$hitText$wheelHeadPart", detailWithSteps)
}

/** Folds compacted old turns into a short summary once they get large (only right after a checkpoint). */
internal suspend fun Agent.maybeSummarize(history: MutableList<ChatMessage>, ui: AgentUi) {
    val p = HistoryPruner.prepare(history, settings.keepTurns)
    if (HistoryPruner.charSize(p.summarizable) < Agent.evolved.int("context.summarizeTokens")) return
    val prompt = buildString {
        if (p.summary != null) append("Önceki özet:\n").append(p.summary).append("\n\n")
        append("Konuşma:\n").append(HistoryPruner.transcript(p.summarizable))
    }
    val system = "Summarize this coding conversation for a future assistant in at most 15 short bullet points, in the conversation's language. " +
        "Keep: user goals and preferences, repos/branches/files touched, decisions, commits and PRs (with links), open problems. Drop code and tool output."
    try {
        val scratch = ArrayList<ChatMessage>()
        val reply = callModel(scratch, listOf(ChatMessage.User(prompt)), editorRef(), "summary", system, emptyList(), ui,
            useCache = false, maxOut = 1024, thinking = "minimal")
        val rec = scratch.filterIsInstance<ChatMessage.UsageRecord>()
        if (reply.text.isNotBlank() && !reply.text.startsWith("(Model boş")) {
            history.add(p.summaryInsertIndex, ChatMessage.Summary(reply.text.trim()))
            history.addAll(p.summaryInsertIndex + 1, rec)
            ui.update()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: StopException) {
        throw e
    } catch (e: Exception) {
        history += ChatMessage.Notice("Özetleme yapılamadı, kısaltılmış geçmişle devam ediliyor: ${e.message}")
    }
}

/**
 * Tool-use loop. Returns the [stopTool] call when the model makes it (its result is left to the caller),
 * or null when the model answered without tools.
 *
 * Kanca hattı: gözlemci (notification) kancaları bu döngüyü asla durdurmaz; yalnızca engelleyici
 * (interception) kancalar CompiledGuardEngine → BotPolicyGateway → TestIntegrityGuard →
 * ProofCarryingPatchGate sırasıyla çalışır. Tüm yürütme çağrıları WorkspaceExecutionSeam üzerinden akar.
 */
suspend fun Agent.agentLoop(
    history: MutableList<ChatMessage>,
    ui: AgentUi,
    ref: ModelRef,
    role: String,
    system: String,
    stableKind: String?,
    toolSpecs: List<ToolSpec>,
    readOnly: Boolean,
    stopTool: String?,
    maxOut: Int? = null,
    maxReads: Int? = null,
    thinking: String? = null,
    allowOps: Boolean = false,
    writeIntent: Boolean = false,
    writeSpecs: List<ToolSpec>? = null,
): ToolCall? {
    var consecutiveFailures = 0
    var reads = 0
    var cur = ref
    var watchdogStrikes = 0
    var swappedImplementer = false
    // Sınırlı cerrahi Mimar devri: en fazla Agent.MAX_ARCHITECT_RECOVERY_TURNS tur, sonra Uygulayıcıya geri dönüş.
    val architectRecovery = ArchitectRecoveryWindow()
    var preRecoveryRef: ModelRef? = null
    var preRecoveryThink: String? = null
    watchdogProse = !readOnly && role in setOf("agent", "editor", "escalation")
    val ci = CiController.CiState()
    val runwayBreaker = com.suarez.coder.mesh.RunwayCostCircuitBreaker(budgetUsd = settings.budgetUsd)
    val loopStartCostUsd = sessionCost(history)
    var loopPassingTests = 0
    var loopResolvedErrors = 0
    // Yetki kurtarma: yazma niyetli görevde salt okunur yanıt gelirse oturumu bir kez READ_WRITE'a yükselt.
    var ro = readOnly
    // A follow-up message inherits the write intent of the unfinished task it continues.
    val writeIntent = writeIntent || (readOnly && writeSpecs != null && ReadOnlyMismatchRecovery.sessionWriteIntent(history))
    var specs = toolSpecs
    val registryToolsAtStart = (tools.specs + tools.readOnlySpecs).mapTo(HashSet()) { it.name }
    var upgrades = 0
    fun tryUpgrade(why: String): Boolean {
        if (!ro || !writeIntent) return false
        val action = ReadOnlyMismatchRecovery.next(upgrades)
        if (action == ReadOnlyMismatchRecovery.Action.HANDOFF) return false
        upgrades++
        ro = false
        specs = writeSpecs ?: toolSpecs
        history += ChatMessage.User(ReadOnlyMismatchRecovery.upgradePrompt(), isHarnessInternal = true)
        history += ChatMessage.Notice(ReadOnlyMismatchRecovery.statusLine(action), why)
        ui.update()
        return true
    }
    // Adaptive budget: the executor starts with low thinking and goes back to the configured level once it struggles.
    val adaptiveThink = settings.adaptiveBudget && role == "agent" && !ro && thinking in setOf("medium", "high", "xhigh")
    var think = if (adaptiveThink) "low" else thinking
    fun raiseThinking(why: String) {
        if (think != thinking) { think = thinking; history += ChatMessage.Notice("Düşünme seviyesi $thinking'e yükseltildi ($why)") }
    }
    var lastTurnWasReadOnlyOnly = true
    // Şeffaflık: salt okunur fazda başlayan görev zaman çizelgesine tek satırla kaydedilir.
    if (ro) {
        history += ChatMessage.Notice(ReadOnlyMismatchRecovery.phaseLine())
        ui.update()
    }
    try {
    for (step in 1..settings.maxSteps) {
        activeLoopModelRef = cur
        ui.step(step, null)
        // Sınırlı cerrahi pencere: bütçe tükendiğinde veya ilk başarılı yama sonrası kontrol Uygulayıcıya döner.
        if (architectRecovery.active && architectRecovery.onTurnStart()) {
            val back = preRecoveryRef ?: cur
            cur = back
            think = preRecoveryThink
            preRecoveryRef = null
            preRecoveryThink = null
            wheelArchitectRecoveryActive = false
            notifyWheelTelemetry()
            history += ChatMessage.Notice(
                "🔁 Sınırlı cerrahi kurtarma tamamlandı: kontrol Uygulayıcıya (${back.model}) geri devredildi (Kilitli Mimar modeli değişmedi).",
            )
            history += ChatMessage.User(
                "[KURTARMA DEVRİ TAMAM — UYGULAYICI]: Mimar cerrahi düzeltmeyi uyguladı. Göreve normal uygulama planıyla devam et; " +
                    "aynı başarısız adımı tekrarlama, mevcut temiz işi koru.",
                isHarnessInternal = true,
            )
            ui.update()
        }
        when (val wv = activeWatchdog?.evaluate()) {
            is ExecutionWatchdog.Verdict.HandoffToLockedArchitect -> {
                val arch = architectRef()
                if (!architectRecovery.active) {
                    preRecoveryRef = cur
                    preRecoveryThink = think
                }
                architectRecovery.start()
                cur = arch
                think = architectThinking()
                wheelArchitectRecoveryActive = true
                notifyWheelTelemetry()
                history += ChatMessage.Notice(
                    "🛡️ Watchdog Seviye 2 (3 dk ilerlemesiz): Kilitli Mimara (${arch.model}) sınırlı cerrahi kurtarma devri " +
                        "(en fazla ${Agent.MAX_ARCHITECT_RECOVERY_TURNS} tur veya ilk başarılı yama; sonra Uygulayıcıya geri dönüş)",
                    wv.reason,
                )
                history += ChatMessage.User(
                    "[WATCHDOG CERRAHİ KURTARMA — KİLİTLİ MİMAR]: Son 3 dakikada yeni dosya değişikliği, test geçişi veya aşama ilerlemesi olmadı. " +
                        "Son hata: ${activeWatchdog?.lastObservedError.orEmpty().ifBlank { "tekrarlayan döngü" }}. " +
                        "Aynı başarısız adımı tekrarlama; mevcut temiz işi koruyarak doğrudan cerrahi düzeltme uygula. " +
                        "En fazla ${Agent.MAX_ARCHITECT_RECOVERY_TURNS} cerrahi turun var; ilk başarılı yamadan sonra kontrol Uygulayıcıya geri devredilecek.",
                    isHarnessInternal = true,
                )
                ui.update()
            }
            is ExecutionWatchdog.Verdict.HardStopStagnation -> {
                history += ChatMessage.Notice(
                    "🛑 Watchdog Seviye 3 (6 dk ilerlemesiz kesin durdurma)\n${wv.rootCause3Lines}",
                    isError = true,
                    code = com.suarez.coder.llm.NoticeCode.WATCHDOG_L3,
                )
                ui.update()
                throw WatchdogStagnationException(wv.rootCause3Lines, wv.stagnantMs)
            }
            else -> Unit
        }
        val steers = drainSteers()
        if (steers.isNotEmpty()) {
            val combined = steers.joinToString("\n- ")
            history += ChatMessage.User("[KULLANICI CANLI YÖNLENDİRMESİ — HEMEN UYGULA]:\n- $combined", isHarnessInternal = true)
            history += ChatMessage.Notice("↪️ Canlı yönlendirme uygulandı", combined)
            ui.update()
        }
        // Rare bulk compaction instead of re-shortening every step: the prefix changes once, then stays cacheable.
        val pace = com.suarez.coder.cost.FinOpsArbitrageEngine.pace(cacheTtl, cacheProviderKey())
        val tail = if (pace.preferCompactAndTurn0) minOf(settings.compactTailChars, 24_000) else settings.compactTailChars
        HistoryPruner.checkpointIndex(history, settings.keepTurns, tail)?.let { idx ->
            val curChars = HistoryPruner.charSize(history)
            val econ = com.suarez.coder.cost.FrontierHarnessOptimizer.evaluatePruneEconomics(
                prefixTokens = ((system.length + (snapshots[stableKind]?.length ?: 0)) / 4).toLong(),
                evictableTokens = ((curChars - tail).coerceAtLeast(0) / 4).toLong(),
                remainingTurns = (settings.maxSteps - step).coerceAtLeast(1),
                inputPricePerMillionUsd = price(cur.model).input,
                hardCapReached = curChars >= tail * 2,
            )
            if (econ.shouldPrune) {
                val mmuEvict = tools.memoryMmu.evictEligibleToL2Async(
                    history = history,
                    keepRecentTurns = com.suarez.coder.wheel.NpuVirtualMemoryMmu.DEFAULT_L1_RECENT_TURNS,
                    minChars = com.suarez.coder.wheel.NpuVirtualMemoryMmu.DEFAULT_EVICT_MIN_CHARS,
                    upToExclusive = idx,
                )
                history.add(idx, ChatMessage.CompactMark)
                snapshots.clear()
                val mmuNote = if (mmuEvict.pagedCount > 0) " · L2 Sayfa +${mmuEvict.pagedCount} (~${mmuEvict.savedTokensEstimate} token)" else ""
                history += ChatMessage.Notice("🗜 Geçmiş toplu sıkıştırıldı (${econ.reason})$mmuNote; önbellek bu adımda bir kez yenilenecek.")
                maybeSummarize(history, ui)
                notifyWheelTelemetry()
                ui.update()
            }
        }
        val stable = stableKind?.let { stableContext(it, history, ui) }
        val prepared = HistoryPruner.prepare(history, settings.keepTurns)
        val compressedRaw = if (settings.forensicDiffEnabled) com.suarez.coder.context.TokenBudgetCompressor.compress(prepared.messages) else prepared.messages
        val smallMode = when {
            settings.freeOnlyMode || cur.model.contains(":free") -> com.suarez.coder.evolution.PinnedGoalAnchor.Mode.FREE_AGENT
            cur.model.contains("flash-lite") || cur.model.contains("mini") || cur.model.contains("nano") -> com.suarez.coder.evolution.PinnedGoalAnchor.Mode.FAST_SMALL
            else -> com.suarez.coder.evolution.PinnedGoalAnchor.Mode.OTHER
        }
        val anchored = if (goalAnchor.applies(smallMode) && activeUserGoal.isNotBlank()) {
            val lastIdx = compressedRaw.indexOfLast { it is ChatMessage.User }
            if (lastIdx >= 0) {
                compressedRaw.mapIndexed { idx, m ->
                    if (idx == lastIdx && m is ChatMessage.User) {
                        m.copy(
                            text = goalAnchor.apply(
                                m.text,
                                smallMode,
                                activeUserGoal,
                                runCompletedSteps.takeLast(3).joinToString("; ").ifBlank { "Başlangıç" },
                                "Mevcut hatayı çöz ve doğrula",
                            ),
                        )
                    } else m
                }
            } else compressedRaw
        } else compressedRaw
        val compressed = if (!ro && isFreeOrSmallModel(cur)) {
            appendSmallModelTurnContext(anchored, cur)
        } else {
            anchored
        }
        // Lazy schemas only narrow the list this loop was given; they never add tools it was not offered. Using the
        // registry's full read-only list here leaked submit_plan (architect-only) into ordinary chats: the model called
        // it and got "Bilinmeyen araç" ten times in a field run.
        // Tools that appear later (an MCP server discovered mid-run) were never withheld, so they stay available.
        val offered = specs.mapTo(HashSet()) { it.name }
        val stepSpecs = (
            if (settings.lazyToolSchemas && stopTool == null) {
                tools.activeSpecs(!ro).filter { it.name in offered || it.name !in registryToolsAtStart }
            } else specs
        )
            .filter { it.name !in modeDeniedTools }
        wheelReadOnlyTurn = ro || (runCompletedFiles.isEmpty() && lastTurnWasReadOnlyOnly && consecutiveFailures == 0 && !wheelBackpressureActive && !wheelFirstCompileOrTestFail)
        wheelSingleFilePatchTurn = !wheelReadOnlyTurn && runCompletedFiles.size <= 1
        wheelRepeatedErrorCount = consecutiveFailures
        val reply = try {
            callModel(history, compressed, cur, role, system, stepSpecs, ui, maxOut = maxOut, thinking = think, stable = stable)
        } catch (e: com.suarez.coder.llm.WatchdogCut) {
            watchdogStrikes++
            history += ChatMessage.User(com.suarez.coder.llm.MidStreamWatchdog.CONSTRAINT, isHarnessInternal = true)
            ui.update()
            if (watchdogStrikes == 1) continue
            val roleLocked = com.suarez.coder.llm.RoleBindingResolver.isRoleStringLocked(settings, role, botProfile)
            val backup = if (!swappedImplementer && !roleLocked && role !in setOf("architect", "planner")) backupImplementer(cur) else null
            if (backup != null) {
                history += ChatMessage.Notice("Yedek uygulayıcıya geçildi (${backup.model}). Kilitli mimar modeli değişmedi.")
                cur = backup
                swappedImplementer = true
                watchdogStrikes = 1
                ui.update()
                continue
            }
            history += ChatMessage.Notice("Akış devre kesicisi ikinci kez durdurdu.", e.partialText.take(300), isError = true)
            return null
        } catch (e: com.suarez.coder.llm.LlmException) {
            // A provider that stops streaming (even after the clean-socket retry) used to end the whole task with an
            // error card; the user then had to ask "durum ne". Move to the backup implementer once and keep going.
            val stalled = e.message?.contains("yeni token üretmedi") == true
            val roleLocked = com.suarez.coder.llm.RoleBindingResolver.isRoleStringLocked(settings, role, botProfile)
            val backup = if (stalled && !swappedImplementer && !roleLocked && role !in setOf("architect", "planner")) {
                backupImplementer(cur)
            } else {
                null
            }
            if (backup == null) throw e
            history += ChatMessage.Notice("${cur.model} yanıt vermeyi kesti; yedek uygulayıcıyla (${backup.model}) devam ediliyor.")
            cur = backup
            swappedImplementer = true
            ui.update()
            continue
        }
        history += reply
        ui.update()
        if (reply.toolCalls.isEmpty()) {
            // Yetki kurtarma: "yetkim yok" halüsinasyonu → yükselt ve aynı görevi bir kez daha dene.
            if (ReadOnlyMismatchRecovery.isMismatch(reply.text, writeIntent, ro)) {
                if (tryUpgrade("model yazma yetkisi olmadığını söyledi")) continue
                // Yükseltme tükendi: salt okunur oturumu kapat, görev yazma yetkili Uygulayıcı'ya devredilir.
                history += ChatMessage.Notice(ReadOnlyMismatchRecovery.statusLine(ReadOnlyMismatchRecovery.Action.HANDOFF),
                    "Görev yazma gerektiriyor; bu salt okunur oturum burada bırakıldı.")
                ui.update()
                return null
            }
            // Until green: the model may not stop on a red CI (twice at most, then the user decides).
            if (settings.untilGreen && ci.lastFailed && !ro && !isEvolutionSession && ci.nudges < 2) {
                ci.nudges++
                history += ChatMessage.User(Agent.AUTO_NUDGE + "CI hâlâ kırmızı. Son hatayı düzelt, commit et ve ci_wait ile doğrula; " +
                    "düzeltilemiyorsa nedenini kısaca açıkla.")
                ui.update()
                continue
            }
            return null
        }

        var stopCall: ToolCall? = null
        val calls = reply.toolCalls
        // Same-turn read-only calls run concurrently with coroutineScope { map { async { ... } }.awaitAll() } in original order.
        var startIdx = 0
        if (calls.size > 1 && calls.all { it.name in Agent.PARALLEL_SAFE } && maxReads == null) {
            ui.step(step, calls.firstOrNull()?.name)
            ui.status("${calls.size} salt-okunur çağrı paralel çalışıyor")
            val results = ParallelToolExecutor.executeOrdered(
                calls = calls,
                isParallelSafe = { true },
            ) { c -> executeTool(c, ro, allowOps, Agent.NoStatusUi(ui), role) }
            ui.status(null)
            results.forEach { (r, _) -> history += r }
            consecutiveFailures = if (results.all { it.first.isError }) consecutiveFailures + 1 else 0
            if (results.all { it.first.isError }) {
                activeWatchdog?.recordFailure(results.firstOrNull()?.first?.content.orEmpty())
            }
            lastTurnWasReadOnlyOnly = true
            wheelRepeatedErrorCount = consecutiveFailures
            notifyWheelTelemetry()
            ui.update()
            continue
        } else if (calls.size > 1 && maxReads == null) {
            var leadReads = 0
            while (leadReads < calls.size && calls[leadReads].name in Agent.PARALLEL_SAFE) leadReads++
            if (leadReads >= 2) {
                val readBatch = calls.subList(0, leadReads)
                ui.step(step, readBatch.firstOrNull()?.name)
                ui.status("$leadReads salt-okunur çağrı paralel çalışıyor")
                val results = ParallelToolExecutor.executeOrdered(
                    calls = readBatch,
                    isParallelSafe = { true },
                ) { c -> executeTool(c, ro, allowOps, Agent.NoStatusUi(ui), role) }
                ui.status(null)
                results.forEach { (r, _) -> history += r }
                ui.update()
                startIdx = leadReads
            }
        }
        var stepHadNonRead = false
        for (i in startIdx until calls.size) {
            val call = calls[i]
            if (call.name !in Agent.PARALLEL_SAFE && call.name != "update" && call.name != "update_todos") {
                stepHadNonRead = true
            }
            ui.step(step, call.name)
            if (call.name == stopTool) { stopCall = call; continue }
            val readCount = if (call.name == "github_read_files") call.args.optJSONArray("paths")?.length() ?: 1 else 1
            if (maxReads != null && call.name in setOf("github_read_file", "github_read_files") && reads >= maxReads) {
                history += ChatMessage.ToolResult(call.id, call.name,
                    "Okuma sınırına ($maxReads dosya) ulaşıldı. Repo haritası ve okuduğun dosyalarla planı şimdi submit_plan ile gönder.")
                ui.update()
                continue
            }
            if (call.name in setOf("github_read_file", "github_read_files")) reads += readCount
            var (result, rejected) = executeTool(call, ro, allowOps, ui, role)
            if (call.name == "ci_wait" && !result.isError) {
                val (r2, next) = ciController.afterCi(call, result, ci, cur, history, ui)
                result = r2
                if (ci.lastFailed) {
                    raiseThinking("kırmızı CI")
                    wheelFirstCompileOrTestFail = true
                    activeWatchdog?.recordFailure(result.content.take(200))
                    tools.memoryMmu.ledger.recordGradleOutcome(exitCode = 1, rawOutput = result.content)
                    runCatching {
                        wheelBus.publishToHub(
                            node = com.suarez.coder.wheel.WheelNode.VERIFIER,
                            kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.ERROR,
                            title = "Kırmızı CI",
                            content = result.content.takeLast(1_200),
                            files = runCompletedFiles.toList(),
                        )
                    }
                    notifyWheelTelemetry()
                    val key = "${tools.activeRepo()}@${context.ref ?: settings.defaultBranch}"
                    lastCheckpointByBranch[key]?.let { cpId ->
                        val rb = speculativeStack?.checkAndRollback(cpId, errorsAfter = 1)
                        if (rb != null && rb.rolledBack) {
                            history += ChatMessage.Notice("⏪ SpeculativeCheckpointStack: ${rb.message}")
                        }
                    }
                } else {
                    loopPassingTests++
                    runCompletedSteps += "CI geçti"
                    wheelFirstCompileOrTestFail = false
                    wheelBackpressureActive = false
                    tools.memoryMmu.ledger.recordGradleOutcome(exitCode = 0, rawOutput = result.content)
                    wheelBus.markVerifierPassed()
                    notifyWheelTelemetry()
                    activeWatchdog?.recordProgress(ExecutionWatchdog.ProgressKind.TEST_PASSED, "CI geçti (${call.args.optString("ref").ifBlank { "HEAD" }})")
                }
                if (next == null) {
                    history += result
                    calls.drop(i + 1).forEach { history += ChatMessage.ToolResult(it.id, it.name, "İptal edildi: kullanıcı durdurdu.", true) }
                    history += ChatMessage.Notice("Kullanıcı kırmızı CI'dan sonra durdurdu.")
                    return null
                }
                cur = next
            } else if (!result.isError && call.name in setOf("patch_file", "github_apply_diff", "github_write_files", "replace_lines", "parallel_swarm")) {
                architectRecovery.recordSuccessfulPatch()
                runCompletedSteps += "${call.name} uygulandı"
                val editedPath = call.args.optString("path").ifBlank { call.name }
                if (editedPath != call.name) {
                    tools.memoryMmu.ledger.markFileModified(editedPath)
                } else {
                    tools.memoryMmu.ledger.recordModifiedFiles(runCompletedFiles)
                }
                wheelBackpressureActive = false
                wheelFirstCompileOrTestFail = false
                runCatching {
                    wheelBus.publishToHub(
                        node = com.suarez.coder.wheel.WheelNode.WORKER,
                        kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.PATCH,
                        title = "${call.name}: $editedPath",
                        content = result.content.take(800),
                        files = if (editedPath != call.name) listOf(editedPath) else runCompletedFiles.toList(),
                    )
                }
                notifyWheelTelemetry()
                activeWatchdog?.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, editedPath)
            } else if (!result.isError && call.name in setOf("github_create_branch", "github_create_pull_request", "submit_plan", "github_run_workflow")) {
                val stageTag = "${call.name}:${call.args.optString("branch").ifBlank { call.args.optString("title") }}"
                activeWatchdog?.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, stageTag)
            }
            if (ci.pendingSig != null && !result.isError && call.name in setOf("patch_file", "github_apply_diff", "github_write_files")) {
                val desc = call.args.optString("path").takeIf { it.isNotBlank() }
                    ?: Regex("(?m)^([\\w./-]+\\.[\\w]+)\\s*$").findAll(call.args.optString("diff")).map { it.groupValues[1] }.distinct().take(4).joinToString()
                ci.fixes += (call.args.optString("message").ifBlank { "değişiklik" }) + " [" + desc + "]"
            }
            if (result.isError && !rejected) {
                sliceCompileErrorContext(result.content)?.let { sliced ->
                    val nextText = if (result.content.lines().size > 40 || result.content.length > 1_500) {
                        "${result.content.lines().take(4).joinToString("\n")}\n\n$sliced"
                    } else {
                        "${result.content}\n\n$sliced"
                    }
                    result = result.copy(content = nextText)
                }
                if (isFreeOrSmallModel(cur) && call.name == "github_write_files") {
                    val arr = call.args.optJSONArray("files")
                    if (arr != null) {
                        val hints = ArrayList<String>()
                        for (fi in 0 until arr.length()) {
                            val fObj = arr.optJSONObject(fi) ?: continue
                            val fPath = fObj.optString("path")
                            val lineCount = fObj.optString("content").lines().size
                            smallModelSkeletonGuidance(cur, fPath, lineCount)?.let { hints += it }
                        }
                        if (hints.isNotEmpty()) {
                            result = result.copy(content = "${result.content}\n\n${hints.joinToString("\n")}")
                        }
                    }
                }
            }
            history += result
            ui.update()
            // Araç salt okunur reddettiyse oturumu yükselt; kalan çağrılar bir sonraki adımda yeniden denenebilir.
            if (result.isError && ReadOnlyMismatchRecovery.isMismatch(result.content, writeIntent, ro)) {
                calls.drop(i + 1).forEach { history += ChatMessage.ToolResult(it.id, it.name, "Yetki yükseltildi; sonraki adımda yeniden çağrılabilir.", true) }
                if (tryUpgrade("araç yazmayı salt okunur gerekçesiyle reddetti")) break
                history += ChatMessage.Notice(ReadOnlyMismatchRecovery.statusLine(ReadOnlyMismatchRecovery.Action.HANDOFF),
                    "Araç yazmayı reddetti; görev yazma yetkili Uygulayıcı'ya devredildi.")
                ui.update()
                return null
            }
            val wasFailing = consecutiveFailures > 0
            consecutiveFailures = if (result.isError && !rejected) consecutiveFailures + 1 else 0
            if (wasFailing && consecutiveFailures == 0) loopResolvedErrors++
            if (result.isError && !rejected) {
                activeWatchdog?.recordFailure(result.content.take(200))
                val digest = com.suarez.coder.mesh.FailureRootCauseExtractor.extract(result.content)
                if (digest.isNotBlank()) runFailedDigests += digest
                if (consecutiveFailures == 1) wheelFirstCompileOrTestFail = true
                wheelRepeatedErrorCount = consecutiveFailures
                runCatching {
                    wheelBus.publishToHub(
                        node = com.suarez.coder.wheel.WheelNode.WORKER,
                        kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.ERROR,
                        title = "Araç Hatası: ${call.name}",
                        content = digest.ifBlank { result.content.take(500) },
                    )
                }
                notifyWheelTelemetry()
            } else {
                wheelRepeatedErrorCount = consecutiveFailures
            }
            val breakerDecision = runwayBreaker.observeTurn(
                newPassingTests = loopPassingTests,
                resolvedErrors = loopResolvedErrors,
                newlyCompletedFiles = runCompletedFiles,
                spentUsd = (sessionCost(history) - loopStartCostUsd).coerceAtLeast(0.0),
            )
            if (breakerDecision.tripped && !isEvolutionSession) {
                runCostBreakerTripped = true
                val handoffToArchitect = if (unattended) {
                    true
                } else {
                    ui.confirm(
                        "⚡ Maliyet Sigortası",
                        "${breakerDecision.summary}\n\nKilitli Mimara (${architectRef().model}) devredilsin mi?",
                        "Kilitli Mimara Devret",
                        "Durdur",
                    )
                }
                if (!handoffToArchitect) {
                    calls.drop(i + 1).forEach { history += ChatMessage.ToolResult(it.id, it.name, "İptal edildi: maliyet sigortası.", true) }
                    history += ChatMessage.Notice("🛑 Maliyet sigortası: kullanıcı durdurdu.", breakerDecision.summary)
                    return null
                }
                cur = architectRef()
                think = architectThinking()
                history += ChatMessage.Notice("⚡ Maliyet sigortası: Kilitli Mimara (${cur.model}) devredildi", breakerDecision.summary)
                ui.update()
            }
            if (consecutiveFailures >= 2) raiseThinking("üst üste hata")
            if (consecutiveFailures >= Agent.MAX_CONSECUTIVE_FAILURES && !isEvolutionSession) {
                // Önce SelfHealingLadder ile kademeli onarım + gerekirse Kilitli Mimar devralması (EscalationPacket + high-think)
                if (filesDir != null) {
                    val packetErr = "Hedef: $activeUserGoal\nSon hata:\n${result.content.take(1_500)}"
                    val healed = runCatching { healWithLadder(packetErr, emptyMap(), history, ui) }.getOrNull()
                    if (healed != null && healed.resolved) {
                        history += ChatMessage.Notice("🪜 ${healed.timelineNotice()}")
                        consecutiveFailures = 0
                        ui.update()
                    }
                }
                // Climb the user's model chain before asking (only if current role is not locked).
                if (!com.suarez.coder.llm.RoleBindingResolver.isRoleStringLocked(settings, role, botProfile)) {
                    Escalation.next(escalationChain(), cur)?.let { up ->
                        history += ChatMessage.Notice("${Agent.MAX_CONSECUTIVE_FAILURES} başarısız deneme: daha güçlü modele geçiliyor (${up.model})")
                        cur = up
                        consecutiveFailures = 0
                        ui.update()
                    }
                }
            }
            if (consecutiveFailures >= Agent.MAX_CONSECUTIVE_FAILURES) {
                val ok = ui.confirmKind(
                    ConfirmKind.CONTINUE_AFTER_FAILURE,
                    "${Agent.MAX_CONSECUTIVE_FAILURES} deneme üst üste başarısız",
                    "Ajan aynı hatayı tekrarlıyor olabilir; devam etmek maliyeti artırır.\n\nSon hata:\n${result.content.take(800)}\n\nDevam edilsin mi?",
                    "Devam et", "Durdur",
                )
                if (!ok) {
                    // Every tool call must get an answer, or the next request is rejected.
                    calls.drop(i + 1).forEach { history += ChatMessage.ToolResult(it.id, it.name, "İptal edildi: kullanıcı durdurdu.", true) }
                    history += ChatMessage.Notice("${Agent.MAX_CONSECUTIVE_FAILURES} başarısız denemeden sonra durduruldu.")
                    return null
                }
                consecutiveFailures = 0
            }
        }
        if (stopCall != null) return stopCall
        lastTurnWasReadOnlyOnly = !stepHadNonRead
    }
    history += ChatMessage.Notice("Adım sınırına (${settings.maxSteps}) ulaşıldı. Devam etmek için \"devam et\" yazın.", code = com.suarez.coder.llm.NoticeCode.STEP_LIMIT)
    return null
    } finally {
        activeLoopModelRef = null
        watchdogProse = false
    }
}

/** Sıfır-maliyet şelalesi etkinse önce ücretsiz kotalardan, yoksa verimli ücretli adaydan seçer (Mimar kilitli kalır). */
internal fun Agent.waterfallNext(current: ModelRef, excluded: Set<String>, preferFree: Boolean = true): ModelRef? {
    if (!settings.zeroCostWaterfallEnabled) return null
    if (com.suarez.coder.llm.RoleBindingResolver.isLocked(settings, com.suarez.coder.data.AgentRole.IMPLEMENTER, botProfile?.endpointBinding)) {
        return null
    }
    val architect = architectRef()
    val domain = com.suarez.coder.evolution.CostToGreenScorer.classify(emptyList(), "")
    val ctgMap = costToGreen?.scores(domain).orEmpty().associateBy { it.modelId.lowercase() }
    val configuredFree = settings.freeQuotaFallbackModels
        .split(',', '\n', ';')
        .mapNotNull { ModelRef.parse(it.trim()) }
    val poolRefs = (configuredFree + freeCandidates() + escalationChain() + listOfNotNull(escalationRef()))
        .distinctBy { it.key }
        .filter {
            it.key !in excluded &&
                it.key != current.key &&
                it.key != architect.key &&
                settings.keyFor(it.provider).isNotBlank() &&
                (!settings.freeOnlyMode || isFreeModel(it))
        }
    if (poolRefs.isEmpty()) return null
    val buckets = poolRefs.map { ref ->
        val score = ctgMap[ref.key.lowercase()]?.let { costToGreen?.selectionScore(it) }
            ?: ctgMap[ref.model.lowercase()]?.let { costToGreen?.selectionScore(it) }
            ?: 0.5
        val tier = if (isFreeModel(ref)) com.suarez.coder.cost.ZeroCostWaterfallRouter.BucketTier.CLOUD_FREE_QUOTA
        else com.suarez.coder.cost.ZeroCostWaterfallRouter.BucketTier.PAID_IMPLEMENTER
        com.suarez.coder.cost.ZeroCostWaterfallRouter.EndpointBucket(
            id = ref.key,
            modelId = ref.key,
            tier = tier,
            costToGreenScore = score,
        )
    }
    val kind = if (preferFree) com.suarez.coder.cost.ZeroCostWaterfallRouter.TaskKind.SIMPLE_CODE
    else com.suarez.coder.cost.ZeroCostWaterfallRouter.TaskKind.HIGH_RISK_COMPLEX
    val chosen = waterfall.selectNext(
        taskKind = kind,
        waterfallEnabled = settings.zeroCostWaterfallEnabled,
        lockedArchitectModelId = architect.key,
        buckets = buckets,
    ).bucket?.modelId ?: return null
    return ModelRef.parse(chosen)?.takeIf { it.key != architect.key }
}

/**
 * Another implementer from the cost-to-green window, else the user's escalation model.
 * The locked architect id is never returned.
 */
internal fun Agent.backupImplementer(current: ModelRef): ModelRef? {
    if (com.suarez.coder.llm.RoleBindingResolver.isLocked(settings, com.suarez.coder.data.AgentRole.IMPLEMENTER, botProfile?.endpointBinding)) {
        return null
    }
    val architect = architectRef()
    waterfallNext(current, setOf(current.key), preferFree = settings.freeOnlyMode)?.let { return it }
    val domain = com.suarez.coder.evolution.CostToGreenScorer.classify(emptyList(), "")
    val ranked = costToGreen?.scores(domain).orEmpty().filter {
        !it.modelId.equals(current.model, true) && !it.modelId.equals(architect.model, true) &&
            !it.modelId.equals(architect.key, true) && !it.coolingDown && it.n > 0
    }
    val picked = ranked.maxByOrNull { costToGreen?.selectionScore(it) ?: 0.0 }?.modelId
    val fromScore = picked?.let { ModelRef.parse(it) ?: ModelRef.parse("gemini/$it") }
        ?.takeIf { !settings.freeOnlyMode || isFreeModel(it) }
    val next = fromScore ?: escalationRef() ?: settings.modelCatalog.mapNotNull { ModelRef.parse(it) }.firstOrNull {
        it.key != current.key && it.key != architect.key &&
            settings.keyFor(it.provider).isNotBlank() && (!settings.freeOnlyMode || isFreeModel(it))
    }
    if (next == null || next.key == architect.key || next.key == current.key) return null
    if (settings.keyFor(next.provider).isBlank()) return null
    if (settings.freeOnlyMode && !isFreeModel(next)) return null
    return next
}

/** Returns the result and whether the user rejected it. */
internal suspend fun Agent.executeTool(call: ToolCall, readOnly: Boolean, allowOps: Boolean, ui: AgentUi, role: String? = null): Pair<ChatMessage.ToolResult, Boolean> {
    val t0 = System.currentTimeMillis()
    return executeToolTimed(call, readOnly, allowOps, ui, role).also { (r, _) ->
        val name = if (call.name == "run_cloud_tool") "run_cloud_tool:" + call.args.optString("tool") else call.name
        span(Span.kindOfTool(call.name), name, t0, ok = !r.isError)
    }
}

/** Tools with side effects: anything the registry asks approval for, plus shells and scripts. */
internal fun Agent.isWriteTool(call: ToolCall): Boolean =
    tools.needsApproval(call) || call.name in setOf("vps_run_shell", "run_batch_script", "github_api", "patch_file",
        "github_write_files", "github_apply_diff", "codemod", "run_cloud_tool") ||
        call.name.contains("commit") || call.name.contains("push") || call.name.contains("merge") || call.name.contains("write")

internal suspend fun Agent.executeToolTimed(call: ToolCall, readOnly: Boolean, allowOps: Boolean, ui: AgentUi, role: String?): Pair<ChatMessage.ToolResult, Boolean> {
    val vpsActive = (call.name == "ci_wait" || call.name == "run_cloud_tool") &&
        settings.executionBackend == "sandbox" && settings.sandboxUrl.isNotBlank()
    ui.status(when {
        call.name == "ci_wait" && vpsActive -> "Sıcak VPS uyandırılıyor..."
        call.name == "ci_wait" -> "GitHub Actions derlemesi bekleniyor"
        vpsActive -> "Sıcak VPS üzerinde çalıştırılıyor: ${call.name}"
        else -> "Araç çalışıyor: ${call.name}"
    })
    return try {
        val method = call.args.optString("method").ifBlank { null }
        if (call.name in modeDeniedTools) {
            return ChatMessage.ToolResult(call.id, call.name, "Bu modda ${call.name} kullanılamaz (mod kısıtı).", true) to false
        }
        botProfile?.let { profile ->
            com.suarez.coder.bots.BotPolicyGateway.enforceToolAllowedOrThrow(profile, call.name, method)
        }
        if (unattended) unattendedDenied(call.name, method)?.let { return ChatMessage.ToolResult(call.id, call.name, it, true) to false }
        // Hard rules (prompt injection, auto-approve): dangerous API calls and writes to unknown repos always ask.
        securityQuestion(call, method)?.let { (title, body) ->
            if (unattended || isEvolutionSession) return ChatMessage.ToolResult(call.id, call.name, "Güvenlik: $title gözetimsiz çalışmada yapılamaz.", true) to false
            if (!ui.confirmKind(ConfirmKind.SECURITY, title, body, "Yine de yap", "İptal")) {
                return ChatMessage.ToolResult(call.id, call.name, "Kullanıcı güvenlik onayı vermedi: $title. Bunu neden yapmak istediğini kullanıcıya açıkla.", true) to true
            }
            call.args.optString("repo").takeIf { it.isNotBlank() }?.let { safety.confirmedRepos += tools.normalizeRepo(it).lowercase() }
        }
        val denied = (if (role in ToolRegistry.ARCHITECT_ROLES) ToolRegistry.architectDenied(call.name, method) else null)
            ?: ToolRegistry.accessError(call.name, method, readOnly, allowOps)
        if (denied == null && tools.needsApproval(call) && !settings.autoApprove &&
            !ui.confirmKind(ConfirmKind.TOOL_PERMISSION, "İzin ver: ${call.name}", "Bu işlem GitHub'da değişiklik yapacak.\n\n" + call.args.toString(2).take(20_000))
        ) {
            ChatMessage.ToolResult(call.id, call.name, "Kullanıcı bu işlemi reddetti. Ne yapmak istediğini kullanıcıya sor.", true) to true
        } else {
            // Onay adımından SONRA ağ/stream kesicisini devreye al (ağır dosya yazma ve Gradle araçları 180 sn; diğerleri 60 sn).
            val dog = kotlin.coroutines.coroutineContext[com.suarez.coder.orchestrator.OrchestratorBase.WheelWorkDispatchContext]?.workerWatchdog
                ?: activeWatchdog
                ?: ExecutionWatchdog()
            val toolIdleMs = ExecutionWatchdog.idleTimeoutForTool(call.name, call.args.toString())
            val rawOut = dog.runWithIdleBreaker(
                operationName = "Araç:${call.name}",
                idleTimeoutMs = toolIdleMs,
                // A tool that writes (commit, shell, batch script, PR...) is never re-run after an idle timeout: the
                // first attempt may have done its work, and a second shell or commit is not harmless.
                maxRetries = if (isWriteTool(call)) 0 else ExecutionWatchdog.MAX_CLEAN_SOCKET_RETRIES,
                onRetry = { _, _ ->
                    ui.status("${call.name}: ${toolIdleMs / 1000L} sn yanıtsız · temiz soketle yeniden deneniyor")
                },
            ) { _, _, heartbeat ->
                tools.onToolHeartbeat = heartbeat
                if (vpsActive) tools.onVpsPhase = { m -> heartbeat(); ui.status(m) }
                try {
                    tools.execute(call, readOnly, allowOps, role)
                } finally {
                    tools.onToolHeartbeat = null
                }
            }
            ChatMessage.ToolResult(call.id, call.name, rawOut) to false
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ChatMessage.ToolResult(call.id, call.name, e.message ?: e.toString(), true) to false
    } finally {
        tools.onToolHeartbeat = null
        ui.status(null)
    }
}

/**
 * Best-of-N Worktree Turnuvası: verilen aday yamaları (isteğe bağlı olarak VPS izole `git worktree`
 * + canlı derleyici tanılaması ile) paralel doğrular ve kazanan yamayı döndürür.
 */
suspend fun Agent.runCandidateTournament(
    repo: String,
    branch: String,
    candidates: List<WorktreeTournament.PatchCandidate>,
    beforeFiles: Map<String, String?> = emptyMap(),
    useVpsWorktrees: Boolean = settings.tournamentEnabled,
    immunityStore: com.suarez.coder.security.ArchitecturalImmunity.Store? = null,
): WorktreeTournament.TournamentOutcome {
    val invariants = runCatching { guards.invariantsForRepo(repo, branch) }.getOrDefault(emptyList())
    val verifier = if (useVpsWorktrees) {
        WorktreeTournament.hotSandboxVerifier(tools.hotBackend(), repo, branch)
    } else null
    return WorktreeTournament.evaluateAndSelect(
        candidates = candidates,
        beforeFiles = beforeFiles,
        invariants = invariants,
        immunityStore = immunityStore,
        vpsVerifier = verifier,
    )
}

/**
 * Paralel Alt-Ajan Dağıtıcısı (`parallel_subagents`): bağımsız araştırma/analiz alt görevlerini
 * salt okunur izole ajanlara eşzamanlı dağıtıp bulguları tek turda toplar.
 */
suspend fun Agent.runParallelSubagents(tasks: List<ToolRegistry.SubagentTask>): String {
    val bounded = tasks.filter { it.goal.isNotBlank() }.take(3)
    if (bounded.isEmpty()) return "Geçerli alt-ajan görevi verilmedi."
    val workerRef = freeCandidates().firstOrNull { settings.keyFor(it.provider).isNotBlank() } ?: editorRef()
    val roSpecs = tools.readOnlySpecs.filter { it.name != "parallel_subagents" && it.name != "submit_plan" }
    val noopUi = object : AgentUi {
        override fun update() = Unit
        override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
    }
    val sys = "Sen salt okunur paralel araştırma alt-ajanısın. Yalnızca okuma araçlarını kullan ve 3 tur içinde kısa, kanıta dayalı yanıt ver."
    val results = kotlinx.coroutines.coroutineScope {
        bounded.mapIndexed { idx, task ->
            async {
                runCatching {
                    val subHistory = mutableListOf<ChatMessage>(
                        ChatMessage.User(buildString {
                            append("Rol: ").append(task.role.ifBlank { "Araştırmacı-${idx + 1}" }).append('\n')
                            append("Görev: ").append(task.goal)
                            if (task.paths.isNotEmpty()) append("\nOdak yollar: ").append(task.paths.joinToString(", "))
                        }),
                    )
                    var lastText = ""
                    for (step in 1..3) {
                        val reply = callModel(
                            subHistory, subHistory, workerRef, "subagent", sys, roSpecs, noopUi,
                            useCache = false, maxOut = settings.maxOutEditor,
                        )
                        subHistory += reply
                        if (reply.text.isNotBlank()) lastText = reply.text
                        if (reply.toolCalls.isEmpty()) break
                        for (call in reply.toolCalls.take(4)) {
                            val out = runCatching {
                                tools.execute(call, readOnly = true, allowOps = false, role = "subagent")
                            }.getOrElse { "Hata: ${it.message}" }
                            subHistory += ChatMessage.ToolResult(call.id, call.name, out.take(6_000))
                        }
                    }
                    if (lastText.isBlank()) {
                        subHistory += ChatMessage.User("Şimdiye kadar topladıklarınla net özeti yaz.")
                        val reply = callModel(
                            subHistory, subHistory,
                            workerRef, "subagent", sys, emptyList(), noopUi,
                            useCache = false, maxOut = settings.maxOutEditor,
                        )
                        lastText = reply.text
                    }
                    "### Alt-Ajan ${idx + 1} [${task.role.ifBlank { "Worker" }}]\n${lastText.trim().take(2_000)}"
                }.getOrElse { e ->
                    "### Alt-Ajan ${idx + 1} [${task.role}]\nHata: ${e.message ?: e.toString()}"
                }
            }
        }.map { it.await() }
    }
    return results.joinToString("\n\n")
}

/**
 * Paralel Yazıcı Swarm (`parallel_swarm`): en fazla 3 çakışmasız dosya grubunu eşzamanlı
 * `ArchitectEditor` işçileriyle düzenler, birleştirilmiş yamayı VPS worktree + güvenlik/imza
 * kapılarından geçirip TEK atomik GitHub commit'i olarak yazar.
 */
suspend fun Agent.runParallelSwarm(
    repo: String,
    branch: String,
    base: String?,
    message: String,
    tasks: List<ToolRegistry.SubagentTask>,
): String {
    val bounded = tasks.filter { it.goal.isNotBlank() && it.paths.isNotEmpty() }.take(3)
    if (bounded.isEmpty()) throw com.suarez.coder.tools.ToolException("parallel_swarm için her görevde geçerli goal ve paths bulunmalıdır.")

    val seen = HashSet<String>()
    for (t in bounded) {
        for (raw in t.paths) {
            val clean = raw.trim().removePrefix("./").removePrefix("/")
            if (!seen.add(clean)) {
                throw com.suarez.coder.tools.ToolException("Swarm görevlerinde çakışan dosya yolu: $clean (her dosya tek işçiye atanmalı)")
            }
        }
    }

    val editor = ArchitectEditor(this)
    val noopUi = object : AgentUi {
        override fun update() = Unit
        override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
    }

    val ringPlan = wheelController.planConcentricExecution(
        subtaskFileGroups = bounded.map { it.paths },
        requestedMaxParallel = bounded.size.coerceIn(1, 3),
    )
    if (ringPlan.useParallelOuterRing) {
        runCatching {
            wheelBus.broadcastContextSnapshot(
                staticAgentPrefix = staticWheelPromptPrefix(),
                mmu = tools.memoryMmu,
                query = message,
            )
        }
    }
    notifyWheelTelemetry()
    val outerWorkerRef = if (ringPlan.useParallelOuterRing) resolveOuterRingWorkerRef() else null

    data class WorkerOut(
        val role: String,
        val outcome: ArchitectEditor.Outcome,
        val paths: List<String>,
        val originals: Map<String, String?>,
        val state: Map<String, String?>,
    )

    val workerOuts = tools.memoryMmu.ledger.executeLockGuardedTasks(
        tasks = bounded,
        workerIdOf = { "swarm-${it.role.ifBlank { "worker" }}" },
        filesOf = { it.paths },
        maxParallel = if (ringPlan.useParallelOuterRing) ringPlan.parallelWorkerLanes else 1,
    ) { task ->
        val paths = task.paths.map { it.trim().removePrefix("./").removePrefix("/") }.distinct()
        val planFiles = paths.map { p -> PlanFile(p, "modify", task.goal) }
        val planText = editor.planTextFor(message, "[${task.role}] ${task.goal}", planFiles)
        val originals = LinkedHashMap<String, String?>()
        val state = LinkedHashMap<String, String?>()
        val outputs = StringBuilder()
        val h = mutableListOf<ChatMessage>()
        val snap = if (ringPlan.useParallelOuterRing) {
            wheelBus.consumeBroadcastSnapshot("swarm-${task.role.ifBlank { "worker" }}")
        } else null
        val outcome = editor.editFiles(
            history = h,
            ui = noopUi,
            planText = planText,
            files = planFiles,
            repo = repo,
            branch = branch,
            base = base,
            originals = originals,
            state = state,
            outputs = outputs,
            sharedPrefixSnapshot = snap?.renderedSharedPrefix,
            workerRefOverride = outerWorkerRef,
            isOuterParallelWorker = ringPlan.useParallelOuterRing,
        )
        if (outcome.ok) {
            tools.memoryMmu.ledger.recordModifiedFiles(paths)
        }
        WorkerOut(task.role, outcome, paths, originals, state)
    }
    notifyWheelTelemetry()

    val failed = workerOuts.filter { !it.outcome.ok }
    if (failed.isNotEmpty()) {
        throw com.suarez.coder.tools.ToolException(
            "Swarm işçisi başarısız, commit yapılmadı:\n" +
                failed.joinToString("\n") { "- [${it.role}]: ${it.outcome.text}" },
        )
    }

    val mergedBefores = LinkedHashMap<String, String?>()
    val staged = ArrayList<Triple<String, String?, String?>>()
    val workerSummaries = ArrayList<String>()
    for (w in workerOuts) {
        var touched = 0
        for (p in w.paths) {
            val before = w.originals[p]
            val after = w.state[p]
            if (after != null && after != before) {
                mergedBefores[p] = before
                staged += Triple(p, before, after)
                touched++
            }
        }
        workerSummaries += "- [${w.role}]: $touched dosya güncellendi (${w.paths.joinToString()})"
    }
    if (staged.isEmpty()) return "Swarm tamamlandı ancak değiştirilen dosya yok."

    // Birden fazla dosya VPS'de birlikte doğrulanacaksa, worktree tanılama + tüm kapıları çalıştırıp tek commit yap.
    val commitRes = tools.verifyAndCommitBatch(repo, branch, base, message, staged, mergedBefores)
    return "[Paralel Swarm · ${workerOuts.size} işçi · ${staged.size} dosya birleştirildi]\n" +
        workerSummaries.joinToString("\n") + "\n$commitRes"
}

/**
 * ErrorScopedContextSlicer ($0, tüm modeller): başarısız Gradle/Kotlin derleme loglarını
 * ±15 satır + hata satırı + sembol imzası penceresine kırpar; gürültülü logları temizler.
 * Sabit sistem önekine asla dokunmaz (yalnızca tur içi mesajlara eklenir).
 */
internal fun Agent.sliceCompileErrorContext(
    gradleLog: String,
    sourceByPath: Map<String, String> = tools.dependencyGraph.sources(),
    repoRoot: String = "",
): String? {
    if (gradleLog.isBlank() || sourceByPath.isEmpty()) return null
    var sliced = com.suarez.coder.evolution.ErrorScopedContextSlicer.slice(gradleLog, sourceByPath, repoRoot)
    if (sliced.windowLines.isEmpty()) {
        val matchPath = Regex("""\b([A-Za-z0-9_/.]+\.kt):\d+:\d+: (?:error|warning):""")
            .find(gradleLog)?.groupValues?.get(1)?.trimStart('/')
        if (!matchPath.isNullOrBlank()) {
            val matchedEntry = sourceByPath.entries.firstOrNull { (k, _) ->
                val normK = k.trimStart('/')
                matchPath == normK || matchPath.endsWith("/$normK")
            }
            if (matchedEntry != null) {
                val augmented = LinkedHashMap<String, String>(sourceByPath)
                augmented[matchPath] = matchedEntry.value
                sliced = com.suarez.coder.evolution.ErrorScopedContextSlicer.slice(gradleLog, augmented, repoRoot)
            }
        }
    }
    if (sliced.windowLines.isEmpty()) return null
    return buildString {
        appendLine("[ErrorScopedContextSlicer · ±15 satır · ${sliced.gradleNoiseLinesStripped} gürültü satırı temizlendi]")
        appendLine("Hata: ${sliced.errorLine}")
        if (sliced.symbolSignature.isNotBlank()) appendLine("Sembol: ${sliced.symbolSignature}")
        appendLine("```kotlin")
        sliced.windowLines.forEach { (ln, src) -> appendLine("$ln: $src") }
        append("```")
    }
}

/**
 * DeterministicKotlinAutoFixer ($0, tüm modeller): Kotlin derleme hatalarından önce
 * paket bildirimi uyumsuzluğu ve belirsiz olmayan eksik import'ları yerel olarak onarır.
 */
internal fun Agent.attemptDeterministicKotlinAutoFix(
    compileLog: String,
    files: MutableMap<String, String>,
    repoRoot: String = "",
): List<Pair<String, com.suarez.coder.evolution.FixReport>> {
    if (files.isEmpty()) return emptyList()
    val appliedFixes = ArrayList<Pair<String, com.suarez.coder.evolution.FixReport>>()
    val unresolvedLines = compileLog.lineSequence().filter { it.contains("Unresolved reference:") }.toList()
    for (path in files.keys.toList()) {
        if (!path.endsWith(".kt", ignoreCase = true)) continue
        var current = files[path] ?: continue
        val pkgFix = com.suarez.coder.evolution.DeterministicKotlinAutoFixer.fixPackageMismatch(path, current, repoRoot)
        if (pkgFix.applied && pkgFix.after != null) {
            current = pkgFix.after
            files[path] = current
            appliedFixes += path to pkgFix
        }
        val fileName = path.substringAfterLast('/')
        for (errLine in unresolvedLines) {
            val matchesPath = errLine.contains(path) || errLine.contains(fileName) || files.size == 1
            if (!matchesPath) continue
            val impFix = com.suarez.coder.evolution.DeterministicKotlinAutoFixer.addMissingImports(
                compileErrorLine = errLine,
                fileText = current,
                indexer = tools.symbolIndex,
                repoRoot = repoRoot,
            )
            if (impFix.applied && impFix.after != null) {
                current = impFix.after
                files[path] = current
                appliedFixes += path to impFix
            }
        }
    }
    return appliedFixes
}

/**
 * RepoExemplarInjector (YALNIZCA free/small modeller): hedefle aynı uzantıdan ≤25 satırlık
 * dinamik repo örneği döndürür; ücretli/frontier modellerde derhal null döner.
 */
internal fun Agent.smallModelExemplarBlock(
    ref: ModelRef,
    targetPaths: Collection<String>,
    repoFiles: Map<String, String> = tools.dependencyGraph.sources(),
): String? {
    if (!isFreeOrSmallModel(ref) || targetPaths.isEmpty() || repoFiles.isEmpty()) return null
    for (path in targetPaths) {
        val ctx = com.suarez.coder.evolution.RepoExemplarInjector.context(
            path = path,
            repoFiles = repoFiles,
            maxLines = com.suarez.coder.evolution.RepoExemplarInjector.MAX_LINES,
        )
        if (!ctx.isNullOrBlank()) return ctx
    }
    return null
}

/**
 * SkeletonFirstWriter (YALNIZCA free/small modeller ve >100 satır): önce-iskelet-sonra-doldur
 * rehberi üretir; ücretli/frontier modellerde derhal null döner.
 */
internal fun Agent.smallModelSkeletonGuidance(
    ref: ModelRef,
    path: String,
    estimatedBodyLines: Int,
): String? {
    if (!isFreeOrSmallModel(ref)) return null
    val sk = com.suarez.coder.evolution.SkeletonFirstWriter.skeletonFor(
        path = path,
        freeOrSmallModel = true,
        estimatedBodyLines = estimatedBodyLines,
    ) ?: return null
    return buildString {
        appendLine("[SkeletonFirstWriter · $path (>100 satır için önce iskelet)]")
        if (sk.pkg.isNotBlank()) appendLine("package ${sk.pkg}")
        sk.signatures.forEach { appendLine(it) }
    }.trimEnd()
}

internal fun Agent.appendSmallModelTurnContext(
    messages: List<ChatMessage>,
    ref: ModelRef,
): List<ChatMessage> {
    val lastIdx = messages.indexOfLast { it is ChatMessage.User }
    if (lastIdx < 0) return messages
    val lastMsg = messages[lastIdx] as? ChatMessage.User ?: return messages
    val sources = tools.dependencyGraph.sources()
    val ktGoalPaths = Regex("""[\w./-]+\.kt\b""").findAll(activeUserGoal).map { it.value }.toList()
    val targetPaths = (runCompletedFiles + tools.readGate.readPaths() + ktGoalPaths)
        .filter { it.endsWith(".kt", ignoreCase = true) }
        .distinct()
    if (targetPaths.isEmpty()) return messages
    val additions = ArrayList<String>(2)
    if (!lastMsg.text.contains("Ornek (")) {
        smallModelExemplarBlock(ref, targetPaths, sources)?.let { additions += it }
    }
    if (!lastMsg.text.contains("[SkeletonFirstWriter")) {
        targetPaths.firstNotNullOfOrNull { p ->
            val lineCount = sources[p]?.lines()?.size ?: 0
            smallModelSkeletonGuidance(ref, p, lineCount)
        }?.let { additions += it }
    }
    if (additions.isEmpty()) return messages
    val suffix = "\n\n" + additions.joinToString("\n\n")
    return messages.mapIndexed { idx, m ->
        if (idx == lastIdx && m is ChatMessage.User) m.copy(text = m.text + suffix) else m
    }
}

/**
 * SelfHealingLadder canlı bağlantısı: Kademe 0 ($0 deterministik) → Kademe 1 (ücretsiz aday) →
 * Kademe 2 (uygulayıcı) → Kademe 3 (kesinlikle kullanıcının kilitli Mimar'ı + EscalationPacket + `high` düşünme).
 */
suspend fun Agent.healWithLadder(
    errorLog: String,
    files: Map<String, String>,
    history: MutableList<ChatMessage> = liveHistory ?: ArrayList(),
    ui: AgentUi = liveUi ?: Agent.NoUi,
): com.suarez.coder.repair.SelfHealingLadder.HealingResult {
    val workingFiles = if (files.isEmpty()) {
        files
    } else {
        LinkedHashMap(files).also { mutable ->
            val fixes = attemptDeterministicKotlinAutoFix(errorLog, mutable)
            if (fixes.isNotEmpty() && !isEvolutionSession) {
                history += ChatMessage.Notice(
                    "⚡ DeterministicKotlinAutoFixer ($0 pre-retry)",
                    fixes.joinToString("\n") { (p, r) -> "- $p: ${r.summary}" },
                )
            }
        }
    }
    val archResolved = com.suarez.coder.llm.RoleBindingResolver.resolve(settings, com.suarez.coder.data.AgentRole.ARCHITECT)
    val arch = archResolved.ref
    val implResolved = com.suarez.coder.llm.RoleBindingResolver.resolve(
        settings,
        com.suarez.coder.data.AgentRole.IMPLEMENTER,
        botBinding = botProfile?.endpointBinding,
    )
    val digest = com.suarez.coder.mesh.FailureRootCauseExtractor.extract(errorLog)
    val rawPacket = com.suarez.coder.mesh.HandoffPacket(
        taskId = "heal-${errorLog.hashCode().toUInt()}",
        goalSummary = activeUserGoal.ifBlank { "Otonom onarım" },
        targetFiles = workingFiles.keys.take(4).map { com.suarez.coder.mesh.TargetRange(it, 1, 80) },
        rootCauseDigest = digest,
    )
    val basePacket = runCatching {
        callGraphBundler.bundle(rawPacket, focusSymbols = workingFiles.keys.map { it.substringAfterLast('/').substringBefore('.') })
    }.getOrDefault(rawPacket)
    val errCacheHit = runCatching {
        semanticDecisionCache?.lookup(
            queryText = digest.ifBlank { errorLog.take(400) },
            repo = tools.activeRepo(),
            kind = com.suarez.coder.mesh.SemanticDecisionCache.RequestKind.COMPILE_ERROR,
        )
    }.getOrNull()
    val enrichedPacket = if (errCacheHit != null) {
        semanticDecisionCache?.injectIntoHandoff(basePacket, errCacheHit) ?: basePacket
    } else basePacket
    val ladder = com.suarez.coder.repair.SelfHealingLadder(
        microConsultChannel = microConsultChannel,
        tier3LockedArchitect = { lockedId, err, targetFiles ->
            val lockedRef = if (archResolved.locked) archResolved.ref else (ModelRef.parse(lockedId) ?: arch)
            val packet = buildString {
                appendLine("[ESCALATION PACKET]")
                appendLine(enrichedPacket.toCompactPrompt(maxChars = 1_600))
                appendLine("Hata / Stderr:\n${err.take(2_500)}")
                if (targetFiles.isNotEmpty()) {
                    appendLine("Dosyalar:")
                    targetFiles.entries.take(4).forEach { (p, body) ->
                        appendLine("### $p\n${body.take(1_500)}")
                    }
                }
            }
            val scratch = ArrayList<ChatMessage>()
            val reply = runCatching {
                callModel(
                    history = history,
                    messages = scratch + ChatMessage.User(packet),
                    ref = lockedRef,
                    role = "architect",
                    system = "Kilitli Mimar olarak hata kök nedenini teşhis et. Yalnızca {\"path\":\"updated content\"} JSON nesnesi veya net çözüm üret.",
                    toolSpecs = emptyList(),
                    ui = ui,
                    useCache = false,
                    maxOut = settings.maxOutEditor,
                    thinking = "high",
                )
            }.getOrNull()
            val raw = reply?.text?.trim().orEmpty()
            val updated = runCatching {
                val obj = JSONObject(raw.substringAfter('{', "").let { "{$it" }.substringBeforeLast('}', "") + "}")
                buildMap<String, String> { obj.keys().forEach { k -> put(k, obj.optString(k)) } }
            }.getOrNull()?.takeIf { it.isNotEmpty() }
            updated to 0.0
        },
    )
    val repo = tools.activeRepo()
    val branch = context.ref ?: settings.defaultBranch
    val invariants = runCatching { guards.invariantsForRepo(repo, branch) }.getOrDefault(emptyList())
    val lockedBindings = buildMap {
        putAll(settings.roleRoutingMatrix.bindings)
        if (implResolved.locked) {
            put(
                com.suarez.coder.data.AgentRole.IMPLEMENTER,
                com.suarez.coder.data.RoleEndpointBinding(implResolved.ref.provider, implResolved.ref.model, implResolved.effortOverride, true),
            )
        }
    }
    return ladder.heal(
        errorLog,
        workingFiles,
        lockedArchitectModelId = arch.key,
        invariants = invariants,
        handoffPacket = enrichedPacket,
        lockedRoleBindings = lockedBindings,
    ).also { res ->
        if (res.tier == com.suarez.coder.repair.SelfHealingLadder.Tier.TIER_2_5_MICRO_CONSULT) {
            runMicroConsultUsed = true
        }
        if (res.resolved) {
            com.suarez.coder.mesh.PostMortemLessonExtractor.recordIfResolved(
                store = memoryStore,
                repoKey = repo,
                tierTag = res.tier.label,
                errorDigest = digest,
                fixSummary = res.summary,
                relatedFiles = workingFiles.keys.take(4).toList(),
                multimodal = multimodalMemory,
            )
        }
    }
}

/** Sends a tiny request to a model and reports latency or the error, to diagnose hangs and wrong settings. */
suspend fun Agent.ping(ref: ModelRef): String {
    val started = System.currentTimeMillis()
    return try {
        val r = kotlinx.coroutines.withTimeout(60_000) {
            client(ref).complete("Reply with the single word OK.", listOf(ChatMessage.User("ping")), emptyList(),
                CallOptions(maxOutputTokens = 64, minimalThinking = true))
        }
        val ms = System.currentTimeMillis() - started
        "✓ ${ref.model}: $ms ms" + if (r.message.text.isBlank()) " (boş yanıt)" else ""
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        "✗ ${ref.model}: 60 sn içinde yanıt yok"
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "✗ ${ref.model}: ${e.message?.take(160)}"
    }
}
