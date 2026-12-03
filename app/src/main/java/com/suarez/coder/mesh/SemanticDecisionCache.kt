package com.suarez.coder.mesh

import com.suarez.coder.memory.Bm25Scorer
import com.suarez.coder.memory.HybridTokenizer
import com.suarez.coder.memory.MultimodalSemanticMemory
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.memory.OnnxEmbeddingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.sqrt

/**
 * 0-Token Anlamsal Karar Önbelleği (`SemanticDecisionCache`).
 *
 * `OnDeviceEmbeddingManager` (`EmbeddingGemma 2` 256-dim NPU) üzerine kurulu hafif k-NN katmanı:
 * yeni bir görev, derleme hatası veya araç yönlendirme isteği geldiğinde geçmiş başarılı
 * `DeterministicTrajectoryRecorder` izleriyle kosinüs benzerliği hesaplar (`threshold >= 0.88`,
 * NPU `< 20 ms`, `$0` maliyet).
 *
 * Model yoksa temiz BM25 / token kosinüs yedeği devreye girer. Tüm disk/vektör/NPU IO'su
 * `Dispatchers.IO` üzerinde çalışır.
 */
class SemanticDecisionCache(
    private val storeFile: File?,
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
    val similarityThreshold: Double = DEFAULT_SIMILARITY_THRESHOLD,
    private val kNeighbors: Int = DEFAULT_K,
) {
    enum class RequestKind { TASK, COMPILE_ERROR, TOOL_ROUTING }

    data class DecisionTrace(
        val id: String,
        val repo: String,
        val kind: RequestKind,
        val queryText: String,
        val targetFiles: List<String> = emptyList(),
        val skills: List<String> = emptyList(),
        val failedHypotheses: List<String> = emptyList(),
        val recommendedLane: ConfidenceGatedRouter.Lane = ConfidenceGatedRouter.Lane.FAST_CHEAP,
        val riskScore: Int = 20,
        val vector: FloatArray? = null,
        val firstPassGreen: Boolean = true,
        val costUsd: Double = 0.0,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        fun searchableText(): String = buildString {
            append(queryText)
            if (targetFiles.isNotEmpty()) append(' ').append(targetFiles.joinToString(" "))
            if (skills.isNotEmpty()) append(' ').append(skills.joinToString(" "))
        }

        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("repo", repo)
            .put("kind", kind.name)
            .put("queryText", queryText)
            .put("targetFiles", JSONArray(targetFiles))
            .put("skills", JSONArray(skills))
            .put("failedHypotheses", JSONArray(failedHypotheses))
            .put("recommendedLane", recommendedLane.name)
            .put("riskScore", riskScore)
            .put("vec", vector?.let(MultimodalSemanticMemory::packVector) ?: JSONObject.NULL)
            .put("firstPassGreen", firstPassGreen)
            .put("costUsd", costUsd)
            .put("createdAt", createdAt)

        companion object {
            fun fromJson(o: JSONObject): DecisionTrace? {
                val id = o.optString("id").trim()
                val query = o.optString("queryText").trim()
                if (id.isBlank() || query.isBlank()) return null
                fun strList(k: String): List<String> {
                    val a = o.optJSONArray(k) ?: return emptyList()
                    return (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
                }
                val kind = runCatching { RequestKind.valueOf(o.optString("kind")) }.getOrDefault(RequestKind.TASK)
                val lane = runCatching { ConfidenceGatedRouter.Lane.valueOf(o.optString("recommendedLane")) }
                    .getOrDefault(ConfidenceGatedRouter.Lane.FAST_CHEAP)
                val vecRaw = o.optString("vec", "").takeIf { it.isNotBlank() && it != "null" }
                return DecisionTrace(
                    id = id,
                    repo = o.optString("repo"),
                    kind = kind,
                    queryText = query,
                    targetFiles = strList("targetFiles"),
                    skills = strList("skills"),
                    failedHypotheses = strList("failedHypotheses"),
                    recommendedLane = lane,
                    riskScore = o.optInt("riskScore", 20),
                    vector = vecRaw?.let(MultimodalSemanticMemory::unpackVector),
                    firstPassGreen = o.optBoolean("firstPassGreen", true),
                    costUsd = o.optDouble("costUsd", 0.0),
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }
    }

    data class CacheHit(
        val similarity: Double,
        val latencyMs: Long,
        val backendUsed: String,
        val targetFiles: List<String>,
        val recommendedSkills: List<String>,
        val failedHypotheses: List<String>,
        val recommendedMinLane: ConfidenceGatedRouter.Lane,
        val matchedTraceIds: List<String>,
    )

    data class CacheStats(
        val totalLookups: Int = 0,
        val cacheHits: Int = 0,
        val totalLatencyMs: Long = 0L,
        val indexedEntries: Int = 0,
        val savedTokensEstimate: Long = 0L,
    ) {
        val hitRatePercent: Int
            get() = if (totalLookups <= 0) 0 else ((cacheHits.toDouble() / totalLookups) * 100.0).toInt().coerceIn(0, 100)

        val avgLatencyMs: Long
            get() = if (totalLookups <= 0) 0L else totalLatencyMs / totalLookups
    }

    private val lock = Any()
    private val traces = LinkedHashMap<String, DecisionTrace>()
    private var loaded = false
    private var totalLookups = 0
    private var cacheHits = 0
    private var totalLatencyMs = 0L
    private var savedTokensEstimate = 0L

    /**
     * Başarılı bir görev/yönlendirme izini 256-dim NPU vektörüyle önbelleğe kaydeder (`Dispatchers.IO`).
     */
    suspend fun recordDecision(
        id: String,
        repo: String,
        kind: RequestKind,
        queryText: String,
        targetFiles: List<String>,
        skills: List<String> = emptyList(),
        failedHypotheses: List<String> = emptyList(),
        recommendedLane: ConfidenceGatedRouter.Lane = ConfidenceGatedRouter.Lane.FAST_CHEAP,
        riskScore: Int = 20,
        firstPassGreen: Boolean = true,
        costUsd: Double = 0.0,
    ): DecisionTrace = withContext(Dispatchers.IO) {
        val cleanQuery = queryText.trim().take(600)
        val emb = runCatching {
            embeddingManager?.embedText(cleanQuery, com.suarez.coder.memory.EmbeddingRole.DOCUMENT)?.vector
        }.getOrNull()
        val trace = DecisionTrace(
            id = id.ifBlank { "sdc-${System.nanoTime()}" },
            repo = repo.trim(),
            kind = kind,
            queryText = cleanQuery,
            targetFiles = targetFiles.map { it.trim().removePrefix("./") }.filter { it.isNotBlank() }.distinct().take(8),
            skills = skills.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(6),
            failedHypotheses = failedHypotheses.map { it.trim().take(180) }.filter { it.isNotBlank() }.distinct().take(10),
            recommendedLane = recommendedLane,
            riskScore = riskScore.coerceIn(0, 100),
            vector = emb,
            firstPassGreen = firstPassGreen,
            costUsd = costUsd.coerceAtLeast(0.0),
        )
        synchronized(lock) {
            load()
            traces[trace.id] = trace
            enforceCap()
            save()
        }
        trace
    }

    /**
     * `DeterministicTrajectoryRecorder` içindeki geçmiş başarılı izleri önbelleğe senkronize eder.
     */
    suspend fun syncFromTrajectories(recorder: DeterministicTrajectoryRecorder?): Int = withContext(Dispatchers.IO) {
        val entries = recorder?.readAllBlocking().orEmpty()
        var added = 0
        for (e in entries) {
            if (!e.firstPassGreen) continue
            val query = e.goalSummary.ifBlank { e.errorSignature }
            if (query.isBlank()) continue
            val already = synchronized(lock) { load(); e.taskId in traces }
            if (already) continue
            val lane = when {
                e.riskScore > ConfidenceGatedRouter.activeThresholds.microConsultMax -> ConfidenceGatedRouter.Lane.LOCKED_ARCHITECT_FULL
                e.microConsultUsed || e.riskScore > ConfidenceGatedRouter.activeThresholds.fastCheapMax -> ConfidenceGatedRouter.Lane.MICRO_CONSULT
                else -> ConfidenceGatedRouter.Lane.FAST_CHEAP
            }
            val kind = if (e.errorSignature.isNotBlank() && e.goalSummary.isBlank()) RequestKind.COMPILE_ERROR else RequestKind.TASK
            recordDecision(
                id = e.taskId,
                repo = e.repo,
                kind = kind,
                queryText = query,
                targetFiles = e.targetFiles,
                skills = e.skillsUsed,
                failedHypotheses = e.failedHypotheses,
                recommendedLane = lane,
                riskScore = e.riskScore,
                firstPassGreen = e.firstPassGreen,
                costUsd = e.costUsd,
            )
            added++
        }
        added
    }

    /**
     * Yeni gelen görev, derleme hatası veya araç yönlendirme isteği için `0` LLM token harcayarak
     * k-NN kosinüs benzerliğiyle (`>= threshold`) kanıtlı önbilgi arar.
     */
    suspend fun lookup(
        queryText: String,
        repo: String = "",
        kind: RequestKind? = null,
    ): CacheHit? = withContext(Dispatchers.IO) {
        val startedNs = System.nanoTime()
        val clean = queryText.trim()
        if (clean.isEmpty()) return@withContext null

        val pool = synchronized(lock) {
            load()
            traces.values.filter { t ->
                t.firstPassGreen &&
                    (repo.isBlank() || t.repo.isBlank() || t.repo.equals(repo, ignoreCase = true)) &&
                    (kind == null || t.kind == kind)
            }
        }
        if (pool.isEmpty()) {
            recordStats(hit = false, elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L))
            return@withContext null
        }

        val embRes = runCatching {
            embeddingManager?.embedText(clean, com.suarez.coder.memory.EmbeddingRole.QUERY)
        }.getOrNull()
        val scored: List<Pair<DecisionTrace, Double>>
        val backendUsed: String

        if (embRes != null && pool.any { it.vector != null }) {
            backendUsed = embRes.accelerator.shortLabel
            scored = pool.mapNotNull { trace ->
                val vec = trace.vector ?: return@mapNotNull null
                val sim = OnDeviceEmbeddingManager.cosine(embRes.vector, vec)
                if (sim >= similarityThreshold) trace to sim else null
            }.sortedByDescending { it.second }.take(kNeighbors)
        } else {
            // Temiz BM25 + token kosinüs yedeği (model yoksa $0 yerel eşleştirme)
            backendUsed = "BM25_FALLBACK"
            val qTokens = HybridTokenizer.tokens(clean)
            if (qTokens.isEmpty()) {
                recordStats(hit = false, elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L))
                return@withContext null
            }
            val queryDocs = pool.map { HybridTokenizer.tokens(it.queryText) }
            val docs = pool.map { HybridTokenizer.tokens(it.searchableText()) }
            val bm25 = Bm25Scorer(docs).scores(qTokens)
            scored = pool.indices.mapNotNull { idx ->
                val queryCos = tokenCosine(qTokens, queryDocs[idx])
                val docCos = tokenCosine(qTokens, docs[idx])
                val baseCos = maxOf(queryCos, docCos)
                val combined = maxOf(baseCos, if (bm25[idx] > 0.0) (baseCos * 0.85 + 0.15).coerceAtMost(1.0) else 0.0)
                if (combined >= similarityThreshold) pool[idx] to combined else null
            }.sortedByDescending { it.second }.take(kNeighbors)
        }

        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        if (scored.isEmpty()) {
            recordStats(hit = false, elapsedMs = elapsedMs)
            return@withContext null
        }

        // k-NN oylaması: en yüksek ağırlıklı hedef dosyalar, SKILL.md listesi, kara liste, min efor şeridi
        val fileScores = LinkedHashMap<String, Double>()
        val skillScores = LinkedHashMap<String, Double>()
        val blacklist = LinkedHashSet<String>()
        var strongestLane = ConfidenceGatedRouter.Lane.FAST_CHEAP

        for ((trace, sim) in scored) {
            trace.targetFiles.forEach { f -> fileScores[f] = (fileScores[f] ?: 0.0) + sim }
            trace.skills.forEach { s -> skillScores[s] = (skillScores[s] ?: 0.0) + sim }
            blacklist.addAll(trace.failedHypotheses)
            if (trace.recommendedLane.ordinal > strongestLane.ordinal) {
                strongestLane = trace.recommendedLane
            }
        }

        val hit = CacheHit(
            similarity = scored.first().second,
            latencyMs = elapsedMs,
            backendUsed = backendUsed,
            targetFiles = fileScores.entries.sortedByDescending { it.value }.map { it.key }.take(6),
            recommendedSkills = skillScores.entries.sortedByDescending { it.value }.map { it.key }.take(4),
            failedHypotheses = blacklist.toList().take(10),
            recommendedMinLane = strongestLane,
            matchedTraceIds = scored.map { it.first.id },
        )
        recordStats(hit = true, elapsedMs = elapsedMs)
        hit
    }

    /**
     * LLM'e gitmeden önce Turn-0 `HandoffPacket` içine kanıtlı önbilgiyi enjekte eder:
     * (a) hedef dosyalar, (b) ilgili SKILL.md listesi, (c) failedHypotheses kara listesi,
     * (d) önerilen minimum efor seviyesi (`ConfidenceGatedRouter` ile entegre).
     */
    fun injectIntoHandoff(packet: HandoffPacket, hit: CacheHit): HandoffPacket {
        val existingPaths = packet.targetFiles.map { it.path }.toSet()
        val cachedRanges = hit.targetFiles.filter { it !in existingPaths }.map { TargetRange(it) }
        val mergedFiles = (cachedRanges + packet.targetFiles).distinctBy { it.path }.take(8)
        val mergedSkills = (packet.recommendedSkills + hit.recommendedSkills).distinct().take(6)
        var updated = packet.copy(
            targetFiles = mergedFiles,
            recommendedSkills = mergedSkills,
            recommendedEffortLane = hit.recommendedMinLane.name,
            cacheSimilarity = hit.similarity,
        )
        for (bad in hit.failedHypotheses) {
            updated = updated.withFailedHypothesis(bad)
        }
        return updated
    }

    fun stats(): CacheStats = synchronized(lock) {
        load()
        CacheStats(
            totalLookups = totalLookups,
            cacheHits = cacheHits,
            totalLatencyMs = totalLatencyMs,
            indexedEntries = traces.size,
            savedTokensEstimate = savedTokensEstimate,
        )
    }

    private fun recordStats(hit: Boolean, elapsedMs: Long) {
        synchronized(lock) {
            load()
            totalLookups++
            if (hit) {
                cacheHits++
                savedTokensEstimate += ESTIMATED_TOKENS_SAVED_PER_HIT
            }
            totalLatencyMs += elapsedMs.coerceAtLeast(0L)
            save()
        }
    }

    private fun tokenCosine(a: List<String>, b: List<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val tfA = a.groupingBy { it }.eachCount()
        val tfB = b.groupingBy { it }.eachCount()
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        tfA.forEach { (k, va) ->
            normA += va * va
            tfB[k]?.let { vb -> dot += va * vb }
        }
        tfB.values.forEach { vb -> normB += vb * vb }
        return if (normA <= 0.0 || normB <= 0.0) 0.0 else (dot / (sqrt(normA) * sqrt(normB))).coerceIn(0.0, 1.0)
    }

    private fun enforceCap() {
        if (traces.size <= MAX_TRACES) return
        val drop = traces.values.sortedBy { it.createdAt }.take(traces.size - MAX_TRACES)
        drop.forEach { traces.remove(it.id) }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = storeFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        totalLookups = obj.optInt("totalLookups", 0)
        cacheHits = obj.optInt("cacheHits", 0)
        totalLatencyMs = obj.optLong("totalLatencyMs", 0L)
        savedTokensEstimate = obj.optLong("savedTokensEstimate", 0L)
        val arr = obj.optJSONArray("traces") ?: return
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i)?.let { DecisionTrace.fromJson(it) } ?: continue
            traces[item.id] = item
        }
    }

    private fun save() {
        val f = storeFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            traces.values.forEach { arr.put(it.toJson()) }
            val body = JSONObject()
                .put("v", 1)
                .put("totalLookups", totalLookups)
                .put("cacheHits", cacheHits)
                .put("totalLatencyMs", totalLatencyMs)
                .put("savedTokensEstimate", savedTokensEstimate)
                .put("traces", arr)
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
        const val DEFAULT_SIMILARITY_THRESHOLD = 0.88
        const val DEFAULT_K = 3
        const val MAX_TRACES = 300
        const val ESTIMATED_TOKENS_SAVED_PER_HIT = 1_400L
        const val FILE_NAME = "semantic_decision_cache.json"

        fun defaultFile(filesDir: File): File = File(File(filesDir, "mesh"), FILE_NAME)
    }
}
