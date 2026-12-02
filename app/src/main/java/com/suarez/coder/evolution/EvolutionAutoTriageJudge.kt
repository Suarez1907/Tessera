package com.suarez.coder.evolution

import com.suarez.coder.evolution.EvolutionProposalStore.JudgeRecommendation
import com.suarez.coder.evolution.EvolutionProposalStore.RejectedProposalRecord
import com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal
import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 2 Katmanlı Otomatik Evrim Hakemi (`EvolutionAutoTriageJudge`).
 *
 * - **Katman 1 (Deterministik Ön Eleme, $0):**
 *   1. Daha önce reddedilen aday/konu tekrarları (`REJECTED_REPEAT`),
 *   2. `keep_turns < 3` aşırı budama adayları (`LOW_KEEP_TURNS`),
 *   3. Mimaride `ultra-cheap` hücre kombinasyonu (`ARCH_ULTRA_CHEAP`),
 *   4. `sıkıştırma < 0.50` aşırı sıkıştırma oranı (`LOW_COMPRESSION_RATIO`),
 *   5. Ağ/DNS hatası kaynaklı `opt-router-thresholds` önerileri (`NETWORK_DNS_ROUTER_THRESHOLD`),
 *   6. Aynı parametrede çakışan daha agresif kopya, örn. `145→110` vs `180→145` (`CONFLICTING_AGGRESSIVE_DUPLICATE`).
 *
 * - **Katman 2 (Tek Çağrılık Hakem):**
 *   Yalnızca Katman 1'den sağ çıkan 1–2 ciddi adayı tek toplu JSON çağrısında mevcut hakem modeline gönderir
 *   (`Hakem Önerisi: ONAYLA / REDDET (%güven)` + 1 cümle Türkçe gerekçe).
 */
object EvolutionAutoTriageJudge {

    const val MIN_KEEP_TURNS = 3.0
    const val MIN_COMPRESSION_RATIO = 0.50
    const val MAX_LAYER2_BATCH = 2

    enum class AutoRejectRule(val label: String) {
        REJECTED_REPEAT("Tekrarlayan Red"),
        LOW_KEEP_TURNS("keep_turns < 3"),
        ARCH_ULTRA_CHEAP("Mimaride ultra-cheap"),
        LOW_COMPRESSION_RATIO("Sıkıştırma < 0.50"),
        NETWORK_DNS_ROUTER_THRESHOLD("Ağ/DNS Kaynaklı Eşik"),
        CONFLICTING_AGGRESSIVE_DUPLICATE("Çakışan Agresif Kopya"),
    }

    data class AutoRejectedProposal(
        val proposal: UnifiedEvolutionProposal,
        val rule: AutoRejectRule,
        val reasonTr: String,
    )

    data class Layer1Result(
        val survivors: List<UnifiedEvolutionProposal>,
        val autoRejected: List<AutoRejectedProposal>,
    )

    data class Layer2BatchResult(
        val judgeModel: String,
        val recommendations: Map<String, JudgeRecommendation>,
        val llmCallsMade: Int,
        val costUsd: Double = 0.0,
        val errorMessage: String? = null,
    )

    private val NETWORK_DNS_MARKERS = listOf(
        "unknownhostexception",
        "unknown host",
        "unable to resolve host",
        "nodename nor servname",
        "temporary failure in name resolution",
        "dns",
        "sockettimeoutexception",
        "connectexception",
        "connection timed out",
        "read timed out",
        "sslhandshakeexception",
        "econnrefused",
        "econnreset",
        "network is unreachable",
        "http 502",
        "http 503",
        "http 504",
        "http 429",
        "rate limit",
        "ağ hatası",
        "bağlantı hatası",
        "zaman aşımı",
    )

    private data class ParamFamilyKey(
        val family: String,
        val targetValue: Double,
        val higherIsSafer: Boolean,
        val displaySpec: String,
    )

    fun triageLayer1(
        proposals: List<UnifiedEvolutionProposal>,
        rejectedRecords: List<RejectedProposalRecord> = emptyList(),
        legacyRejectedTopics: Set<String> = emptySet(),
        recentTrajectories: List<DeterministicTrajectoryRecorder.TrajectoryEntry> = emptyList(),
    ): Layer1Result {
        if (proposals.isEmpty()) return Layer1Result(emptyList(), emptyList())

        val pass1Survivors = ArrayList<UnifiedEvolutionProposal>(proposals.size)
        val autoRejected = ArrayList<AutoRejectedProposal>()

        for (p in proposals) {
            val singleReject = checkSingleProposalRule(
                proposal = p,
                rejectedRecords = rejectedRecords,
                legacyRejectedTopics = legacyRejectedTopics,
                recentTrajectories = recentTrajectories,
            )
            if (singleReject != null) {
                autoRejected += singleReject
            } else {
                pass1Survivors += p
            }
        }

        // Aynı parametrede çakışan daha agresif kopyaları ele (örn. 145→110 vs 180→145)
        val byFamily = LinkedHashMap<String, MutableList<Pair<UnifiedEvolutionProposal, ParamFamilyKey>>>()
        val ungrouped = HashSet<String>()
        for (p in pass1Survivors) {
            val fk = extractParameterFamily(p)
            if (fk != null) {
                byFamily.getOrPut(fk.family) { ArrayList() }.add(p to fk)
            } else {
                ungrouped += p.proposalId
            }
        }

        val loserReasons = LinkedHashMap<String, AutoRejectedProposal>()
        for ((_, entries) in byFamily) {
            if (entries.size <= 1) continue
            val winnerPair = if (entries.first().second.higherIsSafer) {
                entries.maxWithOrNull(
                    compareBy<Pair<UnifiedEvolutionProposal, ParamFamilyKey>> { it.second.targetValue }
                        .thenBy { it.first.createdAt },
                )
            } else {
                entries.minWithOrNull(
                    compareBy<Pair<UnifiedEvolutionProposal, ParamFamilyKey>> { it.second.targetValue }
                        .thenByDescending { it.first.createdAt },
                )
            } ?: continue

            val winProp = winnerPair.first
            val winSpec = winnerPair.second.displaySpec
            for ((candProp, candKey) in entries) {
                if (candProp.proposalId == winProp.proposalId) continue
                loserReasons[candProp.proposalId] = AutoRejectedProposal(
                    proposal = candProp,
                    rule = AutoRejectRule.CONFLICTING_AGGRESSIVE_DUPLICATE,
                    reasonTr = "Aynı parametrede (${candKey.family}) daha agresif kopya (${candKey.displaySpec}); daha güvenli '$winSpec' adayı korundu.",
                )
            }
        }

        val finalSurvivors = ArrayList<UnifiedEvolutionProposal>(pass1Survivors.size)
        for (p in pass1Survivors) {
            val loser = loserReasons[p.proposalId]
            if (loser != null) {
                autoRejected += loser
            } else {
                finalSurvivors += p
            }
        }

        val reindexed = finalSurvivors.mapIndexed { idx, p -> p.copy(indexNumber = idx + 1) }
        return Layer1Result(survivors = reindexed, autoRejected = autoRejected)
    }

    private fun checkSingleProposalRule(
        proposal: UnifiedEvolutionProposal,
        rejectedRecords: List<RejectedProposalRecord>,
        legacyRejectedTopics: Set<String>,
        recentTrajectories: List<DeterministicTrajectoryRecorder.TrajectoryEntry>,
    ): AutoRejectedProposal? {
        // 1. Daha önce reddedilenlerle eşleşen tekrarları otomatik ele
        EvolutionProposalStore.matchesRepeatRejection(proposal, rejectedRecords, legacyRejectedTopics)?.let { msg ->
            return AutoRejectedProposal(
                proposal = proposal,
                rule = AutoRejectRule.REJECTED_REPEAT,
                reasonTr = msg,
            )
        }

        // 2. keep_turns < 3
        extractKeepTurns(proposal)?.let { kt ->
            if (kt < MIN_KEEP_TURNS) {
                val ktDisplay = if (kt % 1.0 == 0.0) kt.toInt().toString() else String.format(Locale.US, "%.1f", kt)
                return AutoRejectedProposal(
                    proposal = proposal,
                    rule = AutoRejectRule.LOW_KEEP_TURNS,
                    reasonTr = "Bağlam koruma turu keep_turns=$ktDisplay < 3; son turlardaki bağlamı kaybetme riski yüksek.",
                )
            }
        }

        // 3. Mimaride ultra-cheap
        if (hasArchitectureUltraCheap(proposal)) {
            return AutoRejectedProposal(
                proposal = proposal,
                rule = AutoRejectRule.ARCH_ULTRA_CHEAP,
                reasonTr = "Mimari görevlerde ultra-cheap profili güvenlik ve doğrulama kalitesini düşürür (Kilitli Mimar ilkesine aykırı).",
            )
        }

        // 4. sıkıştırma < 0.50
        extractCompressionRatio(proposal)?.let { cr ->
            if (cr < MIN_COMPRESSION_RATIO) {
                return AutoRejectedProposal(
                    proposal = proposal,
                    rule = AutoRejectRule.LOW_COMPRESSION_RATIO,
                    reasonTr = String.format(
                        Locale.US,
                        "Sıkıştırma oranı %.2f < 0.50; kritik kod ve hata izi kaybı riski taşıyor.",
                        cr,
                    ),
                )
            }
        }

        // 5. Ağ/DNS kaynaklı opt-router-thresholds önerileri
        if (isNetworkDnsRouterProposal(proposal, recentTrajectories)) {
            return AutoRejectedProposal(
                proposal = proposal,
                rule = AutoRejectRule.NETWORK_DNS_ROUTER_THRESHOLD,
                reasonTr = "Başarısızlıklar ağ/DNS hatası kaynaklı görünüyor; yönlendirici eşiklerini düşürmek geçici bağlantı hatalarını çözmez.",
            )
        }

        return null
    }

    internal fun extractKeepTurns(p: UnifiedEvolutionProposal): Double? {
        p.parameters["keep_turns"]?.toDoubleOrNull()?.let { return it }
        val hay = "${p.title} | ${p.diffSummary} | ${p.summaryLine} | ${p.branchName}"
        val arrowMatch = Regex("""(?i)keep[_\s-]?turns\D{0,16}\d+(?:\.\d+)?\s*(?:→|->)\s*(\d+(?:\.\d+)?)""")
            .findAll(hay).lastOrNull()
        if (arrowMatch != null) return arrowMatch.groupValues[1].toDoubleOrNull()
        val directMatch = Regex("""(?i)keep[_\s-]?turns\s*[:=]\s*(\d+(?:\.\d+)?)""")
            .findAll(hay).lastOrNull()
        if (directMatch != null) return directMatch.groupValues[1].toDoubleOrNull()
        return null
    }

    internal fun extractCompressionRatio(p: UnifiedEvolutionProposal): Double? {
        p.parameters["compressionRatio"]?.replace(',', '.')?.toDoubleOrNull()?.let { return it }
        val hay = "${p.diffSummary} | ${p.title} | ${p.summaryLine}"
        val arrowMatch = Regex("""(?i)(?:sıkıştırma|sikistirma|compression(?:[_\s-]?ratio)?)\D{0,18}[0-9]+(?:[.,][0-9]+)?\s*(?:→|->)\s*([0-9]+(?:[.,][0-9]+)?)""")
            .findAll(hay).lastOrNull()
        if (arrowMatch != null) return arrowMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
        val directMatch = Regex("""(?i)(?:sıkıştırma|sikistirma|compression(?:[_\s-]?ratio)?)\s*[:=]\s*([0-9]+(?:[.,][0-9]+)?)""")
            .findAll(hay).lastOrNull()
        if (directMatch != null) return directMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
        return null
    }

    internal fun hasArchitectureUltraCheap(p: UnifiedEvolutionProposal): Boolean {
        val targetCellParam = p.parameters["targetCell"]?.lowercase(Locale.ROOT).orEmpty()
        if (targetCellParam.isNotBlank()) {
            val isArch = "architecture" in targetCellParam || "mimari" in targetCellParam
            val isCheap = "ultra-cheap" in targetCellParam || "ultra_cheap" in targetCellParam
            if (isArch && isCheap) return true
        }
        val arrowTarget = Regex("""(?:→|->)\s*([^)]+)""").findAll(p.title).lastOrNull()?.groupValues?.get(1)
        val zonesToCheck = buildList {
            if (!arrowTarget.isNullOrBlank()) add(arrowTarget)
            add(p.branchName)
            if (arrowTarget == null && "×" !in p.title) {
                add(p.title)
                add(p.diffSummary)
            }
        }
        for (rawZone in zonesToCheck) {
            val z = rawZone.lowercase(Locale.ROOT)
            val hasArch = Regex("""\b(architecture|mimari)\b""").containsMatchIn(z) ||
                "architecture-" in z || "architecture_" in z || "arch-ultra" in z
            val hasUltraCheap = "ultra-cheap" in z || "ultra_cheap" in z
            if (hasArch && hasUltraCheap) return true
        }
        return false
    }

    internal fun isNetworkDnsRouterProposal(
        p: UnifiedEvolutionProposal,
        trajectories: List<DeterministicTrajectoryRecorder.TrajectoryEntry>,
    ): Boolean {
        val hay = "${p.branchName} ${p.title} ${p.diffSummary} ${p.summaryLine}".lowercase(Locale.ROOT)
        val isRouterThresholdProposal = "opt-router" in hay ||
            "confidencegatedrouter" in hay ||
            ("router" in hay && ("eşik" in hay || "threshold" in hay))
        if (!isRouterThresholdProposal) return false

        if (NETWORK_DNS_MARKERS.any { it in hay }) return true

        val failedWithError = trajectories.filter { !it.firstPassGreen && it.errorSignature.isNotBlank() }
        if (failedWithError.isEmpty()) return false
        val lowMidFailures = failedWithError.filter { it.riskScore <= 70 }.ifEmpty { failedWithError }
        val networkCount = lowMidFailures.count { entry ->
            val sigLow = "${entry.errorSignature} ${entry.failedHypotheses.joinToString(" ")}".lowercase(Locale.ROOT)
            NETWORK_DNS_MARKERS.any { marker -> marker in sigLow }
        }
        return networkCount > 0 && networkCount * 2 >= lowMidFailures.size
    }

    private fun extractParameterFamily(p: UnifiedEvolutionProposal): ParamFamilyKey? {
        val hay = "${p.branchName} ${p.title} ${p.diffSummary}"
        val low = hay.lowercase(Locale.ROOT)

        // 1. SmartToolOutputCompressor line_threshold: büyük sayı daha güvenli (ör. 180→145 vs 145→110 => 145 > 110)
        if ("compressor" in low || "line_threshold" in low || "satır sınır" in low) {
            val arrowMatch = Regex("""(\d+(?:\.\d+)?)\s*(?:→|->)\s*(\d+(?:\.\d+)?)""").findAll(hay).lastOrNull()
            if (arrowMatch != null) {
                val from = arrowMatch.groupValues[1].toDoubleOrNull()
                val to = arrowMatch.groupValues[2].toDoubleOrNull()
                if (from != null && to != null) {
                    return ParamFamilyKey(
                        family = "compressor_line_threshold",
                        targetValue = to,
                        higherIsSafer = true,
                        displaySpec = "${arrowMatch.groupValues[1]}→${arrowMatch.groupValues[2]}",
                    )
                }
            }
            val paramVal = p.parameters["line_threshold"]?.toDoubleOrNull()
                ?: Regex("""(?i)(?:line_threshold\s*[:=]|opt-(?:output-)?compressor-)(\d+)""")
                    .findAll(hay).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
            if (paramVal != null) {
                return ParamFamilyKey(
                    family = "compressor_line_threshold",
                    targetValue = paramVal,
                    higherIsSafer = true,
                    displaySpec = "line_threshold=${paramVal.toInt()}",
                )
            }
        }

        // 2. ConfidenceGatedRouter thresholds: aynı ailedeki hızlı-şerit/eşik kopyalarından daha agresif olanı ele
        if ("opt-router" in low || "confidencegatedrouter" in low || "fastcheap" in low) {
            val arrowPair = Regex("""(\d+)/\d+\s*(?:→|->)\s*(\d+)/\d+""").findAll(hay).lastOrNull()
            if (arrowPair != null) {
                val targetFast = arrowPair.groupValues[2].toDoubleOrNull()
                if (targetFast != null) {
                    return ParamFamilyKey(
                        family = "router_fast_cheap_max",
                        targetValue = targetFast,
                        higherIsSafer = true,
                        displaySpec = arrowPair.value,
                    )
                }
            }
            p.parameters["fastCheapMax"]?.toDoubleOrNull()?.let { fc ->
                return ParamFamilyKey(
                    family = "router_fast_cheap_max",
                    targetValue = fc,
                    higherIsSafer = true,
                    displaySpec = "fastCheap=${fc.toInt()}",
                )
            }
        }

        // 3. HistoryPruner old_tool_chars: daha büyük karakter limiti daha az agresif/güvenli
        if ("old_tool_chars" in low || "historypruner" in low) {
            p.parameters["old_tool_chars"]?.toDoubleOrNull()?.let { chars ->
                return ParamFamilyKey(
                    family = "history_pruner_old_tool_chars",
                    targetValue = chars,
                    higherIsSafer = true,
                    displaySpec = "old_tool_chars=${chars.toInt()}",
                )
            }
        }

        return null
    }

    /**
     * Katman 2: Yalnızca Katman 1'den geçen 1–2 ciddi adayı tek toplu JSON çağrısında hakem modeline sorar.
     * Kırmızı çizgi: `architectModel` asla okunmaz veya değiştirilmez; çağıran taraf yalnızca hakem modelini verir.
     */
    suspend fun evaluateLayer2Batch(
        survivors: List<UnifiedEvolutionProposal>,
        judgeModel: String,
        completer: EvolutionCompleter,
        maxUsd: Double = 0.03,
        forceRejudge: Boolean = false,
    ): Layer2BatchResult {
        val batch = survivors
            .filter { forceRejudge || it.judgeRecommendation == null }
            .take(MAX_LAYER2_BATCH)
        if (batch.isEmpty()) {
            return Layer2BatchResult(
                judgeModel = judgeModel,
                recommendations = emptyMap(),
                llmCallsMade = 0,
            )
        }

        val systemPrompt = buildLayer2SystemPrompt()
        val userPrompt = buildLayer2UserPrompt(batch)
        val completion = runCatching { completer.complete(systemPrompt, userPrompt, maxUsd) }
            .onFailure { err ->
                return Layer2BatchResult(
                    judgeModel = judgeModel,
                    recommendations = emptyMap(),
                    llmCallsMade = 1,
                    errorMessage = err.message ?: "Hakem çağrısı başarısız oldu.",
                )
            }
            .getOrNull()

        if (completion == null || completion.text.isBlank()) {
            return Layer2BatchResult(
                judgeModel = judgeModel,
                recommendations = emptyMap(),
                llmCallsMade = 1,
                errorMessage = "Hakem modelinden boş yanıt döndü.",
            )
        }

        val parsed = parseLayer2Recommendations(
            raw = completion.text,
            batch = batch,
            judgeModel = judgeModel.ifBlank { completion.modelId },
        )
        return Layer2BatchResult(
            judgeModel = judgeModel.ifBlank { completion.modelId },
            recommendations = parsed,
            llmCallsMade = 1,
            costUsd = completion.costUsd,
        )
    }

    fun buildLayer2SystemPrompt(): String = """
        Sen kıdemli bir yazılım mühendisliği evrim hakemisin.
        Deterministik ön elemeden geçmiş yalnızca 1-2 ciddi evrim adayını inceliyorsun.
        Her aday için regresyon riskini, Selection vs Held-Out tutarlılığını ve somut faydayı tart.
        Kısıtlar: allowAutoMerge daima false'tur; yalnızca taslak PR önerisi verilir.
        Yalnızca geçerli JSON dizisi döndür (başka metin ekleme):
        [{"id":"<proposalId>","verdict":"ONAYLA|REDDET","confidence":85,"reason":"Tam olarak 1 cümlelik Türkçe gerekçe."}]
    """.trimIndent()

    fun buildLayer2UserPrompt(batch: List<UnifiedEvolutionProposal>): String = buildString {
        appendLine("## Hakem Değerlendirmesi İçin Seçilen Ciddi Evrim Adayları (${batch.size})")
        for (p in batch) {
            appendLine("- id=${p.proposalId} | kaynak=${p.source.badge} | başlık=${p.title} | dal=${p.branchName}")
            if (p.selectionVsHeldOutSummary.isNotBlank()) {
                appendLine("  metrik=${p.selectionVsHeldOutSummary}")
            }
            appendLine("  özet=${p.diffSummary.ifBlank { p.summaryLine }}")
        }
    }

    fun parseLayer2Recommendations(
        raw: String,
        batch: List<UnifiedEvolutionProposal>,
        judgeModel: String,
    ): Map<String, JudgeRecommendation> {
        val out = LinkedHashMap<String, JudgeRecommendation>()
        val validIds = batch.associateBy { it.proposalId }
        val byRawId = batch.associateBy { it.rawCandidateId }
        val arr = extractJsonArrayFromText(raw) ?: return out

        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawKey = o.optString("id").trim().ifBlank { o.optString("proposalId").trim() }
            if (rawKey.isBlank()) continue
            val matched = validIds[rawKey] ?: byRawId[rawKey] ?: continue
            val rawVerdict = o.optString("verdict").trim().uppercase(Locale.ROOT)
            val verdict = when {
                rawVerdict in setOf("ONAYLA", "APPROVE", "PROMOTE", "ACCEPT", "YES") -> "ONAYLA"
                rawVerdict in setOf("REDDET", "REJECT", "DECLINE", "NO") -> "REDDET"
                else -> continue
            }
            val rawConf = o.optDouble("confidence", 75.0)
            val pct = when {
                rawConf.isNaN() -> 75
                rawConf <= 1.0 && rawConf >= 0.0 -> (rawConf * 100.0).roundToInt()
                else -> rawConf.roundToInt()
            }.coerceIn(0, 100)
            val reason = sanitizeSingleSentenceTr(o.optString("reason").ifBlank { o.optString("reasonTr") })
            out[matched.proposalId] = JudgeRecommendation(
                verdict = verdict,
                confidencePct = pct,
                reasonTr = reason,
                judgeModel = judgeModel,
            )
        }
        return out
    }

    private fun sanitizeSingleSentenceTr(raw: String): String {
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        if (clean.isBlank()) return "Held-Out tutarlılığı ve güvenlik sınırları baz alınarak değerlendirildi."
        val endIdx = clean.indexOfFirst { it == '.' || it == '!' }
        val firstSentence = if (endIdx in 12..180) clean.substring(0, endIdx + 1) else clean.take(180)
        return firstSentence
    }

    private fun extractJsonArrayFromText(raw: String): JSONArray? {
        val trimmed = raw.trim()
        runCatching {
            val obj = JSONObject(trimmed)
            obj.optJSONArray("decisions")?.let { return it }
            obj.optJSONArray("recommendations")?.let { return it }
        }
        val start = trimmed.indexOf('[')
        val end = trimmed.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return runCatching { JSONArray(trimmed.substring(start, end + 1)) }.getOrNull()
    }
}
