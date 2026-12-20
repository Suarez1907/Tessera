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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

fun interface CouncilClientFactory {
    fun create(ref: ModelRef): LlmClient
}

fun interface CouncilPriceLookup {
    fun priceFor(modelId: String): Price
}

/**
 * Pure JVM live multi-round group-chat orchestrator for Konsey:
 * - Tur 1: Sequential independent takes streamed live into the group thread
 * - Tur 2..N: Sequential cross-debate rounds (configurable 1..10, live extendable) where each seat keeps
 *   a strict append-only prefix ChatMessage list for server-side KV-cache hits
 * - Mid-debate intervention: Always-unlocked injection immediately visible to all subsequent turns & Chairman
 * - Final Stage: Anonymized `Response A / B / C` peer ranking + aggregate rank math + Chairman decision card
 * - Revision round: Targeted revision + updated Chairman verdict
 */
class LiveCouncilOrchestrator(
    private val clientFactory: CouncilClientFactory,
    private val priceLookup: CouncilPriceLookup = CouncilPriceLookup { Pricing.defaultFor(it) },
    private val seatTimeoutMs: Long = DEFAULT_SEAT_TIMEOUT_MS,
    private val chairmanTimeoutMs: Long = DEFAULT_CHAIRMAN_TIMEOUT_MS,
    private val onCallRecorded: ((ModelRef, String, Usage, Double) -> Unit)? = null,
    initialState: KonseyState = KonseyState(),
) {
    private data class AgendaEvent(
        val round: Int,
        val message: KonseyMessage,
    )

    /** One seat's round-1 answer, held until all seats finish so history and events are written in seat order. */
    private class Round1Take(
        val seat: KonseySeat,
        val seatState: SeatConversationState,
        val prompt: String,
        val interventionCount: Int,
        val message: KonseyMessage,
    )

    private class SeatConversationState {
        val history: MutableList<ChatMessage> = ArrayList()
        var deliveredEventCursor: Int = 0
        var deliveredInterventionCursor: Int = 0
    }

    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<KonseyState> = _state.asStateFlow()

    private val stateLock = Any()
    private val interventions = CopyOnWriteArrayList<String>()
    private val skipToChairman = AtomicBoolean(false)
    private val pausedFlag = AtomicBoolean(false)
    private val targetRounds = AtomicInteger(KonseyConfig.DEFAULT_DEBATE_ROUNDS)
    private val agendaEvents = ArrayList<AgendaEvent>()
    private val seatConversations = LinkedHashMap<String, SeatConversationState>()
    private var activeAgendaId: String = initialState.agendaId
    private var activeTopic: String = initialState.topic
    /**
     * P35a/P-6: each seat's notes for every evidence page of the active agenda, or null for a debate without evidence.
     * Mirrors `KonseyState.evidence`, which is what is saved and restored.
     */
    @Volatile
    private var activeEvidence: CouncilEvidenceNotes? = null
    @Volatile
    private var pauseGate: CompletableDeferred<Unit>? = null

    private fun seatConversationFor(seatId: String): SeatConversationState =
        seatConversations.getOrPut(seatId) { SeatConversationState() }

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
            agendaEvents.clear()
            seatConversations.clear()
            activeAgendaId = next.agendaId
            activeTopic = next.topic
            activeEvidence = next.evidence
            targetRounds.set(next.targetRounds.coerceAtLeast(1))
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
            agendaEvents.clear()
            seatConversations.clear()
            activeAgendaId = ""
            activeTopic = ""
            activeEvidence = null
            targetRounds.set(KonseyConfig.DEFAULT_DEBATE_ROUNDS)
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
     * Extends an ongoing debate live by +1 full cross-debate round across all seats.
     * Returns the updated total target round count, or null if ranking/synthesis has already started.
     */
    fun requestExtraRound(): Int? {
        synchronized(stateLock) {
            val phase = _state.value.phase
            if (phase != KonseyPhase.ROUND_1_INITIAL && phase != KonseyPhase.ROUND_2_DEBATE) {
                return null
            }
            skipToChairman.set(false)
            val nextTarget = targetRounds.incrementAndGet()
            val notice = KonseyMessage(
                id = "msg-" + UUID.randomUUID().toString().take(8),
                agendaId = _state.value.agendaId,
                kind = KonseyMessageKind.SYSTEM_STATUS,
                round = _state.value.currentRound.coerceAtLeast(1),
                senderName = "Konsey",
                text = "+1 tartışma turu eklendi (hedef: $nextTarget tur)",
                isError = false,
            )
            _state.value = _state.value.copy(
                targetRounds = nextTarget,
                messages = _state.value.messages + notice,
                lastActivityAt = notice.timestamp,
            )
            return nextTarget
        }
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
     * Executes a configurable multi-round Konsey session on [topic]:
     * Tur 1 (Independent takes) -> Tur 2..N (Cross-debate) -> Anonymized peer ranking + Chairman verdict.
     */
    suspend fun runDebate(
        topic: String,
        config: KonseyConfig,
        evidence: CouncilEvidencePack? = null,
    ): ChairmanVerdict? {
        val cleanTopic = topic.trim()
        if (cleanTopic.isBlank()) return null

        val safeConfig = config.sanitized()
        // P35a: a pack that cannot be planned is left out, and the debate runs as before.
        // A pack with no readable text (empty or whitespace-only docs) yields no pages, so it is left out too.
        val evidencePlan =
            evidence
                ?.let { pack -> runCatching { CouncilEvidencePacker.plan(pack) }.getOrNull() }
                ?.takeIf { it.pages.isNotEmpty() }
        val initialTarget = safeConfig.debateRounds.coerceIn(KonseyConfig.MIN_DEBATE_ROUNDS, KonseyConfig.MAX_DEBATE_ROUNDS)
        val agendaId = "ag-" + UUID.randomUUID().toString().take(8)
        startSpendMeter(safeConfig.maxCostUsd)
        synchronized(stateLock) {
            interventions.clear()
            agendaEvents.clear()
            seatConversations.clear()
            activeAgendaId = agendaId
            activeTopic = cleanTopic
            activeEvidence = null
            targetRounds.set(initialTarget)
            skipToChairman.set(false)
            pausedFlag.set(false)
            pauseGate?.complete(Unit)
            pauseGate = null
        }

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
                currentRound = 1,
                targetRounds = initialTarget,
                activeSpeakerName = null,
                activeSpeakerModel = null,
                activeSpeakerPreview = "",
                paused = false,
                messages = prev.messages + topicMsg,
                latestVerdict = null,
                lastActivityAt = topicMsg.timestamp,
                evidence = null,
                costCapReached = false,
                seatErrors = emptyList(),
            )
        }

        // ---- P35a: every seat reads every evidence page before giving its first take ----
        if (evidencePlan != null && evidencePlan.pages.isNotEmpty()) {
            val notes = readEvidenceForSeats(agendaId, cleanTopic, safeConfig.seats, evidencePlan)
            activeEvidence = notes
            updateState { it.copy(evidence = notes) }
        }

        val round1Messages = ArrayList<KonseyMessage>()
        val debateMessages = ArrayList<KonseyMessage>()

        // ---- TUR 1: Independent member takes ----
        // Seats answer in parallel (at most ROUND1_SEAT_CONCURRENCY at once). Results are written back in seat order.
        val round1Takes =
            coroutineScope {
                val gate = Semaphore(ROUND1_SEAT_CONCURRENCY)
                safeConfig.seats.mapIndexed { index, seat ->
                    async {
                        gate.withPermit {
                            awaitIfPaused()
                            // The first seat always runs, so a skip request can never leave round 1 empty.
                            if (index > 0 && skipToChairman.get()) return@withPermit null
                            val seatState = synchronized(stateLock) { seatConversationFor(seat.id) }
                            val currentInterventions = interventions.toList()
                            val prompt = buildRound1Prompt(cleanTopic, seat, currentInterventions, evidenceBlockFor(seat.id))
                            val msg =
                                invokeSeatTurn(
                                    agendaId = agendaId,
                                    seat = seat,
                                    round = 1,
                                    kind = KonseyMessageKind.MEMBER_ROUND_1,
                                    systemPrompt = seatSystemPrompt(seat),
                                    priorHistory = seatState.history.toList(),
                                    userPrompt = prompt,
                                    roleTag = "round1",
                                    publishMessage = false,
                                )
                            if (msg == null) null else Round1Take(seat, seatState, prompt, currentInterventions.size, msg)
                        }
                    }
                }.awaitAll()
            }
        val publishedRound1 = round1Takes.filterNotNull()
        if (publishedRound1.isNotEmpty()) {
            updateState { state ->
                state.copy(
                    messages = state.messages + publishedRound1.map { it.message },
                    activeSpeakerPreview = "",
                    lastActivityAt = publishedRound1.last().message.timestamp,
                )
            }
        }
        for (take in round1Takes) {
            if (take == null) continue
            val msg = take.message
            synchronized(stateLock) {
                take.seatState.history += ChatMessage.User(take.prompt)
                take.seatState.history += ChatMessage.Assistant(msg.text, model = take.seat.modelRef.model)
                take.seatState.deliveredInterventionCursor = take.interventionCount
                agendaEvents += AgendaEvent(round = 1, message = msg)
            }
            round1Messages += msg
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
                    currentRound = 0,
                    activeSpeakerName = null,
                    activeSpeakerModel = null,
                    activeSpeakerPreview = "",
                    paused = false,
                )
            }
            return null
        }

        // ---- TUR 2..N: Append-only cross-debate rounds ----
        var nextRound = tryAdvanceToRankingOrNextRound(completedRound = 1, seatCount = safeConfig.seats.size)
        while (nextRound != null) {
            runCrossDebateRound(
                agendaId = agendaId,
                topic = cleanTopic,
                seats = safeConfig.seats,
                round = nextRound,
                outMessages = debateMessages,
            )
            nextRound = tryAdvanceToRankingOrNextRound(completedRound = nextRound, seatCount = safeConfig.seats.size)
        }

        // ---- Final Stage: Anonymized peer ranking + Chairman synthesis ----
        return runStage3RankingAndChairman(
            agendaId = agendaId,
            topic = cleanTopic,
            config = safeConfig,
            round1Messages = round1Messages,
            round2Messages = debateMessages,
            revisionMessages = emptyList(),
            priorVerdict = null,
        )
    }

    /**
     * Extends a finished agenda/draft verdict by 1 additional cross-debate round across all seats,
     * preserving each seat's append-only KV-cache prefix, then re-runs peer ranking & Chairman synthesis.
     */
    suspend fun extendOneMoreRound(config: KonseyConfig): ChairmanVerdict? {
        val snapshot = _state.value
        val agendaId = snapshot.agendaId
        if (agendaId.isBlank()) return null
        val topic = snapshot.topic.ifBlank { snapshot.latestVerdict?.topic.orEmpty() }
        if (topic.isBlank()) return null
        startSpendMeter(config.sanitized().maxCostUsd)

        val safeConfig = config.sanitized()
        hydrateSeatConversationsFromStateIfNeeded(agendaId, topic, safeConfig)

        val maxCompletedRound = snapshot.messages
            .filter {
                it.agendaId == agendaId &&
                    (it.kind == KonseyMessageKind.MEMBER_ROUND_1 || it.kind == KonseyMessageKind.MEMBER_ROUND_2)
            }
            .maxOfOrNull { it.round }
            ?.coerceAtLeast(1) ?: 1

        var round = maxCompletedRound + 1
        synchronized(stateLock) {
            targetRounds.set(round)
            skipToChairman.set(false)
            pausedFlag.set(false)
            pauseGate?.complete(Unit)
            pauseGate = null
        }

        val extraMessages = ArrayList<KonseyMessage>()
        var nextRound: Int? = round
        while (nextRound != null) {
            runCrossDebateRound(
                agendaId = agendaId,
                topic = topic,
                seats = safeConfig.seats,
                round = nextRound,
                outMessages = extraMessages,
            )
            nextRound = tryAdvanceToRankingOrNextRound(completedRound = nextRound, seatCount = safeConfig.seats.size)
        }

        val agendaMsgs = _state.value.messages.filter { it.agendaId == agendaId }
        val allRound1 = agendaMsgs.filter { it.kind == KonseyMessageKind.MEMBER_ROUND_1 }
        val allDebateRounds = agendaMsgs.filter { it.kind == KonseyMessageKind.MEMBER_ROUND_2 }
        return runStage3RankingAndChairman(
            agendaId = agendaId,
            topic = topic,
            config = safeConfig,
            round1Messages = allRound1,
            round2Messages = allDebateRounds,
            revisionMessages = emptyList(),
            priorVerdict = snapshot.latestVerdict,
        )
    }

    private fun tryAdvanceToRankingOrNextRound(completedRound: Int, seatCount: Int): Int? {
        synchronized(stateLock) {
            val candidate = completedRound + 1
            if (!skipToChairman.get() && candidate <= targetRounds.get()) {
                return candidate
            }
            _state.value = _state.value.copy(
                phase = KonseyPhase.ROUND_3_RANKING,
                activeSpeakerName = "Anonim Oylama",
                activeSpeakerModel = "$seatCount üye",
                activeSpeakerPreview = "",
            )
            return null
        }
    }

    private suspend fun runCrossDebateRound(
        agendaId: String,
        topic: String,
        seats: List<KonseySeat>,
        round: Int,
        outMessages: MutableList<KonseyMessage>,
    ) {
        updateState {
            it.copy(
                phase = KonseyPhase.ROUND_2_DEBATE,
                currentRound = round,
                targetRounds = targetRounds.get(),
                activeSpeakerName = null,
                activeSpeakerModel = null,
                activeSpeakerPreview = "",
            )
        }
        appendSystemStatus(agendaId = agendaId, round = round, text = "Tur $round · Çapraz Tartışma", isError = false)

        for (seat in seats) {
            awaitIfPaused()
            if (skipToChairman.get()) break
            if (costCapReached()) {
                noteCostCapOnce(agendaId, round)
                break
            }
            val seatState = synchronized(stateLock) { seatConversationFor(seat.id) }
            val currentInterventions = interventions.toList()
            val deltaSnapshot = synchronized(stateLock) {
                val end = agendaEvents.size
                val start = seatState.deliveredEventCursor.coerceIn(0, end)
                agendaEvents.subList(start, end)
                    .filter { it.message.senderSeatId != seat.id }
                    .toList()
            }
            val interventionsForTurn = if (round == 2 || seatState.deliveredInterventionCursor == 0) {
                currentInterventions
            } else {
                currentInterventions.drop(seatState.deliveredInterventionCursor.coerceIn(0, currentInterventions.size))
            }
            val userPrompt = buildCrossDebateDeltaPrompt(
                round = round,
                topic = topic,
                seat = seat,
                isFirstTurnForSeat = seatState.history.isEmpty(),
                deltaEvents = deltaSnapshot,
                interventionsForTurn = interventionsForTurn,
            )
            val msg = invokeSeatTurn(
                agendaId = agendaId,
                seat = seat,
                round = round,
                kind = KonseyMessageKind.MEMBER_ROUND_2,
                systemPrompt = seatSystemPrompt(seat),
                priorHistory = seatState.history.toList(),
                userPrompt = userPrompt,
                roleTag = "round$round",
            )
            if (msg != null) {
                synchronized(stateLock) {
                    seatState.history += ChatMessage.User(userPrompt)
                    seatState.history += ChatMessage.Assistant(msg.text, model = seat.modelRef.model)
                    agendaEvents += AgendaEvent(round = round, message = msg)
                    seatState.deliveredEventCursor = agendaEvents.size
                    seatState.deliveredInterventionCursor = currentInterventions.size
                }
                outMessages += msg
            }
        }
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

        hydrateSeatConversationsFromStateIfNeeded(agendaId, topic, safeConfig)

        markRevisionRequested(verdictId)
        skipToChairman.set(false)
        pausedFlag.set(false)
        pauseGate?.complete(Unit)
        pauseGate = null

        val nextRevRound = (snapshot.messages.filter { it.agendaId == agendaId }.maxOfOrNull { it.round } ?: 2).coerceAtLeast(2) + 1
        updateState {
            it.copy(
                agendaId = agendaId,
                topic = topic,
                phase = KonseyPhase.REVISION_ROUND,
                currentRound = nextRevRound,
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
            val seatState = synchronized(stateLock) { seatConversationFor(seat.id) }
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
                round = nextRevRound,
                kind = KonseyMessageKind.MEMBER_REVISION,
                systemPrompt = seatSystemPrompt(seat),
                priorHistory = seatState.history.toList(),
                userPrompt = prompt,
                roleTag = "revision",
            )
            if (msg != null) {
                synchronized(stateLock) {
                    seatState.history += ChatMessage.User(prompt)
                    seatState.history += ChatMessage.Assistant(msg.text, model = seat.modelRef.model)
                    agendaEvents += AgendaEvent(round = nextRevRound, message = msg)
                    seatState.deliveredEventCursor = agendaEvents.size
                    seatState.deliveredInterventionCursor = interventions.size
                }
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
                if (costCapReached()) return@async null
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
                    if (ce is TimeoutCancellationException) {
                        recordSeatError("ranking", seat, ce)
                        null
                    } else {
                        throw ce
                    }
                } catch (t: Throwable) {
                    recordSeatError("ranking", seat, t)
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

        val verdictRound = (round2Messages.maxOfOrNull { it.round } ?: 1) + 1
        if (chairmanError != null) {
            appendSystemStatus(agendaId = agendaId, round = verdictRound, text = chairmanError, isError = true)
        }

        val verdictMsg = KonseyMessage(
            id = "msg-" + UUID.randomUUID().toString().take(8),
            agendaId = agendaId,
            kind = KonseyMessageKind.CHAIRMAN_VERDICT,
            round = verdictRound,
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
        priorHistory: List<ChatMessage>,
        userPrompt: String,
        roleTag: String,
        /** False keeps the answer out of the transcript; the caller publishes it later in seat order. */
        publishMessage: Boolean = true,
    ): KonseyMessage? {
        if (costCapReached()) {
            noteCostCapOnce(agendaId, round)
            return null
        }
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
                    history = priorHistory + ChatMessage.User(userPrompt),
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
                    recordSeatError("round $round", seat, IllegalStateException("empty response"))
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
                            messages = if (publishMessage) state.messages + msg else state.messages,
                            activeSpeakerPreview = "",
                            lastActivityAt = msg.timestamp,
                        )
                    }
                    msg
                }
            }
        } catch (ce: CancellationException) {
            if (ce is TimeoutCancellationException) {
                recordSeatError("round $round", seat, ce)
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
            recordSeatError("round $round", seat, t)
            appendSystemStatus(
                agendaId = agendaId,
                round = round,
                text = "${seat.shortLabel()} yanıt veremedi (${t::class.simpleName}: ${t.message?.take(90) ?: "hata"}); devam ediliyor.",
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

    /** Spend of the debate in progress. Reset by runDebate and extendOneMoreRound; read by every seat call. */
    private val spendLock = Any()
    private var debateSpendUsd = 0.0
    private var debateMaxCostUsd: Double? = null
    private val capNoted = AtomicBoolean(false)

    private fun startSpendMeter(maxCostUsd: Double?) {
        synchronized(spendLock) {
            debateSpendUsd = 0.0
            debateMaxCostUsd = maxCostUsd
        }
        capNoted.set(false)
    }

    private fun costCapReached(): Boolean =
        synchronized(spendLock) { debateMaxCostUsd?.let { debateSpendUsd >= it } ?: false }

    /** Once per debate: a visible note and a state flag, so the UI and the transcript both say why seats stopped. */
    private fun noteCostCapOnce(agendaId: String, round: Int) {
        if (!capNoted.compareAndSet(false, true)) return
        val (spent, cap) = synchronized(spendLock) { debateSpendUsd to debateMaxCostUsd }
        updateState { it.copy(costCapReached = true) }
        appendSystemStatus(
            agendaId = agendaId,
            round = round,
            text = "Maliyet sınırına ulaşıldı (\$${String.format(java.util.Locale.ROOT, "%.4f", spent)} / \$${String.format(java.util.Locale.ROOT, "%.4f", cap ?: 0.0)}). " +
                "Yeni üye çağrısı başlatılmadı; mevcut görüşlerle devam ediliyor.",
            isError = true,
        )
    }

    private fun recordSeatError(
        stage: String,
        seat: KonseySeat,
        t: Throwable,
    ) {
        val err =
            KonseySeatError(
                stage = stage,
                seatId = seat.id,
                seatName = seat.shortLabel(),
                errorType = t::class.simpleName ?: "Error",
                message = (t.message ?: "").take(200),
            )
        updateState { it.copy(seatErrors = it.seatErrors + err) }
    }

    private fun resolveCallCost(modelId: String, usage: Usage, apiCostUsd: Double?): Double {
        if (apiCostUsd != null && apiCostUsd >= 0.0) return apiCostUsd
        usage.actualUsd?.takeIf { it.isFinite() && it > 0.0 }?.let { return it }
        val price = priceLookup.priceFor(modelId)
        return Pricing.cost(usage, price)
    }

    private fun recordCallStats(ref: ModelRef, roleTag: String, usage: Usage, costUsd: Double) {
        synchronized(spendLock) { debateSpendUsd += costUsd.coerceAtLeast(0.0) }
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
        val distinctDebateRounds = round2.map { it.round.coerceAtLeast(2) }.distinct()
        for (seat in seats) {
            val r1 = round1.lastOrNull { it.senderSeatId == seat.id }?.text.orEmpty().trim()
            val seatDebates = round2.filter { it.senderSeatId == seat.id && it.text.isNotBlank() }
                .groupBy { it.round.coerceAtLeast(2) }
                .toSortedMap()
            val debateBlock = seatDebates.entries.joinToString("\n\n") { (rnd, msgs) ->
                val body = msgs.joinToString("\n") { it.text.trim() }
                if (distinctDebateRounds.size <= 1) {
                    "[Çapraz Tartışma Görüşü]\n$body"
                } else {
                    "[Tur $rnd Görüşü]\n$body"
                }
            }
            val combined = when {
                r1.isNotBlank() && debateBlock.isNotBlank() -> "$r1\n\n$debateBlock"
                debateBlock.isNotBlank() -> debateBlock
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

    /**
     * Deterministically hydrates per-seat append-only history from persisted messages when an orchestrator
     * instance resumes an existing agenda (e.g., after app restart). No-op when the live in-memory history
     * for [agendaId] is already active, preserving 100% byte-identical prefixes.
     */
    private fun hydrateSeatConversationsFromStateIfNeeded(
        agendaId: String,
        topic: String,
        config: KonseyConfig,
    ) {
        synchronized(stateLock) {
            if (activeAgendaId == agendaId && seatConversations.isNotEmpty()) {
                return
            }
            agendaEvents.clear()
            seatConversations.clear()
            activeAgendaId = agendaId
            activeTopic = topic

            val seatById = config.seats.associateBy { it.id }
            val agendaMsgs = _state.value.messages.filter { it.agendaId == agendaId }
            val replayInterventions = ArrayList<String>()

            for (m in agendaMsgs) {
                when (m.kind) {
                    KonseyMessageKind.USER_INTERVENTION -> {
                        if (m.text.isNotBlank()) replayInterventions += m.text
                    }
                    KonseyMessageKind.MEMBER_ROUND_1 -> {
                        val seatId = m.senderSeatId ?: continue
                        val seat = seatById[seatId] ?: continue
                        val st = seatConversationFor(seatId)
                        val prompt = buildRound1Prompt(topic, seat, replayInterventions.toList(), evidenceBlockFor(seat.id))
                        st.history += ChatMessage.User(prompt)
                        st.history += ChatMessage.Assistant(m.text, model = seat.modelRef.model)
                        st.deliveredInterventionCursor = replayInterventions.size
                        agendaEvents += AgendaEvent(round = 1, message = m)
                    }
                    KonseyMessageKind.MEMBER_ROUND_2 -> {
                        val seatId = m.senderSeatId ?: continue
                        val seat = seatById[seatId] ?: continue
                        val st = seatConversationFor(seatId)
                        val rnd = m.round.coerceAtLeast(2)
                        val end = agendaEvents.size
                        val start = st.deliveredEventCursor.coerceIn(0, end)
                        val delta = agendaEvents.subList(start, end)
                            .filter { it.message.senderSeatId != seatId }
                            .toList()
                        val interventionsForTurn = if (rnd == 2 || st.deliveredInterventionCursor == 0) {
                            replayInterventions.toList()
                        } else {
                            replayInterventions.drop(st.deliveredInterventionCursor.coerceIn(0, replayInterventions.size))
                        }
                        val prompt = buildCrossDebateDeltaPrompt(
                            round = rnd,
                            topic = topic,
                            seat = seat,
                            isFirstTurnForSeat = st.history.isEmpty(),
                            deltaEvents = delta,
                            interventionsForTurn = interventionsForTurn,
                        )
                        st.history += ChatMessage.User(prompt)
                        st.history += ChatMessage.Assistant(m.text, model = seat.modelRef.model)
                        agendaEvents += AgendaEvent(round = rnd, message = m)
                        st.deliveredEventCursor = agendaEvents.size
                        st.deliveredInterventionCursor = replayInterventions.size
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun seatSystemPrompt(seat: KonseySeat): String = buildString {
        append("Sen Tessera Konseyi üyesisin (${seat.shortLabel()}). ")
        if (seat.lens.isNotBlank()) {
            append("Uzmanlık açın: ${seat.lens}. ")
        }
        append("Görüşlerini Türkçe, somut, öz (en fazla 4–6 kısa madde veya 2 kısa paragraf) ve yapıcı tartışma odaklı paylaş.")
    }

    private fun evidenceBlockFor(seatId: String): String? {
        val evidence = activeEvidence ?: return null
        val notes = evidence.notesBySeat[seatId] ?: return null
        return runCatching { CouncilEvidencePacker.renderNotesBlock(evidence, notes) }.getOrNull()
    }

    /**
     * P35a: each seat reads every page in a call of its own, outside its debate history, and keeps notes. Seats read in
     * parallel, at most [EVIDENCE_SEAT_CONCURRENCY] at a time; pages of one seat stay in order. A page that fails or
     * times out is noted as unread and the seat goes on; nothing here stops the debate. Cancellation propagates.
     * The result lists seats in the order given.
     */
    private suspend fun readEvidenceForSeats(
        agendaId: String,
        topic: String,
        seats: List<KonseySeat>,
        plan: CouncilEvidencePlan,
    ): CouncilEvidenceNotes = coroutineScope {
        appendSystemStatus(
            agendaId = agendaId,
            round = 1,
            text = "İnceleme materyali: ${plan.manifest.size} belge, ${plan.pages.size} sayfa. Her üye hepsini okuyor.",
            isError = false,
        )
        val gate = Semaphore(EVIDENCE_SEAT_CONCURRENCY)
        val notesPerSeat =
            seats.map { seat ->
                async { gate.withPermit { readSeatEvidence(agendaId, topic, seat, plan) } }
            }.awaitAll()
        CouncilEvidencePacker.notesRecord(
            plan = plan,
            notesBySeat = seats.mapIndexed { i, seat -> seat.id to notesPerSeat[i] }.toMap(),
        )
    }

    /** One seat's notes for every page, read in page order. */
    private suspend fun readSeatEvidence(
        agendaId: String,
        topic: String,
        seat: KonseySeat,
        plan: CouncilEvidencePlan,
    ): List<String?> {
        val notes = ArrayList<String?>(plan.pages.size)
        for (page in plan.pages) {
            awaitIfPaused()
            updateState {
                it.copy(
                    activeSpeakerName = seat.shortLabel(),
                    activeSpeakerModel = seat.modelRef.key,
                    activeSpeakerPreview = "Sayfa ${page.index}/${page.count} okunuyor",
                    activeSpeakerColorHex = seat.avatarColorHex,
                )
            }
            val note =
                try {
                    withTimeout(seatTimeoutMs) {
                        val client = clientFactory.create(seat.modelRef)
                        val resp =
                            client.complete(
                                system = seatSystemPrompt(seat),
                                history = listOf(ChatMessage.User(CouncilEvidencePacker.renderPagePrompt(plan, page, topic))),
                                tools = emptyList(),
                                options = CallOptions(maxOutputTokens = EVIDENCE_NOTE_MAX_OUTPUT_TOKENS),
                            )
                        val cost = resolveCallCost(seat.modelRef.model, resp.usage, resp.costUsd)
                        recordCallStats(seat.modelRef, "council_evidence", resp.usage, cost)
                        resp.message.text.trim().ifBlank { null }
                    }
                } catch (ce: CancellationException) {
                    if (ce !is TimeoutCancellationException) throw ce
                    null
                } catch (_: Throwable) {
                    null
                }
            if (note == null) {
                appendSystemStatus(
                    agendaId = agendaId,
                    round = 1,
                    text = "${seat.shortLabel()} sayfa ${page.index}/${page.count} için not çıkaramadı; devam ediliyor.",
                    isError = true,
                )
            }
            notes += note
        }
        return notes
    }

    private fun buildRound1Prompt(
        topic: String,
        seat: KonseySeat,
        currentInterventions: List<String>,
        evidenceBlock: String? = null,
    ): String = buildString {
        appendLine("TUR 1 — İLK GÖRÜŞLER")
        appendLine("Konu / İkilem: $topic")
        if (!evidenceBlock.isNullOrBlank()) {
            appendLine()
            appendLine(evidenceBlock)
        }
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

    private fun buildCrossDebateDeltaPrompt(
        round: Int,
        topic: String,
        seat: KonseySeat,
        isFirstTurnForSeat: Boolean,
        deltaEvents: List<AgendaEvent>,
        interventionsForTurn: List<String>,
    ): String = buildString {
        appendLine("TUR $round — ÇAPRAZ TARTIŞMA (DEBATE)")
        if (isFirstTurnForSeat) {
            appendLine("Ana Konu: $topic")
        }
        if (deltaEvents.isNotEmpty()) {
            val grouped = deltaEvents.groupBy { it.round }.toSortedMap()
            for ((evRound, events) in grouped) {
                appendLine()
                if (evRound == round) {
                    appendLine("Tur $round'de şu ana kadar söylenenler:")
                } else {
                    appendLine("Tur $evRound Görüşleri:")
                }
                events.forEach { ev ->
                    val m = ev.message
                    val tag = if (evRound == 1) {
                        m.senderLens.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
                    } else {
                        ""
                    }
                    appendLine("- ${m.senderName}$tag: ${m.text}")
                }
            }
        } else {
            appendLine()
            appendLine("Diğer üyelerden yeni yanıt gelmedi; mevcut pozisyonunu kritik riskler ve alternatiflerle derinleştir.")
        }
        if (interventionsForTurn.isNotEmpty()) {
            appendLine()
            appendLine("KULLANICININ CANLI MÜDAHALESİ (Doğrudan hitap et ve pozisyonunu buna göre güncelle):")
            interventionsForTurn.forEachIndexed { idx, note ->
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

    private fun currentRoundNumber(phase: KonseyPhase): Int {
        val cur = _state.value.currentRound
        if (cur > 0) return cur
        return when (phase) {
            KonseyPhase.ROUND_1_INITIAL, KonseyPhase.IDLE -> 1
            KonseyPhase.ROUND_2_DEBATE -> 2
            else -> 3
        }
    }

    companion object {
        /** P35a: room for one page's notes. */
        const val EVIDENCE_NOTE_MAX_OUTPUT_TOKENS = 1_200
        /** P-6: seats reading evidence at the same time. */
        const val EVIDENCE_SEAT_CONCURRENCY = 5
        const val ROUND1_SEAT_CONCURRENCY = 3

        const val DEFAULT_SEAT_TIMEOUT_MS = 120_000L
        const val DEFAULT_CHAIRMAN_TIMEOUT_MS = 180_000L
    }
}
