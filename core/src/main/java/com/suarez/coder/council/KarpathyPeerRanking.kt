package com.suarez.coder.council

import com.suarez.coder.data.Provider
import kotlin.math.round

/**
 * Pure Kotlin adaptation of `https://github.com/karpathy/llm-council` (`backend/council.py`):
 * - Anonymizes member positions as `Response A`, `Response B`, `Response C`, ...
 * - Parses the `FINAL RANKING:` section (`1. Response A`, ...) with Karpathy's fallback rules
 * - Computes 2-decimal average peer rank positions (lower is better)
 * - Builds Chairman synthesis prompts and parses structured Konsey decision cards
 */
object KarpathyPeerRanking {

    data class AnonymizablePosition(
        val seatId: String,
        val modelKey: String,
        val displayName: String,
        val content: String,
    )

    data class AnonymizedBundle(
        val labels: List<String>,
        val labelToPosition: Map<String, AnonymizablePosition>,
        val labelToModel: Map<String, String>,
        val anonymizedText: String,
    )

    private val FINAL_RANKING_SPLIT_REGEX = Regex("""FINAL\s+RANKING\s*:""", RegexOption.IGNORE_CASE)
    private val NUMBERED_RESPONSE_REGEX = Regex("""\d+\.\s*Response\s+([A-Z])\b""")
    private val ANY_RESPONSE_REGEX = Regex("""Response\s+([A-Z])\b""")

    /**
     * Assigns anonymous `Response A`, `Response B`, ... labels to each position and scrubs
     * model/seat/provider names so Tur 3 peer evaluation remains strictly blind.
     */
    fun anonymizePositions(
        positions: List<AnonymizablePosition>,
        allSeatIdentities: List<String> = emptyList(),
    ): AnonymizedBundle {
        val tokensToScrub = buildSet {
            positions.forEach { pos ->
                addIdentityTokens(pos.displayName)
                addIdentityTokens(pos.modelKey)
                addIdentityTokens(pos.modelKey.substringAfterLast('/'))
                addIdentityTokens(pos.modelKey.substringBefore('/'))
            }
            allSeatIdentities.forEach { addIdentityTokens(it) }
            KonseyConfig.defaultSeats().forEach { seat ->
                addIdentityTokens(seat.displayName)
                addIdentityTokens(seat.modelRef.key)
                addIdentityTokens(seat.modelRef.model)
            }
            addIdentityTokens(KonseyConfig.DEFAULT_CHAIRMAN.key)
            addIdentityTokens(KonseyConfig.DEFAULT_CHAIRMAN.model)
            Provider.entries.forEach { p ->
                if (p.label.length >= 4) add(p.label)
            }
        }
            .filter { it.length >= 3 }
            .sortedByDescending { it.length }

        val labels = ArrayList<String>(positions.size)
        val labelToPosition = LinkedHashMap<String, AnonymizablePosition>(positions.size)
        val labelToModel = LinkedHashMap<String, String>(positions.size)
        val blockParts = ArrayList<String>(positions.size)

        positions.take(26).forEachIndexed { idx, pos ->
            val letter = ('A'.code + idx).toChar()
            val label = "Response $letter"
            val scrubbed = scrubIdentities(pos.content, tokensToScrub)
            labels += label
            labelToPosition[label] = pos.copy(content = scrubbed)
            labelToModel[label] = pos.modelKey
            blockParts += "$label:\n$scrubbed"
        }

        return AnonymizedBundle(
            labels = labels,
            labelToPosition = labelToPosition,
            labelToModel = labelToModel,
            anonymizedText = blockParts.joinToString("\n\n"),
        )
    }

    private fun MutableSet<String>.addIdentityTokens(raw: String) {
        val clean = raw.trim()
        if (clean.length < 3) return
        add(clean)
        clean.substringAfterLast('/').takeIf { it.length >= 3 }?.let { add(it) }
        clean.substringBefore('/').takeIf { it.length >= 3 }?.let { add(it) }
    }

    private fun scrubIdentities(content: String, tokens: List<String>): String {
        var result = content
        for (token in tokens) {
            val escaped = Regex.escape(token)
            val boundaryRegex = if (token.length >= 4) {
                Regex("""(?<![A-Za-z0-9])$escaped(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
            } else {
                Regex("""(?<![A-Za-z0-9_.-])$escaped(?![A-Za-z0-9_.-])""", RegexOption.IGNORE_CASE)
            }
            result = boundaryRegex.replace(result, "[Üye]")
        }
        return result
    }

    /**
     * Builds the Stage 2 peer-ranking prompt matching Karpathy's `stage2_collect_rankings` protocol.
     */
    fun buildRankingPrompt(
        topic: String,
        bundle: AnonymizedBundle,
        userInterventions: List<String> = emptyList(),
    ): String = buildString {
        appendLine("You are evaluating different responses to the following question:")
        appendLine()
        appendLine("Question: $topic")
        if (userInterventions.isNotEmpty()) {
            appendLine()
            appendLine("User Interventions (all evaluations MUST honor these direct user instructions):")
            userInterventions.forEachIndexed { idx, note ->
                appendLine("${idx + 1}. $note")
            }
        }
        appendLine()
        appendLine("Here are the responses from different models (anonymized):")
        appendLine()
        appendLine(bundle.anonymizedText)
        appendLine()
        appendLine("Your task:")
        appendLine("1. First, evaluate each response individually. For each response, explain what it does well and what it does poorly.")
        appendLine("2. Then, at the very end of your response, provide a final ranking.")
        appendLine()
        appendLine("IMPORTANT: Your final ranking MUST be formatted EXACTLY as follows:")
        appendLine("- Start with the line \"FINAL RANKING:\" (all caps, with colon)")
        appendLine("- Then list the responses from best to worst as a numbered list")
        appendLine("- Each line should be: number, period, space, then ONLY the response label (e.g., \"1. Response A\")")
        appendLine("- Do not add any other text or explanations in the ranking section")
        appendLine()
        appendLine("Example of the correct format for your ENTIRE response:")
        appendLine()
        appendLine("Response A provides good detail on X but misses Y...")
        appendLine("Response B is accurate but lacks depth on Z...")
        appendLine("Response C offers the most comprehensive answer...")
        appendLine()
        appendLine("FINAL RANKING:")
        appendLine("1. Response C")
        appendLine("2. Response A")
        appendLine("3. Response B")
        appendLine()
        append("Now provide your evaluation and ranking:")
    }

    /**
     * Exact port of Karpathy's `parse_ranking_from_text(ranking_text)`.
     */
    fun parseRankingFromText(rankingText: String): List<String> {
        if (rankingText.isBlank()) return emptyList()
        val splitParts = if ("FINAL RANKING:" in rankingText) {
            rankingText.split("FINAL RANKING:")
        } else {
            rankingText.split(FINAL_RANKING_SPLIT_REGEX)
        }
        if (splitParts.size >= 2) {
            val rankingSection = splitParts.last()
            val numbered = NUMBERED_RESPONSE_REGEX.findAll(rankingSection)
                .map { "Response ${it.groupValues[1]}" }
                .distinct()
                .toList()
            if (numbered.isNotEmpty()) return numbered

            val sectionMatches = ANY_RESPONSE_REGEX.findAll(rankingSection)
                .map { "Response ${it.groupValues[1]}" }
                .distinct()
                .toList()
            if (sectionMatches.isNotEmpty()) return sectionMatches
        }

        return ANY_RESPONSE_REGEX.findAll(rankingText)
            .map { "Response ${it.groupValues[1]}" }
            .distinct()
            .toList()
    }

    /**
     * Exact port of Karpathy's `calculate_aggregate_rankings(stage2_results, label_to_model)`:
     * collects 1-based rank positions per anonymized label, averages them rounded to 2 decimal places,
     * and sorts ascending (lower average rank = better).
     */
    fun calculateAggregateRankings(
        ballots: List<PeerBallot>,
        labelToPosition: Map<String, AnonymizablePosition>,
    ): List<PeerRankEntry> {
        val positionsByLabel = LinkedHashMap<String, MutableList<Int>>()

        for (ballot in ballots) {
            val parsed = ballot.parsedRanking.ifEmpty { parseRankingFromText(ballot.rawEvaluation) }
            parsed.forEachIndexed { idx, label ->
                if (label in labelToPosition) {
                    positionsByLabel.getOrPut(label) { ArrayList() }.add(idx + 1)
                }
            }
        }

        val aggregate = ArrayList<PeerRankEntry>(positionsByLabel.size)
        for ((label, ranks) in positionsByLabel) {
            if (ranks.isEmpty()) continue
            val pos = labelToPosition[label] ?: continue
            val avg = round((ranks.sum().toDouble() / ranks.size.toDouble()) * 100.0) / 100.0
            aggregate += PeerRankEntry(
                label = label,
                seatId = pos.seatId,
                modelKey = pos.modelKey,
                displayName = pos.displayName,
                averageRank = avg,
                rankingsCount = ranks.size,
            )
        }

        return aggregate.sortedWith(
            compareBy<PeerRankEntry>({ it.averageRank }, { -it.rankingsCount }, { it.label }),
        )
    }

    /**
     * Builds the Chairman synthesis prompt inspired by Karpathy's `stage3_synthesize_final`,
     * enriched with multi-round debate transcript, mid-debate user interventions, and anonymized peer scores.
     */
    fun buildChairmanPrompt(
        topic: String,
        round1Messages: List<KonseyMessage>,
        round2Messages: List<KonseyMessage>,
        revisionMessages: List<KonseyMessage>,
        userInterventions: List<String>,
        ballots: List<PeerBallot>,
        aggregateRankings: List<PeerRankEntry>,
        labelToPosition: Map<String, AnonymizablePosition>,
        priorVerdict: ChairmanVerdict? = null,
    ): String = buildString {
        appendLine("Sen Konsey Başkanı (Chairman)'sın. Birden fazla yapay zeka modeli kullanıcının konusunu canlı grup tartışmasında ele aldı, birbirinin kör noktalarını tartıştı ve anonim oylama yaptı.")
        appendLine()
        appendLine("Original Question: $topic")
        if (userInterventions.isNotEmpty()) {
            appendLine()
            appendLine("KULLANICI MÜDAHALELERİ (Mutlaka doğrudan yanıtlanmalı ve karara yansıtılmalıdır):")
            userInterventions.forEachIndexed { idx, note ->
                appendLine("${idx + 1}. $note")
            }
        }
        if (priorVerdict != null) {
            appendLine()
            appendLine("ÖNCEKİ BAŞKAN KARARI (Revize edilmek üzere):")
            appendLine(priorVerdict.rawMarkdown)
        }
        appendLine()
        appendLine("STAGE 1 - Tur 1 İlk Görüşler:")
        round1Messages.forEach { m ->
            appendLine("Model: ${m.senderName} (${m.senderModelKey}${m.senderLens.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()})")
            appendLine("Response: ${m.text}")
            appendLine()
        }
        if (round2Messages.isNotEmpty()) {
            val byRound = round2Messages.groupBy { it.round.coerceAtLeast(2) }.toSortedMap()
            for ((roundNum, roundMsgs) in byRound) {
                appendLine("STAGE 1.5 - Tur $roundNum Çapraz Tartışma:")
                roundMsgs.forEach { m ->
                    appendLine("Model: ${m.senderName} (${m.senderModelKey})")
                    appendLine("Debate: ${m.text}")
                    appendLine()
                }
            }
        }
        if (revisionMessages.isNotEmpty()) {
            appendLine("REVİZE TURU YANITLARI:")
            revisionMessages.forEach { m ->
                appendLine("Model: ${m.senderName} (${m.senderModelKey})")
                appendLine("Revision: ${m.text}")
                appendLine()
            }
        }
        if (ballots.isNotEmpty()) {
            appendLine("STAGE 2 - Peer Rankings (Anonim Etiket Eşlemesi: ${labelToPosition.entries.joinToString(", ") { "${it.key}=${it.value.displayName}" }}):")
            ballots.forEach { b ->
                appendLine("Voter: ${b.voterModelKey}")
                appendLine("Ranking: ${b.rawEvaluation}")
                appendLine()
            }
        }
        if (aggregateRankings.isNotEmpty()) {
            appendLine("AGGREGATE RANKINGS (Düşük ortalama sıra daha iyidir):")
            aggregateRankings.forEachIndexed { i, entry ->
                appendLine("${i + 1}. ${entry.displayName} (${entry.label}) - Ortalama Sıra: ${entry.averageRank} (${entry.rankingsCount} oy)")
            }
            appendLine()
        }
        appendLine("Başkan olarak görevin tüm bu tartışmayı, çapraz eleştirileri, anonim oylama sonuçlarını ve kullanıcının tüm müdahalelerini tek, net ve uygulanabilir bir Konsey Kararı olarak sentezlemektir.")
        appendLine("Yanıtını Türkçe ve TAM OLARAK aşağıdaki 3 başlıkla yapılandır:")
        appendLine()
        appendLine("## Nihai Öneri & Gerekçe")
        appendLine("(Somut karar, neden bu yolun seçildiği ve varsa kullanıcı müdahalelerine doğrudan cevaplar)")
        appendLine()
        appendLine("## Üye Uzlaşma / İtiraz Özeti")
        appendLine("(Üyelerin hangi noktalarda birleştiği, önemli itirazlar ve anonim oylama sıralamasının ne gösterdiği)")
        appendLine()
        appendLine("## Açık Sorular / Riskler")
        appendLine("- Risk veya açık soru 1")
        appendLine("- Risk veya açık soru 2")
    }

    /**
     * Parses the Chairman's markdown output into a structured [ChairmanVerdict].
     */
    fun parseChairmanVerdict(
        verdictId: String,
        agendaId: String,
        topic: String,
        chairmanModelKey: String,
        chairmanDisplayName: String,
        rawMarkdown: String,
        aggregateRankings: List<PeerRankEntry>,
        labelToSeatId: Map<String, String>,
        revisionCount: Int = 0,
    ): ChairmanVerdict {
        val clean = rawMarkdown.trim()
        val sections = splitMarkdownSections(clean)

        val recommendation = sections.firstOrNull { (h, _) ->
            h.contains("nihai", ignoreCase = true) || h.contains("öneri", ignoreCase = true) || h.contains("karar", ignoreCase = true)
        }?.second?.takeIf { it.isNotBlank() }
            ?: clean.ifBlank { "Konsey Başkanı nihai değerlendirmeyi tamamladı." }

        val consensusSummary = sections.firstOrNull { (h, _) ->
            h.contains("uzlaşma", ignoreCase = true) || h.contains("itiraz", ignoreCase = true) || h.contains("oylama", ignoreCase = true)
        }?.second?.takeIf { it.isNotBlank() }
            ?: if (aggregateRankings.isNotEmpty()) {
                aggregateRankings.joinToString(" · ") { "${it.displayName} (${it.averageRank})" }
            } else {
                "Üyeler arası değerlendirme sentezlendi."
            }

        val risksBlock = sections.firstOrNull { (h, _) ->
            h.contains("risk", ignoreCase = true) || h.contains("açık soru", ignoreCase = true) || h.contains("soru", ignoreCase = true)
        }?.second.orEmpty()

        val openRisks = risksBlock.lines()
            .map { line ->
                line.trim()
                    .removePrefix("- ")
                    .removePrefix("* ")
                    .removePrefix("• ")
                    .replaceFirst(Regex("""^\d+\.\s+"""), "")
                    .trim()
            }
            .filter { it.isNotBlank() }

        return ChairmanVerdict(
            verdictId = verdictId,
            agendaId = agendaId,
            topic = topic,
            chairmanModelKey = chairmanModelKey,
            chairmanDisplayName = chairmanDisplayName,
            rawMarkdown = clean,
            recommendation = recommendation,
            consensusSummary = consensusSummary,
            openRisks = openRisks,
            aggregateRankings = aggregateRankings,
            labelToSeatId = labelToSeatId,
            consensusState = ConsensusState.DRAFT_VERDICT,
            revisionCount = revisionCount,
        )
    }

    private fun splitMarkdownSections(markdown: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var currentHeader: String? = null
        val buf = StringBuilder()
        for (line in markdown.lines()) {
            val trimmed = line.trim()
            val headerMatch = Regex("""^#{1,3}\s+(.+)$""").find(trimmed)
            if (headerMatch != null) {
                if (currentHeader != null) {
                    out += currentHeader to buf.toString().trim()
                    buf.clear()
                }
                currentHeader = headerMatch.groupValues[1].trim()
            } else if (currentHeader != null) {
                buf.appendLine(line)
            }
        }
        if (currentHeader != null) {
            out += currentHeader to buf.toString().trim()
        }
        return out
    }
}
