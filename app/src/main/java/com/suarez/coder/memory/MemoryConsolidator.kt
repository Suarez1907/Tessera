package com.suarez.coder.memory

import com.suarez.coder.evolution.PrivacyFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.math.sqrt

/**
 * 2. Gece Hafıza Konsolidasyonu ve Çapraz-Repo Transferi (`MemoryConsolidator`).
 *
 * `OngoingDotScheduler` gece döngüsüne bağlanan **Uyku Konsolidasyonu** adımı (`Dispatchers.IO`):
 * - `MultimodalSemanticMemory` içindeki tüm ders (`LESSON`) ve playbook (`PLAYBOOK`) vektörlerini
 *   `EmbeddingGemma 2` kosinüs kümelemesiyle (`similarity >= 0.85`) gruplar (model/vektör yoksa
 *   temiz BM25/token yedeği devreye girer).
 * - Aynı konudaki `3+` tekrarlı dersi tek bir net, yüksek-güvenli soyut prensibe sıkıştırır;
 *   eskilerini silmek yerine `superseded = true` olarak işaretler (versiyonlu hafıza, sıfır şişme).
 * - Her prensibi `REPO_LOCAL` veya `UNIVERSAL` (tüm Android/Kotlin/Python/Godot projelerinde geçerli)
 *   olarak etiketler; `UNIVERSAL` prensipler diğer repolardaki Turn-0 bağlamına otomatik aktarılır.
 */
class MemoryConsolidator(
    private val statsFile: File? = null,
    private val similarityThreshold: Double = DEFAULT_SIMILARITY_THRESHOLD,
    private val minClusterSize: Int = DEFAULT_MIN_CLUSTER_SIZE,
) {
    data class ConsolidatedPrinciple(
        val id: String,
        val repoKey: String,
        val scope: MultimodalSemanticMemory.MemoryScope,
        val title: String,
        val summary: String,
        val sourceIds: List<String>,
        val confidence: Double,
        val techTags: List<String>,
    )

    data class ConsolidationReport(
        val clustersFound: Int,
        val supersededCount: Int,
        val principlesCreated: List<ConsolidatedPrinciple>,
        val universalCount: Int,
        val repoLocalCount: Int,
        val activePrincipleCount: Int,
        val totalSupersededInMemory: Int,
        val usedVectorClustering: Boolean,
    )

    data class ConsolidationStats(
        val activePrinciples: Int = 0,
        val supersededItems: Int = 0,
        val universalPrinciples: Int = 0,
        val repoLocalPrinciples: Int = 0,
        val lastConsolidatedAt: Long = 0L,
    )

    suspend fun consolidateSleepCycle(
        memory: MultimodalSemanticMemory,
        hybridStore: HybridMemoryStore? = null,
        embeddingManager: OnDeviceEmbeddingManager? = null,
    ): ConsolidationReport = withContext(Dispatchers.IO) {
        val candidates = memory.allItems(repoKey = null, includeSuperseded = false, includeUniversal = true)
            .filter {
                it.modality == MultimodalSemanticMemory.Modality.LESSON ||
                    it.modality == MultimodalSemanticMemory.Modality.PLAYBOOK
            }

        if (candidates.size < minClusterSize) {
            val allWithSuperseded = memory.allItems(repoKey = null, includeSuperseded = true, includeUniversal = true)
            val stats = computeStats(allWithSuperseded)
            saveStats(stats)
            return@withContext ConsolidationReport(
                clustersFound = 0,
                supersededCount = 0,
                principlesCreated = emptyList(),
                universalCount = stats.universalPrinciples,
                repoLocalCount = stats.repoLocalPrinciples,
                activePrincipleCount = stats.activePrinciples,
                totalSupersededInMemory = stats.supersededItems,
                usedVectorClustering = false,
            )
        }

        // Eksik vektörleri yerel EmbeddingGemma 2 varsa tamamla (0 API maliyeti)
        var usedVector = false
        val vectorMap = HashMap<String, FloatArray>(candidates.size)
        for (item in candidates) {
            val existing = item.vector
            if (existing != null) {
                vectorMap[item.id] = existing
                usedVector = true
            } else if (embeddingManager != null) {
                val emb = runCatching {
                    embeddingManager.embedText(
                        item.searchableText(),
                        EmbeddingRole.DOCUMENT,
                    )?.vector
                }.getOrNull()
                if (emb != null) {
                    vectorMap[item.id] = emb
                    usedVector = true
                }
            }
        }

        val clusters = buildClusters(candidates, vectorMap)
        val created = ArrayList<ConsolidatedPrinciple>()
        var newlySuperseded = 0

        for (cluster in clusters) {
            if (cluster.size < minClusterSize) continue
            val principle = synthesizePrinciple(cluster)
            val repVector = averageNormalizedVector(cluster.mapNotNull { vectorMap[it.id] })
            val newItem = MultimodalSemanticMemory.VectorItem(
                id = principle.id,
                repoKey = principle.repoKey,
                modality = MultimodalSemanticMemory.Modality.LESSON,
                title = principle.title,
                summary = principle.summary,
                relatedFiles = cluster.flatMap { it.relatedFiles }.distinct().take(6),
                tags = (listOf("consolidated", principle.scope.name.lowercase()) + principle.techTags).distinct(),
                vector = repVector,
                superseded = false,
                supersededById = null,
                scope = principle.scope,
                confidence = principle.confidence,
                principleSourceCount = cluster.sumOf { it.principleSourceCount },
            )
            memory.consolidateCluster(newItem, principle.sourceIds)
            hybridStore?.let { hs ->
                runCatching {
                    hs.upsertWithSupersede(
                        MemoryEntry(
                            id = principle.id,
                            repoKey = principle.repoKey,
                            kind = MemoryKind.BUG_TRAP_ROOT_CAUSE,
                            title = principle.title,
                            summary = principle.summary,
                            relatedFiles = newItem.relatedFiles,
                            tags = newItem.tags,
                            confidence = principle.confidence,
                        ),
                    )
                }
            }
            created += principle
            newlySuperseded += principle.sourceIds.size
        }

        val allAfter = memory.allItems(repoKey = null, includeSuperseded = true, includeUniversal = true)
        val stats = computeStats(allAfter).copy(lastConsolidatedAt = System.currentTimeMillis())
        saveStats(stats)

        ConsolidationReport(
            clustersFound = created.size,
            supersededCount = newlySuperseded,
            principlesCreated = created,
            universalCount = stats.universalPrinciples,
            repoLocalCount = stats.repoLocalPrinciples,
            activePrincipleCount = stats.activePrinciples,
            totalSupersededInMemory = stats.supersededItems,
            usedVectorClustering = usedVector,
        )
    }

    fun stats(memory: MultimodalSemanticMemory? = null): ConsolidationStats {
        if (memory != null) {
            val all = memory.allItems(repoKey = null, includeSuperseded = true, includeUniversal = true)
            val computed = computeStats(all)
            val persisted = loadStats()
            return computed.copy(lastConsolidatedAt = persisted.lastConsolidatedAt)
        }
        return loadStats()
    }

    private fun buildClusters(
        items: List<MultimodalSemanticMemory.VectorItem>,
        vectorMap: Map<String, FloatArray>,
    ): List<List<MultimodalSemanticMemory.VectorItem>> {
        val visited = HashSet<String>()
        val clusters = ArrayList<List<MultimodalSemanticMemory.VectorItem>>()
        val tokenMap = items.associate { it.id to HybridTokenizer.tokens(it.searchableText()) }

        for (seed in items) {
            if (seed.id in visited) continue
            val cluster = ArrayList<MultimodalSemanticMemory.VectorItem>()
            cluster += seed
            visited += seed.id

            for (other in items) {
                if (other.id in visited) continue
                val sim = similarity(seed, other, vectorMap, tokenMap)
                if (sim >= similarityThreshold) {
                    cluster += other
                    visited += other.id
                }
            }
            clusters += cluster
        }
        return clusters
    }

    private fun similarity(
        a: MultimodalSemanticMemory.VectorItem,
        b: MultimodalSemanticMemory.VectorItem,
        vectorMap: Map<String, FloatArray>,
        tokenMap: Map<String, List<String>>,
    ): Double {
        val va = vectorMap[a.id]
        val vb = vectorMap[b.id]
        if (va != null && vb != null) {
            return OnDeviceEmbeddingManager.cosine(va, vb)
        }
        // Temiz BM25 / token kosinüs yedeği
        val ta = tokenMap[a.id].orEmpty()
        val tb = tokenMap[b.id].orEmpty()
        return tokenCosine(ta, tb)
    }

    private fun synthesizePrinciple(cluster: List<MultimodalSemanticMemory.VectorItem>): ConsolidatedPrinciple {
        val repos = cluster.map { it.repoKey }.filter { it.isNotBlank() }.distinct()
        val best = cluster.maxByOrNull { it.confidence * 10.0 + it.summary.length.coerceAtMost(200) * 0.01 } ?: cluster.first()
        val combinedText = cluster.joinToString(" ") { "${it.title} ${it.summary}" }
        val techTags = detectTechTags(combinedText, cluster.flatMap { it.relatedFiles })
        val scope = classifyScope(cluster, repos, techTags)

        val rawSummary = buildString {
            append(best.summary.trim().removeSuffix("."))
            val extraClauses = cluster
                .filter { it.id != best.id }
                .map { it.summary.trim().take(120) }
                .distinct()
                .take(2)
            if (extraClauses.isNotEmpty() && !best.summary.equals(extraClauses.first(), ignoreCase = true)) {
                append(" | Sentez (${cluster.size} iz): ")
                append(extraClauses.joinToString("; "))
            }
        }.take(280)

        val safeSummary = if (scope == MultimodalSemanticMemory.MemoryScope.UNIVERSAL) {
            val priv = PrivacyFilter.apply(rawSummary, repos)
            if (priv.rejected || priv.text.isNullOrBlank()) {
                // Gizlilik filtresi repo özel adı yakalarsa REPO_LOCAL kalmalıydı; güvenli soyut başlığa düş
                "${techTags.firstOrNull() ?: "Genel"} prensip: ${best.title.take(160)}"
            } else {
                priv.text
            }
        } else rawSummary

        val avgConf = cluster.map { it.confidence }.average()
        val boostedConf = (avgConf + 0.14).coerceIn(0.85, 0.99)
        val totalSources = cluster.sumOf { it.principleSourceCount }
        val prefix = if (scope == MultimodalSemanticMemory.MemoryScope.UNIVERSAL) "Evrensel Prensip" else "Repo Prensibi"
        val cleanTitle = "$prefix (${totalSources}x): ${best.title.removePrefix("Evrensel Prensip").removePrefix("Repo Prensibi").trim().take(80)}"
        val repoKey = if (scope == MultimodalSemanticMemory.MemoryScope.UNIVERSAL && repos.size > 1) {
            "universal"
        } else {
            best.repoKey.ifBlank { "universal" }
        }

        return ConsolidatedPrinciple(
            id = "prin-${System.currentTimeMillis()}-${best.id.hashCode().toUInt()}",
            repoKey = repoKey,
            scope = scope,
            title = cleanTitle.take(120),
            summary = safeSummary,
            sourceIds = cluster.map { it.id },
            confidence = boostedConf,
            techTags = techTags,
        )
    }

    internal fun classifyScope(
        cluster: List<MultimodalSemanticMemory.VectorItem>,
        distinctRepos: List<String>,
        techTags: List<String>,
    ): MultimodalSemanticMemory.MemoryScope {
        val text = cluster.joinToString(" ") { "${it.title} ${it.summary} ${it.tags.joinToString(" ")}" }.lowercase()
        val hasRepoSpecificMarker = Regex("\\b(localhost|127\\.0\\.0\\.1|internal-api|secret|endpoint|staging)\\b").containsMatchIn(text) ||
            cluster.any { it.tags.contains("repo_local_only") }
        if (hasRepoSpecificMarker) return MultimodalSemanticMemory.MemoryScope.REPO_LOCAL
        if (distinctRepos.size >= 2) return MultimodalSemanticMemory.MemoryScope.UNIVERSAL
        if (techTags.any { it in UNIVERSAL_TECH_TAGS }) return MultimodalSemanticMemory.MemoryScope.UNIVERSAL
        return MultimodalSemanticMemory.MemoryScope.REPO_LOCAL
    }

    /**
     * Whole-word / extension matching: substring tests made "ci" match "decision", "r8" match any hash and
     * "git" match "digit", so nearly every lesson became UNIVERSAL and leaked into unrelated repositories.
     */
    private fun detectTechTags(text: String, files: List<String>): List<String> {
        val blob = (text + " " + files.joinToString(" ")).lowercase()
        fun word(vararg w: String) = w.any { Regex("(?<![a-z0-9])" + Regex.escape(it) + "(?![a-z0-9])").containsMatchIn(blob) }
        fun ext(vararg e: String) = e.any { Regex("\\." + Regex.escape(it) + "\\b").containsMatchIn(blob) }
        return buildList {
            if (word("kotlin", "compose", "coroutine", "coroutines") || ext("kt", "kts")) add("android-kotlin")
            if (word("gradle", "proguard", "r8", "android") || ext("gradle")) add("android-gradle")
            if (word("python", "pytest", "fastapi") || ext("py")) add("python")
            if (word("godot", "gdscript") || ext("gd", "tscn")) add("godot")
            if (word("git", "ci", "workflow", "workflows", "github actions") || ext("yml", "yaml")) add("ci-git")
        }.distinct()
    }

    private fun averageNormalizedVector(vectors: List<FloatArray>): FloatArray? {
        if (vectors.isEmpty()) return null
        val dim = vectors.first().size
        val sum = FloatArray(dim)
        for (v in vectors) {
            val n = minOf(dim, v.size)
            for (i in 0 until n) sum[i] += v[i]
        }
        return OnDeviceEmbeddingManager.normalizeMatryoshka(sum, dim)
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

    private fun computeStats(all: List<MultimodalSemanticMemory.VectorItem>): ConsolidationStats {
        val activePrinciples = all.filter {
            !it.superseded && (it.tags.contains("consolidated") || it.principleSourceCount >= minClusterSize)
        }
        val supersededItems = all.count { it.superseded }
        val universal = activePrinciples.count { it.scope == MultimodalSemanticMemory.MemoryScope.UNIVERSAL }
        val repoLocal = activePrinciples.count { it.scope == MultimodalSemanticMemory.MemoryScope.REPO_LOCAL }
        return ConsolidationStats(
            activePrinciples = activePrinciples.size,
            supersededItems = supersededItems,
            universalPrinciples = universal,
            repoLocalPrinciples = repoLocal,
        )
    }

    private fun loadStats(): ConsolidationStats {
        val f = statsFile ?: return ConsolidationStats()
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return ConsolidationStats()
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return ConsolidationStats()
        return ConsolidationStats(
            activePrinciples = o.optInt("activePrinciples", 0),
            supersededItems = o.optInt("supersededItems", 0),
            universalPrinciples = o.optInt("universalPrinciples", 0),
            repoLocalPrinciples = o.optInt("repoLocalPrinciples", 0),
            lastConsolidatedAt = o.optLong("lastConsolidatedAt", 0L),
        )
    }

    private fun saveStats(stats: ConsolidationStats) {
        val f = statsFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val body = JSONObject()
                .put("activePrinciples", stats.activePrinciples)
                .put("supersededItems", stats.supersededItems)
                .put("universalPrinciples", stats.universalPrinciples)
                .put("repoLocalPrinciples", stats.repoLocalPrinciples)
                .put("lastConsolidatedAt", stats.lastConsolidatedAt)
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
        const val DEFAULT_SIMILARITY_THRESHOLD = 0.85
        const val DEFAULT_MIN_CLUSTER_SIZE = 3
        const val STATS_FILE_NAME = "memory_consolidation_stats.json"
        private val UNIVERSAL_TECH_TAGS = setOf("android-kotlin", "android-gradle", "python", "godot", "ci-git")

        fun defaultStatsFile(filesDir: File): File = File(File(filesDir, "memory"), STATS_FILE_NAME)
    }
}
