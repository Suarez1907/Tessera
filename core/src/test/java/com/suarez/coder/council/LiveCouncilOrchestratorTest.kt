package com.suarez.coder.council

import com.suarez.coder.cost.Price
import com.suarez.coder.data.Provider
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.LlmResponse
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.llm.Usage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class LiveCouncilOrchestratorTest {

    private fun sixSeatConfig(): KonseyConfig {
        val base = KonseyConfig.defaultConfig()
        val extra = KonseySeat(
            id = "seat-6",
            modelRef = ModelRef(Provider.AZURE_AI, "gpt-5.4"),
            displayName = "GPT-5.4",
            avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[5],
            lens = KonseySeat.DEFAULT_LENSES[5],
        )
        return base.copy(seats = base.seats + extra)
    }

    @Test
    fun multiRoundDebatePropagatesTranscriptAcrossSixSeatsWithGracefulPartialFailure() = runBlocking {
        val config = sixSeatConfig()
        val recordedCalls = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        val promptsBySeat = Collections.synchronizedMap(HashMap<String, MutableList<String>>())

        val orchestrator = LiveCouncilOrchestrator(
            clientFactory = { ref ->
                object : LlmClient {
                    override val model: String = ref.model
                    override suspend fun complete(
                        system: String,
                        history: List<ChatMessage>,
                        tools: List<ToolSpec>,
                        options: CallOptions,
                    ): LlmResponse {
                        val prompt = (history.last() as ChatMessage.User).text
                        promptsBySeat.getOrPut(ref.key) { Collections.synchronizedList(ArrayList()) }.add(prompt)

                        // Seat 2 (qwen4-max) fails in Tur 1 only
                        if (ref.model == "qwen4-max" && prompt.contains("TUR 1")) {
                            throw IllegalStateException("Simulated HTTP 503 for Qwen")
                        }
                        // Seat 5 (gemini-4-hydrogen) times out in Tur 2 & Tur 3
                        if (ref.model == "gemini-4-hydrogen" && !prompt.contains("TUR 1")) {
                            delay(400L)
                        }
                        // Chairman verdict
                        if (ref.model == config.chairman.model && prompt.contains("Konsey Başkanı")) {
                            return LlmResponse(
                                message = ChatMessage.Assistant(
                                    text = """
                                        ## Nihai Öneri & Gerekçe
                                        Modüler SQLite + arka plan senkronizasyonu seçildi.

                                        ## Üye Uzlaşma / İtiraz Özeti
                                        Başarılı üyeler çoğunlukla uzlaştı.

                                        ## Açık Sorular / Riskler
                                        - İki oturum arası kuyruk kilidi doğrulanmalı
                                    """.trimIndent(),
                                ),
                                usage = Usage(input = 1000, output = 300),
                            )
                        }
                        if (prompt.contains("FINAL RANKING:")) {
                            return LlmResponse(
                                message = ChatMessage.Assistant(
                                    text = "Değerlendirme tamam.\nFINAL RANKING:\n1. Response A\n2. Response B\n3. Response C\n4. Response D",
                                ),
                                usage = Usage(input = 400, output = 80),
                            )
                        }
                        if (prompt.contains("TUR 1")) {
                            return LlmResponse(
                                message = ChatMessage.Assistant("Tur1-${ref.model}: Yerel önbellek önce gelmeli."),
                                usage = Usage(input = 200, output = 60),
                            )
                        }
                        return LlmResponse(
                            message = ChatMessage.Assistant("Tur2-${ref.model}: Ergo ve Nova Pro görüşlerine katılıyorum."),
                            usage = Usage(input = 350, output = 90),
                        )
                    }

                    override suspend fun listModels(): List<String> = listOf(ref.model)
                }
            },
            priceLookup = { Price(1.0, 2.0, 0.1) },
            seatTimeoutMs = 80L,
            chairmanTimeoutMs = 500L,
            onCallRecorded = { ref, role, _, _ -> recordedCalls.add(ref.model to role) },
        )

        val verdict = orchestrator.runDebate("Offline cache vs cloud sync", config)
        assertNotNull(verdict)
        val state = orchestrator.state.value
        assertEquals(KonseyPhase.COMPLETE, state.phase)
        assertEquals(ConsensusState.DRAFT_VERDICT, verdict!!.consensusState)

        // Tur 1: 5 of 6 succeeded (qwen4-max failed gracefully without aborting remaining seats)
        val round1Msgs = state.messages.filter { it.kind == KonseyMessageKind.MEMBER_ROUND_1 }
        assertEquals(5, round1Msgs.size)

        // Tur 1 prompts are independent (none contain another seat's Tur 1 output)
        val seat3Tur1Prompt = promptsBySeat["nvidia_nim/nemotron-3-ultra-550b"]!!.first { it.contains("TUR 1") }
        assertFalse(seat3Tur1Prompt.contains("Tur1-global.amazon.ergo-1.0"))

        // Tur 2: 5 of 6 succeeded (gemini-4-hydrogen timed out gracefully)
        val round2Msgs = state.messages.filter { it.kind == KonseyMessageKind.MEMBER_ROUND_2 }
        assertEquals(5, round2Msgs.size)

        // Tur 2 prompt saw Tur 1 outputs
        val seat2Tur2Prompt = promptsBySeat["qwen/qwen4-max"]!!.first { it.contains("TUR 2") }
        assertTrue(seat2Tur2Prompt.contains("Tur1-global.amazon.ergo-1.0"))

        // Tur 3 peer ranking prompts remained strictly anonymized
        val rankPrompt = promptsBySeat["aws_bedrock/global.amazon.ergo-1.0"]!!.first { it.contains("FINAL RANKING:") }
        assertTrue(rankPrompt.contains("Response A:"))
        assertFalse(rankPrompt.contains("global.amazon.ergo-1.0"))
        assertFalse(rankPrompt.contains("nemotron-3-ultra-550b"))

        // Partial failures generated status notices & stats were accumulated
        assertTrue(state.messages.any { it.kind == KonseyMessageKind.SYSTEM_STATUS && it.isError })
        assertTrue(verdict.aggregateRankings.isNotEmpty())
        assertEquals("seat-1", verdict.aggregateRankings.first().seatId)
        assertTrue(state.stats.callsCount >= 14)
        assertTrue(state.stats.totalTokens > 0L)
        assertTrue(recordedCalls.any { it.second == "chairman" })
    }

    @Test
    fun midDebateUserInterventionIsInjectedIntoSubsequentTurnsAndChairman() = runBlocking {
        val config = KonseyConfig.defaultConfig()
        val seat2Entered = CompletableDeferred<Unit>()
        val releaseSeat2 = CompletableDeferred<Unit>()
        val seenPrompts = Collections.synchronizedMap(HashMap<String, MutableList<String>>())
        val interventionText = "Ek kısıt: Aylık maliyet 25 doları kesinlikle aşmamalı!"

        val orchestrator = LiveCouncilOrchestrator(
            clientFactory = { ref ->
                object : LlmClient {
                    override val model: String = ref.model
                    override suspend fun complete(
                        system: String,
                        history: List<ChatMessage>,
                        tools: List<ToolSpec>,
                        options: CallOptions,
                    ): LlmResponse {
                        val prompt = (history.last() as ChatMessage.User).text
                        seenPrompts.getOrPut(ref.model) { Collections.synchronizedList(ArrayList()) }.add(prompt)

                        if (ref.model == "qwen4-max" && prompt.contains("TUR 1")) {
                            seat2Entered.complete(Unit)
                            releaseSeat2.await()
                        }
                        if (ref.model == config.chairman.model && prompt.contains("Konsey Başkanı")) {
                            return LlmResponse(
                                message = ChatMessage.Assistant(
                                    "## Nihai Öneri & Gerekçe\n25 dolar sınırı korundu.\n\n## Üye Uzlaşma / İtiraz Özeti\nUzlaşıldı.\n\n## Açık Sorular / Riskler\n- Yok",
                                ),
                                usage = Usage(100, 40),
                            )
                        }
                        if (prompt.contains("FINAL RANKING:")) {
                            return LlmResponse(
                                message = ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B\n3. Response C\n4. Response D\n5. Response E"),
                                usage = Usage(100, 20),
                            )
                        }
                        return LlmResponse(
                            message = ChatMessage.Assistant("Görüş: ${ref.model}"),
                            usage = Usage(100, 30),
                        )
                    }

                    override suspend fun listModels(): List<String> = emptyList()
                }
            },
        )

        val job = async { orchestrator.runDebate("Bulut maliyeti nasıl düşer?", config) }
        seat2Entered.await()

        val injected = orchestrator.injectUserIntervention(interventionText)
        assertNotNull(injected)
        assertEquals(KonseyMessageKind.USER_INTERVENTION, injected!!.kind)
        assertTrue(orchestrator.state.value.messages.any { it.text == interventionText })

        releaseSeat2.complete(Unit)
        val verdict = job.await()
        assertNotNull(verdict)

        // Tur 1 runs seats in parallel (bounded), so which Tur 1 prompts already held the intervention depends on timing.
        // Delivery is still guaranteed from Tur 2 on, which the assertions below check.

        // All Tur 2 debate prompts & ranking prompts & Chairman prompt saw the intervention
        config.seats.forEach { seat ->
            val r2Prompt = seenPrompts[seat.modelRef.model]!!.first { it.contains("TUR 2") }
            assertTrue("${seat.modelRef.model} Tur 2 missed user intervention", r2Prompt.contains(interventionText))
        }
        val chairmanPrompt = seenPrompts[config.chairman.model]!!.last()
        assertTrue(chairmanPrompt.contains(interventionText))
    }

    @Test
    fun earlyChairmanRequestAndConsensusRevisionStateTransitionsWorkCleanly() = runBlocking {
        val config = KonseyConfig.defaultConfig()
        val seat2Entered = CompletableDeferred<Unit>()
        val releaseSeat2 = CompletableDeferred<Unit>()

        val orchestrator = LiveCouncilOrchestrator(
            clientFactory = { ref ->
                object : LlmClient {
                    override val model: String = ref.model
                    override suspend fun complete(
                        system: String,
                        history: List<ChatMessage>,
                        tools: List<ToolSpec>,
                        options: CallOptions,
                    ): LlmResponse {
                        val prompt = (history.last() as ChatMessage.User).text
                        if (ref.model == "qwen4-max" && prompt.contains("TUR 1")) {
                            seat2Entered.complete(Unit)
                            releaseSeat2.await()
                        }
                        if (ref.model == config.chairman.model && prompt.contains("Konsey Başkanı")) {
                            val isRev = prompt.contains("REVİZE TURU")
                            val body = if (isRev) {
                                "## Nihai Öneri & Gerekçe\nRevize edildi: Canary rollout eklendi.\n\n## Üye Uzlaşma / İtiraz Özeti\nRevize uzlaşma.\n\n## Açık Sorular / Riskler\n- Canary metriği"
                            } else {
                                "## Nihai Öneri & Gerekçe\nİlk taslak öneri.\n\n## Üye Uzlaşma / İtiraz Özeti\nİlk uzlaşma.\n\n## Açık Sorular / Riskler\n- Rollback riski"
                            }
                            return LlmResponse(ChatMessage.Assistant(body), Usage(120, 45))
                        }
                        if (prompt.contains("FINAL RANKING:")) {
                            return LlmResponse(
                                message = ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B"),
                                usage = Usage(90, 20),
                            )
                        }
                        return LlmResponse(ChatMessage.Assistant("Kısa katkı: ${ref.model}"), Usage(80, 25))
                    }

                    override suspend fun listModels(): List<String> = emptyList()
                }
            },
        )

        val job = async { orchestrator.runDebate("Release stratejisi", config) }
        seat2Entered.await()
        orchestrator.requestChairmanNow()
        releaseSeat2.complete(Unit)

        val firstVerdict = job.await()!!
        // Seats already running when the chairman was requested finish their Tur 1 take; seats not yet started are skipped.
        // Which seats those are depends on timing under bounded parallel Tur 1, so only the lower bound is fixed.
        assertTrue(orchestrator.state.value.messages.count { it.kind == KonseyMessageKind.MEMBER_ROUND_1 } >= 2)
        // Tur 2 is skipped completely.
        assertEquals(0, orchestrator.state.value.messages.count { it.kind == KonseyMessageKind.MEMBER_ROUND_2 })
        assertEquals(ConsensusState.DRAFT_VERDICT, firstVerdict.consensusState)

        // DRAFT_VERDICT -> REVISION_REQUESTED -> new DRAFT_VERDICT (revisionCount=1) -> APPROVED
        val revVerdict = orchestrator.runRevisionRound(firstVerdict.verdictId, "Canary rollout şartı ekle", config)!!
        val storedFirst = orchestrator.state.value.messages
            .first { it.verdict?.verdictId == firstVerdict.verdictId }.verdict!!
        assertEquals(ConsensusState.REVISION_REQUESTED, storedFirst.consensusState)
        assertEquals(1, revVerdict.revisionCount)
        assertEquals(ConsensusState.DRAFT_VERDICT, revVerdict.consensusState)
        assertTrue(revVerdict.recommendation.contains("Canary rollout"))

        val approved = orchestrator.approveVerdict(revVerdict.verdictId)!!
        assertEquals(ConsensusState.APPROVED, approved.consensusState)
        assertEquals(ConsensusState.APPROVED, orchestrator.state.value.latestVerdict?.consensusState)

        val dispatched = orchestrator.markSentToKodcu(approved.verdictId, "bm-konsey1")!!
        assertEquals("bm-konsey1", dispatched.sentToKodcuMissionId)
    }

    @Test
    fun defaultTimeoutsSupportDeepReasoningSeatsAndChairman() {
        assertEquals(120_000L, LiveCouncilOrchestrator.DEFAULT_SEAT_TIMEOUT_MS)
        assertEquals(180_000L, LiveCouncilOrchestrator.DEFAULT_CHAIRMAN_TIMEOUT_MS)

        val defaultOrchestrator = LiveCouncilOrchestrator(
            clientFactory = { ref ->
                object : LlmClient {
                    override val model: String = ref.model
                    override suspend fun complete(
                        system: String,
                        history: List<ChatMessage>,
                        tools: List<ToolSpec>,
                        options: CallOptions,
                    ): LlmResponse = LlmResponse(ChatMessage.Assistant("ok"), Usage())

                    override suspend fun listModels(): List<String> = emptyList()
                }
            },
        )
        val seatField = LiveCouncilOrchestrator::class.java.getDeclaredField("seatTimeoutMs").apply { isAccessible = true }
        val chairField = LiveCouncilOrchestrator::class.java.getDeclaredField("chairmanTimeoutMs").apply { isAccessible = true }
        assertEquals(120_000L, seatField.getLong(defaultOrchestrator))
        assertEquals(180_000L, chairField.getLong(defaultOrchestrator))
    }
}
