package com.suarez.coder.council

import com.suarez.coder.data.Provider
import com.suarez.coder.llm.ModelRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KarpathyPeerRankingTest {

    @Test
    fun parseRankingFromTextExtractsNumberedListAndFallbacks() {
        val exact = """
            Response A has strong architecture but ignores cost.
            Response B covers cost and UX cleanly.
            Response C lacks concrete validation.

            FINAL RANKING:
            1. Response B
            2. Response A
            3. Response C
        """.trimIndent()
        assertEquals(
            listOf("Response B", "Response A", "Response C"),
            KarpathyPeerRanking.parseRankingFromText(exact),
        )

        val unnumberedAfterHeader = """
            Evaluation notes...
            FINAL RANKING:
            Response C > Response A > Response B (Response C again)
        """.trimIndent()
        assertEquals(
            listOf("Response C", "Response A", "Response B"),
            KarpathyPeerRanking.parseRankingFromText(unnumberedAfterHeader),
        )

        val noHeaderFallback = "Overall Response D beats Response A and Response B."
        assertEquals(
            listOf("Response D", "Response A", "Response B"),
            KarpathyPeerRanking.parseRankingFromText(noHeaderFallback),
        )
    }

    @Test
    fun calculateAggregateRankingsComputesExactAveragesAndSortsBestFirst() {
        val positions = listOf(
            KarpathyPeerRanking.AnonymizablePosition("s1", "aws_bedrock/global.amazon.ergo-1.0", "Ergo 1.0", "Pos 1"),
            KarpathyPeerRanking.AnonymizablePosition("s2", "qwen/qwen4-max", "Qwen 4 Max", "Pos 2"),
            KarpathyPeerRanking.AnonymizablePosition("s3", "nvidia_nim/nemotron-3-ultra-550b", "Nemotron 3", "Pos 3"),
            KarpathyPeerRanking.AnonymizablePosition("s4", "aws_bedrock/amazon.nova-pro-v1:0", "Nova Pro", "Pos 4"),
            KarpathyPeerRanking.AnonymizablePosition("s5", "gemini/gemini-4-hydrogen", "Gemini 4 H", "Pos 5"),
        )
        val bundle = KarpathyPeerRanking.anonymizePositions(positions)
        val ballots = listOf(
            PeerBallot("s1", "m1", "FINAL RANKING:\n1. Response B\n2. Response A\n3. Response C\n4. Response E\n5. Response D", emptyList()),
            PeerBallot("s2", "m2", "FINAL RANKING:\n1. Response B\n2. Response C\n3. Response A\n4. Response D\n5. Response E", emptyList()),
            PeerBallot("s3", "m3", "FINAL RANKING:\n1. Response A\n2. Response B\n3. Response E\n4. Response C\n5. Response D", emptyList()),
            PeerBallot("s4", "m4", "FINAL RANKING:\n1. Response B\n2. Response E\n3. Response A\n4. Response C\n5. Response D", emptyList()),
            // Includes an unknown label Response Z that must be ignored cleanly
            PeerBallot("s5", "m5", "FINAL RANKING:\n1. Response C\n2. Response B\n3. Response Z\n4. Response A\n5. Response D", emptyList()),
        )

        val agg = KarpathyPeerRanking.calculateAggregateRankings(ballots, bundle.labelToPosition)
        assertEquals(5, agg.size)
        // Response B positions: 1, 1, 2, 1, 2 => 7/5 = 1.40
        assertEquals("Response B", agg[0].label)
        assertEquals("s2", agg[0].seatId)
        assertEquals(1.40, agg[0].averageRank, 0.001)
        assertEquals(5, agg[0].rankingsCount)

        // Response A positions: 2, 3, 1, 3, 4 => 13/5 = 2.60
        val entryA = agg.first { it.label == "Response A" }
        assertEquals(2.60, entryA.averageRank, 0.001)
        assertEquals(5, entryA.rankingsCount)

        // Response C positions: 3, 2, 4, 4, 1 => 14/5 = 2.80
        val entryC = agg.first { it.label == "Response C" }
        assertEquals(2.80, entryC.averageRank, 0.001)
        assertEquals(5, entryC.rankingsCount)
    }

    @Test
    fun anonymizePositionsHidesAllModelProviderAndDisplayNamesDuringPeerRanking() {
        val positions = listOf(
            KarpathyPeerRanking.AnonymizablePosition(
                seatId = "seat-1",
                modelKey = "aws_bedrock/global.amazon.ergo-1.0",
                displayName = "Ergo 1.0",
                content = "Ergo 1.0 olarak diyorum ki qwen4-max önerisini AWS Bedrock üzerinde tutalım.",
            ),
            KarpathyPeerRanking.AnonymizablePosition(
                seatId = "seat-2",
                modelKey = "qwen/qwen4-max",
                displayName = "Qwen 4 Max",
                content = "Nemotron 3 Ultra (nemotron-3-ultra-550b) yaklaşımı NVIDIA NIM ile riskli.",
            ),
            KarpathyPeerRanking.AnonymizablePosition(
                seatId = "seat-3",
                modelKey = "nvidia_nim/nemotron-3-ultra-550b",
                displayName = "Nemotron 3 Ultra",
                content = "Gemini 4 Hydrogen (gemini-4-hydrogen) hız avantajına odaklanmalı.",
            ),
        )
        val identities = positions.flatMap { listOf(it.displayName, it.modelKey, it.modelKey.substringAfterLast('/')) }
        val bundle = KarpathyPeerRanking.anonymizePositions(positions, identities)
        val prompt = KarpathyPeerRanking.buildRankingPrompt("Örnek konu", bundle, listOf("Kullanıcı bütçeyi kıstı"))

        assertTrue(prompt.contains("Response A:"))
        assertTrue(prompt.contains("Response B:"))
        assertTrue(prompt.contains("Response C:"))
        assertTrue(prompt.contains("Kullanıcı bütçeyi kıstı"))
        assertTrue(prompt.contains("FINAL RANKING:"))

        listOf(
            "Ergo 1.0",
            "global.amazon.ergo-1.0",
            "Qwen 4 Max",
            "qwen4-max",
            "Nemotron 3 Ultra",
            "nemotron-3-ultra-550b",
            "Gemini 4 Hydrogen",
            "gemini-4-hydrogen",
            "AWS Bedrock",
            "NVIDIA NIM",
            "aws_bedrock",
            "nvidia_nim",
        ).forEach { secret ->
            assertFalse("Ranking prompt leaked identity token '$secret'", prompt.contains(secret, ignoreCase = true))
        }
    }

    @Test
    fun parseChairmanVerdictExtractsStructuredSectionsAndFallback() {
        val md = """
            ## Nihai Öneri & Gerekçe
            Event-sourced SQLite kuyruğu kullanılmalı ve kullanıcı bütçe sınırına uyulmalı.

            ## Üye Uzlaşma / İtiraz Özeti
            5 üyeden 4'ü SQLite kuyruğunda birleşti; Nova Pro maliyet riskine dikkat çekti.

            ## Açık Sorular / Riskler
            - Offline çakışma çözümü test edilmeli
            - Migration geri alma planı hazırlanmalı
        """.trimIndent()

        val parsed = KarpathyPeerRanking.parseChairmanVerdict(
            verdictId = "v-1",
            agendaId = "ag-1",
            topic = "Sync mimarisi",
            chairmanModelKey = "gemini/gemini-4-neon",
            chairmanDisplayName = "gemini-4-neon",
            rawMarkdown = md,
            aggregateRankings = emptyList(),
            labelToSeatId = mapOf("Response A" to "seat-1"),
        )
        assertTrue(parsed.recommendation.contains("SQLite"))
        assertTrue(parsed.consensusSummary.contains("Nova Pro"))
        assertEquals(2, parsed.openRisks.size)
        assertEquals("Offline çakışma çözümü test edilmeli", parsed.openRisks[0])
        assertEquals(ConsensusState.DRAFT_VERDICT, parsed.consensusState)
    }

    @Test
    fun konseyConfigClampsSeatsAutoSeedsFromConfiguredProvidersAndRoundTripsJson() {
        val defaultCfg = KonseyConfig.defaultConfig()
        assertEquals(5, defaultCfg.seats.size)
        assertEquals("gemini-4-neon", defaultCfg.chairman.model)

        // Too few (1 seat) -> padded to MIN_SEATS (2); too many (7 seats) -> clamped to MAX_SEATS (6)
        val singleSeat = KonseyConfig(seats = listOf(defaultCfg.seats.first()), chairman = defaultCfg.chairman).sanitized()
        assertEquals(KonseyConfig.MIN_SEATS, singleSeat.seats.size)

        val extraSeats = defaultCfg.seats + defaultCfg.seats.take(2).mapIndexed { i, s -> s.copy(id = "extra-$i") }
        val sevenSeat = KonseyConfig(seats = extraSeats, chairman = defaultCfg.chairman).sanitized()
        assertEquals(KonseyConfig.MAX_SEATS, sevenSeat.seats.size)

        // JSON round-trip
        val json = sevenSeat.toJson()
        val restored = KonseyConfig.fromJson(json)
        assertNotNull(restored)
        assertEquals(sevenSeat.seats.size, restored!!.seats.size)
        assertEquals(sevenSeat.chairman, restored.chairman)

        // autoSeed respects configured providers
        val seeded = KonseyConfig.autoSeed(
            mapOf(
                Provider.AWS_BEDROCK to listOf("global.amazon.ergo-1.0", "amazon.nova-pro-v1:0"),
                Provider.QWEN to listOf("qwen4-max"),
                Provider.NVIDIA_NIM to listOf("nemotron-3-ultra-550b"),
                Provider.GEMINI to listOf("gemini-4-hydrogen", "gemini-4-neon"),
            ),
        )
        assertEquals(5, seeded.seats.size)
        assertEquals(ModelRef(Provider.GEMINI, "gemini-4-neon"), seeded.chairman)
        assertTrue(seeded.seats.any { it.modelRef.model == "global.amazon.ergo-1.0" })
        assertTrue(seeded.seats.any { it.modelRef.model == "qwen4-max" })
        assertTrue(seeded.seats.any { it.modelRef.model == "nemotron-3-ultra-550b" })
    }
}
