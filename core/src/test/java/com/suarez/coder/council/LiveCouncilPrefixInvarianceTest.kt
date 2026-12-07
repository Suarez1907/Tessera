package com.suarez.coder.council

import com.suarez.coder.cost.Price
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.LlmResponse
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.llm.Usage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * LiveCouncilOrchestrator KV-cache önek değişmezliği:
 * Koltuk sistem öneki Tur 1 / Tur 5 / Tur 10'da bayt-bayt (ve referans) özdeş;
 * koltuk geçmişi yalnızca sona eklenir (append-only), önceki mesajlar yerinde değişmez.
 */
class LiveCouncilPrefixInvarianceTest {

    private data class SeatCall(val model: String, val system: String, val history: List<ChatMessage>)

    private fun twoSeatConfig(rounds: Int): KonseyConfig {
        val defaults = KonseyConfig.defaultConfig()
        return defaults.copy(seats = defaults.seats.take(2), debateRounds = rounds)
    }

    @Test
    fun seatSystemPrefixIsByteIdenticalAcrossTurns1_5_10AndHistoryIsAppendOnly() = runBlocking {
        val config = twoSeatConfig(rounds = 10)
        val seatModels = config.seats.map { it.modelRef.model }.toSet()
        val calls = CopyOnWriteArrayList<SeatCall>()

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
                        if (system.startsWith("Sen Tessera Konseyi üyesisin")) {
                            calls += SeatCall(ref.model, system, history.toList())
                        }
                        if (ref.model == config.chairman.model && prompt.contains("Konsey Başkanı")) {
                            return LlmResponse(
                                ChatMessage.Assistant(
                                    "## Nihai Öneri & Gerekçe\n10 turlu karar.\n\n## Üye Uzlaşma / İtiraz Özeti\nTam uyum.\n\n## Açık Sorular / Riskler\n- Yok",
                                ),
                                Usage(300, 90),
                            )
                        }
                        if (prompt.contains("FINAL RANKING:")) {
                            return LlmResponse(
                                ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B"),
                                Usage(120, 30),
                            )
                        }
                        val roundTag = Regex("""TUR\s+(\d+)""").find(prompt)?.groupValues?.get(1) ?: "1"
                        return LlmResponse(
                            ChatMessage.Assistant("Tur$roundTag-${ref.model} net görüş."),
                            Usage(input = 200, output = 40, cached = if (roundTag != "1") 150 else 0),
                        )
                    }

                    override suspend fun listModels(): List<String> = emptyList()
                }
            },
            priceLookup = { Price(1.0, 2.0, 0.1) },
        )

        val verdict = orchestrator.runDebate("KV-cache önek değişmezliği", config)
        assertNotNull(verdict)

        for (model in seatModels) {
            val seatCalls = calls.filter { it.model == model }
            assertEquals("10 tur bekleniyordu (1 ilk + 9 çapraz)", 10, seatCalls.size)

            // Sistem öneki Tur 1/5/10'da bayt-bayt özdeş.
            val sys1 = seatCalls[0].system
            assertEquals(sys1, seatCalls[4].system)
            assertEquals(sys1, seatCalls[9].system)
            assertTrue(seatCalls.all { it.system == sys1 })
            // Dondurulmuş tek nesne: referans eşitliği.
            assertTrue(seatCalls.all { it.system === sys1 })
            // Önek dinamik token içermez (tur numarası / zaman damgası).
            assertTrue(!Regex("""TUR\s+\d+""").containsMatchIn(sys1))
            assertTrue(!Regex("\\b20\\d\\d-\\d\\d-\\d\\d\\b").containsMatchIn(sys1))

            // Append-only: her turun geçmişi bir sonrakinin ön eki olarak yerinde korunur.
            for (i in 0 until seatCalls.size - 1) {
                val earlier = seatCalls[i].history
                val later = seatCalls[i + 1].history
                assertTrue(later.size >= earlier.size)
                for (j in earlier.indices) {
                    assertEquals(
                        "Koltuk mesajı $j yerinde değiştirilmiş (KV-cache prefix bust)",
                        earlier[j],
                        later[j],
                    )
                }
            }
        }
    }
}
