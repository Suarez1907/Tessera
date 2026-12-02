package com.suarez.coder.memory

import com.suarez.coder.bots.ProactiveBriefingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID

/**
 * Evrim / Brifing Tekilleştirme & Çevrimdışı Karar Arşivi (`SemanticMemoryHub`).
 *
 * 1. `ResearcherBot` ve `Evrim V1/V2/V3` yeni öneri ürettiğinde geçmiş önerilerle `768-dim`
 *    kosinüs benzerliği `>= 0.90` ise tekrar eden öneriyi otomatik eler.
 * 2. Geçmiş mimari kararları, PR özetlerini ve `AutoRecoveryLedger` raporlarını cihaz-içi
 *    vektör deposuna kaydeder; internet yokken bile BM25 + EmbeddingGemma 2 RRF ile arar.
 * 3. Aktif model veya boyut (`modelId + dimension` imzası) değiştiğinde uyumsuz vektörleri sıfırlar.
 */
class SemanticMemoryHub(
    private val storeFile: File?,
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
    private val embedderOverride: (suspend (text: String, role: OnnxEmbeddingEngine.EmbeddingRole, title: String?) -> FloatArray?)? = null,
    private val signatureOverride: (() -> OnDeviceEmbeddingManager.IndexSignature)? = null,
) {

    enum class RecordKind {
        EVOLUTION_PROPOSAL,
        RESEARCH_PROPOSAL,
        ARCHITECTURAL_DECISION,
        PR_SUMMARY,
        AUTO_RECOVERY_REPORT,
    }

    data class ArchiveRecord(
        val id: String,
        val repoKey: String,
        val kind: RecordKind,
        val title: String,
        val summary: String,
        val relatedFiles: List<String> = emptyList(),
        val sourceTag: String = "",
        val vector: FloatArray? = null,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        fun searchableText(): String = buildString {
            append(title).append(' ').append(summary)
            if (relatedFiles.isNotEmpty()) append(' ').append(relatedFiles.joinToString(" "))
            if (sourceTag.isNotBlank()) append(' ').append(sourceTag)
        }

        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("repoKey", repoKey)
            .put("kind", kind.name)
            .put("title", title)
            .put("summary", summary)
            .put("relatedFiles", JSONArray(relatedFiles))
            .put("sourceTag", sourceTag)
            .put("vec", vector?.let(::packVector) ?: JSONObject.NULL)
            .put("createdAt", createdAt)

        companion object {
            fun fromJson(o: JSONObject): ArchiveRecord? {
                val id = o.optString("id").trim()
                if (id.isBlank()) return null
                val kind = runCatching { RecordKind.valueOf(o.optString("kind")) }
                    .getOrDefault(RecordKind.ARCHITECTURAL_DECISION)
                val filesArr = o.optJSONArray("relatedFiles")
                val files = if (filesArr == null) emptyList() else (0 until filesArr.length()).mapNotNull {
                    filesArr.optString(it).takeIf { s -> s.isNotBlank() }
                }
                val vecRaw = o.optString("vec", "").takeIf { it.isNotBlank() && it != "null" }
                return ArchiveRecord(
                    id = id,
                    repoKey = o.optString("repoKey"),
                    kind = kind,
                    title = o.optString("title"),
                    summary = o.optString("summary"),
                    relatedFiles = files,
                    sourceTag = o.optString("sourceTag"),
                    vector = vecRaw?.let(::unpackVector),
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }
    }

    data class DedupVerdict(
        val isDuplicate: Boolean,
        val maxCosine: Double,
        val matchedRecordId: String? = null,
        val matchedTitle: String? = null,
        val reason: String = "",
    )

    data class ArchiveHit(
        val record: ArchiveRecord,
        val score: Double,
        val cosineScore: Double?,
        val signals: List<String>,
    )

    data class HubStats(
        val totalRecords: Int,
        val proposalCount: Int,
        val decisionCount: Int,
        val prCount: Int,
        val recoveryCount: Int,
        val deduplicatedCount: Int,
        val signature: OnDeviceEmbeddingManager.IndexSignature,
    )

    private val lock = Any()
    private val records = LinkedHashMap<String, ArchiveRecord>()
    private var loaded = false
    private var storedModelId: String = ""
    private var storedDim: Int = 0
    private var deduplicatedCount: Int = 0

    fun currentSignature(): OnDeviceEmbeddingManager.IndexSignature {
        signatureOverride?.let { return it() }
        embeddingManager?.let { return it.currentIndexSignature() }
        return OnDeviceEmbeddingManager.IndexSignature("offline", OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS)
    }

    fun syncSignature(sig: OnDeviceEmbeddingManager.IndexSignature = currentSignature()): Boolean = synchronized(lock) {
        load()
        resetIncompatibleVectorsLocked(sig, forceSave = true)
    }

    private fun resetIncompatibleVectorsLocked(
        sig: OnDeviceEmbeddingManager.IndexSignature,
        forceSave: Boolean,
    ): Boolean {
        val sigChanged = storedModelId.isNotBlank() &&
            (storedModelId != sig.modelId || (storedDim > 0 && storedDim != sig.dimension))
        val dimChanged = records.values.any { r ->
            r.vector != null && r.vector.isNotEmpty() && r.vector.size != sig.dimension
        }
        storedModelId = sig.modelId
        storedDim = sig.dimension
        if (!sigChanged && !dimChanged) {
            if (forceSave) save()
            return false
        }
        for ((k, r) in records.entries.toList()) {
            if (r.vector != null) {
                records[k] = r.copy(vector = null)
            }
        }
        if (forceSave) save()
        return true
    }

    /**
     * Yeni Evrim / Araştırmacı önerisinin geçmiş önerilerle kosinüs benzerliğini ölçer.
     * `>= 0.90` eşleşmelerde `isDuplicate = true` döner.
     */
    suspend fun checkDuplicateProposal(
        repoKey: String,
        title: String,
        summary: String,
        threshold: Double = DEDUP_COSINE_THRESHOLD,
        candidateVector: FloatArray? = null,
    ): DedupVerdict = withContext(Dispatchers.IO) {
        val sig = currentSignature()
        val normRepo = HybridMemoryStore.normRepo(repoKey)
        val existingProposals = synchronized(lock) {
            load()
            resetIncompatibleVectorsLocked(sig, forceSave = false)
            records.values.filter { r ->
                r.kind in PROPOSAL_KINDS && (normRepo.isBlank() || r.repoKey.isBlank() || r.repoKey == normRepo)
            }.toList()
        }
        if (existingProposals.isEmpty()) {
            return@withContext DedupVerdict(false, 0.0, reason = "Geçmiş öneri yok")
        }

        val cleanTitle = title.trim()
        val cleanSummary = summary.trim()
        val combined = "$cleanTitle\n$cleanSummary"
        val vec = candidateVector ?: embedTextInternal(combined, OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT, cleanTitle)

        var maxCos = 0.0
        var bestMatch: ArchiveRecord? = null

        if (vec != null && vec.isNotEmpty()) {
            for (prev in existingProposals) {
                val pVec = prev.vector ?: continue
                if (pVec.size != vec.size) continue
                val cos = OnDeviceEmbeddingManager.cosine(vec, pVec)
                if (cos > maxCos) {
                    maxCos = cos
                    bestMatch = prev
                }
            }
            if (maxCos >= threshold && bestMatch != null) {
                return@withContext DedupVerdict(
                    isDuplicate = true,
                    maxCosine = maxCos,
                    matchedRecordId = bestMatch.id,
                    matchedTitle = bestMatch.title,
                    reason = String.format(
                        java.util.Locale.US,
                        "Kosinüs %.3f ≥ %.2f ('%s' ile mükerrer)",
                        maxCos,
                        threshold,
                        bestMatch.title.take(60),
                    ),
                )
            }
        }

        // Çevrimdışı / model indirilmemiş durumda deterministik sözlüksel tekilleştirme yedeği
        val candTokens = HybridTokenizer.tokens(combined).toSet()
        if (candTokens.isNotEmpty()) {
            for (prev in existingProposals) {
                if (prev.title.equals(cleanTitle, ignoreCase = true) && prev.summary.equals(cleanSummary, ignoreCase = true)) {
                    return@withContext DedupVerdict(
                        isDuplicate = true,
                        maxCosine = 1.0,
                        matchedRecordId = prev.id,
                        matchedTitle = prev.title,
                        reason = "Başlık ve özet birebir aynı",
                    )
                }
                val prevTokens = HybridTokenizer.tokens("${prev.title}\n${prev.summary}").toSet()
                val union = candTokens.union(prevTokens).size
                val jaccard = if (union == 0) 0.0 else candTokens.intersect(prevTokens).size.toDouble() / union.toDouble()
                if (jaccard >= LEXICAL_DEDUP_THRESHOLD && vec == null) {
                    return@withContext DedupVerdict(
                        isDuplicate = true,
                        maxCosine = jaccard,
                        matchedRecordId = prev.id,
                        matchedTitle = prev.title,
                        reason = String.format(java.util.Locale.US, "Sözlüksel benzerlik %.3f ≥ %.2f", jaccard, LEXICAL_DEDUP_THRESHOLD),
                    )
                }
            }
        }

        DedupVerdict(
            isDuplicate = false,
            maxCosine = maxCos,
            matchedRecordId = bestMatch?.id,
            matchedTitle = bestMatch?.title,
            reason = String.format(java.util.Locale.US, "Benzersiz öneri (en yakın=%.3f < %.2f)", maxCos, threshold),
        )
    }

    /**
     * Benzerlik `< 0.90` ise öneriyi kaydeder (`true`); aksi halde eler ve sayacı artırır (`false`).
     */
    suspend fun recordUniqueProposal(
        repoKey: String,
        kind: RecordKind,
        id: String,
        title: String,
        summary: String,
        relatedFiles: List<String> = emptyList(),
        sourceTag: String = "",
        threshold: Double = DEDUP_COSINE_THRESHOLD,
    ): Pair<Boolean, DedupVerdict> = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim().take(140)
        val cleanSummary = summary.trim().take(800)
        val vec = embedTextInternal("$cleanTitle\n$cleanSummary", OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT, cleanTitle)
        val verdict = checkDuplicateProposal(
            repoKey = repoKey,
            title = cleanTitle,
            summary = cleanSummary,
            threshold = threshold,
            candidateVector = vec,
        )
        if (verdict.isDuplicate) {
            synchronized(lock) {
                load()
                deduplicatedCount++
                save()
            }
            return@withContext false to verdict
        }

        val sig = currentSignature()
        val recordId = id.ifBlank { "prop-${UUID.randomUUID().toString().take(8)}" }
        val record = ArchiveRecord(
            id = recordId,
            repoKey = HybridMemoryStore.normRepo(repoKey),
            kind = kind,
            title = cleanTitle,
            summary = cleanSummary,
            relatedFiles = relatedFiles.map { HybridMemoryStore.normPath(it) }.filter { it.isNotBlank() }.distinct(),
            sourceTag = sourceTag,
            vector = vec,
        )
        synchronized(lock) {
            load()
            resetIncompatibleVectorsLocked(sig, forceSave = false)
            records[record.id] = record
            enforceCapLocked()
            save()
        }
        true to verdict
    }

    /** Sabah/Akşam Brifingi ve Evrim V1/V2/V3 adaylarını `>= 0.90` kosinüs eşiğiyle tekilleştirir. */
    suspend fun deduplicateEvidenceCards(
        repoKey: String,
        cards: List<ProactiveBriefingEngine.EvolutionEvidenceCard>,
        threshold: Double = DEDUP_COSINE_THRESHOLD,
    ): List<ProactiveBriefingEngine.EvolutionEvidenceCard> = withContext(Dispatchers.IO) {
        if (cards.size <= 1) return@withContext cards
        val kept = ArrayList<ProactiveBriefingEngine.EvolutionEvidenceCard>(cards.size)
        val keptVectors = ArrayList<FloatArray?>()
        var dropped = 0
        for (card in cards) {
            val text = "${card.title}\n${card.diffSummary}\n${card.summaryLine}"
            val vec = embedTextInternal(text, OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT, card.title)
            var isDup = false
            for (i in kept.indices) {
                val prevCard = kept[i]
                val prevVec = keptVectors[i]
                if (vec != null && prevVec != null && vec.size == prevVec.size) {
                    if (OnDeviceEmbeddingManager.cosine(vec, prevVec) >= threshold) {
                        isDup = true
                        break
                    }
                } else if (prevCard.title.equals(card.title, ignoreCase = true) && prevCard.diffSummary == card.diffSummary) {
                    isDup = true
                    break
                }
            }
            if (isDup) {
                dropped++
            } else {
                kept += card.copy(indexNumber = kept.size + 1)
                keptVectors += vec
            }
        }
        if (dropped > 0) {
            synchronized(lock) {
                load()
                deduplicatedCount += dropped
                save()
            }
        }
        kept
    }

    suspend fun archiveArchitecturalDecision(
        repoKey: String,
        title: String,
        summary: String,
        relatedFiles: List<String> = emptyList(),
        id: String = "",
    ): ArchiveRecord = upsertArchive(
        repoKey = repoKey,
        kind = RecordKind.ARCHITECTURAL_DECISION,
        id = id.ifBlank { "arch-${UUID.randomUUID().toString().take(8)}" },
        title = title,
        summary = summary,
        relatedFiles = relatedFiles,
        sourceTag = "architecture",
    )

    suspend fun archivePrSummary(
        repoKey: String,
        title: String,
        branch: String,
        summary: String,
        relatedFiles: List<String> = emptyList(),
        id: String = "",
    ): ArchiveRecord = upsertArchive(
        repoKey = repoKey,
        kind = RecordKind.PR_SUMMARY,
        id = id.ifBlank { "pr-${UUID.randomUUID().toString().take(8)}" },
        title = if (branch.isNotBlank()) "$title ($branch)" else title,
        summary = summary,
        relatedFiles = relatedFiles,
        sourceTag = branch.ifBlank { "pr" },
    )

    suspend fun archiveAutoRecoveryReport(
        repoKey: String,
        report: String,
        relatedFiles: List<String> = emptyList(),
        id: String = "",
    ): ArchiveRecord? {
        val clean = report.trim()
        if (clean.isBlank() || clean.startsWith("Otomatik kurtarma gerekmedi")) return null
        val firstMeaningfulLine = clean.lines()
            .firstOrNull { it.isNotBlank() && !it.startsWith("🧾") }
            ?.take(120) ?: "Otonom Kurtarma Raporu"
        return upsertArchive(
            repoKey = repoKey,
            kind = RecordKind.AUTO_RECOVERY_REPORT,
            id = id.ifBlank { "rec-${UUID.randomUUID().toString().take(8)}" },
            title = firstMeaningfulLine,
            summary = clean.take(1_200),
            relatedFiles = relatedFiles,
            sourceTag = "AutoRecoveryLedger",
        )
    }

    private suspend fun upsertArchive(
        repoKey: String,
        kind: RecordKind,
        id: String,
        title: String,
        summary: String,
        relatedFiles: List<String>,
        sourceTag: String,
    ): ArchiveRecord = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim().take(140)
        val cleanSummary = summary.trim().take(1_200)
        val combined = "$cleanTitle\n$cleanSummary\n${relatedFiles.joinToString(" ")}"
        val vec = embedTextInternal(combined, OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT, cleanTitle)
        val sig = currentSignature()
        val item = ArchiveRecord(
            id = id,
            repoKey = HybridMemoryStore.normRepo(repoKey),
            kind = kind,
            title = cleanTitle,
            summary = cleanSummary,
            relatedFiles = relatedFiles.map { HybridMemoryStore.normPath(it) }.filter { it.isNotBlank() }.distinct(),
            sourceTag = sourceTag,
            vector = vec,
        )
        synchronized(lock) {
            load()
            resetIncompatibleVectorsLocked(sig, forceSave = false)
            records[item.id] = item
            enforceCapLocked()
            save()
        }
        item
    }

    /** İnternet yokken bile yerel arşivdeki kararları, PR'ları ve AutoRecovery raporlarını anlamsal olarak arar. */
    suspend fun searchOffline(
        query: String,
        repoKey: String? = null,
        kinds: Set<RecordKind> = RecordKind.entries.toSet(),
        topK: Int = 6,
    ): List<ArchiveHit> = withContext(Dispatchers.IO) {
        val normRepo = repoKey?.let { HybridMemoryStore.normRepo(it) }.orEmpty()
        val sig = currentSignature()
        val scope = synchronized(lock) {
            load()
            resetIncompatibleVectorsLocked(sig, forceSave = true)
            records.values.filter { r ->
                r.kind in kinds && (normRepo.isBlank() || r.repoKey.isBlank() || r.repoKey == normRepo)
            }.toList()
        }
        if (scope.isEmpty()) return@withContext emptyList()

        val queryVec = if (query.isNotBlank()) {
            embedTextInternal(query, OnnxEmbeddingEngine.EmbeddingRole.QUERY, null)
        } else null

        val cosById = LinkedHashMap<String, Double>()
        if (queryVec != null && queryVec.isNotEmpty()) {
            for (r in scope) {
                val rv = r.vector ?: continue
                if (rv.size != queryVec.size) continue
                val cos = OnDeviceEmbeddingManager.cosine(queryVec, rv)
                if (cos > 0.0) cosById[r.id] = cos
            }
        }
        val vecRank = cosById.entries.sortedByDescending { it.value }.map { it.key }

        val qTokens = HybridTokenizer.tokens(query)
        val bm25Rank = if (qTokens.isEmpty()) emptyList() else {
            val scorer = Bm25Scorer(scope.map { HybridTokenizer.tokens(it.searchableText()) })
            val scores = scorer.scores(qTokens)
            scope.indices
                .filter { scores[it] > 0.0 }
                .sortedByDescending { scores[it] }
                .map { scope[it].id }
        }

        val rankings = listOf(vecRank, bm25Rank).filter { it.isNotEmpty() }
        val fused = if (rankings.isEmpty()) {
            scope.sortedByDescending { it.createdAt }
                .mapIndexed { idx, r -> r.id to 1.0 / (HybridMemorySearch.RRF_K + idx + 1) }
                .toMap()
        } else {
            HybridMemorySearch.rrf(rankings, k = HybridMemorySearch.RRF_K)
        }

        val byId = scope.associateBy { it.id }
        fused.entries
            .sortedByDescending { it.value }
            .take(topK.coerceIn(1, 20))
            .mapNotNull { (id, score) ->
                val rec = byId[id] ?: return@mapNotNull null
                val signals = buildList {
                    if (id in vecRank) add("embeddinggemma2")
                    if (id in bm25Rank) add("bm25")
                }
                ArchiveHit(
                    record = rec,
                    score = score,
                    cosineScore = cosById[id],
                    signals = signals,
                )
            }
    }

    fun stats(): HubStats = synchronized(lock) {
        load()
        val list = records.values
        HubStats(
            totalRecords = list.size,
            proposalCount = list.count { it.kind in PROPOSAL_KINDS },
            decisionCount = list.count { it.kind == RecordKind.ARCHITECTURAL_DECISION },
            prCount = list.count { it.kind == RecordKind.PR_SUMMARY },
            recoveryCount = list.count { it.kind == RecordKind.AUTO_RECOVERY_REPORT },
            deduplicatedCount = deduplicatedCount,
            signature = currentSignature(),
        )
    }

    private suspend fun embedTextInternal(
        text: String,
        role: OnnxEmbeddingEngine.EmbeddingRole,
        title: String?,
    ): FloatArray? {
        val overrideFn = embedderOverride
        if (overrideFn != null) {
            return runCatching { overrideFn(text, role, title) }.getOrNull()
        }
        return runCatching {
            embeddingManager?.embedText(text, role, documentTitle = title)?.vector
        }.getOrNull()
    }

    private fun enforceCapLocked() {
        if (records.size <= MAX_RECORDS) return
        val oldest = records.values.sortedBy { it.createdAt }.take(records.size - MAX_RECORDS)
        oldest.forEach { records.remove(it.id) }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = storeFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        storedModelId = root.optString("modelId", "")
        storedDim = root.optInt("dim", 0)
        deduplicatedCount = root.optInt("deduplicatedCount", 0)
        val arr = root.optJSONArray("records") ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rec = ArchiveRecord.fromJson(o) ?: continue
            records[rec.id] = rec
        }
    }

    private fun save() {
        val f = storeFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            records.values.forEach { arr.put(it.toJson()) }
            val body = JSONObject()
                .put("v", 1)
                .put("modelId", storedModelId)
                .put("dim", storedDim)
                .put("deduplicatedCount", deduplicatedCount)
                .put("records", arr)
                .toString()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEDUP_COSINE_THRESHOLD = 0.90
        private const val LEXICAL_DEDUP_THRESHOLD = 0.92
        const val MAX_RECORDS = 500
        const val DEFAULT_FILE_NAME = "semantic_memory_hub.json"

        val PROPOSAL_KINDS = setOf(
            RecordKind.EVOLUTION_PROPOSAL,
            RecordKind.RESEARCH_PROPOSAL,
        )

        fun defaultFile(filesDir: File): File = File(File(filesDir, "memory"), DEFAULT_FILE_NAME)

        internal fun packVector(v: FloatArray): String {
            val b = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            v.forEach { b.putFloat(it) }
            return Base64.getEncoder().encodeToString(b.array())
        }

        internal fun unpackVector(s: String): FloatArray? = runCatching {
            val b = ByteBuffer.wrap(Base64.getDecoder().decode(s)).order(ByteOrder.LITTLE_ENDIAN)
            FloatArray(b.remaining() / 4) { b.float }
        }.getOrNull()
    }
}
