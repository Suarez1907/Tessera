package com.suarez.coder.council

import com.suarez.coder.cost.Price
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.LlmResponse
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.llm.Usage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class LiveCouncilParallelCostCapTest {
    /** Fake council: round-1 prompts are recognised by "TUR 1"; every call's cost is [costUsd]. */
    private class Fake(
        val costUsd: Double = 0.0,
        val round1DelayMs: (seatIndex: Int) -> Long = { 0L },
        val failingSeatModel: String? = null,
    ) {
        val round1Calls = Collections.synchronizedList(ArrayList<String>())
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val round1Span = Collections.synchronizedList(ArrayList<Long>())

        fun factory(seatModels: List<String>): CouncilClientFactory =
            CouncilClientFactory { ref ->
                object : LlmClient {
                    override val model: String = ref.model

                    override suspend fun complete(
                        system: String,
                        history: List<ChatMessage>,
                        tools: List<ToolSpec>,
                        options: CallOptions,
                    ): LlmResponse {
                        val prompt = (history.last() as ChatMessage.User).text
                        val isRound1 = prompt.contains("TUR 1")
                        if (isRound1) {
                            round1Calls += ref.model
                            val now = inFlight.incrementAndGet()
                            maxInFlight.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                            val start = System.nanoTime()
                            try {
                                val idx = seatModels.indexOf(ref.model).coerceAtLeast(0)
                                delay(round1DelayMs(idx))
                                if (ref.model == failingSeatModel) throw IllegalStateException("Simulated HTTP 503")
                            } finally {
                                round1Span += (System.nanoTime() - start) / 1_000_000L
                                inFlight.decrementAndGet()
                            }
                        }
                        return LlmResponse(
                            message = ChatMessage.Assistant("Görüş-${ref.model}: somut bir öneri."),
                            usage = Usage(input = 100, output = 50),
                            costUsd = costUsd,
                        )
                    }

                    override suspend fun listModels(): List<String> = listOf(ref.model)
                }
            }
    }

    private fun fiveSeats(maxCost: Double?): KonseyConfig {
        val base = KonseyConfig.defaultConfig()
        val extra =
            listOf("extra-a", "extra-b").mapIndexed { i, model ->
                KonseySeat(
                    id = "extra-${i + 1}",
                    modelRef = com.suarez.coder.llm.ModelRef(com.suarez.coder.data.Provider.AZURE_AI, model),
                    displayName = model,
                    avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[(i + 3) % KonseySeat.DEFAULT_AVATAR_COLORS.size],
                    lens = KonseySeat.DEFAULT_LENSES[(i + 3) % KonseySeat.DEFAULT_LENSES.size],
                )
            }
        return base.copy(seats = (base.seats.take(3) + extra), maxCostUsd = maxCost)
    }

    private fun orchestrator(fake: Fake, seats: List<KonseySeat>) =
        LiveCouncilOrchestrator(
            clientFactory = fake.factory(seats.map { it.modelRef.model }),
            priceLookup = { Price(0.0, 0.0, 0.0) },
            seatTimeoutMs = 5_000L,
            chairmanTimeoutMs = 5_000L,
        )

    @Test
    fun round1SeatsRunInParallelWithABoundAndKeepSeatOrder() = runBlocking {
        val config = fiveSeats(maxCost = null)
        // Earlier seats are slower, so they would finish last if the seats were not written back in order.
        val fake = Fake(round1DelayMs = { idx -> 300L - idx * 50L })
        val o = orchestrator(fake, config.seats)

        o.runDebate("Önbellek stratejisi", config)

        val round1 = o.state.value.messages.filter { it.kind == KonseyMessageKind.MEMBER_ROUND_1 }
        assertEquals(config.seats.map { it.id }, round1.map { it.senderSeatId })
        assertTrue("round-1 calls overlapped: max ${fake.maxInFlight.get()}", fake.maxInFlight.get() >= 2)
        assertTrue("bound of ${ORCHESTRATOR_BOUND} exceeded: ${fake.maxInFlight.get()}", fake.maxInFlight.get() <= ORCHESTRATOR_BOUND)
        // Sequential round 1 would take 5 x ~250 ms; with three at a time it is two waves.
        val span = fake.round1Span.maxOrNull() ?: 0L
        assertTrue("single call took $span ms", span < 1_000L)
    }

    @Test
    fun costCapStopsStartingNewSeatCallsAndSaysSo() = runBlocking {
        val config = fiveSeats(maxCost = 0.8)
        val fake = Fake(costUsd = 0.5, round1DelayMs = { 150L })
        val o = orchestrator(fake, config.seats)

        val verdictOrNull = o.runDebate("Bulut maliyeti", config)

        val state = o.state.value
        assertTrue("cost cap flag not set", state.costCapReached)
        assertTrue("round 1 should not call every seat once the cap is hit: ${fake.round1Calls.size}", fake.round1Calls.size < config.seats.size)
        assertTrue(state.messages.any { it.isError && it.text.contains("Maliyet sınırına ulaşıldı") })
        // The debate still ends: a verdict or, at worst, a null return after a clear message, never a hang.
        assertTrue(verdictOrNull != null || state.messages.isNotEmpty())
    }

    @Test
    fun noCapWhenMaxCostIsNull() = runBlocking {
        val config = fiveSeats(maxCost = null)
        val fake = Fake(costUsd = 5.0)
        val o = orchestrator(fake, config.seats)

        o.runDebate("Ücretsiz tartışma", config)

        assertFalse(o.state.value.costCapReached)
        assertEquals(config.seats.size, fake.round1Calls.size)
    }

    @Test
    fun failingSeatIsRecordedInStateAndShownInTheRound() = runBlocking {
        val config = fiveSeats(maxCost = null)
        val failing = config.seats[1].modelRef.model
        val fake = Fake(failingSeatModel = failing)
        val o = orchestrator(fake, config.seats)

        o.runDebate("Hata görünürlüğü", config)

        val errors = o.state.value.seatErrors.filter { it.stage == "round 1" }
        assertEquals(1, errors.size)
        assertEquals(config.seats[1].id, errors.single().seatId)
        assertEquals("IllegalStateException", errors.single().errorType)
        assertTrue(errors.single().message, errors.single().message.contains("503"))
        val shown = o.state.value.messages.single { it.isError && it.text.contains(config.seats[1].shortLabel()) && it.text.contains("503") }
        assertTrue(shown.text, shown.text.contains("IllegalStateException"))
    }

    companion object {
        private const val ORCHESTRATOR_BOUND = LiveCouncilOrchestrator.ROUND1_SEAT_CONCURRENCY
    }
}
