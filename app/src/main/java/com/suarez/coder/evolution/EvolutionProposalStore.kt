package com.suarez.coder.evolution

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * V1 (TrajectoryGuided), V2 (MAP-Elites), V3 (Meta-Evrim) ve AlphaEvolve evrim adaylarını
 * küresel olarak benzersiz `proposalId` altında birleştiren, açılmış taslak PR'ları, hakem
 * kararlarını ve kalıcı reddedilenler deposunu yöneten tekil evrim aday deposu.
 *
 * Kırmızı çizgi: `allowAutoMerge` her zaman `false` kalır.
 */
class EvolutionProposalStore(private val evolutionDir: File? = null) {

    enum class ProposalSource(val badge: String, val idPrefix: String) {
        V1_TRAJECTORY_GUIDED("V1 Trajectory", "v1"),
        V2_MAP_ELITES("V2 MAP-Elites", "v2"),
        V3_META_EVOLUTION("V3 Meta-Evrim", "v3"),
        ALPHA_EVOLVE("AlphaEvolve", "alpha"),
    }

    enum class PrSubmissionStatus { IDLE, OPENING, OPENED, ERROR }

    data class JudgeRecommendation(
        val verdict: String, // ONAYLA | REDDET
        val confidencePct: Int,
        val reasonTr: String,
        val judgeModel: String = "",
        val judgedAt: Long = System.currentTimeMillis(),
    ) {
        fun formattedHeader(): String = "Hakem Önerisi: $verdict (%${confidencePct.coerceIn(0, 100)})"

        fun toJson(): JSONObject = JSONObject()
            .put("verdict", verdict)
            .put("confidencePct", confidencePct.coerceIn(0, 100))
            .put("reasonTr", reasonTr)
            .put("judgeModel", judgeModel)
            .put("judgedAt", judgedAt)

        companion object {
            fun fromJson(o: JSONObject): JudgeRecommendation? {
                val v = o.optString("verdict").trim().uppercase(Locale.ROOT)
                if (v != "ONAYLA" && v != "REDDET") return null
                return JudgeRecommendation(
                    verdict = v,
                    confidencePct = o.optInt("confidencePct", 70).coerceIn(0, 100),
                    reasonTr = o.optString("reasonTr").trim().ifBlank { "Gerekçe belirtilmedi." },
                    judgeModel = o.optString("judgeModel"),
                    judgedAt = o.optLong("judgedAt", 0L),
                )
            }
        }
    }

    data class OpenedEvolutionPr(
        val proposalId: String,
        val rawCandidateId: String,
        val title: String,
        val source: ProposalSource,
        val repo: String,
        val baseBranch: String,
        val headBranch: String,
        val prNumber: Int,
        val prUrl: String,
        val touchedFiles: List<String> = emptyList(),
        val openedAt: Long = System.currentTimeMillis(),
        val draft: Boolean = true,
        val allowAutoMerge: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("proposalId", proposalId)
            .put("rawCandidateId", rawCandidateId)
            .put("title", title)
            .put("source", source.name)
            .put("repo", repo)
            .put("baseBranch", baseBranch)
            .put("headBranch", headBranch)
            .put("prNumber", prNumber)
            .put("prUrl", prUrl)
            .put("touchedFiles", JSONArray(touchedFiles))
            .put("openedAt", openedAt)
            .put("draft", draft)
            .put("allowAutoMerge", false)

        companion object {
            fun fromJson(o: JSONObject): OpenedEvolutionPr? {
                val pid = o.optString("proposalId").trim()
                val url =
                    if (o.isNull("prUrl")) {
                        ""
                    } else {
                        o.optString("prUrl").trim().takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }.orEmpty()
                    }
                val num = o.optInt("prNumber", 0)
                if (pid.isBlank() || url.isBlank() || num <= 0) return null
                val src = runCatching { ProposalSource.valueOf(o.optString("source")) }
                    .getOrDefault(ProposalSource.V1_TRAJECTORY_GUIDED)
                val filesArr = o.optJSONArray("touchedFiles")
                val files = buildList {
                    if (filesArr != null) {
                        for (i in 0 until filesArr.length()) {
                            filesArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                        }
                    }
                }
                return OpenedEvolutionPr(
                    proposalId = pid,
                    rawCandidateId = o.optString("rawCandidateId", pid),
                    title = o.optString("title"),
                    source = src,
                    repo = o.optString("repo", EvolutionGuard.SELF_REPO),
                    baseBranch = o.optString("baseBranch", EvolutionPrPublisher.DEFAULT_TARGET_BRANCH),
                    headBranch = o.optString("headBranch"),
                    prNumber = num,
                    prUrl = url,
                    touchedFiles = files,
                    openedAt = o.optLong("openedAt", 0L),
                    draft = o.optBoolean("draft", true),
                    allowAutoMerge = false,
                )
            }
        }
    }

    data class RejectedProposalRecord(
        val proposalId: String,
        val rawCandidateId: String,
        val source: ProposalSource,
        val title: String,
        val branchName: String,
        val fingerprint: String,
        val rejectedAt: Long = System.currentTimeMillis(),
        val reason: String = "Kullanıcı tarafından reddedildi",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("proposalId", proposalId)
            .put("rawCandidateId", rawCandidateId)
            .put("source", source.name)
            .put("title", title)
            .put("branchName", branchName)
            .put("fingerprint", fingerprint)
            .put("rejectedAt", rejectedAt)
            .put("reason", reason)

        companion object {
            fun fromJson(o: JSONObject): RejectedProposalRecord? {
                val pid = o.optString("proposalId").trim()
                if (pid.isBlank()) return null
                val src = runCatching { ProposalSource.valueOf(o.optString("source")) }
                    .getOrDefault(ProposalSource.V1_TRAJECTORY_GUIDED)
                return RejectedProposalRecord(
                    proposalId = pid,
                    rawCandidateId = o.optString("rawCandidateId", pid),
                    source = src,
                    title = o.optString("title"),
                    branchName = o.optString("branchName"),
                    fingerprint = o.optString("fingerprint"),
                    rejectedAt = o.optLong("rejectedAt", 0L),
                    reason = o.optString("reason", "Kullanıcı tarafından reddedildi"),
                )
            }
        }
    }

    data class UnifiedEvolutionProposal(
        val proposalId: String,
        val rawCandidateId: String,
        val source: ProposalSource,
        val indexNumber: Int,
        val title: String,
        val branchName: String,
        val summaryLine: String,
        val diffSummary: String,
        val selectionVsHeldOutSummary: String = "",
        val targetPath: String = "",
        val parameters: Map<String, String> = emptyMap(),
        val prNumber: Int? = null,
        val prUrl: String? = null,
        val allowAutoMerge: Boolean = false,
        val createdAt: Long = System.currentTimeMillis(),
        val prStatus: PrSubmissionStatus = PrSubmissionStatus.IDLE,
        val prErrorMessage: String? = null,
        val judgeRecommendation: JudgeRecommendation? = null,
    )

    private val lock = Any()
    private val stateFile: File? = evolutionDir?.let { File(it, FILE_NAME) }
    private var loaded = false
    private val rejectedList = ArrayList<RejectedProposalRecord>()
    private val openedList = ArrayList<OpenedEvolutionPr>()
    private val judgeMap = LinkedHashMap<String, JudgeRecommendation>()

    fun rejectedRecords(): List<RejectedProposalRecord> = synchronized(lock) {
        load()
        rejectedList.toList()
    }

    fun openedPrs(): List<OpenedEvolutionPr> = synchronized(lock) {
        load()
        openedList.sortedByDescending { it.openedAt }
    }

    fun judgeRecommendations(): Map<String, JudgeRecommendation> = synchronized(lock) {
        load()
        LinkedHashMap(judgeMap)
    }

    fun recordRejection(
        proposal: UnifiedEvolutionProposal,
        reason: String = "Kullanıcı tarafından reddedildi",
    ): RejectedProposalRecord = synchronized(lock) {
        load()
        val fp = normalizeFingerprint(
            proposal.source,
            proposal.title,
            proposal.branchName,
            proposal.diffSummary,
        )
        val rec = RejectedProposalRecord(
            proposalId = proposal.proposalId,
            rawCandidateId = proposal.rawCandidateId,
            source = proposal.source,
            title = proposal.title,
            branchName = proposal.branchName,
            fingerprint = fp,
            reason = reason,
        )
        rejectedList.removeAll { it.proposalId == rec.proposalId || (it.fingerprint.isNotBlank() && it.fingerprint == fp) }
        rejectedList.add(rec)
        if (rejectedList.size > MAX_HISTORY) {
            val trim = rejectedList.takeLast(MAX_HISTORY)
            rejectedList.clear()
            rejectedList.addAll(trim)
        }
        save()
        rec
    }

    fun recordRejectionById(
        candidateIdOrProposalId: String,
        source: ProposalSource = ProposalSource.V1_TRAJECTORY_GUIDED,
        title: String = candidateIdOrProposalId,
        branchName: String = "",
        diffSummary: String = "",
        reason: String = "Kullanıcı tarafından reddedildi",
    ): RejectedProposalRecord = synchronized(lock) {
        load()
        val clean = candidateIdOrProposalId.trim()
        val fp = normalizeFingerprint(source, title, branchName, diffSummary)
        val rec = RejectedProposalRecord(
            proposalId = clean,
            rawCandidateId = stripSourcePrefix(clean),
            source = source,
            title = title,
            branchName = branchName,
            fingerprint = fp,
            reason = reason,
        )
        rejectedList.removeAll { it.proposalId == rec.proposalId || it.rawCandidateId == rec.rawCandidateId }
        rejectedList.add(rec)
        save()
        rec
    }

    fun recordOpenedPr(pr: OpenedEvolutionPr): OpenedEvolutionPr = synchronized(lock) {
        load()
        val safePr = pr.copy(allowAutoMerge = false)
        openedList.removeAll {
            it.proposalId == safePr.proposalId ||
                (safePr.prNumber > 0 && it.prNumber == safePr.prNumber && it.repo == safePr.repo)
        }
        openedList.add(safePr)
        if (openedList.size > MAX_HISTORY) {
            val trim = openedList.takeLast(MAX_HISTORY)
            openedList.clear()
            openedList.addAll(trim)
        }
        save()
        safePr
    }

    fun saveJudgeRecommendations(recs: Map<String, JudgeRecommendation>) {
        if (recs.isEmpty()) return
        synchronized(lock) {
            load()
            judgeMap.putAll(recs)
            while (judgeMap.size > MAX_HISTORY) {
                val firstKey = judgeMap.keys.firstOrNull() ?: break
                judgeMap.remove(firstKey)
            }
            save()
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = stateFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        obj.optJSONArray("rejected")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { RejectedProposalRecord.fromJson(it) }?.let { rejectedList.add(it) }
            }
        }
        obj.optJSONArray("openedPrs")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { OpenedEvolutionPr.fromJson(it) }?.let { openedList.add(it) }
            }
        }
        obj.optJSONObject("judgeRecommendations")?.let { jObj ->
            val keys = jObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                jObj.optJSONObject(k)?.let { JudgeRecommendation.fromJson(it) }?.let { judgeMap[k] = it }
            }
        }
    }

    private fun save() {
        val f = stateFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val body = JSONObject()
                .put("v", 1)
                .put("rejected", JSONArray().also { a -> rejectedList.forEach { a.put(it.toJson()) } })
                .put("openedPrs", JSONArray().also { a -> openedList.forEach { a.put(it.toJson()) } })
                .put(
                    "judgeRecommendations",
                    JSONObject().also { o -> judgeMap.forEach { (k, v) -> o.put(k, v.toJson()) } },
                )
                .toString(2)
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val FILE_NAME = "evolution_proposals_state.json"
        const val MAX_HISTORY = 120

        fun stripSourcePrefix(id: String): String =
            id.removePrefix("v1:")
                .removePrefix("v2:")
                .removePrefix("v3:")
                .let { s ->
                    if (s.startsWith("alpha:")) s.substringAfter("alpha:").substringAfter(':', s) else s
                }

        fun normalizeFingerprint(
            source: ProposalSource,
            title: String,
            branchName: String,
            diffSummary: String = "",
        ): String {
            val cleanBranch = branchName.lowercase(Locale.ROOT)
                .replace(Regex("-[0-9]{2,6}$"), "")
                .replace(Regex("[^a-z0-9/_-]+"), "-")
                .trim('-')
            val cleanTitle = title.lowercase(Locale.ROOT)
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(80)
            val cleanDiff = diffSummary.lowercase(Locale.ROOT)
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(60)
            return "${source.idPrefix}|$cleanBranch|$cleanTitle|$cleanDiff"
        }

        fun matchesExactRejection(
            proposal: UnifiedEvolutionProposal,
            rejectedRecords: List<RejectedProposalRecord>,
        ): RejectedProposalRecord? = rejectedRecords.firstOrNull { r ->
            r.proposalId == proposal.proposalId ||
                (r.rawCandidateId.isNotBlank() &&
                    r.rawCandidateId == proposal.rawCandidateId &&
                    r.source == proposal.source)
        }

        fun matchesRepeatRejection(
            proposal: UnifiedEvolutionProposal,
            rejectedRecords: List<RejectedProposalRecord>,
            legacyRejectedTopics: Set<String> = emptySet(),
        ): String? {
            val fp = normalizeFingerprint(
                proposal.source,
                proposal.title,
                proposal.branchName,
                proposal.diffSummary,
            )
            rejectedRecords.firstOrNull { r ->
                (r.fingerprint.isNotBlank() && r.fingerprint == fp) ||
                    (r.branchName.isNotBlank() &&
                        proposal.branchName.isNotBlank() &&
                        r.branchName.equals(proposal.branchName, ignoreCase = true)) ||
                    (r.title.isNotBlank() &&
                        proposal.title.isNotBlank() &&
                        EvolutionGuard.similarTopic(r.title, proposal.title))
            }?.let { match ->
                return "Daha önce reddedilen '${match.title.take(48)}' adayı ile eşleşiyor."
            }
            val topicHit = legacyRejectedTopics.firstOrNull { topic ->
                topic.isNotBlank() &&
                    (EvolutionGuard.similarTopic(topic, proposal.title) ||
                        (proposal.branchName.isNotBlank() && EvolutionGuard.similarTopic(topic, proposal.branchName)))
            }
            if (topicHit != null) {
                return "Kalıcı olarak reddedilen '$topicHit' konusu ile eşleşiyor."
            }
            return null
        }

        fun unify(
            paretoCandidates: List<ParetoEvolutionGate.CandidateEvaluation>,
            metaCandidates: List<MetaEvolutionController.MetaCandidateRecord>,
            alphaRecords: List<AlphaEvolveKernelRunner.KernelRecord>,
            rejectedRecords: List<RejectedProposalRecord> = emptyList(),
            openedPrs: List<OpenedEvolutionPr> = emptyList(),
            judgeCache: Map<String, JudgeRecommendation> = emptyMap(),
        ): List<UnifiedEvolutionProposal> {
            val seenIds = HashSet<String>()
            val openedById = openedPrs.flatMap { listOf(it.proposalId, it.rawCandidateId) }
                .filter { it.isNotBlank() }
                .toHashSet()
            val out = ArrayList<UnifiedEvolutionProposal>()

            // 1. V1 TrajectoryGuided & V2 MAP-Elites candidates
            paretoCandidates
                .filter { it.verdict == ParetoEvolutionGate.Verdict.WINNER && it.status == "PENDING_USER" }
                .forEach { c ->
                    val isV2 = c.candidateId.startsWith("mapx-") ||
                        c.branchName.contains("map-xover", ignoreCase = true) ||
                        c.title.contains("MAP-Elites", ignoreCase = true)
                    val source = if (isV2) ProposalSource.V2_MAP_ELITES else ProposalSource.V1_TRAJECTORY_GUIDED
                    val pid = "${source.idPrefix}:${c.candidateId}"
                    if (pid in seenIds || pid in openedById || c.candidateId in openedById) return@forEach
                    val idx = out.size + 1
                    val params = extractInlineParameters(c.title, c.diffSummary, c.reason, c.branchName)
                    val inferredTarget = inferTargetPath(c.branchName, c.title, c.diffSummary)
                    val item = UnifiedEvolutionProposal(
                        proposalId = pid,
                        rawCandidateId = c.candidateId,
                        source = source,
                        indexNumber = idx,
                        title = c.title,
                        branchName = c.branchName,
                        summaryLine = c.formatEvidenceLine(idx),
                        diffSummary = c.diffSummary.ifBlank { c.reason },
                        selectionVsHeldOutSummary = c.formatSelectionVsHeldOut(),
                        targetPath = inferredTarget,
                        parameters = params,
                        prNumber = c.prNumber,
                        prUrl = c.prUrl,
                        allowAutoMerge = false,
                        createdAt = c.evaluatedAt,
                        judgeRecommendation = judgeCache[pid],
                    )
                    if (matchesExactRejection(item, rejectedRecords) == null) {
                        seenIds += pid
                        out += item
                    }
                }

            // 2. V3 Meta-Evolution candidates
            metaCandidates
                .filter { it.status == "PENDING_USER" }
                .forEach { m ->
                    val pid = "${ProposalSource.V3_META_EVOLUTION.idPrefix}:${m.candidateId}"
                    if (pid in seenIds || pid in openedById || m.candidateId in openedById) return@forEach
                    val idx = out.size + 1
                    val cmp = String.format(
                        Locale.US,
                        "Selection: %%%d | Held-Out: %%%d · Net: %.3f → %.3f",
                        m.selectionPassAt1Pct,
                        m.heldOutPassAt1Pct,
                        m.baselineNetScore,
                        m.candidateNetScore,
                    )
                    val item = UnifiedEvolutionProposal(
                        proposalId = pid,
                        rawCandidateId = m.candidateId,
                        source = ProposalSource.V3_META_EVOLUTION,
                        indexNumber = idx,
                        title = "Meta-Evrim Tur #${m.roundNumber} (${m.proposedConfig.preferredMutationTemplate})",
                        branchName = m.branchName,
                        summaryLine = "Meta-Evrim Adayı #$idx — $cmp",
                        diffSummary = "diversity=${m.proposedConfig.mutationDiversity}, snippet=${m.proposedConfig.contextSnippetLines}, cluster=${m.proposedConfig.errorClusterThreshold}",
                        selectionVsHeldOutSummary = cmp,
                        targetPath = ".coder/rules/meta-policy-r${m.roundNumber}.md",
                        parameters = mapOf(
                            "mutationDiversity" to m.proposedConfig.mutationDiversity.toString(),
                            "contextSnippetLines" to m.proposedConfig.contextSnippetLines.toString(),
                            "errorClusterThreshold" to m.proposedConfig.errorClusterThreshold.toString(),
                        ),
                        prNumber = m.prNumber,
                        prUrl = m.prUrl,
                        allowAutoMerge = false,
                        createdAt = m.createdAt,
                        judgeRecommendation = judgeCache[pid],
                    )
                    if (matchesExactRejection(item, rejectedRecords) == null) {
                        seenIds += pid
                        out += item
                    }
                }

            // 3. AlphaEvolve Kernel records
            alphaRecords
                .filter { it.bestCandidateId.isNotBlank() && it.status == "PENDING_USER" }
                .forEach { a ->
                    val pid = a.canonicalProposalId()
                    if (pid in seenIds || pid in openedById || a.bestCandidateId in openedById) return@forEach
                    val idx = out.size + 1
                    val scoreLine = String.format(
                        Locale.US,
                        "AlphaEvolve [%s] Skor: %.3f (%s) · Mimar: %s",
                        a.kernel.label,
                        a.score.compositeScore,
                        a.score.source,
                        a.architectModelUsed,
                    )
                    val params = extractInlineParameters(a.diffSummary, a.branchName, a.kernel.label)
                    val item = UnifiedEvolutionProposal(
                        proposalId = pid,
                        rawCandidateId = a.bestCandidateId,
                        source = ProposalSource.ALPHA_EVOLVE,
                        indexNumber = idx,
                        title = "AlphaEvolve ${a.kernel.label}",
                        branchName = a.branchName,
                        summaryLine = "AlphaEvolve Adayı #$idx — $scoreLine",
                        diffSummary = a.diffSummary,
                        selectionVsHeldOutSummary = scoreLine,
                        targetPath = a.kernel.targetPath,
                        parameters = params + mapOf("kernel" to a.kernel.name),
                        prNumber = a.prNumber,
                        prUrl = a.prUrl,
                        allowAutoMerge = false,
                        createdAt = a.updatedAt,
                        judgeRecommendation = judgeCache[pid],
                    )
                    if (matchesExactRejection(item, rejectedRecords) == null) {
                        seenIds += pid
                        out += item
                    }
                }

            return out.mapIndexed { i, item -> item.copy(indexNumber = i + 1) }
        }

        internal fun inferTargetPath(branchName: String, title: String, diffSummary: String): String {
            val hay = "$branchName $title $diffSummary".lowercase(Locale.ROOT)
            return when {
                "compressor" in hay || "line_threshold" in hay || "smarttooloutputcompressor" in hay ->
                    "app/src/main/java/com/suarez/coder/mesh/SmartToolOutputCompressor.kt"
                "router" in hay || "confidencegatedrouter" in hay || "fastcheap" in hay ->
                    "app/src/main/java/com/suarez/coder/mesh/ConfidenceGatedRouter.kt"
                "historypruner" in hay || "old_tool_chars" in hay || "keep_turns" in hay ->
                    "app/src/main/java/com/suarez/coder/context/HistoryPruner.kt"
                "hybridmemorysearch" in hay || "rrf_k" in hay ->
                    "app/src/main/java/com/suarez/coder/memory/HybridMemorySearch.kt"
                "failurerootcause" in hay ->
                    "app/src/main/java/com/suarez/coder/mesh/FailureRootCauseExtractor.kt"
                else -> ".coder/rules/evo-harness-tuning.md"
            }
        }

        internal fun extractInlineParameters(vararg texts: String): Map<String, String> {
            val merged = texts.joinToString(" | ")
            val map = LinkedHashMap<String, String>()
            Regex("""(?i)keep[_\s-]?turns\s*(?::|=|→|->)\s*(\d+(?:\.\d+)?)""")
                .findAll(merged).lastOrNull()?.let { map["keep_turns"] = it.groupValues[1] }
            Regex("""(?i)old[_\s-]?tool[_\s-]?chars\s*(?::|=|→|->)\s*(\d+(?:\.\d+)?)""")
                .findAll(merged).lastOrNull()?.let { map["old_tool_chars"] = it.groupValues[1] }
            Regex("""(?i)(?:line[_\s-]?threshold|satır sınır[ıi]nı düşür)\D{0,24}(?:\d+\s*(?:→|->)\s*)?(\d+)""")
                .findAll(merged).lastOrNull()?.let { map["line_threshold"] = it.groupValues[1] }
            Regex("""(?i)(?:sıkıştırma|sikistirma|compression(?:_?ratio)?)\s*[:=]\s*([0-9]+(?:[.,][0-9]+)?)""")
                .findAll(merged).lastOrNull()?.let {
                    map["compressionRatio"] = it.groupValues[1].replace(',', '.')
                }
            Regex("""(?i)fast[_\s-]?cheap(?:Max)?\s*(?:<=|=|:)\s*(\d+)""")
                .findAll(merged).lastOrNull()?.let { map["fastCheapMax"] = it.groupValues[1] }
            return map
        }
    }
}
