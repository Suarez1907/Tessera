package com.suarez.coder.memory

import com.suarez.coder.context.RepoDependencyGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * Ortak 256-dim Matryoshka uzayında çapraz-modal (Metin + Kod + Ders + Playbook + Ekran Görüntüsü) semantik hafıza.
 *
 * Arama ve vektörleme önceliği:
 *  1. Cihaz-içi LiteRT EmbeddingGemma 2 (NPU -> GPU -> CPU, 0 API maliyeti, çevrimdışı)
 *  2. Sıcak VPS `EmbeddingGemma 2` (`/v1/memory/upsert` & `/v1/memory/search`, 244+ dosya indeksleme)
 *  3. Saf yerel BM25 + RRF yedeği (sıfır ağ, sıfır çökme)
 */
class MultimodalSemanticMemory(
    private val storeFile: File?,
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
    private val vpsBridge: VpsMemoryBridge? = null,
) {
    enum class Modality { TEXT, CODE, LESSON, PLAYBOOK, VISUAL_QA, IMAGE }
    enum class MemoryScope { REPO_LOCAL, UNIVERSAL }

    data class VectorItem(
        val id: String,
        val repoKey: String,
        val modality: Modality,
        val title: String,
        val summary: String,
        val relatedFiles: List<String> = emptyList(),
        val tags: List<String> = emptyList(),
        val vector: FloatArray? = null,
        val createdAt: Long = System.currentTimeMillis(),
        val superseded: Boolean = false,
        val supersededById: String? = null,
        val scope: MemoryScope = MemoryScope.REPO_LOCAL,
        val confidence: Double = 0.7,
        val principleSourceCount: Int = 1,
    ) {
        fun searchableText(): String = buildString {
            append(title).append(' ').append(summary)
            if (relatedFiles.isNotEmpty()) append(' ').append(relatedFiles.joinToString(" "))
            if (tags.isNotEmpty()) append(' ').append(tags.joinToString(" "))
        }

        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("repoKey", repoKey)
            .put("modality", modality.name)
            .put("title", title)
            .put("summary", summary)
            .put("relatedFiles", JSONArray(relatedFiles))
            .put("tags", JSONArray(tags))
            .put("vec", vector?.let(::packVector) ?: JSONObject.NULL)
            .put("createdAt", createdAt)
            .put("superseded", superseded)
            .put("supersededById", supersededById ?: JSONObject.NULL)
            .put("scope", scope.name)
            .put("confidence", confidence)
            .put("principleSourceCount", principleSourceCount)

        companion object {
            fun fromJson(o: JSONObject): VectorItem? {
                val id = o.optString("id").trim()
                if (id.isBlank()) return null
                val mod = runCatching { Modality.valueOf(o.optString("modality")) }.getOrDefault(Modality.TEXT)
                val relArr = o.optJSONArray("relatedFiles")
                val files = if (relArr == null) emptyList() else (0 until relArr.length()).mapNotNull {
                    relArr.optString(it).takeIf { s -> s.isNotBlank() }
                }
                val tagArr = o.optJSONArray("tags")
                val tags = if (tagArr == null) emptyList() else (0 until tagArr.length()).mapNotNull {
                    tagArr.optString(it).takeIf { s -> s.isNotBlank() }
                }
                val vecRaw = o.optString("vec", "").takeIf { it.isNotBlank() && it != "null" }
                val supBy = o.optString("supersededById", "").takeIf { it.isNotBlank() && it != "null" }
                val memScope = runCatching { MemoryScope.valueOf(o.optString("scope")) }.getOrDefault(MemoryScope.REPO_LOCAL)
                return VectorItem(
                    id = id,
                    repoKey = o.optString("repoKey"),
                    modality = mod,
                    title = o.optString("title"),
                    summary = o.optString("summary"),
                    relatedFiles = files,
                    tags = tags,
                    vector = vecRaw?.let(::unpackVector),
                    createdAt = o.optLong("createdAt", 0L),
                    superseded = o.optBoolean("superseded", false),
                    supersededById = supBy,
                    scope = memScope,
                    confidence = o.optDouble("confidence", 0.7).coerceIn(0.0, 1.0),
                    principleSourceCount = o.optInt("principleSourceCount", 1).coerceAtLeast(1),
                )
            }
        }
    }

    data class MultimodalHit(
        val item: VectorItem,
        val score: Double,
        val signals: List<String>,
    )

    data class CrossModalSearchResult(
        val hits: List<MultimodalHit>,
        val vectorScoresById: Map<String, Double>,
        val matchedFiles: List<String>,
        val backendUsed: String,
    )

    interface VpsMemoryBridge {
        suspend fun upsert(
            repoKey: String,
            id: String,
            kind: String,
            title: String,
            text: String,
            relatedFiles: List<String>,
            tags: List<String>,
            imageBytes: ByteArray? = null,
        ): Boolean

        suspend fun search(
            repoKey: String,
            queryText: String,
            imageBytes: ByteArray? = null,
            topK: Int = 5,
        ): List<VpsSearchMatch>
    }

    data class VpsSearchMatch(
        val id: String,
        val title: String,
        val summary: String,
        val score: Double,
        val relatedFiles: List<String> = emptyList(),
        val modality: String = "TEXT",
    )

    private val lock = Any()
    private val items = LinkedHashMap<String, VectorItem>()
    private var loaded = false
    private var storedModelId: String = ""
    private var storedDim: Int = 0

    fun vectorIndexStats(): Pair<Int, Int> = synchronized(lock) {
        load()
        val live = items.values.filter { !it.superseded }
        live.size to live.count { it.vector != null && it.vector.isNotEmpty() }
    }

    fun syncSignature(sig: OnDeviceEmbeddingManager.IndexSignature? = embeddingManager?.currentIndexSignature()): Boolean =
        synchronized(lock) {
            load()
            syncSignatureLocked(sig, forceSave = true)
        }

    private fun syncSignatureLocked(
        sig: OnDeviceEmbeddingManager.IndexSignature?,
        forceSave: Boolean,
    ): Boolean {
        if (sig == null) return false
        val targetDim = sig.dimension.coerceAtLeast(1)
        val sigChanged = sig.modelId != "none" && storedModelId.isNotBlank() &&
            (storedModelId != sig.modelId || (storedDim > 0 && storedDim != targetDim))
        val dimMismatch = items.values.any { it.vector != null && it.vector.isNotEmpty() && it.vector.size != targetDim }
        if (sig.modelId != "none") {
            storedModelId = sig.modelId
        }
        storedDim = targetDim
        if (!sigChanged && !dimMismatch) {
            if (forceSave) save()
            return false
        }
        for ((k, v) in items.entries.toList()) {
            if (v.vector != null) {
                items[k] = v.copy(vector = null)
            }
        }
        if (forceSave) save()
        return true
    }

    fun allItems(
        repoKey: String? = null,
        includeSuperseded: Boolean = false,
        includeUniversal: Boolean = false,
    ): List<VectorItem> = synchronized(lock) {
        load()
        val norm = repoKey?.let { HybridMemoryStore.normRepo(it) }
        items.values
            .filter { item ->
                if (!includeSuperseded && item.superseded) return@filter false
                if (norm.isNullOrBlank()) return@filter true
                HybridMemoryStore.normRepo(item.repoKey) == norm ||
                    (includeUniversal && item.scope == MemoryScope.UNIVERSAL)
            }
            .sortedByDescending { it.createdAt }
    }

    /**
     * Gece Uyku Konsolidasyonu desteği: kümelenmiş tekrarlı dersleri tek bir soyut prensiple değiştirir,
     * eski öğeleri silmek yerine `superseded = true` olarak işaretler (versiyonlu hafıza, sıfır şişme).
     */
    suspend fun consolidateCluster(
        consolidatedItem: VectorItem,
        supersededIds: Collection<String>,
    ): VectorItem = withContext(Dispatchers.IO) {
        val vec = consolidatedItem.vector ?: runCatching {
            embeddingManager?.embedText(
                "${consolidatedItem.title}\n${consolidatedItem.summary}",
                OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT,
            )?.vector
        }.getOrNull()
        val savedItem = consolidatedItem.copy(vector = vec, superseded = false, supersededById = null)
        synchronized(lock) {
            load()
            for (oldId in supersededIds) {
                val old = items[oldId] ?: continue
                if (old.id == savedItem.id) continue
                items[oldId] = old.copy(superseded = true, supersededById = savedItem.id)
            }
            items[savedItem.id] = savedItem
            enforceCap(HybridMemoryStore.normRepo(savedItem.repoKey))
            save()
        }
        savedItem
    }

    /**
     * Metin/kod/ders/playbook girdisini ortak 256-dim uzayda yerel olarak vektörler;
     * yerel model yoksa VPS'e yollar; ikisi de yoksa metni BM25 indeksi için saklar.
     */
    suspend fun upsertText(
        id: String,
        repoKey: String,
        modality: Modality,
        title: String,
        summary: String,
        relatedFiles: List<String> = emptyList(),
        tags: List<String> = emptyList(),
    ): VectorItem = withContext(Dispatchers.IO) {
        syncSignature()
        val normRepo = HybridMemoryStore.normRepo(repoKey)
        val combined = "$title\n$summary\n${relatedFiles.joinToString(" ")}"
        val docTitle = relatedFiles.firstOrNull() ?: title
        val localVec = runCatching {
            embeddingManager?.embedText(combined, OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT, documentTitle = docTitle)?.vector
        }.getOrNull()
        val item = VectorItem(
            id = id.ifBlank { "vec-${System.nanoTime()}" },
            repoKey = normRepo,
            modality = modality,
            title = title.trim().take(120),
            summary = summary.trim().take(600),
            relatedFiles = relatedFiles.map { HybridMemoryStore.normPath(it) }.filter { it.isNotBlank() }.distinct(),
            tags = tags.distinct(),
            vector = localVec,
        )
        synchronized(lock) {
            load()
            items[item.id] = item
            enforceCap(normRepo)
            save()
        }
        // VPS senkronu (isteğe bağlı, sessiz fallback)
        runCatching {
            vpsBridge?.upsert(
                repoKey = normRepo,
                id = item.id,
                kind = modality.name,
                title = item.title,
                text = combined,
                relatedFiles = item.relatedFiles,
                tags = item.tags,
                imageBytes = null,
            )
        }
        item
    }

    /**
     * Ekran görüntüsü / UI tasarımı / VisualQaGate karesini metin/kodla AYNI 256-dim uzayda saklar.
     * Vision modülü sonradan kapatılsa bile mevcut metin indeksine dokunulmaz.
     */
    suspend fun upsertVisual(
        id: String,
        repoKey: String,
        modality: Modality = Modality.VISUAL_QA,
        title: String,
        summary: String,
        imageBytes: ByteArray,
        relatedFiles: List<String> = emptyList(),
        tags: List<String> = emptyList(),
    ): VectorItem = withContext(Dispatchers.IO) {
        syncSignature()
        val normRepo = HybridMemoryStore.normRepo(repoKey)
        val imageVec = runCatching { embeddingManager?.embedImage(imageBytes)?.vector }.getOrNull()
        val textVec = if (imageVec == null) {
            val docTitle = relatedFiles.firstOrNull() ?: title
            runCatching {
                embeddingManager?.embedText("$title\n$summary", OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT, documentTitle = docTitle)?.vector
            }.getOrNull()
        } else null
        val dimTag = "${imageVec?.size ?: textVec?.size ?: embeddingManager?.targetDimension() ?: OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS}d"
        val item = VectorItem(
            id = id.ifBlank { "vis-${System.nanoTime()}" },
            repoKey = normRepo,
            modality = modality,
            title = title.trim().take(120),
            summary = summary.trim().take(600),
            relatedFiles = relatedFiles.map { HybridMemoryStore.normPath(it) }.filter { it.isNotBlank() }.distinct(),
            tags = (tags + listOf("visual", dimTag)).distinct(),
            vector = imageVec ?: textVec,
        )
        synchronized(lock) {
            load()
            items[item.id] = item
            enforceCap(normRepo)
            save()
        }
        runCatching {
            vpsBridge?.upsert(
                repoKey = normRepo,
                id = item.id,
                kind = modality.name,
                title = item.title,
                text = "$title\n$summary",
                relatedFiles = item.relatedFiles,
                tags = item.tags,
                imageBytes = imageBytes,
            )
        }
        item
    }

    /**
     * Çapraz-modal arama (0 API maliyeti):
     * Kullanıcı ekran görüntüsü attığında veya metin sorguladığında aynı 256-dim uzaydaki
     * ilgili Kotlin/Compose dosyalarını, geçmiş UI hatalarını ve tasarım kararlarını bulur.
     */
    suspend fun searchCrossModal(
        repoKey: String,
        queryText: String,
        queryImagesBytes: List<ByteArray> = emptyList(),
        memoryEntries: List<MemoryEntry> = emptyList(),
        graph: RepoDependencyGraph? = null,
        topK: Int = HybridMemorySearch.TOP_K,
    ): CrossModalSearchResult = withContext(Dispatchers.IO) {
        syncSignature()
        val normRepo = HybridMemoryStore.normRepo(repoKey)
        val localScope = allItems(normRepo, includeSuperseded = false, includeUniversal = true)
        val memoryAsItems = memoryEntries
            .filter { HybridMemoryStore.normRepo(it.repoKey) == normRepo && it.status == MemoryStatus.ACTIVE }
            .map { e ->
                VectorItem(
                    id = e.id,
                    repoKey = normRepo,
                    modality = when (e.kind) {
                        MemoryKind.BUG_TRAP_ROOT_CAUSE -> Modality.LESSON
                        MemoryKind.REPO_CONVENTION -> Modality.PLAYBOOK
                        else -> Modality.TEXT
                    },
                    title = e.title,
                    summary = e.summary,
                    relatedFiles = e.relatedFiles,
                    tags = e.tags,
                    vector = synchronized(lock) { load(); items[e.id]?.vector },
                    createdAt = e.createdAt,
                )
            }
        val combinedMap = LinkedHashMap<String, VectorItem>()
        memoryAsItems.forEach { combinedMap[it.id] = it }
        localScope.forEach { combinedMap[it.id] = it }
        val pool = combinedMap.values.toList()

        // 1. Yerel EmbeddingGemma 2 (metin ve/veya görsel sorgu vektörü)
        var backendUsed = "LOCAL_BM25"
        val queryVectors = ArrayList<FloatArray>()
        for (img in queryImagesBytes) {
            val emb = runCatching { embeddingManager?.embedImage(img) }.getOrNull()
            if (emb != null) {
                queryVectors += emb.vector
                backendUsed = "LOCAL_${emb.accelerator.shortLabel}"
            }
        }
        if (queryText.isNotBlank()) {
            val emb = runCatching {
                embeddingManager?.embedText(queryText, OnnxEmbeddingEngine.EmbeddingRole.QUERY)
            }.getOrNull()
            if (emb != null) {
                queryVectors += emb.vector
                if (backendUsed == "LOCAL_BM25") backendUsed = "LOCAL_${emb.accelerator.shortLabel}"
            }
        }

        val vectorScores = LinkedHashMap<String, Double>()
        if (queryVectors.isNotEmpty()) {
            for (item in pool) {
                val vec = item.vector ?: continue
                val best = queryVectors.maxOf { qv -> OnDeviceEmbeddingManager.cosine(qv, vec) }
                if (best > 0.0) {
                    vectorScores[item.id] = best
                }
            }
        }

        // 2. Yerel vektör bulunamadıysa veya Vision modülü indirilmediyse VPS EmbeddingGemma 2 fallback
        if (vectorScores.isEmpty() && vpsBridge != null) {
            val vpsMatches = runCatching {
                vpsBridge.search(
                    repoKey = normRepo,
                    queryText = queryText,
                    imageBytes = queryImagesBytes.firstOrNull(),
                    topK = topK,
                )
            }.getOrNull().orEmpty()
            if (vpsMatches.isNotEmpty()) {
                backendUsed = "VPS_EMBEDDING_GEMMA_2"
                for (m in vpsMatches) {
                    vectorScores[m.id] = m.score
                    if (m.id !in combinedMap) {
                        combinedMap[m.id] = VectorItem(
                            id = m.id,
                            repoKey = normRepo,
                            modality = runCatching { Modality.valueOf(m.modality) }.getOrDefault(Modality.TEXT),
                            title = m.title,
                            summary = m.summary,
                            relatedFiles = m.relatedFiles,
                        )
                    }
                }
            }
        }

        val allItemsPool = combinedMap.values.toList()
        if (allItemsPool.isEmpty()) {
            return@withContext CrossModalSearchResult(emptyList(), vectorScores, emptyList(), backendUsed)
        }

        // 3. Yerel BM25 (her zaman hazır, $0) + RRF birleştirme
        val qTokens = HybridTokenizer.tokens(queryText)
        val bm25Rank: List<String> = if (qTokens.isEmpty()) emptyList() else {
            val scorer = Bm25Scorer(allItemsPool.map { HybridTokenizer.tokens(it.searchableText()) })
            val scores = scorer.scores(qTokens)
            allItemsPool.indices
                .filter { scores[it] > 0.0 }
                .sortedByDescending { scores[it] }
                .map { allItemsPool[it].id }
        }
        val vecRank: List<String> = vectorScores.entries
            .filter { it.value > 0.0 }
            .sortedByDescending { it.value }
            .map { it.key }
        val graphRank: List<String> = if (graph == null) emptyList() else {
            allItemsPool
                .filter { item -> item.relatedFiles.any { p -> graph.source(p) != null } }
                .sortedByDescending { it.createdAt }
                .map { it.id }
        }

        val rankings = listOf(bm25Rank, vecRank, graphRank).filter { it.isNotEmpty() }
        val fused = if (rankings.isEmpty()) {
            allItemsPool.sortedByDescending { it.createdAt }
                .mapIndexed { idx, item -> item.id to 1.0 / (HybridMemorySearch.RRF_K + idx + 1) }
                .toMap()
        } else {
            HybridMemorySearch.rrf(rankings)
        }

        val hits = fused.entries
            .sortedByDescending { it.value }
            .mapNotNull { (id, score) ->
                val item = combinedMap[id] ?: return@mapNotNull null
                val signals = buildList {
                    if (id in bm25Rank) add("bm25")
                    if (id in vecRank) add("embeddinggemma2")
                    if (id in graphRank) add("graf")
                }
                MultimodalHit(item, score, signals)
            }
            .take(topK)

        val matchedFiles = hits
            .flatMap { it.item.relatedFiles }
            .filter { it.isNotBlank() }
            .distinct()
            .take(6)

        CrossModalSearchResult(
            hits = hits,
            vectorScoresById = vectorScores,
            matchedFiles = matchedFiles,
            backendUsed = backendUsed,
        )
    }

    private fun enforceCap(repoKey: String) {
        val repoItems = items.values
            .filter { HybridMemoryStore.normRepo(it.repoKey) == repoKey }
            .sortedBy { it.createdAt }
        val excess = repoItems.size - MAX_ITEMS_PER_REPO
        if (excess > 0) {
            repoItems.take(excess).forEach { items.remove(it.id) }
        }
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
        val arr = root.optJSONArray("items") ?: return
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val item = VectorItem.fromJson(obj) ?: continue
            items[item.id] = item
        }
    }

    private fun save() {
        val f = storeFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            items.values.forEach { arr.put(it.toJson()) }
            val resolvedDim = if (storedDim > 0) storedDim else embeddingManager?.targetDimension() ?: OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS
            val body = JSONObject()
                .put("v", 1)
                .put("modelId", storedModelId)
                .put("dim", resolvedDim)
                .put("items", arr)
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
        const val MAX_ITEMS_PER_REPO = 400
        const val DEFAULT_FILE_NAME = "multimodal_vectors.json"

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
