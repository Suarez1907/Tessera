package com.suarez.coder.council

import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.LlmResponse
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.llm.Usage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** P35a: the council reads a whole evidence pack page by page, read-only, with no per-seat review cap. */
class CouncilEvidenceTest {
    private fun pack(limit: Int) =
        CouncilEvidencePack(
            title = "council-pack",
            docs =
                listOf(
                    CouncilEvidenceDoc("b/Big.kt", "B".repeat(25_000)),
                    CouncilEvidenceDoc("a/Small.kt", "fun small() = 1"),
                    CouncilEvidenceDoc("c/FAILURE_CAUSES.md", "# causes\n" + "x".repeat(3_000)),
                ),
            pageCharLimit = limit,
        )

    @Test
    fun everyDocumentIsPagedAndNothingIsDropped() {
        val plan = CouncilEvidencePacker.plan(pack(10_000))
        val pagedChars = plan.pages.sumOf { it.chars() }
        assertEquals(plan.totalChars(), pagedChars.toLong())
        assertTrue(plan.pages.all { it.chars() <= 10_000 })
        val bigParts = plan.pages.flatMap { it.parts }.filter { it.path.startsWith("b/Big.kt") }
        assertEquals(3, bigParts.size)
        assertTrue(bigParts.first().path.contains("bölüm 1/3"))
        assertEquals(listOf("a/Small.kt", "b/Big.kt", "c/FAILURE_CAUSES.md"), plan.manifest.map { it.first })
    }

    @Test
    fun blankAndWhitespaceOnlyDocsAreSkipped() {
        val plan =
            CouncilEvidencePacker.plan(
                CouncilEvidencePack(
                    title = "blank",
                    docs =
                        listOf(
                            CouncilEvidenceDoc("a/Empty.kt", ""),
                            CouncilEvidenceDoc("b/Spaces.kt", "   \n\t  "),
                            CouncilEvidenceDoc("c/Real.kt", "fun real() = 1"),
                        ),
                ),
            )
        assertEquals(listOf("c/Real.kt" to "fun real() = 1".length), plan.manifest)
        assertEquals(1, plan.pages.size)
        assertEquals(listOf("c/Real.kt"), plan.pages.single().parts.map { it.path })
    }

    @Test
    fun allBlankPackHasNoPages() {
        val plan =
            CouncilEvidencePacker.plan(
                CouncilEvidencePack(
                    title = "blank",
                    docs = listOf(CouncilEvidenceDoc("a/Empty.kt", ""), CouncilEvidenceDoc("b/Spaces.kt", " \n ")),
                ),
            )
        assertTrue(plan.manifest.isEmpty())
        assertTrue(plan.pages.isEmpty())
    }

    @Test
    fun blankOnlyPackSendsNoPageCallAndDebateRunsAsBefore() =
        runBlocking {
            val config = KonseyConfig.defaultConfig().let { it.copy(seats = it.seats.take(2), debateRounds = 1) }
            val prompts = Collections.synchronizedList(ArrayList<String>())
            val orchestrator =
                LiveCouncilOrchestrator(
                    clientFactory = { ref ->
                        object : LlmClient {
                            override val model: String = ref.model

                            override suspend fun listModels(): List<String> = emptyList()

                            override suspend fun complete(
                                system: String,
                                history: List<ChatMessage>,
                                tools: List<ToolSpec>,
                                options: CallOptions,
                            ): LlmResponse {
                                prompts += (history.last() as ChatMessage.User).text
                                return LlmResponse(ChatMessage.Assistant(text = "görüş"), Usage(input = 1, output = 1))
                            }
                        }
                    },
                )
            val blankPack =
                CouncilEvidencePack(
                    title = "blank",
                    docs = listOf(CouncilEvidenceDoc("a/Spaces.kt", "   "), CouncilEvidenceDoc("b/Empty.kt", "")),
                )
            orchestrator.runDebate("Konu", config, blankPack)
            assertTrue(prompts.none { it.contains("İNCELEME") })
        }

    @Test
    fun planIsDeterministic() {
        assertEquals(CouncilEvidencePacker.plan(pack(10_000)), CouncilEvidencePacker.plan(pack(10_000)))
    }

    @Test
    fun eachSeatReadsEveryPageThenGetsItsNotesInRoundOne() =
        runBlocking {
            val config = KonseyConfig.defaultConfig().let { it.copy(seats = it.seats.take(2), debateRounds = 1) }
            val promptsBySeat = Collections.synchronizedMap(HashMap<String, MutableList<String>>())
            val orchestrator =
                LiveCouncilOrchestrator(
                    clientFactory = { ref ->
                        object : LlmClient {
                            override val model: String = ref.model

                            override suspend fun listModels(): List<String> = emptyList()

                            override suspend fun complete(
                                system: String,
                                history: List<ChatMessage>,
                                tools: List<ToolSpec>,
                                options: CallOptions,
                            ): LlmResponse {
                                val prompt = (history.last() as ChatMessage.User).text
                                promptsBySeat.getOrPut(ref.key) { Collections.synchronizedList(ArrayList()) }.add(prompt)
                                assertTrue("tools must stay off: council is read-only", tools.isEmpty())
                                val text =
                                    when {
                                        prompt.startsWith("İNCELEME — SAYFA") -> "not-" + prompt.substringAfter("SAYFA ").substringBefore(" ")
                                        prompt.contains("FINAL RANKING:") -> "FINAL RANKING:\n1. Response A\n2. Response B"
                                        else -> "görüş"
                                    }
                                return LlmResponse(ChatMessage.Assistant(text = text), Usage(input = 10, output = 5))
                            }
                        }
                    },
                )
            val plan = CouncilEvidencePacker.plan(pack(10_000))
            orchestrator.runDebate("Paketi incele", config, pack(10_000))

            for (seat in config.sanitized().seats) {
                val prompts = promptsBySeat.getValue(seat.modelRef.key)
                val pagePrompts = prompts.filter { it.startsWith("İNCELEME — SAYFA") }
                assertEquals("${seat.id} must read every page", plan.pages.size, pagePrompts.size)
                val round1 = prompts.first { it.startsWith("TUR 1") }
                assertTrue(round1.contains("İNCELEME MATERYALİ"))
                plan.pages.forEach { p -> assertTrue(round1.contains("not-${p.index}/${p.count}")) }
                assertFalse("raw pages must not be carried into the debate", round1.contains("B".repeat(500)))
            }
        }

    @Test
    fun withoutEvidenceRoundOneIsUnchanged() =
        runBlocking {
            val config = KonseyConfig.defaultConfig().let { it.copy(seats = it.seats.take(2), debateRounds = 1) }
            val prompts = Collections.synchronizedList(ArrayList<String>())
            val orchestrator =
                LiveCouncilOrchestrator(
                    clientFactory = { ref ->
                        object : LlmClient {
                            override val model: String = ref.model

                            override suspend fun listModels(): List<String> = emptyList()

                            override suspend fun complete(
                                system: String,
                                history: List<ChatMessage>,
                                tools: List<ToolSpec>,
                                options: CallOptions,
                            ): LlmResponse {
                                prompts += (history.last() as ChatMessage.User).text
                                return LlmResponse(ChatMessage.Assistant(text = "görüş"), Usage(input = 1, output = 1))
                            }
                        }
                    },
                )
            orchestrator.runDebate("Konu", config)
            assertTrue(prompts.none { it.contains("İNCELEME") })
        }

    @Test
    fun aFailingPageDoesNotStopTheDebate() =
        runBlocking {
            val config = KonseyConfig.defaultConfig().let { it.copy(seats = it.seats.take(2), debateRounds = 1) }
            val round1 = Collections.synchronizedList(ArrayList<String>())
            val orchestrator =
                LiveCouncilOrchestrator(
                    clientFactory = { ref ->
                        object : LlmClient {
                            override val model: String = ref.model

                            override suspend fun listModels(): List<String> = emptyList()

                            override suspend fun complete(
                                system: String,
                                history: List<ChatMessage>,
                                tools: List<ToolSpec>,
                                options: CallOptions,
                            ): LlmResponse {
                                val prompt = (history.last() as ChatMessage.User).text
                                if (prompt.startsWith("İNCELEME — SAYFA 1/")) error("simulated 503")
                                if (prompt.startsWith("TUR 1")) round1 += prompt
                                return LlmResponse(ChatMessage.Assistant(text = "ok"), Usage(input = 1, output = 1))
                            }
                        }
                    },
                )
            orchestrator.runDebate("Konu", config, pack(10_000))
            assertEquals(2, round1.size)
            assertTrue(round1.all { it.contains("okunamadı") })
        }
}
