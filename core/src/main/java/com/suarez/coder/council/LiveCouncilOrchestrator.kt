package com.suarez.coder.council

import com.suarez.coder.cost.Price
import com.suarez.coder.cost.Pricing
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

fun interface CouncilClientFactory {
    fun create(ref: ModelRef): LlmClient
}

fun interface CouncilPriceLookup {
    fun priceFor(modelId: String): Price
}

/**
 * Pure JVM live multi-round group-chat orchestrator for Konsey:
 * - Tur 1: Sequential independent takes streamed live into the group thread
 * - Tur 2: Sequential cross-debate where members read Tur 1 + live user interventions
 * - Mid-debate intervention: Always-unlocked injection immediately visible to all subsequent turns & Chairman
 * - Tur 3: Anonymized `Response A / B / C` peer ranking + aggregate rank math + Chairman decision card
 * - Revision round: Targeted revision + updated Chairman verdict
 */
class LiveCouncilOrchestrator(
    private val clientFactory: CouncilClientFactory,
    private val priceLookup: CouncilPriceLookup = CouncilPriceLookup { Pricing.defaultFor(it) },
    private val seatTimeoutMs: Long = 45_000L,
    private val chairmanTimeoutMs: Long = 60_000L,
    private val onCallRecorded: ((ModelRef, String, Usage, Double) -> Unit)? = null,
    initialState: KonseyState = KonseyState(),
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<KonseyState> = _state.asStateFlow()

    private val stateLock = Any()
    private val interventions = CopyOnWriteArrayList<String>()
    private val skipToChairman = AtomicBoolean(false)
    private val pausedFlag = AtomicBoolean(false)
    @Volatile
    private var pauseGate: CompletableDeferred<Unit>? = null

    private fun updateState(transform: (KonseyState) -> KonseyState): KonseyState {
        synchronized(stateLock) {
            val next = transform(_state.value)
            _state.value = next
            return next
        }
    }

    fun replaceState(next: KonseyState) {
        synchronized(stateLock) {
            interventions.clear()
            next.messages
                .filter { it.kind == KonseyMessageKind.USER_INTERVENTION && it.agendaId == next.agendaId }
                .forEach { interventions.add(it.text) }
            skipToChairman.set(false)
            pausedFlag.set(false)
            pauseGate?.complete(Unit)
            pauseGate = null
            _state.value = next
        }
    }

    fun clearUnread() {
        updateState { it.copy(unreadCount = 0) }
    }

    fun clearAgenda() {
        synchronized(stateLock) {
            interventions.clear()
            skipToChairman.set(false)
            pausedFlag.set(false)
            pauseGate?.complete(Unit)
            pauseGate = null
            _state.value = KonseyState()
        }
    }

    fun pauseDebate() {
        if (!_state.value.isDebateActive) return
        pausedFlag.set(true)
        if (pauseGate == null || pauseGate?.isCompleted == true) {
            pauseGate = CompletableDeferred()
        }
        updateState { it.copy(paused = true) }
    }

    fun resumeDebate() {
        pausedFlag.set(false)
        pauseGate?.complete(Unit)
        pauseGate = null
        updateState { it.copy(paused = false) }
    }

    fun requestChairmanNow() {
        skipToChairman.set(true)
        resumeDebate()
    }

    /**
     * Immediately injects a user intervention into the live transcript. All subsequent member turns,
     * peer-ranking prompts, and Chairman synthesis directly see and must address this message.
     */
    fun injectUserIntervention(text: String, isRevision: Boolean = false): KonseyMessage? {
        val clean = text.trim()
        if (clean.isBlank()) return null
        interventions.add(clean)
        val cur = _state.value
        val msg = KonseyMessage(
            id = "msg-" + UUID.randomUUID().toString().take(8),
            agendaId = cur.agendaId,
            kind = KonseyMessageKind.USER_INTERVENTION,
            round = currentRoundNumber(cur.phase),
            senderName = "Sen",
            text = if (isRevision) "Revize Talebi: $clean" else clean,
        )
        updateState { state ->
            state.copy(
                messages = state.messages + msg,
                lastActivityAt = msg.timestamp,
            )
        }
        if (pausedFlag.get()) {
            resumeDebate()
        }
        return msg
    }

    fun approveVerdict(verdictId: String): ChairmanVerdict? =
        updateVerdict(verdictId) { it.copy(consensusState = ConsensusState.APPROVED) }

    fun markRevisionRequested(verdictId: String): ChairmanVerdict? =
        updateVerdict(verdictId) { it.copy(consensusState = ConsensusState.REVISION_REQUESTED) }

    fun markSentToKodcu(verdictId: String, missionId: String): ChairmanVerdict? =
        updateVerdict(verdictId) {
            it.copy(
                consensusState = ConsensusState.APPROVED,
                sentToKodcuMissionId = missionId,
            )
        }

    fun markStopped() {
        pausedFlag.set(false)
        pauseGate?.complete(Unit)
        pauseGate = null
        skipToChairman.set(false)
        updateState { state ->
            val fallbackPhase = if (state.latestVerdict != null) KonseyPhase.COMPLETE else KonseyPhase.IDLE
            state.copy(
                phase = fallbackPhase,
                activeSpeakerName = null,
                activeSpeakerModel = null,
                activeSpeakerPreview = "",
                paused = false,
            )
        }
    }

    private fun updateVerdict(
        verdictId: String,
        transform: (ChairmanVerdict) -> ChairmanVerdict,
    ): ChairmanVerdict? {
        var updated: ChairmanVerdict? = null
        updateState { state ->
            val newMessages = state.messages.map { m ->
                val v = m.verdict
                if (v != null && v.verdictId == verdictId) {
                    val nextV = transform(v)
                    updated = nextV
                    m.copy(verdict = nextV)
                } else {
                    m
                }
            }
            val nextLatest = state.latestVerdict?.let { v ->
                if (v.verdictId == verdictId) {
                    val nextV = transform(v)
                    updated = nextV
                    nextV
                } else {
                    v
                }
            }
            state.copy(messages = newMessages, latestVerdict = nextLatest)
        }
        return updated
    }

    /**
     * Executes a full 3-round Konsey session on [topic]:
     * Tur 1 (Independent takes) -> Tur 2 (Cross-debate) -> Tur 3 (Anonymized peer ranking + Chairman verdict).
     */
    suspend fun runDebate(topic: String, config: KonseyConfig): ChairmanVerdict? {
        val cleanTopic = topic.trim()
        if (cleanTopic.isBlank()) return null

        val safeConfig = config.sanitized()
        val agendaId = "ag-" + UUID.randomUUID().toString().take(8)
        interventions.clear()
        skipToChairman.set(false)
        pausedFlag.set(false)
        pauseGate?.complete(Unit)
        pauseGate = null

        val topicMsg = KonseyMessage(
            id = "msg-" + UUID.randomUUID().toString().take(8),
            agendaId = agendaId,
            kind = KonseyMessageKind.USER_TOPIC,
            round = 1,
            senderName = "Sen",
            text = cleanTopic,
        )

        updateState { prev ->
            prev.copy(
                agendaId = agendaId,
                topic = cleanTopic,
                phase = KonseyPhase.ROUND_1_INITIAL,
                activeSpeakerName = null,
                activeSpeakerModel = null,
                activeSpeakerPreview = "",
                paused = false,
                messages = prev.messages + topicMsg,
                latestVerdict = null,
                lastActivityAt = topicMsg.timestamp,
            )
        }

        val round1Messages = ArrayList<KonseyMessage>()
        val round2Messages = ArrayList<KonseyMessage>()

        // ---- TUR 1: Independent member takes ----
        for (seat in safeConfig.seats) {
            awaitIfPaused()
            if (skipToChairman.get() && round1Messages.isNotEmpty()) break
            val prompt = buildRound1Prompt(cleanTopic, seat, interventions.toList())
            val msg = invokeSeatTurn(
                agendaId = agendaId,
                seat = seat,
                round = 1,
                kind = KonseyMessageKind.MEMBER_ROUND_1,
                systemPrompt = seatSystemPrompt(seat),
                userPrompt = prompt,
                roleTag = "round1",
            )
            if (msg != null) {
                round1Messages += msg
            }
        }

        if (round1Messages.isEmpty()) {
            appendSystemStatus(
                agendaId = agendaId,
                round = 1,
                text = "Hiçbir konsey üyesi yanıt veremedi. Sağlayıcı anahtarlarını ve modelleri kontrol edin.",
                isError = true,
            )
            updateState {
                it.copy(
                    phase = KonseyPhase.IDLE,
                    activeSpeakerName = null,
                    activeSpeakerModel = null,
                    activeSpeakerPreview = "",
                    paused = false,
                )
            }
            return null
        }

        // ---- TUR 2: Cross-debate ----
        if (!skipToChairman.get()) {
            updateState {
                it.copy(
                    phase = KonseyPhase.ROUND_2_DEBATE,
                    activeSpeakerName = null,
                    activeSpeakerModel = null,
                    activeSpeakerPreview = "",
                )
            }
            appendSystemStatus(agendaId = agendaId, round = 2, text = "Tur 2 · Çapraz Tartışma", isError = false)

            for (seat in safeConfig.seats) {
                awaitIfPaused()
                if (skipToChairman.get()) break
                val prompt = buildRound2Prompt(
                    topic = cleanTopic,
                    seat = seat,
                    round1Messages = round1Messages,
                    round2MessagesSoFar = round2Messages,
                    userInterventions = interventions.toList(),
                )
                val msg = invokeSeatTurn(
                    agendaId = agendaId,
                    seat = seat,
                    round = 2,
                    kind = KonseyMessageKind.MEMBER_ROUND_2,
                    systemPrompt = seatSystemPrompt(seat),
                    userPrompt = prompt,
                    roleTag = "round2",
                )
                if (msg != null) {
                    round2Messages += msg
                }
            }
        }

        // ---- TUR 3: Anonymized peer ranking + Chairman synthesis ----
        return runStage3RankingAndChairman(
            agendaId = agendaId,
            topic = cleanTopic,
            config = safeConfig,
            round1Messages = round1Messages,
            round2Messages = round2Messages,
            revisionMessages = emptyList(),
            priorVerdict = null,
        )
    }

    /**
     * Runs a targeted revision round after the user taps "Revize İste" and enters feedback.
     */
    suspend fun runRevisionRound(
        verdictId: String,
        feedback: String,
        config: KonseyConfig,
    ): ChairmanVerdict? {
        val cleanFeedback = feedback.trim()
        if (cleanFeedback.isBlank()) return null

        val safeConfig = config.sanitized()
        val snapshot = _state.value
        val priorVerdict = snapshot.latestVerdict?.takeIf { it.verdictId == verdictId }
            ?: snapshot.messages.lastOrNull { it.verdict?.verdictId == verdictId }?.verdict
        val agendaId = priorVerdict?.agendaId?.ifBlank { snapshot.agendaId }
            ?: snapshot.agendaId.ifBlank { "ag-" + UUID.randomUUID().toString().take(8) }
        val topic = priorVerdict?.topic?.ifBlank { snapshot.topic } ?: snapshot.topic.ifBlank { cleanFeedback }

        markRevisionRequested(verdictId)
        skipToChairman.set(false)
        pausedFlag.set(false)
        pauseGate?.complete(Unit)
        pauseGate = null

        updateState {
            it.copy(
                agendaId = agendaId,
                topic = topic,
                phase = KonseyPhase.REVISION_ROUND,
                activeSpeakerName = null,
                activeSpeakerModel = null,
                activeSpeakerPreview = "",
                paused = false,
            )
        }
        injectUserIntervention(cleanFeedback, isRevision = true)

        val agendaMsgs = _state.value.messages.filter { it.agendaId == agendaId }
        val round1Msgs = agendaMsgs.filter { it.kind == KonseyMessageKind.MEMBER_ROUND_1 }
        val round2Msgs = agendaMsgs.filter { it.kind == KonseyMessageKind.MEMBER_ROUND_2 }
        val revisionMsgs = ArrayList<KonseyMessage>()

        for (seat in safeConfig.seats) {
            awaitIfPaused()
            if (skipToChairman.get() && revisionMsgs.isNotEmpty()) break
            val prompt = buildRevisionPrompt(
                topic = topic,
                seat = seat,
                priorVerdict = priorVerdict,
                revisionFeedback = cleanFeedback,
                interventions = interventions.toList(),
                revisionSoFar = revisionMsgs,
            )
            val msg = invokeSeatTurn(
                agendaId = agendaId,
                seat = seat,
                round = 3,
                kind = KonseyMessageKind.MEMBER_REVISION,
                systemPrompt = seatSystemPrompt(seat),
                userPrompt = prompt,
                roleTag = "revision",
            )
            if (msg != null) {
                revisionMsgs += msg
            }
        }

        val verdict = synthesizeChairmanVerdict(
            agendaId = agendaId,
            topic = topic,
            config = safeConfig,
            round1Messages = round1Msgs,
            round2Messages = round2Msgs,
            revisionMessages = revisionMsgs,
            ballots = emptyList(),
            aggregateRankings = priorVerdict?.aggregateRankings.orEmpty(),
            labelToPosition = emptyMap(),
            priorVerdict = priorVerdict,
            revisionCount = (priorVerdict?.revisionCount ?: 0) + 1,
        )
        return verdict
    }

    private suspend fun runStage3RankingAndChairman(
        agendaId: String,
        topic: String,
        config: KonseyConfig,
        round1Messages: List<KonseyMessage>,
        round2Messages: List<KonseyMessage>,
        revisionMessages: List<KonseyMessage>,
        priorVerdict: ChairmanVerdict?,
    ): ChairmanVerdict {
        updateState {
            it.copy(
                phase = KonseyPhase.ROUND_3_RANKING,
                activeSpeakerName = "Anonim Oylama",
                activeSpeakerModel = "${config.seats.size} üye",
                activeSpeakerPreview = "",
            )
        }

        val positions = buildAnonymizablePositions(config.seats, round1Messages, round2Messages)
        val identities = config.seats.flatMap { listOf(it.displayName, it.modelRef.key, it.modelRef.model) }
        val bundle = KarpathyPeerRanking.anonymizePositions(positions, identities)
        val labelToSeatId = bundle.labelToPosition.mapValues { it.value.seatId }

        val ballots = if (positions.size >= 2) {
            val rankingPrompt = KarpathyPeerRanking.buildRankingPrompt(
                topic = topic,
                bundle = bundle,
                userInterventions = interventions.toList(),
            )
            collectPeerBallots(config.seats, rankingPrompt)
        } else {
            emptyList()
        }

        val aggregate = if (ballots.isNotEmpty()) {
            KarpathyPeerRanking.calculateAggregateRankings(ballots, bundle.labelToPosition)
        } else {
            emptyList()
        }

        return synthesizeChairmanVerdict(
            agendaId = agendaId,
            topic = topic,
            config = config,
            round1Messages = round1Messages,
            round2Messages = round2Messages,
            revisionMessages = revisionMessages,
            ballots = ballots,
            aggregateRankings = aggregate,
            labelToPosition = bundle.labelToPosition,
            priorVerdict = priorVerdict,
            revisionCount = priorVerdict?.revisionCount ?: 0,
        )
    }

    private suspend fun collectPeerBallots(
        seats: List<KonseySeat>,
        rankingPrompt: String,
    ): List<PeerBallot> = coroutineScope {
        seats.map { seat ->
            async {
                try {
                    withTimeout(seatTimeoutMs) {
                        val client = clientFactory.create(seat.modelRef)
                        val resp = client.complete(
                            system = "You are an impartial peer evaluator. Output concise critique followed strictly by FINAL RANKING:.",
                            history = listOf(ChatMessage.User(rankingPrompt)),
                            tools = emptyList(),
                            options = CallOptions(maxOutputTokens = 700, minimalThinking = true),
                        )
                        val cost = resolveCallCost(seat.modelRef.model, resp.usage, resp.costUsd)
                        recordCallStats(seat.modelRef, "rank", resp.usage, cost)
                        val raw = resp.message.text.trim()
                        val parsed = KarpathyPeerRanking.parseRankingFromText(raw)
                        if (raw.isBlank() || parsed.isEmpty()) null else PeerBallot(
                            voterSeatId = seat.id,
                            voterModelKey = seat.modelRef.key,
                            rawEvaluation = raw,
                            parsedRanking = parsed,
                        )
                    }
                } catch (ce: CancellationException) {
                    if (ce is TimeoutCancellationException) null else throw ce
                } catch (_: Throwable) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun synthesizeChairmanVerdict(
        agendaId: String,
        topic: String,
        config: KonseyConfig,
        round1Messages: List<KonseyMessage>,
        round2Messages: List<KonseyMessage>,
        revisionMessages: List<KonseyMessage>,
        ballots: List<PeerBallot>,
        aggregateRankings: List<PeerRankEntry>,
        labelToPosition: Map<String, KarpathyPeerRanking.AnonymizablePosition>,
        priorVerdict: ChairmanVerdict?,
        revisionCount: Int,
    ): ChairmanVerdict {
        val chairmanRef = config.chairman
        val chairmanLabel = config.chairmanLabel()
        updateState {
            it.copy(
                phase = KonseyPhase.CHAIRMAN_SYNTHESIS,
                activeSpeakerName = "Başkan · $chairmanLabel",
                activeSpeakerModel = chairmanRef.key,
                activeSpeakerPreview = "",
                activeSpeakerColorHex = 0xFFD97706L,
            )
        }

        val chairmanPrompt = KarpathyPeerRanking.buildChairmanPrompt(
            topic = topic,
            round1Messages = round1Messages,
            round2Messages = round2Messages,
            revisionMessages = revisionMessages,
            userInterventions = interventions.toList(),
            ballots = ballots,
            aggregateRankings = aggregateRankings,
            labelToPosition = labelToPosition,
            priorVerdict = priorVerdict,
        )

        var chairmanUsage: Usage? = null
        var chairmanCost = 0.0
        var chairmanError: String? = null
        var rawMarkdown = ""

        try {
            withTimeout(chairmanTimeoutMs) {
                val client = clientFactory.create(chairmanRef)
                val resp = client.complete(
                    system = "Sen Konsey Başkanı'sın. Tüm tartışmayı, kullanıcı müdahalelerini ve anonim oylama verilerini sentezleyip Türkçe net bir Konsey Kararı yaz.",
                    history = listOf(ChatMessage.User(chairmanPrompt)),
                    tools = emptyList(),
                    options = CallOptions(
                        maxOutputTokens = 1_400,
                        onProgress = { prog ->
                            if (prog.previewText.isNotBlank()) {
                                updateState { it.copy(activeSpeakerPreview = prog.previewText) }
                            }
                        },
                    ),
                )
                rawMarkdown = resp.message.text.trim()
                chairmanUsage = resp.usage
                chairmanCost = resolveCallCost(chairmanRef.model, resp.usage, resp.costUsd)
                recordCallStats(chairmanRef, "chairman", resp.usage, chairmanCost)
            }
        } catch (ce: CancellationException) {
            if (ce is TimeoutCancellationException) {
                chairmanError = "Başkan zaman aşımına uğradı; oylama özetiyle taslak oluşturuldu."
            } else {
                throw ce
            }
        } catch (t: Throwable) {
            chairmanError = "Başkan yanıtı alınamadı (${t.message?.take(100) ?: "hata"}); oylama özetiyle taslak oluşturuldu."
        }

        val labelToSeatId = labelToPosition.mapValues { it.value.seatId }
        val verdictId = "v-" + UUID.randomUUID().toString().take(8)
        val verdict = if (rawMarkdown.isNotBlank()) {
            KarpathyPeerRanking.parseChairmanVerdict(
                verdictId = verdictId,
                agendaId = agendaId,
                topic = topic,
                chairmanModelKey = chairmanRef.key,
                chairmanDisplayName = chairmanLabel,
                rawMarkdown = rawMarkdown,
                aggregateRankings = aggregateRankings,
                labelToSeatId = labelToSeatId,
                revisionCount = revisionCount,
            )
        } else {
            val topRank = aggregateRankings.firstOrNull()
            val topMsg = topRank?.let { r ->
                (round2Messages + round1Messages).lastOrNull { it.senderSeatId == r.seatId }?.text
            } ?: (round2Messages + round1Messages).lastOrNull()?.text.orEmpty()
            ChairmanVerdict(
                verdictId = verdictId,
                agendaId = agendaId,
                topic = topic,
                chairmanModelKey = chairmanRef.key,
                chairmanDisplayName = chairmanLabel,
                rawMarkdown = topMsg,
                recommendation = topMsg.take(800).ifBlank { "Başkan yanıtı üretilemedi." },
                consensusSummary = if (aggregateRankings.isNotEmpty()) {
                    "Anonim oylama lideri: ${aggregateRankings.first().displayName} (ort. ${aggregateRankings.first().averageRank})"
                } else {
                    "Üye görüşleri toplandı."
                },
                openRisks = listOfNotNull(chairmanError),
                aggregateRankings = aggregateRankings,
                labelToSeatId = labelToSeatId,
                consensusState = ConsensusState.DRAFT_VERDICT,
                revisionCount = revisionCount,
            )
        }

        if (chairmanError != null) {
            appendSystemStatus(agendaId = agendaId, round = 3, text = chairmanError, isError = true)
        }

        val verdictMsg = KonseyMessage(
            id = "msg-" + UUID.randomUUID().toString().take(8),
            agendaId = agendaId,
            kind = KonseyMessageKind.CHAIRMAN_VERDICT,
            round = 3,
            senderName = "Başkan · $chairmanLabel",
            senderModelKey = chairmanRef.key,
            senderLens = "Konsey Başkanı",
            avatarColorHex = 0xFFD97706L,
            text = verdict.recommendation,
            verdict = verdict,
            usage = chairmanUsage,
            costUsd = chairmanCost,
        )

        updateState { state ->
            state.copy(
                phase = KonseyPhase.COMPLETE,
                activeSpeakerName = null,
                activeSpeakerModel = null,
                activeSpeakerPreview = "",
                paused = false,
                messages = state.messages + verdictMsg,
                latestVerdict = verdict,
                lastActivityAt = verdictMsg.timestamp,
            )
        }
        return verdict
    }

    private suspend fun invokeSeatTurn(
        agendaId: String,
        seat: KonseySeat,
        round: Int,
        kind: KonseyMessageKind,
        systemPrompt: String,
        userPrompt: String,
        roleTag: String,
    ): KonseyMessage? {
        updateState {
            it.copy(
                activeSpeakerName = seat.shortLabel(),
                activeSpeakerModel = seat.modelRef.key,
                activeSpeakerPreview = "",
                activeSpeakerColorHex = seat.avatarColorHex,
            )
        }
        return try {
            withTimeout(seatTimeoutMs) {
                val client = clientFactory.create(seat.modelRef)
                val resp = client.complete(
                    system = systemPrompt,
                    history = listOf(ChatMessage.User(userPrompt)),
                    tools = emptyList(),
                    options = CallOptions(
                        maxOutputTokens = 700,
                        onProgress = { prog ->
                            if (prog.previewText.isNotBlank()) {
                                updateState { s -> s.copy(activeSpeakerPreview = prog.previewText) }
                            }
                        },
                    ),
                )
                val text = resp.message.text.trim()
                val cost = resolveCallCost(seat.modelRef.model, resp.usage, resp.costUsd)
                recordCallStats(seat.modelRef, roleTag, resp.usage, cost)
                if (text.isBlank()) {
                    appendSystemStatus(
                        agendaId = agendaId,
                        round = round,
                        text = "${seat.shortLabel()} boş yanıt döndürdü; diğer üyelerle devam ediliyor.",
                        isError = true,
                    )
                    null
                } else {
                    val msg = KonseyMessage(
                        id = "msg-" + UUID.randomUUID().toString().take(8),
                        agendaId = agendaId,
                        kind = kind,
                        round = round,
                        senderSeatId = seat.id,
                        senderName = seat.shortLabel(),
                        senderModelKey = seat.modelRef.key,
                        senderLens = seat.lens,
                        avatarColorHex = seat.avatarColorHex,
                        text = text,
                        usage = resp.usage,
                        costUsd = cost,
                    )
                    updateState { state ->
                        state.copy(
                            messages = state.messages + msg,
                            activeSpeakerPreview = "",
                            lastActivityAt = msg.timestamp,
                        )
                    }
                    msg
                }
            }
        } catch (ce: CancellationException) {
            if (ce is TimeoutCancellationException) {
                appendSystemStatus(
                    agendaId = agendaId,
                    round = round,
                    text = "${seat.shortLabel()} zaman aşımına uğradı; kalan üyelerle devam ediliyor.",
                    isError = true,
                )
                null
            } else {
                throw ce
            }
        } catch (t: Throwable) {
            appendSystemStatus(
                agendaId = agendaId,
                round = round,
                text = "${seat.shortLabel()} yanıt veremedi (${t.message?.take(90) ?: "hata"}); devam ediliyor.",
                isError = true,
            )
            null
        }
    }

    private fun appendSystemStatus(agendaId: String, round: Int, text: String, isError: Boolean) {
        val msg = KonseyMessage(
            id = "msg-" + UUID.randomUUID().toString().take(8),
            agendaId = agendaId,
            kind = KonseyMessageKind.SYSTEM_STATUS,
            round = round,
            senderName = "Konsey",
            text = text,
            isError = isError,
        )
        updateState { state ->
            state.copy(
                messages = state.messages + msg,
                lastActivityAt = msg.timestamp,
            )
        }
    }

    private suspend fun awaitIfPaused() {
        while (pausedFlag.get()) {
            val gate = pauseGate ?: break
            gate.await()
        }
    }

    private fun resolveCallCost(modelId: String, usage: Usage, apiCostUsd: Double?): Double {
        if (apiCostUsd != null && apiCostUsd >= 0.0) return apiCostUsd
        val price = priceLookup.priceFor(modelId)
        return Pricing.cost(usage, price)
    }

    private fun recordCallStats(ref: ModelRef, roleTag: String, usage: Usage, costUsd: Double) {
        updateState { state ->
            state.copy(stats = state.stats.plus(usage, costUsd))
        }
        onCallRecorded?.invoke(ref, roleTag, usage, costUsd)
    }

    private fun buildAnonymizablePositions(
        seats: List<KonseySeat>,
        round1: List<KonseyMessage>,
        round2: List<KonseyMessage>,
    ): List<KarpathyPeerRanking.AnonymizablePosition> {
        val bySeat = ArrayList<KarpathyPeerRanking.AnonymizablePosition>()
        for (seat in seats) {
            val r1 = round1.lastOrNull { it.senderSeatId == seat.id }?.text.orEmpty().trim()
            val r2 = round2.lastOrNull { it.senderSeatId == seat.id }?.text.orEmpty().trim()
            val combined = when {
                r1.isNotBlank() && r2.isNotBlank() -> "$r1\n\n[Çapraz Tartışma Görüşü]\n$r2"
                r2.isNotBlank() -> r2
                r1.isNotBlank() -> r1
                else -> ""
            }
            if (combined.isNotBlank()) {
                bySeat += KarpathyPeerRanking.AnonymizablePosition(
                    seatId = seat.id,
                    modelKey = seat.modelRef.key,
                    displayName = seat.shortLabel(),
                    content = combined,
                )
            }
        }
        return bySeat
    }

    private fun seatSystemPrompt(seat: KonseySeat): String = buildString {
        append("Sen Tessera Konseyi üyesisin (${seat.shortLabel()}). ")
        if (seat.lens.isNotBlank()) {
            append("Uzmanlık açın: ${seat.lens}. ")
        }
        append("Görüşlerini Türkçe, somut, öz (en fazla 4–6 kısa madde veya 2 kısa paragraf) ve yapıcı tartışma odaklı paylaş.")
    }

    private fun buildRound1Prompt(
        topic: String,
        seat: KonseySeat,
        currentInterventions: List<String>,
    ): String = buildString {
        appendLine("TUR 1 — İLK GÖRÜŞLER")
        appendLine("Konu / İkilem: $topic")
        if (seat.lens.isNotBlank()) {
            appendLine("Senin Perspektif Açın: ${seat.lens}")
        }
        if (currentInterventions.isNotEmpty()) {
            appendLine()
            appendLine("Kullanıcının Canlı Müdahaleleri (MUTLAKA doğrudan dikkate al ve yanıtla):")
            currentInterventions.forEachIndexed { idx, note ->
                appendLine("${idx + 1}. $note")
            }
        }
        appendLine()
        append("Diğer üyelerden bağımsız olarak ilk teknik/stratejik görüşünü, ana trade-off'ları ve önerini net biçimde yaz.")
    }

    private fun buildRound2Prompt(
        topic: String,
        seat: KonseySeat,
        round1Messages: List<KonseyMessage>,
        round2MessagesSoFar: List<KonseyMessage>,
        userInterventions: List<String>,
    ): String = buildString {
        appendLine("TUR 2 — ÇAPRAZ TARTIŞMA (DEBATE)")
        appendLine("Ana Konu: $topic")
        appendLine()
        appendLine("Tur 1 Görüşleri:")
        round1Messages.forEach { m ->
            val tag = m.senderLens.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
            appendLine("- ${m.senderName}$tag: ${m.text}")
        }
        if (round2MessagesSoFar.isNotEmpty()) {
            appendLine()
            appendLine("Tur 2'de şu ana kadar söylenenler:")
            round2MessagesSoFar.forEach { m ->
                appendLine("- ${m.senderName}: ${m.text}")
            }
        }
        if (userInterventions.isNotEmpty()) {
            appendLine()
            appendLine("KULLANICININ CANLI MÜDAHALESİ (Doğrudan hitap et ve pozisyonunu buna göre güncelle):")
            userInterventions.forEachIndexed { idx, note ->
                appendLine("${idx + 1}. $note")
            }
        }
        appendLine()
        append("(${seat.shortLabel()}${seat.lens.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}): ")
        append("Katılmadığın noktaları, kör noktaları, riskleri ve varsa kullanıcının müdahalesini doğrudan adresleyerek kısa ve keskin bir yanıt ver.")
    }

    private fun buildRevisionPrompt(
        topic: String,
        seat: KonseySeat,
        priorVerdict: ChairmanVerdict?,
        revisionFeedback: String,
        interventions: List<String>,
        revisionSoFar: List<KonseyMessage>,
    ): String = buildString {
        appendLine("REVİZE TURU")
        appendLine("Konu: $topic")
        if (priorVerdict != null) {
            appendLine()
            appendLine("Önceki Başkan Kararı:")
            appendLine(priorVerdict.recommendation)
        }
        appendLine()
        appendLine("Kullanıcının Revize Talebi: $revisionFeedback")
        if (interventions.size > 1) {
            appendLine()
            appendLine("Önceki Kullanıcı Müdahaleleri:")
            interventions.dropLast(1).forEachIndexed { i, note -> appendLine("${i + 1}. $note") }
        }
        if (revisionSoFar.isNotEmpty()) {
            appendLine()
            appendLine("Diğer Üyelerin Revize Görüşleri:")
            revisionSoFar.forEach { m -> appendLine("- ${m.senderName}: ${m.text}") }
        }
        appendLine()
        append("Kullanıcının revize talebine odaklanarak kararın hangi kısımlarının nasıl güncellenmesi gerektiğini kısaca yaz.")
    }

    private fun currentRoundNumber(phase: KonseyPhase): Int = when (phase) {
        KonseyPhase.ROUND_1_INITIAL, KonseyPhase.IDLE -> 1
        KonseyPhase.ROUND_2_DEBATE -> 2
        else -> 3
    }
}
