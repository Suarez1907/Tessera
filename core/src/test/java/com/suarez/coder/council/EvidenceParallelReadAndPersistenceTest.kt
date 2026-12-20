package com.suarez.coder.council

import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.LlmResponse
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.llm.Usage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * P-6: parallel evidence reads, persisted evidence notes, and a Stage 2 system prompt that stays the same across rounds.
 */
class EvidenceParallelReadAndPersistenceTest {

    private data class Call(val model: String, val system: String, val history: List<ChatMessage>) {
        val prompt: String get() = (history.last() as ChatMessage.User).text
    }

    private class Fake(
        private val pageDelayMs: Long = 0L,
        /** Seat model and page index whose evidence call throws. */
        private val failingPage: Pair<String, Int>? = null,
    ) {
        val calls = Collections.synchronizedList(ArrayList<Call>())

        fun factory() = CouncilClientFactory { ref ->
            object : LlmClient {
                override val model: String = ref.model

                override suspend fun complete(
                    system: String,
                    history: List<ChatMessage>,
                    tools: List<ToolSpec>,
                    options: CallOptions,
                ): LlmResponse {
                    val call = Call(ref.model, system, history)
                    calls += call
                    val prompt = call.prompt
                    if (prompt.startsWith("İNCELEME — SAYFA")) {
                        if (pageDelayMs > 0) delay(pageDelayMs)
                        val page = Regex("SAYFA (\\d+)/").find(prompt)!!.groupValues[1].toInt()
                        if (failingPage == ref.model to page) throw IllegalStateException("simulated failure")
                        return LlmResponse(
                            message = ChatMessage.Assistant("not-${ref.model}-p$page"),
                            usage = Usage(input = 100, output = 20),
                        )
                    }
                    if (prompt.contains("Konsey Başkanı")) {
                        return LlmResponse(
                            message = ChatMessage.Assistant("## Nihai Öneri & Gerekçe\nSeçenek A.\n\n## Açık Sorular / Riskler\n- yok"),
                            usage = Usage(input = 500, output = 100),
                        )
                    }
                    if (prompt.contains("FINAL RANKING:")) {
                        return LlmResponse(
                            message = ChatMessage.Assistant("FINAL RANKING:\n1. Response A\n2. Response B\n3. Response C"),
                            usage = Usage(input = 100, output = 20),
                        )
                    }
                    return LlmResponse(
                        message = ChatMessage.Assistant("görüş-${ref.model}-${prompt.take(12).hashCode()}"),
                        usage = Usage(input = 100, output = 20),
                    )
                }

                override suspend fun listModels(): List<String> = emptyList()
            }
        }
    }

    private fun fiveSeatConfig(rounds: Int): KonseyConfig {
        val base = KonseyConfig.defaultConfig()
        check(base.seats.size >= 5) { "default roster needs at least five seats" }
        return base.copy(seats = base.seats.take(5), debateRounds = rounds)
    }

    /** Four pages: each document is exactly one page at the minimum page size. */
    private fun fourPagePack(): CouncilEvidencePack =
        CouncilEvidencePack(
            title = "Test paketi",
            docs = (1..4).map { i ->
                CouncilEvidenceDoc(path = "src/File$i.kt", content = "x".repeat(CouncilEvidencePack.MIN_PAGE_CHAR_LIMIT))
            },
            pageCharLimit = CouncilEvidencePack.MIN_PAGE_CHAR_LIMIT,
        )

    @Test
    fun parallelEvidenceReadTakesAboutOneSeatTimeAndKeepsSeatOrder() = runBlocking {
        val seatDelayMs = 150L
        val fake = Fake(pageDelayMs = seatDelayMs)
        val config = fiveSeatConfig(rounds = 1)
        val orchestrator = LiveCouncilOrchestrator(clientFactory = fake.factory())

        val started = System.nanoTime()
        orchestrator.runDebate("Önbellek tasarımı", config, fourPagePack())
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        // Sequential reads would take 5 seats x 4 pages x 150 ms = 3000 ms of evidence calls alone.
        // In parallel the evidence phase is about one seat's 4 pages = 600 ms. The bound leaves room for the debate itself.
        assertTrue("evidence read took ${elapsedMs} ms, expected close to one seat's time", elapsedMs < 2_000)

        val evidence = orchestrator.state.value.evidence
        assertNotNull(evidence)
        assertEquals(config.seats.map { it.id }, evidence!!.notesBySeat.keys.toList())
        assertEquals(4, evidence.pageCount)
        config.seats.forEach { seat ->
            val expected = (1..4).map { "not-${seat.modelRef.model}-p$it" }
            assertEquals("pages of ${seat.id} stay in order", expected, evidence.notesBySeat[seat.id])
        }
    }

    @Test
    fun evidenceNotesSurviveSaveAndRestoreAndRebuildTheSameRoundOnePrompt() = runBlocking {
        val config = fiveSeatConfig(rounds = 1)
        val fake = Fake(failingPage = config.seats[1].modelRef.model to 2)
        val first = LiveCouncilOrchestrator(clientFactory = fake.factory())
        first.runDebate("Önbellek tasarımı", config, fourPagePack())

        val round1Prompt = fake.calls.first { it.model == config.seats[0].modelRef.model && it.prompt.contains("TUR 1") }.prompt
        assertTrue(round1Prompt.contains("İNCELEME MATERYALİ"))
        val savedEvidence = first.state.value.evidence
        assertNotNull(savedEvidence)

        // Save to disk format and restore into a fresh orchestrator, as after a restart.
        val saved = first.state.value.toJson().toString()
        val restoredState = KonseyState.fromJson(saved)
        assertEquals(savedEvidence, restoredState.evidence)
        assertNull(restoredState.evidence!!.notesBySeat[config.seats[1].id]!![1])

        val restartFake = Fake()
        val second = LiveCouncilOrchestrator(clientFactory = restartFake.factory())
        second.replaceState(restoredState)
        assertNotNull(second.extendOneMoreRound(config))

        // The next debate round re-sends the Round 1 turn as its first message. It must match the original exactly.
        val replayedRound1 = restartFake.calls.first { it.model == config.seats[0].modelRef.model && it.prompt.contains("TUR 2") }
        assertEquals(round1Prompt, (replayedRound1.history.first() as ChatMessage.User).text)
    }

    @Test
    fun stage2SystemPromptIsIdenticalAcrossRoundsForEachSeat() = runBlocking {
        val config = fiveSeatConfig(rounds = 3)
        val fake = Fake()
        val orchestrator = LiveCouncilOrchestrator(clientFactory = fake.factory())
        orchestrator.runDebate("Önbellek tasarımı", config, fourPagePack())

        config.seats.forEach { seat ->
            val debateCalls = fake.calls.filter {
                it.model == seat.modelRef.model && !it.prompt.startsWith("İNCELEME — SAYFA") && it.prompt.contains("TUR ")
            }
            assertTrue("expected Tur 1 and Tur 2 calls for ${seat.id}", debateCalls.count { it.prompt.contains("TUR 2") } >= 1)
            val systems = debateCalls.map { it.system }.toSet()
            assertEquals("system prompt of ${seat.id} changed between rounds", 1, systems.size)
            assertTrue("round text must stay out of the system prompt", systems.single().none { it == '\n' })
        }
    }
}
