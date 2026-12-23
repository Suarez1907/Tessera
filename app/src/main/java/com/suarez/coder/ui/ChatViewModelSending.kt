package com.suarez.coder.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.DurationFormatter
import com.suarez.coder.agent.StopException
import com.suarez.coder.agent.WatchdogStagnationException
import com.suarez.coder.agent.routerRef
import com.suarez.coder.apk.ApkDownloader
import com.suarez.coder.apk.ApkTarget
import com.suarez.coder.bots.AgentBotWorker
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotRunnerPool
import com.suarez.coder.bots.CiRadarMission
import com.suarez.coder.bots.FreeModelRateLimiter
import com.suarez.coder.bots.SupervisorDecision
import com.suarez.coder.bots.SupervisorDecisionType
import com.suarez.coder.ci.CiWatchService
import com.suarez.coder.cost.CostBreakdown
import com.suarez.coder.cost.Ledger
import com.suarez.coder.cost.LedgerEntry
import com.suarez.coder.cost.Pricing
import com.suarez.coder.cost.PricingCatalogSync
import com.suarez.coder.council.ChairmanVerdict
import com.suarez.coder.council.ConsensusState
import com.suarez.coder.council.CouncilClientFactory
import com.suarez.coder.council.CouncilPriceLookup
import com.suarez.coder.council.KonseyConfig
import com.suarez.coder.council.KonseyConfigSeeder
import com.suarez.coder.council.KonseyMessageKind
import com.suarez.coder.council.KonseyPhase
import com.suarez.coder.council.KonseyState
import com.suarez.coder.council.KonseyStore
import com.suarez.coder.council.LiveCouncilOrchestrator
import com.suarez.coder.data.CompactionJournal
import com.suarez.coder.data.ProjectProfile
import com.suarez.coder.data.Provider
import com.suarez.coder.data.SessionMeta
import com.suarez.coder.data.SessionStore
import com.suarez.coder.data.Settings
import com.suarez.coder.decision.Route
import com.suarez.coder.evolution.AdaptiveRouting
import com.suarez.coder.evolution.EvoTier
import com.suarez.coder.evolution.EvolutionEngine
import com.suarez.coder.evolution.EvolutionGuard
import com.suarez.coder.evolution.EvolutionLogEntry
import com.suarez.coder.evolution.EvolutionWorker
import com.suarez.coder.evolution.PendingSelfPr
import com.suarez.coder.evolution.PrState
import com.suarez.coder.evolution.SessionTraceRecorder
import com.suarez.coder.execution.ChatConversation
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.ExecutionModeResolver
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.github.OpenPullRequestWithChecks
import com.suarez.coder.github.PullRequestCiStatus
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Http
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.LlmException
import com.suarez.coder.llm.LlmResponse
import com.suarez.coder.llm.MessageJson
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.OpenRouterCatalog
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.media.ImagePrep
import com.suarez.coder.notifications.CoderMissionNotification
import com.suarez.coder.notifications.TaskNotificationOutcome
import com.suarez.coder.orchestrator.OrchestratorHooks
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.OrchestratorStore
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolRegistry
import com.suarez.coder.util.runCatchingCancellable
import com.suarez.coder.wheel.NpuImpactTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import kotlin.coroutines.coroutineContext

// Sending a message and running the agent turn. State stays in ChatViewModel; these are its methods, kept in their own file.

fun ChatViewModel.acceptDataConsent() {
    settings.dataConsentAccepted = true
    val pending = consentPendingText
    consentPendingText = null
    pending?.let { send(it) }
}

fun ChatViewModel.declineDataConsent() {
    consentPendingText = null
}

/** Where data goes, named for the consent dialog: configured providers plus the VPS and GitHub. */
fun ChatViewModel.dataDestinations(): List<String> =
    buildList {
        com.suarez.coder.data.Provider.entries
            .forEach { p -> if (settings.keyFor(p).isNotBlank()) add(p.label) }
        if (settings.sandboxUrl.isNotBlank()) add("Kendi VPS'in (${settings.sandboxUrl.substringAfter("://").substringBefore('/')})")
        if (settings.githubToken.isNotBlank()) add("GitHub")
    }

/** Returns false when the draft has to stay in the composer. */
fun ChatViewModel.send(text: String): Boolean {
    // First message: nothing leaves the device before the user has seen where it goes (Robolectric tests skip it).
    if (!settings.dataConsentAccepted && !isRobolectricRuntime()) {
        consentPendingText = text
        return true
    }
    // Direct merge/release commands are intercepted before any coding job starts.
    when (val cmd = parseDirectChatCommand(text)) {
        is ChatViewModel.ChatDirectCommand.Merge, is ChatViewModel.ChatDirectCommand.Release -> {
            messages += ChatMessage.User(text.trim())
            save()
            confirmThen(cmd)
            return true
        }

        null -> {
            Unit
        }
    }
    if (running) {
        val hasLiveRun = runs[currentSessionId]?.job?.isActive == true
        val hasLiveVps = vpsJobStreams[currentSessionId]?.isActive == true
        if (hasLiveRun || hasLiveVps) {
            // Who lets every task merge by itself wants a pull request for each, so a new, long task waits in the queue.
            val vpsChat = vpsChats[currentSessionId]?.takeIf { hasDraft(text) && (!settings.autoMergeOnGreenCi || isSteeringMessage(text)) }
            if (vpsChat != null) {
                if (isReadingDocument()) return false
                tellVpsJob(vpsChat, takeDraft(text).message)
                return true
            }
            // A follow-up steers the running work (like a terminal agent); a new, long task still waits in the queue.
            if (text.isNotBlank() && isSteeringMessage(text) && vpsChats[currentSessionId] == null) {
                if (hasLiveRun) {
                    messages += ChatMessage.User(text.trim())
                    steerRun(text)
                    return true
                }
            }
            if (text.isNotBlank()) {
                val pos = enqueueChatPrompt(text)
                messages += ChatMessage.Notice("Sıraya eklendi (#$pos)", text.trim().take(120))
                save(now = true)
            }
            return true
        }
        // Aktif job kalmadıysa takılı kalan running kilidini temizle ve yeni mesajı normal gönder.
        releaseSessionLock(currentSessionId, agent)
    }
    if (isReadingDocument()) return false
    if (!hasDraft(text)) return true
    if (attachments.isNotEmpty() && !picturesGoToRunner() && !visionSupported()) {
        pendingSendText = text
        visionWarning = "Seçili model(ler)den biri görselleri göremiyor. Görseller bu modellere gönderilmez; " +
            "yalnızca bir not eklenir. Yine de gönderilsin mi? Görsel için Gemini veya görsel destekli bir OpenRouter modeli seçin."
        return false
    }
    // Yeni görev başlarken önceki çalışmadan kalan bayat hata kartını temizle.
    runError = null
    doSend(text)
    return true
}

private fun ChatViewModel.hasDraft(text: String): Boolean = text.isNotBlank() || attachments.isNotEmpty() || docs.any { it.text != null }

private fun ChatViewModel.isReadingDocument(): Boolean {
    if (docs.none { it.busy != null }) return false
    docStatus = "Belge hâlâ okunuyor; bitince gönder."
    return true
}

/** The runner shows a picture to the model that works, and when that one is blind, another model tells it what is there. */
private fun ChatViewModel.picturesGoToRunner(): Boolean =
    settings.sandboxUrl.isNotBlank() && runBackendFor(settings.executionMode, settings.npuGuidedVpsExecution, override = null) != RunBackend.PHONE

/** A message sent while work runs: short, or not a new write task of its own. */
internal fun isSteeringMessage(text: String): Boolean {
    val t = text.trim()
    return t.length <= com.suarez.coder.omni.OmniCapabilityRouter.OPEN_TASK_FOLLOW_UP_CHARS ||
        !com.suarez.coder.agent.ReadOnlyMismatchRecovery.hasWriteIntent(t)
}

fun ChatViewModel.steerRun(text: String) {
    val clean = text.trim()
    if (clean.isBlank() || !running) return
    agent.steer(clean)
    messages += ChatMessage.Notice("↪️ Canlı yönlendirme sıraya alındı", clean)
    save(now = true)
}

fun ChatViewModel.answerVisionWarning(send: Boolean) {
    visionWarning = null
    val t = pendingSendText
    pendingSendText = null
    if (send && t != null) doSend(t)
}

/** Models that may read the user's message: the main one, and the editor when routing can pick it. */
internal fun ChatViewModel.visionSupported(): Boolean {
    val refs =
        buildList {
            add(agent.mainRef())
            if (settings.smartRouting) add(agent.editorRef())
        }
    return refs.all { agent.supportsVision(it) }
}

/** What stood in the composer, ready to leave the phone: what looks like a secret is masked, and documents are part of the text. */
private class Draft(
    /** The words as the user meant them, before anything was masked. */
    val body: String,
    val masked: String,
    documents: List<String>,
    images: List<String>,
) {
    val message = ChatMessage.User((listOf(masked) + documents).joinToString("\n\n"), images)
}

/** Empties the composer. */
private fun ChatViewModel.takeDraft(text: String): Draft {
    val images = attachments.toList()
    attachments.clear()
    val documents =
        docs.mapNotNull { d ->
            d.text?.let {
                com.suarez.coder.docs.DocumentReader
                    .block(d.name, it)
            }
        }
    docs.clear()
    docStatus = null
    val body = expandSkillCommand(text.trim()).ifBlank { if (documents.isNotEmpty()) "Ekteki belgeyi oku." else "(Ekran görüntüsüne bak.)" }
    val redacted = if (settings.tier0Redact) tier0().redact(body).masked else body
    return Draft(body, noteOutboundMask(redacted), documents, images)
}

internal fun ChatViewModel.doSend(text: String) {
    previewJob?.cancel()
    preview = null
    agent.prefetchedPaths =
        if (settings.speculativePrefetchEnabled) {
            prefetcher.consumeIfFresh()?.candidatePaths.orEmpty()
        } else {
            emptyList()
        }
    prefetcher.clear()
    val draft = takeDraft(text)
    val body = draft.body
    val masked = draft.masked
    noteIntentHint(body)
    if (settings.tier0Classify && offline() && tier0().classify(body) != com.suarez.coder.edge.Tier0Class.COMPLEX) {
        messages += draft.message
        com.suarez.coder.edge
            .PrepQueue(
                java.io.File(getApplication<Application>().filesDir, "tier0-queue.txt"),
            ).enqueue(tier0().classify(body).name, masked)
        messages += ChatMessage.Notice("Çevrimdışı ön-sınıflandırma kuyruğuna alındı")
        save()
        return
    }
    recordCheckpoint()
    messages += draft.message
    if (com.suarez.coder.qa.CrashLoopRecorder
            .looksLikeCrash(body)
    ) {
        val frames =
            com.suarez.coder.qa.CrashLoopRecorder
                .parseCrashTrace(body)
        if (frames.isNotEmpty()) {
            messages +=
                ChatMessage.ContextBlock(frames.take(20).joinToString("\n") { "${it.file}:${it.line} ${it.symbol}" }, "çökme izi")
        }
    }
    val isOmniTurn =
        isOmniModeActive() ||
            com.suarez.coder.omni.OmniCapabilityRouter
                .hasOmniTrigger(masked)
    val omniDispatch =
        if (isOmniTurn) {
            val bots = runCatching { botProfileStore.all() }.getOrDefault(emptyList())
            com.suarez.coder.bots.OmniBotDispatcher
                .route(
                    prompt = masked,
                    settings = settings,
                    bots = bots,
                    repo = activeSessionTarget.repo,
                    branch = activeSessionTarget.branch,
                    hasAttachments = draft.message.images.isNotEmpty(),
                    previousCapability = lastOmniDecision?.primaryCapability,
                    openTask = com.suarez.coder.session.TaskState.from(messages).open,
                ).also { dispatch ->
                    lastOmniDecision = dispatch.decision
                    messages += dispatch.routeInfo
                }
        } else {
            null
        }
    save()
    // "Hayır, olmadı" right after a run is a correction signal for the previous trace.
    lastTraceId?.takeIf { SessionTraceRecorder.isCorrection(text) }?.let { id ->
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.traces().firstOrNull { it.id == id }?.let { before ->
                val after = before.copy(userCorrection = true)
                evoStore.updateTrace(id) { after }
                manager.relearn(before, after)
            }
        }
    }
    lastTraceId = null
    if (omniDispatch?.useKonsey == true) {
        openKonsey()
        sendKonseyMessage(omniDispatch.cleanPrompt)
        return
    }
    val mode =
        com.suarez.coder.orchestrator.OrchestratorMode
            .of(settings.orchestratorMode)
    val skipSpecForOmni =
        omniDispatch != null && (
            omniDispatch.effectiveReadOnly ||
                omniDispatch.decision.primaryCapability == com.suarez.coder.omni.OmniCapability.DIRECT_CHAT
        )
    if (!skipSpecForOmni &&
        com.suarez.coder.session.SpecApprovalGate
            .needsApproval(settings.specApproval, body, mode)
    ) {
        holdSpec(body)
        return
    }
    val omniRouteOverride =
        when {
            omniDispatch == null -> null
            omniDispatch.effectiveReadOnly -> Route.QUESTION_ONLY
            omniDispatch.decision.primaryCapability == com.suarez.coder.omni.OmniCapability.DIRECT_CHAT -> Route.QUESTION_ONLY
            else -> null
        }
    start(omniRouteOverride, omniDispatch)
}

fun ChatViewModel.addDocuments(uris: List<Uri>) {
    val app = getApplication<Application>()
    for (uri in uris.take(com.suarez.coder.docs.DocumentReader.MAX_DOCS - docs.size)) {
        val name =
            runCatching {
                app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "belge"
        val id = System.nanoTime()
        docs += ChatViewModel.DocAttachment(id, name, busy = "okunuyor")

        fun update(f: (ChatViewModel.DocAttachment) -> ChatViewModel.DocAttachment) {
            val i = docs.indexOfFirst { it.id == id }
            if (i >= 0) docs[i] = f(docs[i])
        }
        viewModelScope.launch {
            val result =
                runCatching {
                    withContext(Dispatchers.IO) {
                        val bytes =
                            app.contentResolver.openInputStream(uri)?.use { s ->
                                val b = s.readBytes()
                                if (b.size >
                                    com.suarez.coder.docs.DocumentReader.MAX_BYTES
                                ) {
                                    throw IllegalStateException("Belge 15 MB'tan büyük.")
                                }
                                b
                            } ?: throw IllegalStateException("Belge açılamadı.")
                        com.suarez.coder.docs.DocumentReader
                            .extract(name, bytes) ?: run {
                            withContext(Dispatchers.Main) { update { it.copy(busy = "bulutta dönüştürülüyor (markitdown)") } }
                            val runner = agent.tools.cloud ?: throw IllegalStateException("Bulut araçları için GitHub token gerekli.")
                            com.suarez.coder.docs
                                .DocsConverter(agent.tools.github, runner)
                                .convert(agent.tools.activeRepo(), name, bytes)
                        }
                    }
                }
            result
                .onSuccess { t -> update { it.copy(text = t, busy = null) } }
                .onFailure { e -> update { it.copy(busy = null, error = e.message?.take(240) ?: "Okunamadı") } }
        }
    }
}

fun ChatViewModel.removeDocument(id: Long) {
    docs.removeAll { it.id == id }
    docStatus = null
}

/** Konsey/Bot bestecileri için: eklenen belgelerin okunmuş metin blokları (henüz gönderilmedi). */
fun ChatViewModel.pendingDocBlocks(): List<String> =
    docs.mapNotNull { d ->
        d.text?.let {
            com.suarez.coder.docs.DocumentReader
                .block(d.name, it)
        }
    }

/** Konsey/Bot gönderiminde belgeler tüketildikten sonra çağrılır. */
fun ChatViewModel.clearPendingDocs() {
    docs.clear()
    docStatus = null
}

/** Ana sohbet transcript'ini Markdown dosyası olarak paylaşır (FileProvider + ACTION_SEND). */
fun ChatViewModel.shareChatTranscript(): String {
    val markdown = ChatTranscriptExporter.formatMarkdown(headerTitle, messages.toList())
    return ChatTranscriptExporter.shareTextFile(
        getApplication(),
        ChatTranscriptExporter.timestampedFileName("tessera-sohbet"),
        markdown,
    )
}

/** Konsey transcript'ini Markdown dosyası olarak paylaşır. */
fun ChatViewModel.shareKonseyTranscript(): String {
    val lines = konseyState.messages.map { it.senderName to it.text }
    val markdown = ChatTranscriptExporter.formatKonseyMarkdown(konseyState.topic, lines)
    return ChatTranscriptExporter.shareTextFile(
        getApplication(),
        ChatTranscriptExporter.timestampedFileName("tessera-konsey"),
        markdown,
    )
}

/** Bot grup odası transcript'ini Markdown dosyası olarak paylaşır. */
fun ChatViewModel.shareBotRoomTranscript(lines: List<Pair<String, String>>): String {
    val markdown = ChatTranscriptExporter.formatBotRoomMarkdown(lines)
    return ChatTranscriptExporter.shareTextFile(
        getApplication(),
        ChatTranscriptExporter.timestampedFileName("tessera-bot-odasi"),
        markdown,
    )
}

/** Resizes picked images on a background thread (long edge ≤ 1568 px, JPEG 80%). */
fun ChatViewModel.addImages(uris: List<Uri>) {
    val room = ImagePrep.MAX_IMAGES - attachments.size
    if (room <= 0) return
    viewModelScope.launch(Dispatchers.IO) {
        for (uri in uris.take(room)) {
            val path = runCatching { ImagePrep.prepare(getApplication(), uri) }.getOrNull() ?: continue
            withContext(Dispatchers.Main) { if (attachments.size < ImagePrep.MAX_IMAGES) attachments += path }
        }
    }
}

fun ChatViewModel.removeImage(path: String) {
    attachments.remove(path)
    runCatching { File(path).delete() }
}

/** Downloads an APK found in the chat; progress and result are exposed in [downloads]. */
fun ChatViewModel.downloadApk(
    url: String,
    target: ApkTarget,
) {
    if (downloads[url] is DownloadState.Running) return
    viewModelScope.launch { fetchApk(url, target) }
}

/** Downloads (or reuses) the APK and returns its file, or null on failure. */
suspend fun ChatViewModel.fetchApk(
    url: String,
    target: ApkTarget,
): File? {
    (downloads[url] as? DownloadState.Ready)?.let { r -> File(r.path).takeIf { it.isFile }?.let { return it } }
    downloads[url] = DownloadState.Running(0)
    val result =
        try {
            val file =
                apkDownloader.download(target) { pct ->
                    viewModelScope.launch {
                        if (downloads[url] is DownloadState.Running) {
                            downloads[url] =
                                DownloadState.Running(pct)
                        }
                    }
                }
            DownloadState.Ready(file.absolutePath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DownloadState.Failed(e.message ?: e.toString())
        }
    downloads[url] = result
    return (result as? DownloadState.Ready)?.let { File(it.path) }
}

/** Stops the current run if any and repeats the last request in Architect mode. Spent cost stays recorded. */
fun ChatViewModel.rerunAsArchitect() {
    val previous = job
    previous?.cancel()
    viewModelScope.launch {
        previous?.join()
        val idx = messages.indexOfLast { it is ChatMessage.User }
        if (idx < 0) return@launch
        val keep = messages.take(idx + 1) + messages.drop(idx + 1).filterIsInstance<ChatMessage.UsageRecord>()
        messages.clear()
        messages.addAll(keep)
        save()
        start(Route.COMPLEX_ARCHITECT)
    }
}

/**
 * Sıkıştırma kilidi: START yazılır, özet başarılıysa SUMMARY, her yolda (hata/durdurma dahil) END.
 * Kilidin kendisi state değiştirmez; yalnızca defteri tutar.
 */
internal suspend fun ChatViewModel.withCompactionLock(
    sessionId: String,
    block: suspend () -> Unit,
) {
    runCatching { compactionJournal.begin(sessionId) }
    try {
        block()
        runCatching { compactionJournal.summary(sessionId, "özet üretildi") }
    } finally {
        // Hata, iptal veya durdurma: kilit her yolda END ile kapanır; orphan START kalmaz.
        runCatching { compactionJournal.end(sessionId) }
    }
}

internal fun ChatViewModel.start(
    override: Route?,
    omniDispatch: com.suarez.coder.bots.OmniBotDispatcher.ResolvedOmniDispatch? = null,
) {
    val capturedSid = currentSessionId
    val capturedAgent = agent
    launchRun { target, work, agentUi ->
        if (omniDispatch != null && omniDispatch.effectiveReadOnly) {
            val roBot =
                omniDispatch.targetBot ?: com.suarez.coder.bots.ResearcherBotProfile
                    .create(target.repo)
            com.suarez.coder.bots.OmniBotDispatcher
                .enforceReadOnlyOnAgent(capturedAgent, roBot)
            omniReadOnlyAgent = capturedAgent
            withCompactionLock(capturedSid) { capturedAgent.run(work, agentUi, Route.QUESTION_ONLY) }
        } else if (omniDispatch != null &&
            omniDispatch.decision.primaryCapability == com.suarez.coder.omni.OmniCapability.DIRECT_CHAT
        ) {
            if (omniReadOnlyAgent === capturedAgent) {
                com.suarez.coder.bots.OmniBotDispatcher
                    .clearReadOnlyOverrideOnAgent(capturedAgent)
                omniReadOnlyAgent = null
            }
            withCompactionLock(capturedSid) { capturedAgent.run(work, agentUi, Route.QUESTION_ONLY) }
        } else {
            if (omniDispatch != null || omniReadOnlyAgent === capturedAgent) {
                com.suarez.coder.bots.OmniBotDispatcher
                    .clearReadOnlyOverrideOnAgent(capturedAgent)
                if (omniReadOnlyAgent === capturedAgent) omniReadOnlyAgent = null
            }
            runOnSelectedBackend(capturedSid, capturedAgent, target, work, agentUi, override)
        }
    }
}

/** Where a normal (non-omni) task runs, from the execution settings. */
internal enum class RunBackend { VPS_PERSISTENT, HYBRID_NPU_VPS, PHONE }

internal fun runBackendFor(
    mode: ExecutionMode,
    npuGuidedVpsExecution: Boolean,
    override: Route?,
): RunBackend =
    when {
        override == null && mode == ExecutionMode.VPS_PERSISTENT -> RunBackend.VPS_PERSISTENT
        override == null && mode == ExecutionMode.HYBRID_PHONE_VPS && npuGuidedVpsExecution -> RunBackend.HYBRID_NPU_VPS
        else -> RunBackend.PHONE
    }

/**
 * Runs a task on the backend the settings select. Used by a fresh send and by a queued task restored after the
 * app restarted, so a restored task goes to the VPS exactly like the original send would have.
 */
internal suspend fun ChatViewModel.runOnSelectedBackend(
    sid: String,
    a: Agent,
    target: ChatSessionTarget,
    work: MutableList<ChatMessage>,
    agentUi: AgentUi,
    override: Route?,
) {
    when (runBackendFor(settings.executionMode, settings.npuGuidedVpsExecution, override)) {
        RunBackend.VPS_PERSISTENT -> runVpsPersistentOrFallback(sid, a, target, work, agentUi, override)
        RunBackend.HYBRID_NPU_VPS -> runNpuGuidedHybridVpsOrFallback(sid, a, target, work, agentUi, override)
        RunBackend.PHONE -> withCompactionLock(sid) { a.run(work, agentUi, override) }
    }
}

internal fun ChatViewModel.activeSingleModelOverride(a: Agent = agent): ModelRef? =
    when {
        a.modelOverride != null -> a.singleRef()
        !settings.architectMode -> a.singleRef()
        else -> null
    }

/** Per-job paid-endpoint cap forwarded to the runner; invalid or non-positive settings fall back to the safe default. */
internal fun vpsJobBudgetUsd(settingBudgetUsd: Double): Double =
    if (settingBudgetUsd.isFinite() && settingBudgetUsd > 0.0) settingBudgetUsd else DEFAULT_VPS_JOB_BUDGET_USD

internal const val DEFAULT_VPS_JOB_BUDGET_USD = 5.0

internal fun ChatViewModel.buildVpsCreateJobRequest(
    a: Agent,
    repo: String,
    baseBranch: String,
    prompt: String,
    npuSemanticHints: org.json.JSONObject? = null,
    conversation: PersistentVpsRunnerClient.Conversation? = null,
): PersistentVpsRunnerClient.CreateJobRequest {
    val singleOverride = activeSingleModelOverride(a)
    return PersistentVpsRunnerClient.CreateJobRequest(
        repo = repo,
        baseBranch = baseBranch,
        prompt = prompt,
        modelBindings =
            PersistentVpsRunnerClient.collectModelBindings(
                settings = settings,
                singleModelOverride = singleOverride,
            ),
        redLines =
            PersistentVpsRunnerClient.RedLines(
                allowAutoMerge = false,
                blockMain = true,
                lockedArchitectModel =
                    PersistentVpsRunnerClient.resolveLockedArchitectModel(
                        settings = settings,
                        singleModelOverride = singleOverride,
                    ),
            ),
        npuSemanticHints = npuSemanticHints,
        maxBudgetUsd = vpsJobBudgetUsd(settings.budgetUsd),
        freeTierMode = settings.freeTierModeEnabled,
        freeTierPool = PersistentVpsRunnerClient.freeTierPoolPayloads(settings),
        // Read-only jobs never run the swarm DAG; the runner also enforces this server-side.
        parallelSwarmEnabled =
            settings.parallelSwarmEnabled &&
                !a.forcedReadOnly &&
                a.botProfile?.sanitized()?.readOnly != true,
        swarmMaxBranches = settings.swarmMaxBranches,
        // Read-only jobs never run the mutation gate; the runner also enforces this server-side.
        mutationGateEnabled =
            settings.mutationGateEnabled &&
                !a.forcedReadOnly &&
                a.botProfile?.sanitized()?.readOnly != true,
        mutationMaxMutants = settings.mutationMaxMutants,
        voiceTranscript = pendingVoiceTranscript.trim().take(600),
        visualProofEnabled = effectiveVisualProofEnabled(),
        // Locked red line: allowAutoMerge stays false (never forwarded as true);
        // autoRelease only fires when the prompt queue is drained.
        allowAutoMerge = false,
        ciInBackground = !settings.autoMergeOnGreenCi,
        autoRelease = settings.autoReleaseOnQueueEnd && pendingChatPrompts.isEmpty(),
        // The measured champion: only values evolution moved off the default, so defaults never override settings.
        tuning =
            runCatching {
                com.suarez.coder.evolution.science.EvolvableConfig
                    .runnerFields(
                        logEvolution.currentConfig(),
                        onlyChangedFrom = com.suarez.coder.evolution.science.EvolvableConfig.DEFAULT,
                    ).takeIf { it.length() > 0 }
            }.getOrNull(),
        conversation = conversation,
    )
}

internal fun ChatViewModel.buildPersistentRunnerClient(baseUrl: String): PersistentVpsRunnerClient {
    val factory = ChatViewModel.testPersistentRunnerFactoryOverride ?: persistentRunnerClientFactory
    return factory?.invoke(baseUrl, settings.sandboxToken)
        ?: PersistentVpsRunnerClient(baseUrl = baseUrl, token = settings.sandboxToken)
}

internal fun ChatViewModel.updateEffectiveModeUi(
    mode: ExecutionMode,
    notice: String?,
    fellBack: Boolean,
) {
    viewModelScope.launch(Dispatchers.Main.immediate) {
        modeOverriddenByFallback = fellBack
        effectiveExecutionMode = mode
        executionModeNotice = notice
        settingsVersion++
    }
}

/**
 * Uses the configured ref when it is a real branch name. A blank ref asks GitHub for
 * `default_branch` instead of assuming `main` (repos whose default is `develop` or `trunk`).
 */
internal suspend fun ChatViewModel.resolveVpsBaseBranch(
    a: Agent,
    repo: String,
    branch: String,
): String {
    VpsBaseBranchResolver.configured(branch, "")?.let { return it }
    if (repo.isBlank() || settings.githubToken.isBlank()) return "main"
    val remote = runCatchingCancellable { withContext(Dispatchers.IO) { a.tools.github.defaultBranch(repo) } }.getOrNull()
    return VpsBaseBranchResolver.resolve(branch, "", remote)
}

internal suspend fun ChatViewModel.runVpsPersistentOrFallback(
    sid: String,
    a: Agent,
    target: ChatSessionTarget,
    work: MutableList<ChatMessage>,
    agentUi: AgentUi,
    override: Route?,
) {
    // Yeni VPS Persistent görevi başlarken bayat runError'u temizle.
    viewModelScope.launch(Dispatchers.Main.immediate) {
        if (sid == currentSessionId) runError = null
    }
    val chat = VpsChatRun(work)
    vpsChats[sid] = chat
    try {
        runVpsPersistent(sid, a, target, chat, agentUi, override)
    } finally {
        vpsChats.remove(sid, chat)
    }
}

private suspend fun ChatViewModel.runVpsPersistent(
    sid: String,
    a: Agent,
    target: ChatSessionTarget,
    chat: VpsChatRun,
    agentUi: AgentUi,
    override: Route?,
) {
    val work = chat.work
    // Taken now: what the user writes from here on goes to the job as a message of its own.
    val conversation = ChatConversation.of(sid, work)
    val promptText = lastRequestIn(work)?.text.orEmpty()
    val prompt = com.suarez.coder.execution.VpsPromptComposer.compose(work).ifBlank { promptText }
    val resolution =
        withContext(Dispatchers.IO) {
            ExecutionModeResolver.resolve(
                requested = settings.executionMode,
                sandboxUrl = settings.sandboxUrl,
                sandboxWakeUrl = settings.sandboxWakeUrl,
                hotBackend = a.tools.hotBackend(),
            )
        }
    val banner =
        listOfNotNull(resolution.urlUpdateNotice, resolution.notice)
            .joinToString("\n")
            .ifBlank { null }
    updateEffectiveModeUi(resolution.effective, banner, resolution.fellBack)
    resolution.urlUpdateNotice?.let {
        work += ChatMessage.Notice(it)
        agentUi.update()
    }
    if (resolution.effective != ExecutionMode.VPS_PERSISTENT) {
        resolution.notice?.let { work += ChatMessage.Notice(it) }
        agentUi.update()
        vpsChats.remove(sid, chat)
        withCompactionLock(sid) { a.run(work, agentUi, override) }
        return
    }

    val targetUrl =
        resolution.resolvedSandboxUrl.trim().trimEnd('/').ifBlank {
            settings.sandboxUrl.trim().trimEnd('/')
        }
    if (targetUrl.isNotBlank() && targetUrl != settings.sandboxUrl.trim().trimEnd('/')) {
        settings.sandboxUrl = targetUrl
    }
    val repo =
        a.tools
            .normalizeRepo(
                target.repo,
            ).ifBlank { target.repo.ifBlank { settings.contextRepo.ifBlank { settings.defaultRepo } } }
    val baseBranch = resolveVpsBaseBranch(a, repo, target.branch)
    a.wheelController.selectGear(
        com.suarez.coder.wheel.WheelGearAndThinkingController.GearSelectionInput(
            estimatedFileCount = settings.contextFiles.size,
            requestText = promptText,
            orchestratorMode =
                com.suarez.coder.orchestrator.OrchestratorMode
                    .of(settings.orchestratorMode),
        ),
    )
    runCatching {
        a.wheelBus.publishToHub(
            node = com.suarez.coder.wheel.WheelNode.ROUTER,
            kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.INTENT,
            title = "VPS Persistent Niyet",
            content = promptText.take(240),
            files = settings.contextFiles,
        )
    }
    a.notifyWheelTelemetry()
    val client = buildPersistentRunnerClient(targetUrl)
    refreshInstalledToolsLater(client)
    if (conversation == null || conversation.history.isEmpty()) noteDuplicateVpsJob(promptText, work)
    val req =
        buildVpsCreateJobRequest(
            a = a,
            repo = repo,
            baseBranch = baseBranch,
            prompt = prompt,
            conversation = conversation,
        )
    val created =
        try {
            withContext(Dispatchers.IO) { ChatConversation.start(client, req) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val fallback =
                withContext(Dispatchers.IO) {
                    if (settings.sandboxUrl.isNotBlank() &&
                        a.tools
                            .hotBackend()
                            .health(com.suarez.coder.execution.HotSandboxBackend.RESOLVER_HEALTH_TIMEOUT_MS)
                            .ok
                    ) {
                        ExecutionMode.HYBRID_PHONE_VPS
                    } else {
                        ExecutionMode.ZERO_VPS_ACTIONS
                    }
                }
            val msg = "VPS Persistent (/v2/jobs) başlatılamadı (${t.message?.take(
                80,
            ) ?: "hata"}); ${fallback.badgeLabel} moduna düşüldü."
            updateEffectiveModeUi(fallback, msg, fellBack = true)
            work += ChatMessage.Notice(msg)
            agentUi.update()
            vpsChats.remove(sid, chat)
            withCompactionLock(sid) { a.run(work, agentUi, override) }
            return
        }

    clearPendingVoiceTranscript()
    vpsJobPrompts[sid] = prompt
    streamCreatedVpsJob(sid, a, target, chat, agentUi, repo, client, created)
}

/** What the user asked for last. */
internal fun lastRequestIn(work: List<ChatMessage>): ChatMessage.User? = work.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal } as? ChatMessage.User

/** The phone's own agent wants to know what the VPS can run. No job has to wait for that. */
private fun ChatViewModel.refreshInstalledToolsLater(client: PersistentVpsRunnerClient) {
    if (!PersistentVpsRunnerClient.installedToolsCacheIsStale()) return
    viewModelScope.launch(Dispatchers.IO) { runCatching { client.refreshInstalledTools() } }
}

/**
 * NPU-Guided Hybrid Bridge: Hibrit modda VPS sağlıklı ve erişilebilirken telefondaki gerçek NPU
 * (EmbeddingGemma 2 + HybridCodeRetriever + SemanticWheelBus) ile `npu_semantic_hints` üretip
 * yürütmeyi bu ipuçlarıyla VPS'e devreder. VPS ulaşılamazsa mevcut telefon-içi Hibrit akışına
 * sessizce geri düşer (hiçbir mevcut Hibrit özelliği değişmez).
 */
internal suspend fun ChatViewModel.runNpuGuidedHybridVpsOrFallback(
    sid: String,
    a: Agent,
    target: ChatSessionTarget,
    work: MutableList<ChatMessage>,
    agentUi: AgentUi,
    override: Route?,
) {
    val chat = VpsChatRun(work)
    vpsChats[sid] = chat
    try {
        runNpuGuidedHybridVps(sid, a, target, chat, agentUi, override)
    } finally {
        vpsChats.remove(sid, chat)
    }
}

private suspend fun ChatViewModel.runNpuGuidedHybridVps(
    sid: String,
    a: Agent,
    target: ChatSessionTarget,
    chat: VpsChatRun,
    agentUi: AgentUi,
    override: Route?,
) {
    val work = chat.work
    // Taken now: what the user writes from here on goes to the job as a message of its own.
    val conversation = ChatConversation.of(sid, work)
    val lastUser = lastRequestIn(work)
    val promptText = lastUser?.text.orEmpty()
    val prompt = com.suarez.coder.execution.VpsPromptComposer.compose(work).ifBlank { promptText }
    val targetUrl = settings.sandboxUrl.trim().trimEnd('/')
    val vpsHealthy =
        targetUrl.isNotBlank() &&
            withContext(Dispatchers.IO) {
                runCatching {
                    a.tools
                        .hotBackend()
                        .health(com.suarez.coder.execution.HotSandboxBackend.RESOLVER_HEALTH_TIMEOUT_MS)
                        .ok
                }.getOrDefault(false)
            }
    if (!vpsHealthy) {
        // Sessiz geri düşüş: mevcut telefon-içi Hibrit akışı aynen koşar.
        vpsChats.remove(sid, chat)
        withCompactionLock(sid) { a.run(work, agentUi, override) }
        return
    }
    val npuMark = work.size
    a.npuImpact.beginRun()
    try {
        val repo =
            a.tools
                .normalizeRepo(
                    target.repo,
                ).ifBlank { target.repo.ifBlank { settings.contextRepo.ifBlank { settings.defaultRepo } } }
        val baseBranch = resolveVpsBaseBranch(a, repo, target.branch)
        val hints = buildNpuSemanticHintsForVps(a, repo, promptText, lastUser?.images.orEmpty())
        val client = buildPersistentRunnerClient(targetUrl)
        refreshInstalledToolsLater(client)
        if (conversation == null || conversation.history.isEmpty()) noteDuplicateVpsJob(promptText, work)
        val req =
            buildVpsCreateJobRequest(
                a = a,
                repo = repo,
                baseBranch = baseBranch,
                prompt = prompt,
                npuSemanticHints = hints?.toJson(),
                conversation = conversation,
            )
        val created =
            try {
                withContext(Dispatchers.IO) { ChatConversation.start(client, req) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // VPS ulaşılamadı: sessizce telefon-içi Hibrit akışına geri düş.
                vpsChats.remove(sid, chat)
                withCompactionLock(sid) { a.run(work, agentUi, override) }
                return
            }
        clearPendingVoiceTranscript()
        vpsJobPrompts[sid] = prompt
        val hintCount = hints?.topFiles?.size ?: 0
        if (hintCount > 0) {
            work += ChatMessage.Notice("NPU-guided VPS görev başlatıldı (${created.jobId}) · $hintCount dosya NPU ipucu")
            agentUi.update()
        }
        streamCreatedVpsJob(sid, a, target, chat, agentUi, repo, client, created)
    } finally {
        val seal =
            a.npuImpact.endRun(
                NpuImpactTelemetry.kvCachePercent(
                    work.drop(npuMark).filterIsInstance<ChatMessage.UsageRecord>(),
                ),
            )
        if (seal.freshlySealed) {
            seal.run?.badgeLine?.let { line ->
                work += ChatMessage.Notice(NpuImpactTelemetry.badgeNotice(line))
                agentUi.update()
            }
        }
    }
}

/** Telefon NPU'sundan VPS görevi için kompakt semantik ipucu paketi üretir; hazır değilse null. */
internal suspend fun ChatViewModel.buildNpuSemanticHintsForVps(
    a: Agent,
    repo: String,
    prompt: String,
    imagePaths: List<String> = emptyList(),
): com.suarez.coder.context.NpuSemanticBriefBuilder.NpuSemanticHints? {
    ChatViewModel.testNpuSemanticHintsOverride?.let { return runCatching { it(repo, prompt) }.getOrNull() }
    val images =
        withContext(Dispatchers.IO) {
            imagePaths.mapNotNull { path ->
                runCatching {
                    java.io
                        .File(path)
                        .takeIf { it.isFile }
                        ?.readBytes()
                }.getOrNull()
            }
        }
    val visual =
        if (images.isEmpty()) {
            emptyList()
        } else {
            val matcher =
                a.npuVisualCodeMatcher ?: com.suarez.coder.context.NpuVisualCodeMatcher(
                    embeddingManager = embeddingManager,
                    retrieverProvider = { a.hybridCodeRetriever },
                )
            try {
                matcher.match(repo, images, prompt).matches
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
        }
    if (prompt.isBlank() && visual.isEmpty()) return null
    return withContext(Dispatchers.IO) {
        runCatching {
            com.suarez.coder.context
                .NpuSemanticBriefBuilder(
                    retriever = a.hybridCodeRetriever,
                    wheelBus = a.wheelBus,
                    similarTasksHint = { a.similarFor?.invoke(repo, prompt) },
                    impactTelemetry = a.npuImpact,
                ).build(repoKey = repo, request = prompt, visualMatches = visual)
        }.getOrNull()
    }
}

/** Oluşturulmuş VPS görevinin oturum kaydını yazar ve SSE akışını sonuna kadar izler. */
internal suspend fun ChatViewModel.streamCreatedVpsJob(
    sid: String,
    a: Agent,
    target: ChatSessionTarget,
    chat: VpsChatRun,
    agentUi: AgentUi,
    repo: String,
    client: PersistentVpsRunnerClient,
    created: PersistentVpsRunnerClient.CreatedJob,
) {
    val work = chat.work
    val snap = chat.snapshot()
    // The chat already shows part of a job that it only joined.
    val seen = withContext(Dispatchers.IO) { sessionStore.getMeta(sid)?.takeIf { it.vpsJobId == created.jobId }?.lastVpsEventId }
    withContext(Dispatchers.IO) {
        sessionStore.save(sid, snap, repo, a.sessionCost(snap), target.branch, target.projectId)
        sessionStore.updateVpsJob(sid, created.jobId, seen, repo)
        val updated = sessionStore.list()
        viewModelScope.launch(Dispatchers.Main.immediate) { sessions = updated }
    }
    viewModelScope.launch(Dispatchers.Main.immediate) {
        if (sid == currentSessionId) {
            activeVpsJobId = created.jobId
            activeVpsJobPaused = false
        }
    }
    vpsJobStarted(sid, chat, created.jobId)
    val currentJob = coroutineContext[Job]
    if (currentJob != null) {
        vpsJobStreams[sid] = currentJob
        lastVpsJobStreams[sid] = currentJob
    }
    resetVpsWheelCacheAccumulators()
    try {
        val usageMark = synchronized(work) { work.size }
        val terminal =
            streamVpsJobEvents(
                sid = sid,
                jobId = created.jobId,
                initialLastEventId = seen,
                client = client,
                chat = chat,
                agentUi = agentUi,
                repo = repo,
                onObservedTool = { name -> a.npuImpact.noteToolCall(name) },
            )
        val unheard = unheardIn(chat, terminal)
        applyVpsTerminalOutcome(sid, terminal, chat, usageMark)
        onVpsTerminalForQueue(sid, terminal, repo, unheard)
        agentUi.streamText(null)
        agentUi.update()
        if (terminal != null) {
            withContext(Dispatchers.IO) {
                sessionStore.clearVpsJob(sid)
                val updated = sessionStore.list()
                viewModelScope.launch(Dispatchers.Main.immediate) { sessions = updated }
            }
        }
    } finally {
        if (currentJob != null) vpsJobStreams.remove(sid, currentJob)
        viewModelScope.launch(Dispatchers.Main.immediate) {
            if (sid == currentSessionId) {
                activeVpsJobId = null
                activeVpsJobPaused = false
            }
        }
    }
}

internal fun ChatViewModel.activeVpsJobStreamForTest(sid: String = currentSessionId): Job? = vpsJobStreams[sid] ?: lastVpsJobStreams[sid]

internal fun ChatViewModel.reconnectActiveVpsJob(
    sid: String,
    jobId: String,
    lastEventId: String?,
    baseUrlOverride: String? = null,
): Job? {
    val cleanJobId = jobId.trim()
    if (sid.isBlank() || cleanJobId.isBlank()) return null
    if (settings.executionMode == ExecutionMode.ZERO_VPS_ACTIONS) return null
    val targetUrl = (baseUrlOverride ?: settings.sandboxUrl).trim()
    if (targetUrl.isBlank()) return null
    val existing = vpsJobStreams[sid]
    if (existing?.isActive == true) return existing
    val targetSnapshot = targetForSession(sid).copy()
    vpsRunTargets[sid] = targetSnapshot

    val launched =
        viewModelScope.launch(Dispatchers.IO) {
            val meta = sessionStore.getMeta(sid)
            val target = targetSnapshot
            val repo =
                target.repo.ifBlank {
                    meta?.repo?.takeIf { it.isNotBlank() } ?: settings.contextRepo.ifBlank { settings.defaultRepo }
                }
            val reqTitle = meta?.title.orEmpty().ifBlank { repo }
            val loaded = sessionStore.load(sid)
            val chat = VpsChatRun(Collections.synchronizedList(ArrayList<ChatMessage>(loaded))).apply { this.jobId = cleanJobId }
            val work = chat.work
            vpsChats[sid] = chat
            val priorObservedStep = maxObservedStepInMessages(loaded)
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (sid == currentSessionId) {
                    val reconnectT0 = clockMs()
                    activeVpsJobId = cleanJobId
                    running = true
                    status = "VPS görevine bağlanılıyor ($cleanJobId)…"
                    if (runStartedAtMs <= 0L) runStartedAtMs = reconnectT0
                    lastMeaningfulProgressMs = maxOf(lastMeaningfulProgressMs, reconnectT0)
                    liveStepCount = maxOf(liveStepCount, priorObservedStep, 1)
                    if (messages.isEmpty()) {
                        messages.addAll(loaded)
                    }
                }
            }
            val agentUi =
                object : AgentUi {
                    override fun update() {
                        val snap = synchronized(work) { work.toList() }
                        if (sid == currentSessionId) {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) sync(snap)
                            }
                        }
                        saveSession(sid, snap, now = false, target = target)
                    }

                    override fun status(text: String?) {
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (sid == currentSessionId) status = text
                        }
                    }

                    override fun streamText(text: String?) {
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (sid == currentSessionId) streamingText = text
                        }
                    }

                    override fun step(
                        stepNumber: Int,
                        toolName: String?,
                    ) {
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (sid == currentSessionId) {
                                liveStepCount = maxOf(liveStepCount, stepNumber)
                                if (!toolName.isNullOrBlank()) liveToolName = toolName
                            }
                        }
                    }

                    override fun meaningfulProgress(atMs: Long) {
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (sid == currentSessionId) {
                                lastMeaningfulProgressMs = maxOf(lastMeaningfulProgressMs, atMs)
                            }
                        }
                    }

                    override suspend fun confirm(
                        title: String,
                        body: String,
                        okText: String,
                        cancelText: String,
                    ) = false
                }

            val client = buildPersistentRunnerClient(targetUrl)
            resetVpsWheelCacheAccumulators()
            var terminal: PersistentVpsRunnerClient.JobEvent? = null
            try {
                val usageMark = synchronized(work) { work.size }
                terminal =
                    streamVpsJobEvents(
                        sid = sid,
                        jobId = cleanJobId,
                        initialLastEventId = lastEventId,
                        client = client,
                        chat = chat,
                        agentUi = agentUi,
                        repo = repo,
                        initialObservedStep = priorObservedStep,
                        onObservedTool = { name -> agent.npuImpact.noteToolCall(name) },
                    )
                val unheard = unheardIn(chat, terminal)
                applyVpsTerminalOutcome(sid, terminal, chat, usageMark)
                onVpsTerminalForQueue(sid, terminal, repo, unheard)
                if (terminal != null) {
                    val finalSnap = synchronized(work) { work.toList() }
                    saveSession(sid, finalSnap, now = true, target = target)
                    sessionStore.save(sid, finalSnap, repo, agent.sessionCost(finalSnap), target.branch, target.projectId)
                    sessionStore.clearVpsJob(sid)
                    val updatedList = sessionStore.list()
                    viewModelScope.launch(Dispatchers.Main.immediate) {
                        sessions = updatedList
                        if (sid == currentSessionId) sync(finalSnap)
                    }
                    notifyVpsOutcome(sid, terminal, reqTitle, repo)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                // The runner no longer knows this job (restarted, cleaned up). Keeping the id would retry and add the
                // same error on every launch, so the job is dropped and the chat says where to look for the result.
                val gone = (e as? PersistentVpsRunnerClient.PersistentRunnerException)?.code == 404
                if (gone) sessionStore.clearVpsJob(sid)
                val errNotice =
                    ChatMessage.Notice(
                        if (gone) {
                            "VPS bu işi artık tanımıyor ($cleanJobId). Sonucu GitHub'daki dal veya PR'dan kontrol et."
                        } else {
                            "VPS Persistent yeniden bağlanma hatası ($cleanJobId): ${e.message ?: e::class.java.simpleName}"
                        },
                        isError = true,
                    )
                work += errNotice
                val snap = synchronized(work) { work.toList() }
                saveSession(sid, snap, now = true, target = target)
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (sid == currentSessionId) {
                        sync(snap)
                        runError = e.message?.take(300)
                    }
                }
            } finally {
                vpsChats.remove(sid, chat)
                vpsJobStreams.remove(sid)
                vpsRunTargets.remove(sid)
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (sid == currentSessionId) {
                        activeVpsJobId = null
                        activeVpsJobPaused = false
                        liveToolName = null
                        status = null
                        streamingText = null
                        running = false
                    }
                }
            }
        }
    vpsJobStreams[sid] = launched
    lastVpsJobStreams[sid] = launched
    return launched
}

/**
 * Reattaches to every VPS job a chat is still waiting for, not only the latest one. The job keeps running on the VPS
 * when Android kills the app; its result (report, PR, notification) only arrives through this stream, which replays
 * from the last seen event. Before, only one session was reattached on launch, so the other tasks never reported back.
 * Called on launch and whenever the app returns to the foreground; an already running stream is left alone.
 */
fun ChatViewModel.reconnectAllPendingVpsJobs() {
    if (settings.executionMode == ExecutionMode.ZERO_VPS_ACTIONS || settings.sandboxUrl.isBlank()) return
    viewModelScope.launch(Dispatchers.IO) {
        val pending = runCatching { sessionStore.list() }.getOrDefault(emptyList()).filter { !it.vpsJobId.isNullOrBlank() }
        withContext(Dispatchers.Main.immediate) {
            for (meta in pending.take(MAX_PARALLEL_RECONNECTS)) {
                if (vpsJobStreams[meta.id]?.isActive == true) continue
                reconnectActiveVpsJob(meta.id, meta.vpsJobId.orEmpty(), meta.lastVpsEventId)
            }
        }
    }
}

private const val MAX_PARALLEL_RECONNECTS = 8

internal fun ChatViewModel.extractVpsEventStep(evt: PersistentVpsRunnerClient.JobEvent): Int? {
    val j = evt.json
    if (j != null) {
        for (key in listOf("step", "stepNumber", "stepCount", "turn", "round")) {
            val n = j.optInt(key, -1)
            if (n > 0) return n
        }
    }
    val msgMatch = ChatViewModel.VPS_STEP_REGEX.find(evt.message)
    return msgMatch
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()
        ?.takeIf { it > 0 }
}

internal fun ChatViewModel.maxObservedStepInMessages(msgs: List<ChatMessage>): Int {
    var best = 0
    for (msg in msgs) {
        val text = (msg as? ChatMessage.Notice)?.text ?: continue
        for (m in ChatViewModel.VPS_STEP_REGEX.findAll(text)) {
            val n = m.groupValues.getOrNull(1)?.toIntOrNull() ?: continue
            if (n > best) best = n
        }
    }
    return best
}

internal fun ChatViewModel.upsertVpsUsageRecord(
    work: MutableList<ChatMessage>,
    existingIndex: Int,
    snap: PersistentVpsRunnerClient.TelemetrySnapshot,
    fallbackModel: String,
): Int {
    val record =
        ChatMessage.UsageRecord(
            model = snap.model.ifBlank { fallbackModel },
            role = "vps",
            usage =
                com.suarez.coder.llm.Usage(
                    input = snap.inputTokens,
                    output = snap.outputTokens,
                    cached = snap.cachedTokens,
                ),
            actualUsd = if (snap.hasEstimatedUsd) snap.estimatedUsd else null,
            label = "VPS Persistent",
            elapsedMs = snap.effectiveElapsedMs,
        )
    return synchronized(work) {
        // A message before the record can be gone by now (JobTranscript.takeBack), so it may stand a little earlier.
        val at = (existingIndex downTo existingIndex - 2).firstOrNull { (work.getOrNull(it) as? ChatMessage.UsageRecord)?.role == "vps" }
        if (existingIndex >= 0 && at != null) {
            work[at] = record
            at
        } else {
            work += record
            work.lastIndex
        }
    }
}

/** What a job does for itself. It shows in the line below the chat while it happens, and is no message of the chat. */
private val QUIET_VPS_EVENTS =
    setOf(
        "ci", "complexity_route", "context_compacted", "core_checkpoint_restored", "core_layer_off", "core_note", "core_rewind", "delivery", "effort_adjusted", "gear",
        "gradle", "handoff", "harness_mode", "job_started", "llm_retry", "npu_hints", "post_pr_finalize", "pr_ready", "prefix_invariant", "prefix_pinning", "price_fallback",
        "provider_switch_deferred", "queued", "readonly_report", "rebase", "slot_released", "swarm_decision", "task_map", "thinking", "tool_output_budget",
        "tool_result_compaction", "user_message", "verifier_result", "verify", "wip_checkpoint", "worktree",
    )

internal suspend fun ChatViewModel.streamVpsJobEvents(
    sid: String,
    jobId: String,
    initialLastEventId: String?,
    client: PersistentVpsRunnerClient,
    chat: VpsChatRun,
    agentUi: AgentUi,
    repo: String,
    initialObservedStep: Int = 0,
    onObservedTool: ((String) -> Unit)? = null,
): PersistentVpsRunnerClient.JobEvent? {
    val work = chat.work
    val live = LiveReply()
    val streamBuf = StringBuilder()
    lastVisualProof = null
    var currentStatus = ""
    var activeUsageIndex = -1
    var observedStepCount =
        maxOf(
            initialObservedStep,
            if (sid == currentSessionId) liveStepCount.coerceAtLeast(0) else 0,
        )
    var lastToolLabel: String? = null
    return client.streamEvents(
        jobId = jobId,
        initialLastEventId = initialLastEventId,
        live = true,
        onEvent = { evt ->
            // The stream is read on IO; everything below touches Compose state and the shared work list, which
            // must only change on the main thread (concurrent modification, lost or doubled messages).
            withContext(Dispatchers.Main.immediate) mainCtx@{
                if (evt.type == "live") {
                    evt.json?.let { live.show(it, agentUi) }
                    agentUi.meaningfulProgress(clockMs())
                    return@mainCtx
                }
                val toolLabel = evt.json?.optString("tool")?.takeIf { it.isNotBlank() }
                toolLabel?.let {
                    lastToolLabel = it
                    onObservedTool?.invoke(it)
                }
                if (!evt.id.isNullOrBlank()) {
                    withContext(Dispatchers.IO) { sessionStore.updateVpsJob(sid, jobId, evt.id, repo) }
                }
                val kind = evt.type.lowercase()
                val text = evt.message
                val incomingStep = extractVpsEventStep(evt)
                val now = clockMs()
                if (chat.transcript.take(kind, evt.json, jobId)) {
                    live.clear(agentUi)
                    currentStatus = ""
                    agentUi.status(null)
                    if (incomingStep != null) {
                        observedStepCount = maxOf(observedStepCount, incomingStep)
                        agentUi.step(observedStepCount, toolLabel)
                    }
                    if (kind == "delivered") notePrFromEvent(evt.json, sid, repo)
                    agentUi.meaningfulProgress(now)
                    agentUi.update()
                    return@mainCtx
                }
                when (kind) {
                    "status", "progress", "phase", "step" -> {
                        if (incomingStep != null || kind == "step" || kind == "progress") {
                            observedStepCount =
                                maxOf(
                                    observedStepCount,
                                    incomingStep ?: (observedStepCount + 1).coerceAtLeast(1),
                                )
                            agentUi.step(observedStepCount, toolLabel ?: lastToolLabel)
                        }
                        // LLM keepalive: refresh the live clock without a chat row or a status rewrite.
                        if (evt.json?.optBoolean("keepalive") == true) {
                            agentUi.meaningfulProgress(now)
                            return@mainCtx
                        }
                        val clean = text.take(80)
                        if (clean.isNotBlank() && clean != currentStatus) {
                            currentStatus = clean
                            agentUi.status(clean)
                        }
                        agentUi.meaningfulProgress(now)
                    }

                    "tool" -> {
                        observedStepCount =
                            maxOf(
                                observedStepCount,
                                incomingStep ?: (observedStepCount + 1).coerceAtLeast(1),
                            )
                        val activeLabel = toolLabel ?: text.take(60).takeIf { it.isNotBlank() } ?: lastToolLabel
                        if (!activeLabel.isNullOrBlank()) lastToolLabel = activeLabel
                        agentUi.step(observedStepCount, activeLabel)
                        val clean = text.take(80)
                        if (clean.isNotBlank() && clean != currentStatus) {
                            currentStatus = clean
                            agentUi.status(clean)
                        }
                        agentUi.meaningfulProgress(now)
                        if (!evt.isTerminal && text.isNotBlank()) {
                            work += ChatMessage.Notice(text)
                            agentUi.update()
                        }
                    }

                    "paused" -> {
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (sid == currentSessionId) activeVpsJobPaused = true
                        }
                        work += ChatMessage.Notice(text.ifBlank { "VPS görevi duraklatıldı." })
                        agentUi.update()
                    }

                    "resumed" -> {
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (sid == currentSessionId) activeVpsJobPaused = false
                        }
                        agentUi.meaningfulProgress(now)
                        work += ChatMessage.Notice(text.ifBlank { "VPS görevi sürdürüldü." })
                        agentUi.update()
                    }

                    "delta", "token", "stream" -> {
                        streamBuf.append(evt.data)
                        agentUi.streamText(streamBuf.toString())
                        agentUi.meaningfulProgress(now)
                    }

                    "assistant", "message" -> {
                        streamBuf.setLength(0)
                        live.clear(agentUi)
                        agentUi.meaningfulProgress(now)
                        if (text.isNotBlank()) {
                            work += ChatMessage.Assistant(text)
                            agentUi.update()
                        }
                    }

                    "notice", "warning" -> {
                        if (incomingStep != null) {
                            observedStepCount = maxOf(observedStepCount, incomingStep)
                            agentUi.step(observedStepCount, toolLabel ?: lastToolLabel)
                        }
                        agentUi.meaningfulProgress(now)
                        if (text.isNotBlank()) {
                            work += ChatMessage.Notice(text)
                            agentUi.update()
                        }
                    }

                    "benchmark_summary" -> {
                        // Yapılandırılmış koşu karnesi: yerel deftere yazılır, Kokpit A/B bunu okur.
                        recordBenchmarkSummary(evt.json)
                        agentUi.meaningfulProgress(now)
                    }

                    "free_tier", "free_tier_rotate" -> {
                        // Canlı Free Tier havuz durumu (Kokpit kartı). Anahtar alanı asla okunmaz/saklanmaz.
                        applyFreeTierEvent(kind, evt.json)
                        agentUi.meaningfulProgress(now)
                    }

                    "swarm_plan", "swarm_subtask", "swarm_subtask_done", "swarm_merge", "swarm_integrated", "swarm_fallback" -> {
                        // Canlı Swarm DAG durumu (Kokpit kartı). Yalnızca id/branch/status/özet okunur.
                        evt.json?.let {
                            applySwarmEvent(kind, it)
                            applyVpsWheelEvent(kind, it)
                        }
                        agentUi.meaningfulProgress(now)
                        if (text.isNotBlank()) {
                            work += ChatMessage.Notice(text)
                            agentUi.update()
                        }
                    }

                    "prefix", "cache", "failure_chord" -> {
                        // Canlı VPS çark telemetrisi (NPU Wheel v2 kartı). Ham gövde saklanmaz.
                        evt.json?.let { applyVpsWheelEvent(kind, it) }
                        agentUi.meaningfulProgress(now)
                        if (text.isNotBlank() && kind == "failure_chord") {
                            work += ChatMessage.Notice(text)
                            agentUi.update()
                        }
                    }

                    "visual_proof" -> {
                        PersistentVpsRunnerClient.parseVisualProof(evt.json)?.let { lastVisualProof = it }
                        agentUi.meaningfulProgress(now)
                    }

                    "job_summary" -> {
                        evt.json?.let { applyVpsWheelEvent(kind, it) }
                        val summary = evt.failureSummary
                        if (summary != null && summary.hasContent) {
                            vpsJobs.recordFailureSummary(jobId, summary)
                            val noticeText =
                                buildString {
                                    append(summary.paragraph)
                                    if (summary.nextStep.isNotBlank() && !summary.paragraph.contains(summary.nextStep)) {
                                        if (isNotEmpty()) append("\n")
                                        append("Sonraki adım: ").append(summary.nextStep)
                                    }
                                }
                            if (noticeText.isNotBlank()) {
                                work += ChatMessage.Notice(noticeText, isError = true)
                                agentUi.update()
                            }
                        }
                        agentUi.meaningfulProgress(now)
                    }

                    "mutation_kill_score" -> {
                        // Canlı Mutation Kill Score durumu (Kokpit kartı). Yalnızca sayılar + survived konumları okunur.
                        evt.json?.let { applyMutationEvent(kind, it) }
                        agentUi.meaningfulProgress(now)
                        if (text.isNotBlank()) {
                            work += ChatMessage.Notice(text)
                            agentUi.update()
                        }
                    }

                    "auto_merge", "release_published" -> {
                        notePrFromEvent(evt.json, sid, repo)
                        evt.mergeRelease?.let { snap ->
                            val parts =
                                buildList {
                                    if (snap.merged) add("merge edildi · PR #${snap.prNumber} · ${snap.mergeSha.take(12)}")
                                    if (snap.releaseUrl.isNotBlank()) add("release · ${snap.releaseTag} · ${snap.releaseUrl}")
                                }
                            if (parts.isNotEmpty()) {
                                lastMergeReleaseNotice = parts.joinToString(" · ")
                                work += ChatMessage.Notice("Otomatik merge/release: $lastMergeReleaseNotice")
                                agentUi.update()
                            }
                        }
                        agentUi.meaningfulProgress(now)
                    }

                    "telemetry", "usage" -> {
                        val snap = evt.telemetry ?: return@mainCtx
                        if (snap.hasUsage) {
                            val fallbackModel = activeSingleModelOverride()?.model ?: settings.modelFor(settings.provider)
                            activeUsageIndex = upsertVpsUsageRecord(work, activeUsageIndex, snap, fallbackModel)
                            withContext(Dispatchers.Main.immediate) {
                                agentUi.update()
                            }
                        }
                        if (evt.isTerminal) recordVpsWheelCacheOnCompletion()
                    }

                    "done", "completed", "failed", "error", "cancelled", "canceled", "hard_stop", "stalled", "watchdog_stagnation" -> {
                        if (evt.isTerminal) recordVpsWheelCacheOnCompletion()
                        if (!evt.isTerminal) {
                            if (text.isNotBlank()) {
                                work += ChatMessage.Notice(text)
                                agentUi.update()
                            }
                        }
                    }

                    else -> {
                        if (!evt.isTerminal) {
                            if (incomingStep != null) {
                                observedStepCount = maxOf(observedStepCount, incomingStep)
                                agentUi.step(observedStepCount, toolLabel ?: lastToolLabel)
                            }
                            val clean = text.take(80)
                            if (clean.isNotBlank() && clean != currentStatus) {
                                currentStatus = clean
                                agentUi.status(clean)
                            }
                            agentUi.meaningfulProgress(now)
                            if (text.isNotBlank() && kind !in QUIET_VPS_EVENTS) {
                                work += ChatMessage.Notice(text)
                                agentUi.update()
                            }
                        }
                    }
                }
            }
        },
        onReconnect = { attempt, lastId, _ ->
            agentUi.status("VPS yeniden bağlanılıyor (#$attempt · ${lastId ?: "-"})")
        },
        onReconnected = { _ ->
            currentStatus = ""
            agentUi.step(observedStepCount.coerceAtLeast(1), lastToolLabel)
            agentUi.status("VPS'e yeniden bağlandı · çalışıyor")
            agentUi.meaningfulProgress(clockMs())
        },
    )
}

/** Explicit merge via VPS `/v2/pulls/merge`; token never surfaces in messages. */
fun ChatViewModel.mergePrNow(prNumber: Int) {
    val repo = activeSessionTarget.repo.trim()
    val n = if (prNumber > 0) prNumber else lastKnownPrNumber
    if (repo.isBlank() || n <= 0 || settings.githubToken.isBlank()) {
        val err = "Merge için repo, PR numarası ve GitHub token gerekli."
        lastMergeReleaseNotice = err
        messages += ChatMessage.Notice(err, isError = true)
        save(now = true)
        return
    }
    viewModelScope.launch(Dispatchers.IO) {
        val result =
            runCatching {
                buildPersistentRunnerClient(settings.sandboxUrl).mergePullRequest(
                    repo = repo,
                    prNumber = n,
                    commitTitle = "",
                    githubToken = settings.githubToken,
                )
            }.getOrElse { e ->
                PersistentVpsRunnerClient.MergePullRequestResult(
                    ok = false,
                    merged = false,
                    prNumber = n,
                    code = 0,
                    message = PersistentVpsRunnerClient.redactSecret(e.message.orEmpty(), settings.githubToken),
                )
            }
        val text =
            if (result.merged) {
                "PR #$n merge edildi · ${result.mergeSha.take(12)}"
            } else {
                "PR #$n merge edilemedi: ${result.message}"
            }
        viewModelScope.launch(Dispatchers.Main.immediate) {
            lastMergeReleaseNotice = text
            if (result.merged) lastKnownPrNumber = n
            messages += ChatMessage.Notice(text, isError = !result.merged)
            save(now = true)
        }
    }
}

/** Explicit release via VPS `/v2/releases/publish`; only after a verified merge. */
fun ChatViewModel.publishReleaseNow(
    tag: String = "",
    targetBranch: String = "main",
) {
    val repo = activeSessionTarget.repo.trim()
    val cleanTag = tag.trim()
    if (repo.isBlank() || settings.githubToken.isBlank()) {
        val err = "Release için repo ve GitHub token gerekli."
        lastMergeReleaseNotice = err
        messages += ChatMessage.Notice(err, isError = true)
        save(now = true)
        return
    }
    viewModelScope.launch(Dispatchers.IO) {
        val result =
            runCatching {
                buildPersistentRunnerClient(settings.sandboxUrl).publishRelease(
                    repo = repo,
                    targetBranch = targetBranch.ifBlank { "main" },
                    tagName = cleanTag,
                    name = cleanTag,
                    body = "",
                    githubToken = settings.githubToken,
                )
            }.getOrElse { e ->
                PersistentVpsRunnerClient.PublishReleaseResult(
                    ok = false,
                    published = false,
                    code = 0,
                    message = PersistentVpsRunnerClient.redactSecret(e.message.orEmpty(), settings.githubToken),
                )
            }
        val text =
            if (result.published) {
                "Release yayınlandı · ${result.releaseTag} · ${result.releaseUrl}"
            } else {
                "Release yayınlanamadı: ${result.message}"
            }
        viewModelScope.launch(Dispatchers.Main.immediate) {
            lastMergeReleaseNotice = text
            messages += ChatMessage.Notice(text, isError = !result.published)
            save(now = true)
        }
    }
}

/**
 * After a terminal VPS event: verify merge (explicit merge when auto-merge is on and
 * the runner did not already merge), then advance the queue or publish the queue-end
 * release exactly once. Runs on IO; launching the next prompt hops back to Main.
 */
internal fun ChatViewModel.onVpsTerminalForQueue(
    sid: String,
    terminal: PersistentVpsRunnerClient.JobEvent?,
    repo: String,
    unheard: List<String> = emptyList(),
) {
    // Whatever comes next starts after the run has ended for good. Its end frees the chat, and would free it from the next run.
    val ending = runs[sid]?.job ?: vpsJobStreams[sid]
    if (unheard.isNotEmpty()) {
        viewModelScope.launch {
            ending?.join()
            sendAgain(sid, unheard)
        }
    }
    if (sid != currentSessionId) return
    notePrFromEvent(terminal?.json, sid, repo)
    // Every finished real task feeds the measured evolution (scenario pool + regression watch of the champion).
    // An answer is no task: it can neither pass nor fail.
    if (terminal?.isAnswer == true) {
        vpsJobPrompts.remove(sid)
    } else {
        val pr = terminal?.telemetry?.prNumber?.takeIf { it > 0 } ?: prBySession[sid]?.second ?: 0
        // A job that changed nothing is not a success for the regression watch (it used to count as one).
        val readOnlyJob = terminal?.json?.toString()?.contains("Salt-okunur") == true
        // Nor is a PR whose CI ended red: the evolution's regression watch must see real breakage.
        val ciRed = terminal?.json?.toString()?.let { it.contains("GitHub CI: FAILED") || it.contains("\"ciStatus\":\"FAILED\"") } == true
        val ok = terminal != null && !terminal.isFailed && !terminal.isCancelled && !terminal.isStalled && (pr > 0 || readOnlyJob) && !ciRed
        val prompt = vpsJobPrompts.remove(sid).orEmpty()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                logEvolution.onRealTaskFinished(agent.tools.github, repo, prompt, pr, ok, "$sid-${System.currentTimeMillis()}")
            }.getOrNull()?.let { note ->
                runCatching { Agent.applyEvolvedConfig(getApplication<Application>().filesDir) }
                withContext(Dispatchers.Main) { messages += ChatMessage.Notice(note) }
            }
        }
    }
    val snap = terminal?.telemetry
    val alreadyMerged = snap?.merged == true || terminal?.json?.optBoolean("merged", false) == true
    val failed = terminal == null || terminal.isFailed || terminal.isCancelled || terminal.isStalled
    viewModelScope.launch(Dispatchers.IO) {
        var mergedVerified = alreadyMerged
        // The setting says "on green CI", and the runner's merge call does not look at the checks.
        val green = terminal?.json?.optString("ciStatus") == "GREEN"
        if (!failed && green && settings.autoMergeOnGreenCi && !mergedVerified) {
            // Only this job's own PR in this repo (never a number left over from another session).
            val n = snap?.prNumber?.takeIf { it > 0 } ?: prBySession[sid]?.takeIf { it.first.equals(repo, true) }?.second ?: 0
            if (n > 0 && repo.isNotBlank() && settings.githubToken.isNotBlank()) {
                mergedVerified =
                    runCatching {
                        buildPersistentRunnerClient(settings.sandboxUrl)
                            .mergePullRequest(repo, n, "", settings.githubToken)
                            .merged
                    }.getOrDefault(false)
            }
        }
        val next = if (unheard.isEmpty()) advanceChatQueueAfterTerminal(terminal, mergedVerified) else null
        val releaseDue = !failed && shouldPublishReleaseOnQueueEnd(mergedVerified)
        ending?.join()
        viewModelScope.launch(Dispatchers.Main.immediate) {
            if (releaseDue) publishReleaseNow(snap?.releaseTag.orEmpty())
            if (next != null) doSend(next)
        }
    }
}

internal fun ChatViewModel.applyVpsTerminalOutcome(
    sid: String,
    terminal: PersistentVpsRunnerClient.JobEvent?,
    chat: VpsChatRun,
    usageMark: Int = 0,
) {
    if (terminal == null) return
    val work = chat.work
    if (terminal.isStalled || terminal.isFailed || terminal.isCancelled) chat.transcript.abort()
    val snap =
        terminal.telemetry?.let { base ->
            if (base.visualProof == null && lastVisualProof != null) base.copy(visualProof = lastVisualProof) else base
        } ?: lastVisualProof?.let { PersistentVpsRunnerClient.TelemetrySnapshot(visualProof = it) }
    if (snap != null && snap.hasUsage) {
        val existingIdx =
            synchronized(work) {
                (usageMark.coerceAtLeast(0) until work.size).lastOrNull { idx ->
                    (work[idx] as? ChatMessage.UsageRecord)?.role == "vps"
                } ?: -1
            }
        val fallbackModel = activeSingleModelOverride()?.model ?: settings.modelFor(settings.provider)
        upsertVpsUsageRecord(work, existingIdx, snap, fallbackModel)
    }
    val msgText = terminal.message
    val footer = snap?.let { PersistentVpsRunnerClient.formatTelemetryFooter(it) }?.takeIf { it.isNotBlank() }
    when {
        terminal.isStalled -> {
            val base = "Watchdog Seviye 3 (VPS durduruldu): $msgText"
            val text = if (footer != null && !base.contains(footer)) "$base\n$footer" else base
            work += ChatMessage.Notice(text, isError = true, code = com.suarez.coder.llm.NoticeCode.WATCHDOG_L3)
        }

        terminal.isFailed -> {
            val prefix = if (msgText.contains("HARD_STOP", ignoreCase = true)) "" else "HARD_STOP: "
            val base = "$prefix$msgText"
            val text = if (footer != null && !base.contains(footer)) "$base\n$footer" else base
            work += ChatMessage.Notice(text, isError = true, code = com.suarez.coder.llm.NoticeCode.HARD_STOP)
        }

        terminal.isCancelled -> {
            work += ChatMessage.Notice(msgText.ifBlank { "VPS görevi iptal edildi." })
        }

        else -> {
            val answer = msgText.ifBlank { "VPS Persistent görevi tamamlandı." }
            val alreadyAdded =
                chat.transcript.finish(terminal, snap?.model.orEmpty()) ||
                    (work.lastOrNull() as? ChatMessage.Assistant)?.text == answer
            if (!alreadyAdded) {
                val report = snap?.let { deliveryReportFromSnapshot(it) }
                val model = snap?.model?.ifBlank { null }
                work +=
                    ChatMessage.Assistant(
                        text = answer,
                        model = model.orEmpty(),
                        deliveryReport = report,
                    )
            }
            // completed/done terminal akışı: bayat runError'u temizle; gerçek hata akışı bozulmaz.
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (sid == currentSessionId) runError = null
            }
        }
    }
}

/** VPS telemetri anlık görüntüsünden kart raporunu kurar; alan yoksa null döner. */
internal fun ChatViewModel.deliveryReportFromSnapshot(snap: PersistentVpsRunnerClient.TelemetrySnapshot): VpsDeliveryReport? {
    if (snap.whatWasDone.isBlank() && snap.modelBreakdown.isEmpty() && snap.effectiveElapsedMs <= 0L &&
        snap.visualProof == null && snap.failureSummary == null
    ) {
        return null
    }
    return VpsDeliveryReport(
        whatWasDone = snap.whatWasDone,
        modelBreakdown =
            snap.modelBreakdown.map { e ->
                VpsModelUsageLine(
                    role = e.role,
                    model = e.model,
                    calls = e.calls,
                    inputTokens = e.inputTokens,
                    cachedTokens = e.cachedTokens,
                    outputTokens = e.outputTokens,
                    cachePct = e.cachePct,
                    estimatedUsd = e.estimatedUsd,
                )
            },
        elapsedMs = snap.effectiveElapsedMs,
        visualProof =
            snap.visualProof?.let {
                VpsVisualProofSummary(
                    artifactCount = it.artifactCount,
                    passed = it.passed,
                    pixelDiffPct = it.pixelDiffPct,
                    dimensionMismatch = it.dimensionMismatch,
                )
            },
        failureSummary = snap.failureSummary?.toVpsFailureSummary(),
    )
}

internal fun ChatViewModel.notifyVpsOutcome(
    sid: String,
    terminal: PersistentVpsRunnerClient.JobEvent,
    reqTitle: String,
    repo: String,
) {
    val outcome =
        when {
            terminal.isStalled -> TaskNotificationOutcome.WATCHDOG_STAGNATION
            terminal.isFailed -> TaskNotificationOutcome.HARD_STOP
            terminal.isCancelled -> return
            onScreen && sid == currentSessionId -> return
            else -> TaskNotificationOutcome.COMPLETED
        }
    CoderMissionNotification.notifyTaskOutcome(
        getApplication(),
        outcome,
        reqTitle.ifBlank { repo },
        terminal.answer.ifEmpty { terminal.message },
    )
}

fun ChatViewModel.controlActiveVpsJob(action: PersistentVpsRunnerClient.JobControlAction) {
    val sid = currentSessionId
    val targetJobId = activeVpsJobId ?: sessionStore.getMeta(sid)?.vpsJobId ?: return
    val targetUrl = settings.sandboxUrl
    if (targetUrl.isBlank()) return
    viewModelScope.launch(Dispatchers.IO) {
        val client = buildPersistentRunnerClient(targetUrl)
        val result = runCatchingCancellable { client.control(targetJobId, action) }
        val res = result.getOrNull()
        viewModelScope.launch(Dispatchers.Main.immediate) updateUi@{
            if (sid != currentSessionId || activeVpsJobId != targetJobId) return@updateUi
            if (res?.ok != true) {
                runError = "VPS komutu gönderilemedi${res?.code?.let { " (HTTP $it)" }.orEmpty()}."
                return@updateUi
            }
            when (action) {
                PersistentVpsRunnerClient.JobControlAction.PAUSE -> {
                    if (res?.ok == true) activeVpsJobPaused = true
                }

                PersistentVpsRunnerClient.JobControlAction.RESUME -> {
                    if (res?.ok == true) activeVpsJobPaused = false
                }

                PersistentVpsRunnerClient.JobControlAction.CANCEL -> {
                    status = "VPS iptali bekleniyor…"
                }
            }
        }
    }
}

internal fun ChatViewModel.hasActiveRunForTest(sid: String = currentSessionId): Boolean =
    runs[sid]?.job?.isActive == true || vpsJobStreams[sid]?.isActive == true

internal fun ChatViewModel.releaseSessionLock(
    sid: String,
    agentToReset: Agent? = null,
    watchdogReason: String? = null,
    cancelActiveJob: Boolean = false,
) {
    agentToReset?.activeWatchdog = null
    if (sid == currentSessionId) agent.activeWatchdog = null
    val removedRun = runs.remove(sid)
    if (cancelActiveJob) {
        removedRun?.job?.cancel()
        vpsJobStreams.remove(sid)?.cancel()
    } else {
        val vpsJob = vpsJobStreams[sid]
        if (vpsJob != null && !vpsJob.isActive) vpsJobStreams.remove(sid, vpsJob)
    }
    if (sid == currentSessionId) {
        pending?.answer?.let { if (!it.isCompleted) it.complete(false) }
        pending = null
        status = null
        streamingText = null
        runStartedAtMs = 0L
        lastMeaningfulProgressMs = 0L
        liveStepCount = 0
        liveToolName = null
        activeVpsJobId = null
        activeVpsJobPaused = false
        pauseRequested = false
        running = false
        activePlan?.takeIf { it.state == PlanState.RUNNING }?.let { plan ->
            val paused =
                plan.copy(
                    state = PlanState.PAUSED,
                    note = watchdogReason?.take(260) ?: plan.note,
                )
            activePlan = paused
            runCatching { planStore.save(sid, paused) }
        }
    }
}

internal fun ChatViewModel.launchRunForTest(block: suspend (MutableList<ChatMessage>, AgentUi) -> Unit): Job? =
    launchRun { _, work, agentUi -> block(work, agentUi) }

internal fun ChatViewModel.launchRun(block: suspend (ChatSessionTarget, MutableList<ChatMessage>, AgentUi) -> Unit): Job? {
    val sid = currentSessionId
    val target = targetForSession(sid).copy()
    if (runs.size >= maxRuns) {
        return enqueuePendingRun(sid, target, messages.toList(), block)
    }
    return launchRunNow(sid, target, block)
}

internal fun ChatViewModel.enqueuePendingRun(
    sid: String,
    target: ChatSessionTarget,
    workSnapshot: List<ChatMessage>,
    block: suspend (ChatSessionTarget, MutableList<ChatMessage>, AgentUi) -> Unit,
): Job? {
    val prompt = (workSnapshot.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal } as? ChatMessage.User)?.text.orEmpty()
    val record =
        com.suarez.coder.data.PendingRunRecord(
            sessionId = sid,
            repoId = target.repo,
            branch = target.branch,
            projectId = target.projectId,
            prompt = prompt,
            requestPayloadJson =
                org.json
                    .JSONObject()
                    .put("prompt", prompt)
                    .put("repo", target.repo)
                    .put("branch", target.branch)
                    .toString(),
            createdAtEpochMs = System.currentTimeMillis(),
        )
    pendingRunBlocks[record.queueId] = block
    pendingRunWork[record.queueId] = workSnapshot
    pendingRunAgents[record.queueId] = agent
    pendingRunStore.enqueue(record)
    val pos = pendingRunStore.positionOf(record.queueId)
    if (sid == currentSessionId) {
        messages += ChatMessage.Notice("Sırada ($pos. sıra)")
        save()
    } else {
        saveSession(sid, workSnapshot + ChatMessage.Notice("Sırada ($pos. sıra)"), now = true, target = target)
    }
    return null
}

fun ChatViewModel.cancelPendingRun(queueId: String) {
    val record =
        pendingRuns.firstOrNull { it.queueId == queueId } ?: pendingRunStore.snapshot().firstOrNull { it.queueId == queueId } ?: return
    if (!pendingRunStore.cancel(queueId)) return
    pendingRunBlocks.remove(queueId)
    pendingRunWork.remove(queueId)
    pendingRunAgents.remove(queueId)
    val notice = ChatMessage.Notice("Sıradaki görev iptal edildi.")
    if (record.sessionId == currentSessionId) {
        messages += notice
        save(now = true)
    } else {
        val loaded = runCatching { sessionStore.load(record.sessionId) }.getOrDefault(emptyList())
        saveSession(
            record.sessionId,
            loaded + notice,
            now = true,
            target = ChatSessionTarget(record.repoId, record.branch, record.projectId),
        )
    }
}

internal fun ChatViewModel.drainPendingRuns() {
    while (runs.size < maxRuns) {
        val record = pendingRunStore.claimNext() ?: return
        val block = pendingRunBlocks.remove(record.queueId)
        val workSnapshot = pendingRunWork.remove(record.queueId)
        val capturedAgent = pendingRunAgents.remove(record.queueId)
        val target = ChatSessionTarget(record.repoId, record.branch, record.projectId)
        sessionTargets[record.sessionId] = target
        if (block == null) {
            // Uygulama yeniden başlatıldı: kayıtlı prompt ile kendi oturumunda başlat.
            val prompt =
                record.prompt.ifBlank {
                    runCatching { org.json.JSONObject(record.requestPayloadJson).optString("prompt") }.getOrDefault("")
                }
            if (prompt.isBlank()) continue
            val a = capturedAgent ?: wire(Agent(settings, getApplication<Application>().filesDir))
            val loaded = runCatching { sessionStore.load(record.sessionId) }.getOrDefault(emptyList())
            val work = loaded.toMutableList()
            if (work.none { it is ChatMessage.User && it.text == prompt }) work += ChatMessage.User(prompt)
            val restoredSid = record.sessionId
            launchRunNow(
                restoredSid,
                target,
                { t, w, ui -> runOnSelectedBackend(restoredSid, a, t, w, ui, null) },
                agentOverride = a,
                workOverride = work,
            )
        } else {
            launchRunNow(record.sessionId, target, block, agentOverride = capturedAgent, workOverride = workSnapshot?.toMutableList())
        }
    }
}

internal fun ChatViewModel.launchRunNow(
    sid: String,
    target: ChatSessionTarget,
    block: suspend (ChatSessionTarget, MutableList<ChatMessage>, AgentUi) -> Unit,
    agentOverride: Agent? = null,
    workOverride: MutableList<ChatMessage>? = null,
): Job? {
    running = true
    runError = null
    canRate = false
    lastRating = 0
    val a = agentOverride ?: agent
    configureAgentTarget(a, target)
    runCatching {
        val ab =
            com.suarez.coder.evolution
                .StrategyAbOptimizer(java.io.File(evoStore.dir, "ab.json"), settings.architectModel)
        if (settings.abEnabled) {
            ab.ensureActive()
            a.implementerTactic = ab.pin(sid).hint
        } else {
            a.implementerTactic = null
        }
    }
    val run =
        ChatViewModel.Run(
            sid,
            a,
            workOverride ?: if (sid == currentSessionId) messages.toMutableList() else sessionStore.load(sid).toMutableList(),
            target,
        )
    runs[sid] = run
    val baseRepo = a.tools.normalizeRepo(target.repo)
    if (baseRepo.isNotBlank() && settings.githubToken.isNotBlank()) {
        viewModelScope.launch(Dispatchers.IO) {
            val branch = target.branch.ifBlank { null }
            runCatching { a.tools.github.headSha(baseRepo, branch) }.getOrNull()?.let { run.base = it to (branch ?: "") }
        }
    }
    val runT0 = clockMs()
    runStartedAtMs = runT0
    lastMeaningfulProgressMs = runT0
    liveStepCount = 1
    liveToolName = null
    val launched =
        viewModelScope.launch {
            val work = run.work
            val runStart = work.size
            val reqTitle =
                (work.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal } as? ChatMessage.User)
                    ?.text
                    ?.lineSequence()
                    ?.firstOrNull()
                    .orEmpty()
                    .take(60)
            var notifyOutcome: TaskNotificationOutcome? = null
            var notifyDetail = ""
            val agentUi =
                object : AgentUi {
                    override fun update() {
                        if (sid ==
                            currentSessionId
                        ) {
                            sync(work)
                            save(target = target)
                        } else {
                            saveSession(sid, work, target = target)
                        }
                    }

                    override fun status(text: String?) {
                        if (sid == currentSessionId) ui.status(text)
                    }

                    override fun streamText(text: String?) {
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (sid == currentSessionId) streamingText = text
                        }
                    }

                    override fun step(
                        stepNumber: Int,
                        toolName: String?,
                    ) {
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (sid == currentSessionId) {
                                liveStepCount = maxOf(liveStepCount, stepNumber)
                                if (!toolName.isNullOrBlank()) liveToolName = toolName
                            }
                        }
                    }

                    override fun meaningfulProgress(atMs: Long) {
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (sid == currentSessionId) lastMeaningfulProgressMs = maxOf(lastMeaningfulProgressMs, atMs)
                        }
                    }

                    override suspend fun confirm(
                        title: String,
                        body: String,
                        okText: String,
                        cancelText: String,
                    ) = ui.confirm(if (sid == currentSessionId) title else "[Arka plan] $title", body, okText, cancelText)

                    override suspend fun confirmKind(
                        kind: com.suarez.coder.agent.ConfirmKind,
                        title: String,
                        body: String,
                        okText: String,
                        cancelText: String,
                    ) = ui.confirmKind(kind, if (sid == currentSessionId) title else "[Arka plan] $title", body, okText, cancelText)
                }
            try {
                block(target, work, agentUi)
                val watchdogNotice =
                    work
                        .drop(runStart)
                        .filterIsInstance<ChatMessage.Notice>()
                        .lastOrNull {
                            com.suarez.coder.llm.NoticeCode
                                .of(it) == com.suarez.coder.llm.NoticeCode.WATCHDOG_L3
                        }
                val watchdogPlan = activePlan?.note?.takeIf { it.contains("Watchdog Durdurdu", ignoreCase = true) }
                val hardStoppedNotice =
                    work
                        .drop(runStart)
                        .filterIsInstance<ChatMessage.Notice>()
                        .lastOrNull {
                            com.suarez.coder.llm.NoticeCode
                                .of(it) == com.suarez.coder.llm.NoticeCode.HARD_STOP
                        }
                val hardStoppedPlan = activePlan?.note?.takeIf { it.contains("HARD_STOP", ignoreCase = true) }
                if (watchdogNotice != null || watchdogPlan != null) {
                    notifyOutcome = TaskNotificationOutcome.WATCHDOG_STAGNATION
                    notifyDetail = watchdogPlan ?: watchdogNotice?.text.orEmpty()
                    if (sid == currentSessionId && runError == null) runError = notifyDetail.take(300)
                } else if (hardStoppedNotice != null || hardStoppedPlan != null) {
                    notifyOutcome = TaskNotificationOutcome.HARD_STOP
                    notifyDetail = hardStoppedPlan
                        ?: "${hardStoppedNotice?.text.orEmpty()}\n${hardStoppedNotice?.detail.orEmpty()}".trim()
                    if (sid == currentSessionId && runError == null) runError = notifyDetail.take(300)
                } else {
                    // Başarılı tamamlanma: önceki çalışmadan kalan bayat hata kartı ekranda kalmasın.
                    if (sid == currentSessionId) runError = null
                    val elapsedTr = DurationFormatter.formatDurationTr((System.currentTimeMillis() - runT0).coerceAtLeast(0L))
                    val answer =
                        (
                            work
                                .drop(
                                    runStart,
                                ).lastOrNull { it is ChatMessage.Assistant && it.text.isNotBlank() } as? ChatMessage.Assistant
                        )?.text
                            .orEmpty()
                            .take(280)
                    notifyOutcome = TaskNotificationOutcome.COMPLETED.takeUnless { onScreen && sid == currentSessionId }
                    notifyDetail = if (answer.isBlank()) "Süre: $elapsedTr" else "Süre: $elapsedTr\n$answer"
                }
            } catch (e: WatchdogStagnationException) {
                if (work.drop(runStart).none {
                        it is ChatMessage.Notice &&
                            com.suarez.coder.llm.NoticeCode
                                .of(it) == com.suarez.coder.llm.NoticeCode.WATCHDOG_L3
                    }
                ) {
                    work +=
                        ChatMessage.Notice(
                            "🛑 Watchdog Seviye 3 (6 dk ilerlemesiz kesin durdurma)\n${e.summary3Lines}",
                            isError = true,
                            code = com.suarez.coder.llm.NoticeCode.WATCHDOG_L3,
                        )
                }
                if (sid == currentSessionId) runError = e.summary3Lines.take(300)
                // Watchdog durdurması sonrası sohbet kilidini ve aktif job referanslarını hemen temizle.
                releaseSessionLock(sid, a, watchdogReason = e.summary3Lines, cancelActiveJob = true)
                notifyOutcome = TaskNotificationOutcome.WATCHDOG_STAGNATION
                notifyDetail = e.summary3Lines
            } catch (e: CancellationException) {
                work += ChatMessage.Notice("Durduruldu.", code = com.suarez.coder.llm.NoticeCode.STOPPED)
            } catch (e: StopException) {
                val msg = e.message ?: "Durduruldu."
                work +=
                    ChatMessage.Notice(
                        msg,
                        code =
                            e.code
                                ?: if (msg.contains(
                                        "HARD_STOP",
                                        ignoreCase = true,
                                    )
                                ) {
                                    com.suarez.coder.llm.NoticeCode.HARD_STOP
                                } else {
                                    com.suarez.coder.llm.NoticeCode.STOPPED
                                },
                    )
                if (msg.contains("HARD_STOP", ignoreCase = true)) {
                    notifyOutcome = TaskNotificationOutcome.HARD_STOP
                    notifyDetail = msg
                }
            } catch (e: Exception) {
                val msg = e.message ?: e.toString()
                work +=
                    ChatMessage.Notice(
                        "Hata: $msg",
                        isError = true,
                        code =
                            if (msg.contains(
                                    "HARD_STOP",
                                    ignoreCase = true,
                                )
                            ) {
                                com.suarez.coder.llm.NoticeCode.HARD_STOP
                            } else {
                                com.suarez.coder.llm.NoticeCode.ERROR
                            },
                    )
                // Sessiz yutma yok: görünür hata kartı + "Sıkıştır & Tekrar Dene" butonu.
                if (sid == currentSessionId) runError = msg.take(300)
                if (msg.contains("HARD_STOP", ignoreCase = true)) {
                    notifyOutcome = TaskNotificationOutcome.HARD_STOP
                    notifyDetail = msg
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val msg = t.message ?: t.toString()
                work +=
                    ChatMessage.Notice(
                        "Hata: $msg",
                        isError = true,
                        code =
                            if (msg.contains(
                                    "HARD_STOP",
                                    ignoreCase = true,
                                )
                            ) {
                                com.suarez.coder.llm.NoticeCode.HARD_STOP
                            } else {
                                com.suarez.coder.llm.NoticeCode.ERROR
                            },
                    )
                if (sid == currentSessionId) runError = msg.take(300)
                if (msg.contains("HARD_STOP", ignoreCase = true)) {
                    notifyOutcome = TaskNotificationOutcome.HARD_STOP
                    notifyDetail = msg
                }
            } finally {
                val stagnationNote = if (notifyOutcome == TaskNotificationOutcome.WATCHDOG_STAGNATION) notifyDetail else null
                releaseSessionLock(sid, a, watchdogReason = stagnationNote, cancelActiveJob = false)
                runCatching {
                    (
                        work.drop(runStart).firstOrNull { it is ChatMessage.User } as? ChatMessage.User
                            ?: work.take(runStart).lastOrNull { it is ChatMessage.User } as? ChatMessage.User
                    )?.let { u ->
                        a.onSpan?.invoke(
                            com.suarez.coder.agent.Span(
                                com.suarez.coder.agent.Span.RUN,
                                u.text
                                    .lineSequence()
                                    .first()
                                    .take(60),
                                runT0,
                                System.currentTimeMillis(),
                            ),
                        )
                    }
                }
                if (sid == currentSessionId) {
                    runCatching { sync(work) }
                    runCatching { save(now = true, target = target) }
                    runCatching {
                        com.suarez.coder.notifications.CoderMissionService
                            .stop(getApplication())
                    }
                } else {
                    runCatching { saveSession(sid, work, now = true, target = target) }
                    runCatching { notifyBackgroundDone(work) }
                }
                notifyOutcome?.let { outKind ->
                    runCatching { CoderMissionNotification.notifyTaskOutcome(getApplication(), outKind, reqTitle, notifyDetail) }
                }
                runCatching { refreshBackground() }
                runCatching { recordTrace(work, runStart, sid, a, run.base, target) }
                runCatching {
                    val row = com.suarez.coder.session.TaskOutcomeLog.measure(
                        work.toList(), runStart, sid, a.tools.normalizeRepo(target.repo), runT0, clockMs(),
                    ) { a.costOf(it) }
                    viewModelScope.launch(Dispatchers.IO) {
                        runCatching {
                            com.suarez.coder.session.TaskOutcomeLog.forFilesDir(getApplication<Application>().filesDir).append(row)
                        }
                    }
                }
                runCatching { drainPendingRuns() }
                if (sid == currentSessionId && activeSessionTarget != target) configureAgentTarget(a, activeSessionTarget)
            }
        }
    run.job = launched
    return launched
}

internal fun ChatViewModel.notifyBackgroundDone(work: List<ChatMessage>) {
    val ctx = getApplication<Application>()
    val request = (work.lastOrNull { it is ChatMessage.User } as? ChatMessage.User)?.text.orEmpty()
    val answer =
        (work.lastOrNull { it is ChatMessage.Assistant && it.text.isNotBlank() } as? ChatMessage.Assistant)?.text
            ?: (work.lastOrNull { it is ChatMessage.Notice } as? ChatMessage.Notice)?.text ?: ""
    com.suarez.coder.ci.TaskNotifier.done(
        ctx,
        "Arka plan görevi bitti",
        com.suarez.coder.docs.DocumentReader
            .collapse(request)
            .take(80),
        answer.take(400),
    )
}

fun ChatViewModel.enhancePrompt(
    text: String,
    onResult: (String) -> Unit,
) {
    if (text.isBlank() || enhancing) return
    enhancing = true
    viewModelScope.launch {
        val a = agent
        val tmp = ArrayList<ChatMessage>()
        val system =
            "Rewrite the user's request to a coding agent as a precise task, in the user's language, as plain text (no " +
                "markdown headings). Keep their intent and every detail they gave; do not invent features. " +
                "Structure: one goal sentence; " +
                "then short lines for: where (files/screens, only if known or obvious), behavior, acceptance criteria, out of scope. " +
                "Keep @mentions and /commands unchanged. At most 12 lines. Output only the rewritten request."
        val recent =
            messages
                .takeLast(6)
                .joinToString("\n") { m ->
                    when (m) {
                        is ChatMessage.User -> {
                            "User: " + m.text.take(300)
                        }

                        is ChatMessage.Assistant -> {
                            "Assistant: " +
                                m.text.take(300)
                        }

                        else -> {
                            ""
                        }
                    }
                }.trim()
        val r =
            runCatching {
                a.callModel(
                    tmp,
                    listOf(ChatMessage.User(text.take(4_000) + (if (recent.isNotBlank()) "\n\nRecent chat:\n$recent" else ""))),
                    a.routerRef() ?: a.editorRef(),
                    "agent",
                    system,
                    emptyList(),
                    ui,
                    useCache = false,
                    maxOut = 2_048,
                    thinking = "low",
                )
            }
        enhancing = false
        r
            .onSuccess { reply ->
                messages += tmp.filterIsInstance<ChatMessage.UsageRecord>()
                save()
                reply.text
                    .trim()
                    .takeIf { it.isNotBlank() }
                    ?.let(onResult)
            }.onFailure { e -> if (e !is CancellationException) docStatus = "İstek iyileştirilemedi: ${e.message?.take(120)}" }
    }
}

fun ChatViewModel.rewindToTurn(turnIndex: Int) {
    if (running) return
    val cp = checkpoints().load().lastOrNull { it.turnIndex == turnIndex } ?: return
    val plan = checkpoints().rewind(cp.checkpointId)
    if (plan.git.force || plan.git.forcePushesMain) {
        messages += ChatMessage.Notice("Geri sarma reddedildi: main dalına force-push yok.", isError = true)
        save()
        return
    }
    val kept = messages.take(plan.messageCount)
    messages.clear()
    messages.addAll(kept)
    save()
    val sha = plan.git.sha
    if (plan.git.action == "create_branch" && !sha.isNullOrBlank() && plan.git.repo.isNotBlank()) {
        viewModelScope.launch {
            val r =
                runCatchingCancellable {
                    withContext(
                        Dispatchers.IO,
                    ) { agent.tools.github.createBranchAt(plan.git.repo, plan.git.branch, sha) }
                }
            messages +=
                ChatMessage.Notice(
                    r.fold({ "Geri alma dalı: ${plan.git.branch}" }, { "Dal oluşturulamadı: ${it.message?.take(160)}" }),
                    isError = r.isFailure,
                )
            save()
        }
    } else {
        messages += ChatMessage.Notice("Sohbet bu tura döndü.")
        save()
    }
}

fun ChatViewModel.forkFromTurn(turnIndex: Int) {
    if (running) return
    val cp = checkpoints().load().lastOrNull { it.turnIndex == turnIndex } ?: return
    val fork = checkpoints().fork(cp.checkpointId)
    if (fork.force) return
    val kept = messages.take(fork.messageCount).toList()
    val id = sessionStore.newId()
    val sourceTarget = targetForSession(currentSessionId)
    val forkTarget =
        sourceTarget.copy(
            repo = cp.repo.ifBlank { sourceTarget.repo },
            branch = fork.branch.ifBlank { sourceTarget.branch },
        )
    sessionTargets[id] = forkTarget
    viewModelScope.launch {
        // Disk yazımı ana iş parçacığında yapılmaz (büyük sohbetlerde takılma).
        withContext(Dispatchers.IO) {
            sessionStore.save(id, kept, forkTarget.repo, cp.cumulativeCostUsd, forkTarget.branch, forkTarget.projectId)
        }
        val sha = cp.commitSha
        if (!sha.isNullOrBlank() && cp.repo.isNotBlank()) {
            runCatchingCancellable { withContext(Dispatchers.IO) { agent.tools.github.createBranchAt(cp.repo, fork.branch, sha) } }
        }
        sessions = withContext(Dispatchers.IO) { sessionStore.list() }
        openSession(id)
        messages += ChatMessage.Notice("Bu noktadan dallanıldı: ${fork.branch}")
        save()
    }
}

/**
 * Sohbeti verilen mesajdan (dahil) çatallar: 0..messageIndex kopyalanır, yeni oturum açılır.
 * Geçersiz indekste null döner; istisna fırlatmaz.
 */
suspend fun ChatViewModel.forkSessionAt(messageIndex: Int): String? {
    val slice = ChatViewModel.forkSlice(messages.toList(), messageIndex) ?: return null
    val sourceId = currentSessionId
    val sourceTarget = targetForSession(sourceId).copy()
    val repo = sourceTarget.repo.ifBlank { repoNow() }
    val cost = runCatching { agent.sessionCost(slice) }.getOrDefault(0.0)
    val newId = sessionStore.newId()
    val forkTarget = sourceTarget.copy(repo = repo)
    val saved =
        runCatching {
            withContext(Dispatchers.IO) {
                sessionStore.save(newId, slice, repo, cost, forkTarget.branch, forkTarget.projectId)
            }
        }
    if (saved.isFailure) return null
    val listedAfterFork = withContext(Dispatchers.IO) { sessionStore.list() }
    withContext(Dispatchers.Main) {
        save(now = true)
        releaseForegroundAgent()
        running = false
        status = null
        sessionTargets[newId] = forkTarget
        currentSessionId = newId
        activeSessionTarget = forkTarget
        configureAgentTarget(agent, forkTarget)
        messages.clear()
        messages.addAll(slice)
        sessions = listedAfterFork
        preview = null
        timeline = emptyList()
        activePlan = null
        pauseRequested = false
        refreshBackground()
    }
    return newId
}

fun ChatViewModel.approveSpec(
    disabled: Set<String>,
    note: String,
) {
    val card = pendingSpec ?: return
    val locked = settings.architectModel
    pendingSpec = null
    val approved =
        com.suarez.coder.session.SpecApprovalGate.approve(
            com.suarez.coder.session.SpecApprovalGate
                .lock(card, locked),
            disabled,
            note,
        )
    messages += ChatMessage.Notice("Spec onaylandı · ${approved.risk}", approved.summary())
    save()
    start(null)
}

fun ChatViewModel.cancelSpec() {
    pendingSpec = null
}

/** Shows a $0 card immediately, then lets the locked architect replace the text. The architect id is never written. */
internal fun ChatViewModel.holdSpec(body: String) {
    val locked = settings.architectModel
    pendingSpec =
        com.suarez.coder.session.SpecApprovalGate.lock(
            com.suarez.coder.session.SpecApprovalGate
                .draft(body, locked),
            locked,
        )
    viewModelScope.launch {
        val json =
            runCatching {
                val tmp = ArrayList<ChatMessage>()
                val system =
                    "Kilitli mimarsın. Yalnızca şu JSON'u üret, başka metin yazma: " +
                        "{\"items\":[{\"title\":\"...\"}],\"files\":[\"yol\"]," +
                        "\"costLow\":0.02,\"costHigh\":0.08,\"risk\":\"Düşük\"}. " +
                        "risk yalnızca Düşük, Orta veya Yüksek. Model kimliğini değiştirme."
                agent
                    .callModel(
                        tmp,
                        listOf(ChatMessage.User(body.take(4_000))),
                        agent.architectRef(),
                        "architect",
                        system,
                        emptyList(),
                        ui,
                        useCache = false,
                        maxOut = 2_048,
                        thinking = "low",
                    ).text
            }.getOrNull() ?: return@launch
        val parsed =
            com.suarez.coder.session.SpecApprovalGate
                .parse(json, locked) ?: return@launch
        if (pendingSpec != null && settings.architectModel == locked) {
            pendingSpec =
                com.suarez.coder.session.SpecApprovalGate
                    .lock(parsed, locked)
        }
    }
}

fun ChatViewModel.fixLastCrash(autoTriggered: Boolean = false) {
    val rec = crashBanner ?: return
    val dir = getApplication<Application>().filesDir
    val fp =
        com.suarez.coder.qa.CrashLoopRecorder
            .fingerprint(rec)
    val attempt =
        com.suarez.coder.qa.CrashLoopRecorder
            .recordRepairAttempt(dir, fp)
    val affected =
        com.suarez.coder.qa.CrashLoopRecorder
            .affectedFiles(rec)
    val prompt =
        com.suarez.coder.qa.CrashLoopRecorder
            .prompt(rec) +
            (if (autoTriggered) "\n[Kapalı Döngü Cihaz QA · Otomatik Deneme #$attempt]" else "") +
            (if (affected.isNotEmpty()) "\nÖncelikli dosyalar: ${affected.joinToString()}" else "")
    com.suarez.coder.qa.CrashLoopRecorder
        .resolve(dir)
    crashBanner = null
    doSend(prompt)
}

fun ChatViewModel.polishVoice(text: String): String = if (!settings.tier0Voice) text else tier0().structureVoiceNow(text)

fun ChatViewModel.tier0Status(): String =
    com.suarez.coder.edge
        .LiteRtLmBackend(settings.tier0ModelPath.ifBlank { null })
        .status()

fun ChatViewModel.downloadUnifiedEmbeddingModel(url: String = settings.embeddingGemmaModelUrl) {
    val resolved =
        com.suarez.coder.memory.OnDeviceEmbeddingManager
            .resolveModelUrl(url)
    settings.embeddingGemmaModelUrl = resolved
    embeddingManager.startUnifiedDownload(resolved)
}

fun ChatViewModel.cancelUnifiedEmbeddingDownload() {
    embeddingManager.cancelUnifiedDownload()
}

fun ChatViewModel.deleteUnifiedEmbeddingModel() {
    viewModelScope.launch(Dispatchers.IO) {
        embeddingManager.deleteUnifiedModel()
        settings.embeddingGemmaLastAccelerator = "NONE"
        refreshSettings()
    }
}

fun ChatViewModel.discoverMcpTools() = mcp.discover()

fun ChatViewModel.importTier0Model(uri: android.net.Uri) = edgeModels.importTier0(uri)

fun ChatViewModel.importUnifiedEmbeddingModel(uri: android.net.Uri) {
    viewModelScope.launch(Dispatchers.IO) {
        val ok = embeddingManager.importLocalModelFromUri(getApplication(), uri)
        if (ok) {
            settings.embeddingGemmaLastAccelerator = "NONE"
            refreshSettings()
            triggerAutoNpuIndexIfNeeded()
        }
    }
}

fun ChatViewModel.setUnifiedEmbeddingEnabled(enabled: Boolean) {
    settings.embeddingGemmaEnabled = enabled
    embeddingManager.setUnifiedEnabled(enabled)
    refreshSettings()
    if (enabled) triggerAutoNpuIndexIfNeeded()
}

fun ChatViewModel.downloadEmbeddingModule(kind: com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind) {
    val url =
        when (kind) {
            com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE -> settings.embeddingGemmaTextUrl
            com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind.VISION -> settings.embeddingGemmaVisionUrl
        }
    embeddingManager.startDownload(kind, url)
}

fun ChatViewModel.pauseEmbeddingModule(kind: com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind) {
    embeddingManager.pauseDownload(kind)
}

fun ChatViewModel.deleteEmbeddingModule(kind: com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind) {
    viewModelScope.launch(Dispatchers.IO) {
        embeddingManager.deleteModule(kind)
    }
}

fun ChatViewModel.setEmbeddingModuleEnabled(
    kind: com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind,
    enabled: Boolean,
) {
    when (kind) {
        com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE -> settings.embeddingGemmaTextEnabled = enabled
        com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind.VISION -> settings.embeddingGemmaVisionEnabled = enabled
    }
    embeddingManager.setModuleEnabled(kind, enabled)
    refreshSettings()
}

fun ChatViewModel.setEmbeddingTargetDim(dim: Int) {
    val normalized =
        com.suarez.coder.memory.OnDeviceEmbeddingManager
            .normalizeTargetDimension(dim)
    settings.embeddingGemmaTargetDim = normalized
    embeddingManager.setTargetDimension(normalized)
    refreshSettings()
}

fun ChatViewModel.downloadVisionTower(url: String = settings.embeddingGemmaVisionOnnxUrl) {
    val resolved =
        com.suarez.coder.memory.OnDeviceEmbeddingManager
            .resolveVisionUrl(url)
    settings.embeddingGemmaVisionOnnxUrl = resolved
    embeddingManager.startVisionTowerDownload(resolved)
}

fun ChatViewModel.cancelVisionTowerDownload() {
    embeddingManager.cancelVisionTowerDownload()
}

fun ChatViewModel.deleteVisionTower() {
    viewModelScope.launch(Dispatchers.IO) {
        embeddingManager.deleteVisionTower()
        refreshSettings()
    }
}

fun ChatViewModel.setVisionTowerEnabled(enabled: Boolean) {
    settings.embeddingGemmaVisionTowerEnabled = enabled
    embeddingManager.setVisionTowerEnabled(enabled)
    refreshSettings()
}

fun ChatViewModel.onDeviceIntelligenceTelemetry(): ChatViewModel.OnDeviceIntelligenceTelemetry {
    val app = getApplication<Application>()
    val embState = embeddingManager.state.value
    val repo = settings.contextRepo.ifBlank { settings.defaultRepo }
    val codeStats =
        runCatching {
            com.suarez.coder.memory.MemoryRuntime
                .codeRetriever(app)
                .stats(repo.ifBlank { null })
        }.getOrNull()
    val hubStats =
        runCatching {
            com.suarez.coder.memory.MemoryRuntime
                .semanticMemoryHub(app)
                .stats()
        }.getOrNull()
    val wt = agent.wheelTelemetrySnapshot()
    return ChatViewModel.OnDeviceIntelligenceTelemetry(
        activeModelLabel = embState.unifiedModel.fileName.ifBlank { "Model seçilmedi (BM25/VPS)" },
        targetDim = embState.targetVectorDim,
        indexedFilesCount = codeStats?.totalIndexedFiles ?: 0,
        indexedChunksCount = codeStats?.totalChunks ?: 0,
        offlineDecisionCount = hubStats?.decisionCount ?: 0,
        offlinePrCount = hubStats?.prCount ?: 0,
        offlineRecoveryCount = hubStats?.recoveryCount ?: 0,
        deduplicatedProposalsCount = hubStats?.deduplicatedCount ?: 0,
        visionTowerReady =
            embState.visionTower.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY &&
                embState.visionTower.enabled,
        visionTowerFileName = embState.visionTower.fileName.ifBlank { "vision_encoder_q4.onnx" },
        visionTowerBytes = embState.visionTower.downloadedBytes,
        signatureKey = embState.indexSignatureKey,
        wheelActiveRingLabel = "${wt.activeRing.shortLabel} · ${wt.activeGear.shortLabel}",
        wheelParallelWorkers = wt.parallelWorkerCount,
        wheelFailureChords = wt.failureChordCount,
        wheelPrefixHash = wt.activePrefixHash,
        wheelPrefixReusePercent = wt.prefixCacheReusePercent,
    )
}

/** Aktif repo kaynaklarını veya yerleşik prob dosyalarını BM25 + ONNX RRF (k=60) ile sınar. */
fun ChatViewModel.runHybridSearchDiagnostic(query: String = "5G soket koptu Http.kt pingInterval") {
    if (hybridSearchTesting) return
    hybridSearchTesting = true
    viewModelScope.launch {
        val summary =
            withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val retriever =
                    com.suarez.coder.memory.MemoryRuntime
                        .codeRetriever(app)
                val repo = settings.contextRepo.ifBlank { settings.defaultRepo }.ifBlank { "local/probe" }
                val graphSources = agent.tools.dependencyGraph.sources()
                val files =
                    if (graphSources.isNotEmpty()) {
                        graphSources.entries.take(40).map { (path, content) ->
                            com.suarez.coder.context.HybridCodeRetriever
                                .CodeFile(path, content)
                        }
                    } else {
                        listOf(
                            com.suarez.coder.context.HybridCodeRetriever.CodeFile(
                                path = "app/src/main/java/com/suarez/coder/llm/Http.kt",
                                content =
                                    "object Http { val client = OkHttpClient.Builder()" +
                                        ".pingInterval(20, TimeUnit.SECONDS).retryOnConnectionFailure(true).build() }",
                            ),
                            com.suarez.coder.context.HybridCodeRetriever.CodeFile(
                                path = "app/src/main/java/com/suarez/coder/memory/OnnxEmbeddingEngine.kt",
                                content = "class OnnxEmbeddingEngine { suspend fun embedText() {} fun normalizeL2() {} }",
                            ),
                            com.suarez.coder.context.HybridCodeRetriever.CodeFile(
                                path = "app/src/main/java/com/suarez/coder/ui/OnDeviceNpuScreen.kt",
                                content = "@Composable fun OnDeviceNpuScreen() { Text(\"Cihaz-İçi NPU\") }",
                            ),
                        )
                    }
                val idxStats = retriever.indexFilesIncremental(repo, files, pruneMissing = false)
                val res = retriever.retrieveTopCodeMap(repo, query, topK = 8)
                val topPaths =
                    res.hits.take(3).joinToString(" · ") {
                        "${it.path.substringAfterLast('/')} (${it.signals.joinToString("+")})"
                    }
                "${res.backendUsed} · ${res.latencyMs}ms · ${idxStats.totalIndexedFiles} dosya (${idxStats.skippedUnchangedFiles} önbellekten) → Top: $topPaths"
            }
        hybridSearchTestResult = summary
        hybridSearchTesting = false
    }
}

/** Ayarlar ve Kokpit üzerinden tek dokunuşla ONNX (NNAPI / CPU / BM25) kosinüs benchmark çalıştırır. */
fun ChatViewModel.benchmarkEmbeddings(onResult: ((com.suarez.coder.memory.OnnxEmbeddingEngine.BenchmarkResult) -> Unit)? = null) {
    viewModelScope.launch {
        val result = embeddingManager.runLiveBenchmark()
        settings.embeddingGemmaLastAccelerator = result.activeAccelerator.shortLabel
        loadEvolutionVelocity()
        onResult?.invoke(result)
    }
}

fun ChatViewModel.clearDocsCache() {
    java.io
        .File(getApplication<Application>().filesDir, "live-docs")
        .listFiles()
        ?.forEach { it.delete() }
}

internal fun ChatViewModel.tier0() =
    com.suarez.coder.edge.Tier0EdgeEngine(
        edgeBackend(),
        com.suarez.coder.edge
            .Tier0Flags(settings.tier0Redact, settings.tier0Voice, settings.tier0Classify),
    )

/** Cihaz-içi kalkanlar. Her çağrı ayarları o anki değerlerle okur; hepsi fail-open'dır. */
internal fun ChatViewModel.onDeviceGuards() =
    com.suarez.coder.edge.OnDeviceGuardsCoordinator(
        com.suarez.coder.edge.OnDeviceGuardFlags(
            secretMask = settings.guardSecretMask,
            duplicateWarning = settings.guardDuplicateWarn,
            jobDigest = settings.guardJobDigest,
            intentRouting = settings.guardIntentRoute,
        ),
    )

/** Giden buluta metnin son maskesi. Kalkan kapalıysa ya da hata verirse metni olduğu gibi döndürür. */
internal fun ChatViewModel.noteOutboundMask(text: String): String {
    val result = onDeviceGuards().maskOutbound(text) ?: return text
    if (result.redactedCount > 0) {
        onDeviceGuardStats = onDeviceGuardStats.copy(maskedSecrets = onDeviceGuardStats.maskedSecrets + result.redactedCount)
    }
    return result.maskedText
}

/** Niyet ipucunu NPU ekranı için kaydeder. Yönlendirmeyi değiştirmez. */
internal fun ChatViewModel.noteIntentHint(prompt: String) {
    val hint = onDeviceGuards().classifyIntent(prompt) ?: return
    onDeviceGuardStats = onDeviceGuardStats.copy(lastIntent = hint.route)
}

/** Benzer bir VPS işi varsa sohbete uyarı notu ekler. İşi asla engellemez. */
internal fun ChatViewModel.noteDuplicateVpsJob(
    promptText: String,
    work: MutableList<ChatMessage>,
) {
    val history =
        vpsJobs.jobs.map {
            com.suarez.coder.edge.guards.PastRequest(title = it.promptPreview, ref = "VPS ${it.jobId.take(8)}")
        }
    val warning = onDeviceGuards().duplicateWarning(promptText, history) ?: return
    onDeviceGuardStats = onDeviceGuardStats.copy(duplicateWarnings = onDeviceGuardStats.duplicateWarnings + 1)
    work += ChatMessage.Notice(warning.messageTr)
}

internal fun ChatViewModel.edgeBackend(): com.suarez.coder.edge.LocalEdgeModelBackend {
    val path = settings.tier0ModelPath
    // Eski sürümler content:// adresini kaydediyordu; bu bir dosya yolu değildir, sezgisel moda düşülür.
    return if (path.isBlank() || path.startsWith("content://")) {
        com.suarez.coder.edge
            .HeuristicFallbackBackend()
    } else {
        com.suarez.coder.edge
            .LiteRtLmBackend(path)
    }
}

internal fun ChatViewModel.checkpoints() =
    com.suarez.coder.session.CheckpointManager(
        java.io.File(getApplication<Application>().filesDir, "checkpoints/$currentSessionId.json"),
    )

internal fun ChatViewModel.recordCheckpoint() {
    val sid = currentSessionId
    val snap = messages.toList()
    val turns = snap.count { it is ChatMessage.User }
    val repo = repoNow()
    val contextRef = settings.contextRef
    val defaultBranch = settings.defaultBranch
    val token = settings.githubToken
    val msgCount = snap.size
    val cost = agent.sessionCost(snap)
    val at = System.currentTimeMillis()
    val dir = getApplication<Application>().filesDir
    val github = agent.tools.github
    viewModelScope.launch(Dispatchers.IO) {
        val remote =
            if (VpsBaseBranchResolver.configured(contextRef, defaultBranch) == null &&
                repo.isNotBlank() && token.isNotBlank()
            ) {
                runCatching { github.defaultBranch(repo) }.getOrNull()
            } else {
                null
            }
        val branch = VpsBaseBranchResolver.resolve(contextRef, defaultBranch, remote)
        com.suarez.coder.session
            .CheckpointManager(java.io.File(dir, "checkpoints/$sid.json"))
            .record(sid, turns, repo, branch, null, msgCount, cost, at)
    }
}

internal fun ChatViewModel.offline(): Boolean =
    runCatching {
        val ctx = getApplication<Application>()
        val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val net = cm.activeNetwork ?: return true
        val caps = cm.getNetworkCapabilities(net) ?: return true
        !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

internal fun ChatViewModel.publishMission(stage: String) {
    val long = settings.orchestratorMode == "CONTRACT_DAG" || settings.autoShip || settings.untilGreen
    if (!running || !long) return
    val phase =
        when {
            stage.contains("APK", true) -> com.suarez.coder.notifications.MissionSnapshot.Phase.APK_READY
            stage.contains("PR", true) -> com.suarez.coder.notifications.MissionSnapshot.Phase.PR_READY
            else -> com.suarez.coder.notifications.MissionSnapshot.Phase.RUNNING
        }
    com.suarez.coder.notifications.CoderMissionService.start(
        getApplication(),
        com.suarez.coder.notifications.MissionSnapshot(
            repoNow().ifBlank {
                "Tessera"
            },
            stage.take(80),
            agent.sessionCost(messages.toList()),
            phase,
        ),
    )
}

fun ChatViewModel.testSandbox(onResult: (String) -> Unit) {
    val url = settings.sandboxUrl
    if (url.isBlank()) {
        onResult("Adres yok")
        return
    }
    viewModelScope.launch {
        onResult(runCatchingCancellable { agent.tools.hotBackend().pingLabel() }.getOrDefault("Erişilemedi · GitHub Actions"))
    }
}

/** Canlı VPS telemetrisini (LSP daemonlar, aktif işler, webhook olayları, aktif modüller) çeker. */
fun ChatViewModel.fetchSandboxTelemetry(onResult: (com.suarez.coder.execution.HotSandboxBackend.SandboxTelemetry) -> Unit) {
    if (settings.sandboxUrl.isBlank()) {
        val offline =
            com.suarez.coder.execution.HotSandboxBackend
                .SandboxTelemetry(false, 0)
        vpsTelemetry = offline
        onResult(offline)
        return
    }
    viewModelScope.launch {
        val t =
            withContext(Dispatchers.IO) {
                runCatchingCancellable { agent.tools.hotBackend().telemetry() }
                    .getOrDefault(
                        com.suarez.coder.execution.HotSandboxBackend
                            .SandboxTelemetry(false, 0),
                    )
            }
        vpsTelemetry = t
        onResult(t)
    }
}

/** Benchmark defterini Dispatchers.IO üzerinde Kokpit'e yükler (son 50 koşu, en yeni önce). */
fun ChatViewModel.loadBenchmarkRuns() {
    viewModelScope.launch {
        val runs = withContext(Dispatchers.IO) { benchmarkStore.load() }
        benchmarkRuns = runs
    }
}

/**
 * `benchmark_summary` SSE gövdesini deftere yazar. Bozuk/eksik payload sessizce atlanır;
 * aynı jobId yeniden gelirse (SSE replay) kayıt güncellenir, çift sayılmaz.
 */
fun ChatViewModel.recordBenchmarkSummary(payload: org.json.JSONObject?) {
    val record =
        payload?.let {
            runCatching {
                com.suarez.coder.benchmark.SessionBenchmarkRecord
                    .fromJson(it)
            }.getOrNull()
        } ?: return
    if (record.jobId.isBlank()) return
    viewModelScope.launch {
        val next = withContext(Dispatchers.IO) { benchmarkStore.append(record) }
        benchmarkRuns = next
    }
}

/** Harness v5: okunmuş yörünge telemetrisini Dispatchers.IO üzerinde Kokpit'e yükler. */
fun ChatViewModel.loadHarnessTelemetry(
    onResult: ((com.suarez.coder.mesh.DeterministicTrajectoryRecorder.TelemetrySummary) -> Unit)? = null,
) {
    viewModelScope.launch {
        val summary =
            withContext(Dispatchers.IO) {
                agent.trajectoryRecorder?.readSummary(limit = 200)
                    ?: com.suarez.coder.mesh.DeterministicTrajectoryRecorder
                        .TelemetrySummary(0, 0, 0, 0.0, 0, 0)
            }
        harnessTelemetry = summary
        onResult?.invoke(summary)
    }
}

/** V2 Bileşik Öz-Gelişim Hızı metriklerini Dispatchers.IO üzerinde Kokpit'e yükler. */
fun ChatViewModel.loadEvolutionVelocity(onResult: ((EvolutionVelocitySnapshot) -> Unit)? = null) {
    viewModelScope.launch {
        val snapshot =
            withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val gate =
                    com.suarez.coder.evolution
                        .ParetoEvolutionGate(java.io.File(evoStore.dir, "pareto_candidates.json"))
                val evals = gate.historyBlocking()
                val cacheStats =
                    com.suarez.coder.memory.MemoryRuntime
                        .semanticDecisionCache(app)
                        .stats()
                val consolidator =
                    com.suarez.coder.memory.MemoryConsolidator(
                        com.suarez.coder.memory.MemoryConsolidator
                            .defaultStatsFile(app.filesDir),
                    )
                val consStats =
                    consolidator.stats(
                        com.suarez.coder.memory.MemoryRuntime
                            .multimodal(app),
                    )
                val mapOccupancy =
                    com.suarez.coder.evolution
                        .MapElitesEvolutionArchive(
                            com.suarez.coder.evolution.MapElitesEvolutionArchive
                                .defaultFile(evoStore.dir),
                        ).occupancyStats()
                val goldenSuite =
                    com.suarez.coder.evolution.GoldenEvalSuite(
                        com.suarez.coder.evolution.GoldenEvalSuite
                            .defaultFile(evoStore.dir),
                    )
                val framesCount =
                    com.suarez.coder.memory.MemoryRuntime
                        .visualRegressionMemory(app)
                        .allFrames()
                        .size
                val lineageCount =
                    com.suarez.coder.evolution
                        .DarwinLineageArchive(
                            com.suarez.coder.evolution.DarwinLineageArchive
                                .defaultFile(evoStore.dir),
                        ).allNodesBlocking()
                        .size
                val metaCtrl =
                    com.suarez.coder.evolution.MetaEvolutionController(
                        com.suarez.coder.evolution.MetaEvolutionController
                            .defaultFile(evoStore.dir),
                    )
                val alphaCount =
                    com.suarez.coder.evolution
                        .AlphaEvolveKernelRunner(
                            com.suarez.coder.evolution.AlphaEvolveKernelRunner
                                .defaultFile(evoStore.dir),
                        ).allRecordsBlocking()
                        .size
                val expCount =
                    com.suarez.coder.evolution
                        .CrossLineageExperienceHub(
                            com.suarez.coder.evolution.CrossLineageExperienceHub
                                .defaultFile(evoStore.dir),
                        ).allCardsBlocking()
                        .size
                EvolutionVelocitySnapshot.collect(
                    paretoEvals = evals,
                    cacheStats = cacheStats,
                    consolidationStats = consStats,
                    mapOccupancy = mapOccupancy,
                    embeddingState = embeddingManager.state.value,
                    goldenSuite = goldenSuite,
                    visualFramesCount = framesCount,
                    lineageNodesCount = lineageCount,
                    metaRoundsCount = metaCtrl.currentRoundCount(),
                    alphaEvolveRecordsCount = alphaCount,
                    experienceCardsCount = expCount,
                )
            }
        evolutionVelocity = snapshot
        onResult?.invoke(snapshot)
    }
}

/** Etkin repoyu VPS SSD önbelleğine ve Gradle daemonuna ön-ısıtır. */
fun ChatViewModel.warmSandboxRepo(onResult: (String) -> Unit) {
    val repo = settings.contextRepo.ifBlank { settings.defaultRepo }
    val branch = settings.contextRef.ifBlank { settings.defaultBranch }
    if (settings.sandboxUrl.isBlank()) {
        onResult("Önce Sandbox adresi girin.")
        return
    }
    if (repo.isBlank()) {
        onResult("Önce varsayılan repo belirleyin.")
        return
    }
    viewModelScope.launch {
        val ok =
            withContext(Dispatchers.IO) {
                runCatchingCancellable { agent.tools.hotBackend().warm(repo, branch) }.getOrDefault(false)
            }
        onResult(if (ok) "✓ $repo ($branch) VPS'e ısıtıldı" else "✗ VPS ısıtma başarısız")
    }
}

/** Rewinds by opening a new branch at the saved commit. Never force-resets and never moves main. */
fun ChatViewModel.rewind(p: com.suarez.coder.agent.Checkpoints.Point) {
    if (running) return
    viewModelScope.launch {
        val sha = p.sha
        if (sha.isNullOrBlank()) {
            messages += ChatMessage.Notice("Bu noktanın commit'i yok. Dal silinmedi ve force-reset yapılmadı.")
            save()
            return@launch
        }
        val branch = "coder/rewind-${System.currentTimeMillis()}"
        if (!ui.confirm(
                "Kontrol noktasına dön",
                "${p.repo}\n$branch dalı ${sha.take(7)} üzerine açılacak. main hareket ettirilmez.",
                "Geri dön",
                "Vazgeç",
            )
        ) {
            return@launch
        }
        val r = runCatchingCancellable { withContext(Dispatchers.IO) { agent.tools.github.createBranchAt(p.repo, branch, sha) } }
        messages +=
            ChatMessage.Notice(
                r.fold({ "Geri alma dalı: $branch" }, { "Dal oluşturulamadı: ${it.message?.take(200)}" }),
                isError = r.isFailure,
            )
        agent.invalidateSnapshot()
        agent.context.invalidate()
        save()
    }
}

fun ChatViewModel.loadRepoPaths() {
    val repo = agent.tools.activeRepo()
    if (repo.isBlank() || repo == pathsRepo || settings.githubToken.isBlank()) return
    pathsRepo = repo
    viewModelScope.launch {
        repoPaths =
            runCatching {
                withContext(Dispatchers.IO) {
                    agent.tools.filteredTree(repo, settings.contextRef.ifBlank { null }).map { it.path }
                }
            }.getOrDefault(emptyList())
    }
}
