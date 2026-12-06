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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class KonseyRoundsAndKvCacheTest {

    private data class RecordedSeatCall(
        val system: String,
        val history: List<ChatMessage>,
    )

    private fun threeSeatConfig(debateRounds: Int): KonseyConfig {
        val defaults = KonseyConfig.defaultConfig()
        return defaults.copy(
            seats = defaults.seats.take(3),
            debateRounds = debateRounds,
        )
    }

    @Test
    fun konseyConfigRoundTripsCustomDebateRoundsClampsRangeAndDefaultsSafely() {
        val defaultCfg = KonseyConfig.defaultConfig()
        assertEquals(KonseyConfig.DEFAULT_DEBATE_ROUNDS, defaultCfg.debateRounds)

        val tooLow = defaultCfg.copy(debateRounds = 0).sanitized()
        assertEquals(KonseyConfig.MIN_DEBATE_ROUNDS, tooLow.debateRounds)

        val negative = defaultCfg.copy(debateRounds = -4).sanitized()
        assertEquals(KonseyConfig.MIN_DEBATE_ROUNDS, negative.debateRounds)

        val tooHigh = defaultCfg.copy(debateRounds = 15).sanitized()
        assertEquals(KonseyConfig.MAX_DEBATE_ROUNDS, tooHigh.debateRounds)

        val sixRounds = defaultCfg.copy(debateRounds = 6).sanitized()
        val restored = KonseyConfig.fromJson(sixRounds.toJson())
        assertNotNull(restored)
        assertEquals(6, restored!!.debateRounds)

        // Backward compatibility: saved JSON without debateRounds defaults to DEFAULT_DEBATE_ROUNDS (2)
        val legacyJson = """
            {
              "seats": [
                {"id": "seat-1", "modelKey": "aws_bedrock/global.amazon.ergo-1.0", "displayName": "Ergo 1.0", "avatarColorHex": 1929007, "lens": "Mimar"},
                {"id": "seat-2", "modelKey": "qwen/qwen4-max", "displayName": "Qwen 4 Max", "avatarColorHex": 8142573, "lens": "Risk"}
              ],
              "chairman": "gemini/gemini-4-neon",
              "chairmanDisplayName": "gemini-4-neon"
            }
        """.trimIndent()
        val legacyRestored = KonseyConfig.fromJson(legacyJson)
        assertNotNull(legacyRestored)
        assertEquals(KonseyConfig.DEFAULT_DEBATE_ROUNDS, legacyRestored!!.debateRounds)

        // KonseyState preserves currentRound / targetRounds
        val state = KonseyState(
            agendaId = "ag-1",
            topic = "Önbellek tasarımı",
            phase = KonseyPhase.ROUND_2_DEBATE,
            currentRound = 4,
            targetRounds = 6,
        )
        val stateRestored = KonseyState.fromJson(state.toJson().toString())
        assertEquals(4, stateRestored.currentRound)
        assertEquals(6, stateRestored.targetRounds)
        assertEquals("Tur 4/6 · Çapraz Tartışma", stateRestored.phaseHeadline())
    }

    @Test
    fun sessionStatsCompactLabelFormatsCachedTokenSavings() {
        assertEquals("0 çağrı · $0", KonseySessionStats().compactLabel())

        val withoutCache = KonseySessionStats(
            totalInputTokens = 1000L,
            totalOutputTokens = 500L,
            totalCachedTokens = 0L,
            totalCostUsd = 0.01,
            callsCount = 4,
        )
        assertFalse(withoutCache.compactLabel().contains("önbellek"))

        val withCache = KonseySessionStats(
            totalInputTokens = 2000L,
            totalOutputTokens = 500L,
            totalCachedTokens = 1200L,
            totalCostUsd = 0.012,
            callsCount = 6,
        )
        val label = withCache.compactLabel()
        assertTrue("Expected cache hit summary in '$label'", label.contains("önbellek 1.2k (%60)"))
        assertEquals(60, withCache.cacheHitPercent())
    }

    @Test
    fun orchestratorExecutesConfiguredFourRoundsAndFormatsChairmanPromptByRound() = runBlocking {
        val config = threeSeatConfig(debateRounds = 4)
        var capturedChairmanPrompt = ""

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
                        if (ref.model == config.chairman.model && prompt.contains("Konsey Başkanı")) {
                            capturedChairmanPrompt = prompt
                            return LlmResponse(
                                ChatMessage.Assistant(
                                    "## Nihai Öneri & Gerekçe\n4 turlu karar.\n\n## Üye Uzlaşma / İtiraz Özeti\nTam uyum.\n\n## Açık Sorular / Riskler\n- Yok",
                                ),
                                Usage(300, 90),
                            )
                        }
                        if (prompt.contains("FINAL RANKING:")) {
                            return LlmResponse(
                                ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B\n3. Response C"),
                                Usage(120, 30),
                            )
                        }
                        val roundTag = Regex("""TUR\s+(\d+)""").find(prompt)?.groupValues?.get(1) ?: "1"
                        return LlmResponse(
                            ChatMessage.Assistant("Tur$roundTag-${ref.model} net görüş."),
                            Usage(input = 200, output = 40, cached = if (roundTag != "1") 120 else 0),
                        )
                    }

                    override suspend fun listModels(): List<String> = emptyList()
                }
            },
            priceLookup = { Price(1.0, 2.0, 0.1) },
        )

        val verdict = orchestrator.runDebate("KV-cache ve multi-round kuyruk", config)
        assertNotNull(verdict)
        val state = orchestrator.state.value
        assertEquals(KonseyPhase.COMPLETE, state.phase)
        assertEquals(4, state.currentRound)
        assertEquals(4, state.targetRounds)

        val r1 = state.messages.filter { it.kind == KonseyMessageKind.MEMBER_ROUND_1 }
        val r2Plus = state.messages.filter { it.kind == KonseyMessageKind.MEMBER_ROUND_2 }
        assertEquals(3, r1.size)
        assertEquals(9, r2Plus.size)
        assertEquals(listOf(2, 3, 4), r2Plus.map { it.round }.distinct().sorted())

        assertTrue(capturedChairmanPrompt.contains("STAGE 1.5 - Tur 2 Çapraz Tartışma:"))
        assertTrue(capturedChairmanPrompt.contains("STAGE 1.5 - Tur 3 Çapraz Tartışma:"))
        assertTrue(capturedChairmanPrompt.contains("STAGE 1.5 - Tur 4 Çapraz Tartışma:"))
        assertTrue(state.stats.totalCachedTokens > 0L)
        assertTrue(state.stats.compactLabel().contains("önbellek"))
    }

    @Test
    fun orchestratorExtendsLiveAndPostVerdictViaExtendOneMoreRoundAndConcludesEarlyViaChairmanNow() = runBlocking {
        // Part A + B: Live extension (+1 from Tur 2 -> Tur 3) and post-verdict extension (-> Tur 4)
        val config2Rounds = threeSeatConfig(debateRounds = 2)
        val enteredTur2 = CompletableDeferred<Unit>()
        val releaseTur2 = CompletableDeferred<Unit>()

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
                        if (ref.model == config2Rounds.seats.first().modelRef.model && prompt.contains("TUR 2")) {
                            if (!enteredTur2.isCompleted) {
                                enteredTur2.complete(Unit)
                                releaseTur2.await()
                            }
                        }
                        if (ref.model == config2Rounds.chairman.model && prompt.contains("Konsey Başkanı")) {
                            return LlmResponse(
                                ChatMessage.Assistant(
                                    "## Nihai Öneri & Gerekçe\nSentez hazır.\n\n## Üye Uzlaşma / İtiraz Özeti\nUzlaşma sağlandı.\n\n## Açık Sorular / Riskler\n- Yok",
                                ),
                                Usage(150, 50),
                            )
                        }
                        if (prompt.contains("FINAL RANKING:")) {
                            return LlmResponse(
                                ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B\n3. Response C"),
                                Usage(100, 25),
                            )
                        }
                        val roundTag = Regex("""TUR\s+(\d+)""").find(prompt)?.groupValues?.get(1) ?: "1"
                        return LlmResponse(ChatMessage.Assistant("Tur$roundTag-${ref.model}"), Usage(100, 30))
                    }

                    override suspend fun listModels(): List<String> = emptyList()
                }
            },
        )

        val liveJob = async { orchestrator.runDebate("Uzatılabilir tartışma", config2Rounds) }
        enteredTur2.await()

        val updatedTarget = orchestrator.requestExtraRound()
        assertEquals(3, updatedTarget)
        assertEquals(3, orchestrator.state.value.targetRounds)
        releaseTur2.complete(Unit)

        val firstVerdict = liveJob.await()
        assertNotNull(firstVerdict)
        val roundsAfterLiveExt = orchestrator.state.value.messages
            .filter { it.kind == KonseyMessageKind.MEMBER_ROUND_2 }
            .map { it.round }
            .distinct()
            .sorted()
        assertEquals(listOf(2, 3), roundsAfterLiveExt)

        // Post-verdict "+1 Tur Daha Tartışın" adds Tur 4 and produces a new verdict
        val secondVerdict = orchestrator.extendOneMoreRound(config2Rounds)
        assertNotNull(secondVerdict)
        assertNotEquals(firstVerdict!!.verdictId, secondVerdict!!.verdictId)
        val roundsAfterPostExt = orchestrator.state.value.messages
            .filter { it.kind == KonseyMessageKind.MEMBER_ROUND_2 }
            .map { it.round }
            .distinct()
            .sorted()
        assertEquals(listOf(2, 3, 4), roundsAfterPostExt)

        // Part C: Conclude early via requestChairmanNow() during a 5-round debate
        val config5Rounds = threeSeatConfig(debateRounds = 5)
        val earlyEnteredTur2 = CompletableDeferred<Unit>()
        val earlyReleaseTur2 = CompletableDeferred<Unit>()
        val earlyOrch = LiveCouncilOrchestrator(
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
                        if (ref.model == config5Rounds.seats.first().modelRef.model && prompt.contains("TUR 2")) {
                            earlyEnteredTur2.complete(Unit)
                            earlyReleaseTur2.await()
                        }
                        if (ref.model == config5Rounds.chairman.model && prompt.contains("Konsey Başkanı")) {
                            return LlmResponse(
                                ChatMessage.Assistant(
                                    "## Nihai Öneri & Gerekçe\nErken karar.\n\n## Üye Uzlaşma / İtiraz Özeti\nTamam.\n\n## Açık Sorular / Riskler\n- Yok",
                                ),
                                Usage(120, 40),
                            )
                        }
                        if (prompt.contains("FINAL RANKING:")) {
                            return LlmResponse(
                                ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B\n3. Response C"),
                                Usage(90, 20),
                            )
                        }
                        return LlmResponse(ChatMessage.Assistant("Görüş ${ref.model}"), Usage(80, 25))
                    }

                    override suspend fun listModels(): List<String> = emptyList()
                }
            },
        )

        val earlyJob = async { earlyOrch.runDebate("5 turlu ama erken kesilen", config5Rounds) }
        earlyEnteredTur2.await()
        earlyOrch.requestChairmanNow()
        earlyReleaseTur2.complete(Unit)

        val earlyVerdict = earlyJob.await()
        assertNotNull(earlyVerdict)
        val maxRoundReached = earlyOrch.state.value.messages
            .filter { it.kind == KonseyMessageKind.MEMBER_ROUND_2 }
            .maxOf { it.round }
        assertEquals(2, maxRoundReached)
        // Seat #1 ran Tur 2 before requestChairmanNow(), remaining seats in Tur 2 and Tur 3..5 were skipped
        assertEquals(1, earlyOrch.state.value.messages.count { it.kind == KonseyMessageKind.MEMBER_ROUND_2 })
    }

    @Test
    fun orchestratorMaintainsStrictPerSeatAppendOnlyPrefixAcrossMultiRoundAndExtension() = runBlocking {
        val config = threeSeatConfig(debateRounds = 3)
        val seatCalls = Collections.synchronizedMap(LinkedHashMap<String, MutableList<RecordedSeatCall>>())
        val tur2Seat2Reached = CompletableDeferred<Unit>()
        val releaseTur2Seat2 = CompletableDeferred<Unit>()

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
                        if (ref.model == config.chairman.model && prompt.contains("Konsey Başkanı")) {
                            return LlmResponse(
                                ChatMessage.Assistant(
                                    "## Nihai Öneri & Gerekçe\nÖn bellek dostu karar.\n\n## Üye Uzlaşma / İtiraz Özeti\nTam uyum.\n\n## Açık Sorular / Riskler\n- Yok",
                                ),
                                Usage(200, 60),
                            )
                        }
                        if (prompt.contains("FINAL RANKING:")) {
                            return LlmResponse(
                                ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B\n3. Response C"),
                                Usage(100, 20),
                            )
                        }
                        // Record exact (system, history) snapshot for every debate turn per seat
                        seatCalls.getOrPut(ref.key) { Collections.synchronizedList(ArrayList()) }
                            .add(RecordedSeatCall(system = system, history = history.toList()))

                        if (ref.model == config.seats[1].modelRef.model && prompt.contains("TUR 2")) {
                            tur2Seat2Reached.complete(Unit)
                            releaseTur2Seat2.await()
                        }

                        val roundTag = Regex("""TUR\s+(\d+)""").find(prompt)?.groupValues?.get(1) ?: "Rev"
                        return LlmResponse(
                            ChatMessage.Assistant("Turn-$roundTag-${ref.model}: Yanıt."),
                            Usage(input = 150, output = 40, cached = if (roundTag != "1") 100 else 0),
                        )
                    }

                    override suspend fun listModels(): List<String> = emptyList()
                }
            },
        )

        val job = async { orchestrator.runDebate("KV-cache prefix değişmezliği testi", config) }
        tur2Seat2Reached.await()
        orchestrator.injectUserIntervention("Canlı kısıt: Gecikme 200ms altında kalmalı")
        releaseTur2Seat2.complete(Unit)

        assertNotNull(job.await())
        // Also extend by +1 round after verdict to verify Round 4 keeps the exact Round 1..3 prefix intact
        assertNotNull(orchestrator.extendOneMoreRound(config))

        config.seats.forEach { seat ->
            val calls = seatCalls[seat.modelRef.key]
            assertNotNull("Expected recorded calls for ${seat.modelRef.key}", calls)
            assertEquals("Seat ${seat.id} should have 4 debate calls (Tur 1..4)", 4, calls!!.size)

            val expectedSystem = calls[0].system
            calls.forEachIndexed { roundIdx, call ->
                assertEquals(
                    "Seat ${seat.id} system prompt changed at round ${roundIdx + 1}",
                    expectedSystem,
                    call.system,
                )
                assertEquals((roundIdx * 2) + 1, call.history.size)
                call.history.forEachIndexed { msgIdx, msg ->
                    if (msgIdx % 2 == 0) {
                        assertTrue("Expected User message at [$roundIdx][$msgIdx]", msg is ChatMessage.User)
                    } else {
                        assertTrue("Expected Assistant message at [$roundIdx][$msgIdx]", msg is ChatMessage.Assistant)
                    }
                }
            }

            // Strict append-only prefix invariance: every message at index i in Round k is byte-identical at index i in Round k+1
            for (k in 0 until calls.lastIndex) {
                val prev = calls[k].history
                val next = calls[k + 1].history
                assertTrue("Round ${k + 2} history must strictly grow beyond Round ${k + 1}", next.size > prev.size)
                for (i in prev.indices) {
                    assertEquals(
                        "Seat ${seat.id} prefix mutated between round ${k + 1} and ${k + 2} at history[$i]",
                        prev[i],
                        next[i],
                    )
                }
            }
        }
    }
}
