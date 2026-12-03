package com.suarez.coder.evolution

import com.suarez.coder.memory.HybridTokenizer
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.memory.OnnxEmbeddingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.abs

/**
 * V3 Bileşen 2: Soy Ağacı ve Potansiyel Arşivi (`DarwinLineageArchive` — DGM + HGM).
 *
 * Her başarılı `evo/...` adayını bir soy ağacı düğümü ([LineageNode]) olarak `Dispatchers.IO`
 * üzerinde saklar. Ebeveyn seçimi yalnızca anlık skora göre değil, ağırlıklı soy potansiyeliyle
 * yapılır:
 * `parentWeight = 0.45 * heldOutScore + 0.35 * descendantGainAvg + 0.20 * embeddingNoveltyDistance`
 *
 * `noveltyEmbedding256`: `EmbeddingGemma 2` 256-dim NPU/GPU/CPU vektörü (cihaz-içi model yoksa
 * deterministik 256-dim Matryoshka token+ngram iz düşümü yedek olarak kullanılır).
 */
class DarwinLineageArchive(
    private val archiveFile: File? = null,
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
) {
    data class LineageNode(
        val nodeId: String,
        val parentId: String? = null,
        val branchName: String = "",
        val diffSummary: String,
        val selectionScore: Double,
        val heldOutScore: Double,
        val costToGreen: Double,
        val noveltyEmbedding256: FloatArray,
        val descendantGainAvg: Double = 0.0,
        val descendantCount: Int = 0,
        val createdAt: Long = System.currentTimeMillis(),
        val allowAutoMerge: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("nodeId", nodeId)
            .put("parentId", parentId ?: JSONObject.NULL)
            .put("branchName", branchName)
            .put("diffSummary", diffSummary)
            .put("selectionScore", selectionScore)
            .put("heldOutScore", heldOutScore)
            .put("costToGreen", costToGreen)
            .put("noveltyEmbedding256", JSONArray().also { arr ->
                noveltyEmbedding256.forEach { v -> arr.put(v.toDouble()) }
            })
            .put("descendantGainAvg", descendantGainAvg)
            .put("descendantCount", descendantCount)
            .put("createdAt", createdAt)
            .put("allowAutoMerge", false)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is LineageNode) return false
            return nodeId == other.nodeId &&
                parentId == other.parentId &&
                branchName == other.branchName &&
                diffSummary == other.diffSummary &&
                selectionScore == other.selectionScore &&
                heldOutScore == other.heldOutScore &&
                costToGreen == other.costToGreen &&
                noveltyEmbedding256.contentEquals(other.noveltyEmbedding256) &&
                descendantGainAvg == other.descendantGainAvg &&
                descendantCount == other.descendantCount &&
                createdAt == other.createdAt
        }

        override fun hashCode(): Int {
            var res = nodeId.hashCode()
            res = 31 * res + (parentId?.hashCode() ?: 0)
            res = 31 * res + diffSummary.hashCode()
            res = 31 * res + heldOutScore.hashCode()
            res = 31 * res + noveltyEmbedding256.contentHashCode()
            return res
        }

        companion object {
            fun fromJson(o: JSONObject): LineageNode? {
                val id = o.optString("nodeId").trim()
                if (id.isBlank()) return null
                val embArr = o.optJSONArray("noveltyEmbedding256")
                val vec = FloatArray(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) { i ->
                    embArr?.optDouble(i, 0.0)?.toFloat() ?: 0f
                }
                return LineageNode(
                    nodeId = id,
                    parentId = o.optNullableString("parentId"),
                    branchName = o.optString("branchName"),
                    diffSummary = o.optString("diffSummary"),
                    selectionScore = o.optDouble("selectionScore", 0.0),
                    heldOutScore = o.optDouble("heldOutScore", 0.0),
                    costToGreen = o.optDouble("costToGreen", 0.0),
                    noveltyEmbedding256 = OnDeviceEmbeddingManager.normalizeMatryoshka(vec),
                    descendantGainAvg = o.optDouble("descendantGainAvg", 0.0),
                    descendantCount = o.optInt("descendantCount", 0),
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }
    }

    data class ParentSelection(
        val node: LineageNode,
        val parentWeight: Double,
        val embeddingNoveltyDistance: Double,
    )

    private val lock = Any()
    private val nodes = LinkedHashMap<String, LineageNode>()
    private var loaded = false

    suspend fun allNodes(): List<LineageNode> = withContext(Dispatchers.IO) { allNodesBlocking() }

    fun allNodesBlocking(): List<LineageNode> = synchronized(lock) {
        load()
        nodes.values.toList()
    }

    /**
     * Başarılı bir `evo/...` adayını 256-dim NPU/fallback gömme vektörüyle arşive ekler ve
     * soy ağacı üzerindeki tüm ataların `descendantGainAvg` değerlerini günceller.
     */
    suspend fun recordWinner(
        nodeId: String,
        parentId: String?,
        branchName: String,
        diffSummary: String,
        selectionScore: Double,
        heldOutScore: Double,
        costToGreen: Double,
        explicitEmbedding256: FloatArray? = null,
        createdAt: Long = System.currentTimeMillis(),
    ): LineageNode = withContext(Dispatchers.IO) {
        val safeBranch = if (branchName.startsWith(EvolutionGuard.BRANCH_PREFIX)) {
            branchName
        } else {
            EvolutionGuard.BRANCH_PREFIX + branchName.trimStart('/')
        }
        val vec = explicitEmbedding256?.let { OnDeviceEmbeddingManager.normalizeMatryoshka(it) }
            ?: embedText256(embeddingManager, "$safeBranch\n$diffSummary")

        synchronized(lock) {
            load()
            val node = LineageNode(
                nodeId = nodeId,
                parentId = parentId?.takeIf { it.isNotBlank() && it != nodeId },
                branchName = safeBranch,
                diffSummary = diffSummary,
                selectionScore = selectionScore,
                heldOutScore = heldOutScore,
                costToGreen = costToGreen.coerceAtLeast(0.0),
                noveltyEmbedding256 = vec,
                descendantGainAvg = 0.0,
                descendantCount = 0,
                createdAt = createdAt,
            )
            nodes[nodeId] = node
            propagateAncestorGain(node)
            enforceCap()
            save()
            nodes[nodeId] ?: node
        }
    }

    /**
     * Ağırlıklı soy potansiyeline göre en iyi ebeveyni seçer (`Dispatchers.IO`):
     * `parentWeight = 0.45 * heldOutScore + 0.35 * descendantGainAvg + 0.20 * embeddingNoveltyDistance`
     */
    suspend fun selectParent(): ParentSelection? = withContext(Dispatchers.IO) {
        selectParentBlocking()
    }

    fun selectParentBlocking(): ParentSelection? = synchronized(lock) {
        load()
        if (nodes.isEmpty()) return null
        val snapshot = nodes.values.toList()
        snapshot.map { node ->
            val novelty = averageCosineDistance(node, snapshot)
            val weight = computeParentWeight(node.heldOutScore, node.descendantGainAvg, novelty)
            ParentSelection(node = node, parentWeight = weight, embeddingNoveltyDistance = novelty)
        }.maxWithOrNull(
            compareBy<ParentSelection> { it.parentWeight }
                .thenBy { it.node.heldOutScore }
                .thenBy { it.node.createdAt },
        )
    }

    suspend fun selectTopParents(limit: Int = 2): List<ParentSelection> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            load()
            if (nodes.isEmpty()) return@withContext emptyList()
            val snapshot = nodes.values.toList()
            snapshot.map { node ->
                val novelty = averageCosineDistance(node, snapshot)
                val weight = computeParentWeight(node.heldOutScore, node.descendantGainAvg, novelty)
                ParentSelection(node = node, parentWeight = weight, embeddingNoveltyDistance = novelty)
            }.sortedByDescending { it.parentWeight }.take(limit.coerceAtLeast(1))
        }
    }

    private fun propagateAncestorGain(child: LineageNode) {
        val visited = HashSet<String>()
        var cursorId = child.parentId
        while (cursorId != null && visited.add(cursorId)) {
            val ancestor = nodes[cursorId] ?: break
            val delta = child.heldOutScore - ancestor.heldOutScore
            val nextCount = ancestor.descendantCount + 1
            val nextAvg = ((ancestor.descendantGainAvg * ancestor.descendantCount) + delta) / nextCount.toDouble()
            nodes[cursorId] = ancestor.copy(
                descendantGainAvg = nextAvg,
                descendantCount = nextCount,
            )
            cursorId = ancestor.parentId
        }
    }

    private fun enforceCap() {
        if (nodes.size <= MAX_NODES) return
        val drop = nodes.values.sortedBy { it.createdAt }.take(nodes.size - MAX_NODES)
        drop.forEach { nodes.remove(it.nodeId) }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = archiveFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val arr = runCatching { JSONObject(raw).optJSONArray("nodes") }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val node = arr.optJSONObject(i)?.let { LineageNode.fromJson(it) } ?: continue
            nodes[node.nodeId] = node
        }
    }

    private fun save() {
        val f = archiveFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            nodes.values.forEach { arr.put(it.toJson()) }
            val body = JSONObject().put("v", 3).put("nodes", arr).toString(2)
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val WEIGHT_HELD_OUT = 0.45
        const val WEIGHT_DESCENDANT_GAIN = 0.35
        const val WEIGHT_NOVELTY = 0.20
        const val MAX_NODES = 120
        const val FILE_NAME = "darwin_lineage_v3.json"

        fun defaultFile(evolutionDir: File): File = File(evolutionDir, FILE_NAME)

        fun computeParentWeight(
            heldOutScore: Double,
            descendantGainAvg: Double,
            embeddingNoveltyDistance: Double,
        ): Double = (WEIGHT_HELD_OUT * heldOutScore) +
            (WEIGHT_DESCENDANT_GAIN * descendantGainAvg) +
            (WEIGHT_NOVELTY * embeddingNoveltyDistance)

        /**
         * Düğümün diğer tüm düğümlere ortalama kosinüs uzaklığı (`1 - cosine`, `[0.0, 2.0]` bandında,
         * ilk/tek düğüm için `1.0`).
         */
        fun averageCosineDistance(node: LineageNode, allNodes: List<LineageNode>): Double {
            val peers = allNodes.filter { it.nodeId != node.nodeId }
            if (peers.isEmpty()) return 1.0
            var sum = 0.0
            for (p in peers) {
                val cos = OnDeviceEmbeddingManager.cosine(node.noveltyEmbedding256, p.noveltyEmbedding256)
                sum += (1.0 - cos).coerceIn(0.0, 2.0)
            }
            return sum / peers.size.toDouble()
        }

        /**
         * `EmbeddingGemma 2` NPU/GPU/CPU mevcutsa 256-dim gerçek gömme, yoksa deterministik 256-dim
         * Matryoshka token+trigram vektörü üretir.
         */
        internal suspend fun embedText256(
            embeddingManager: OnDeviceEmbeddingManager?,
            text: String,
            role: com.suarez.coder.memory.EmbeddingRole = com.suarez.coder.memory.EmbeddingRole.DOCUMENT,
        ): FloatArray {
            val clean = text.trim()
            if (clean.isNotEmpty() && embeddingManager != null) {
                val npu = runCatching { embeddingManager.embedText(clean, role) }.getOrNull()
                if (npu != null && npu.vector.isNotEmpty()) {
                    return OnDeviceEmbeddingManager.normalizeMatryoshka(npu.vector)
                }
            }
            return deterministic256Embedding(clean)
        }

        /** Çevrimdışı / model indirilmemiş cihazlarda ve testlerde çalışan deterministik 256-dim yedek vektör. */
        fun deterministic256Embedding(text: String): FloatArray {
            val dims = OnDeviceEmbeddingManager.MATRYOSHKA_DIMS
            val vec = FloatArray(dims)
            val clean = text.trim().lowercase()
            if (clean.isEmpty()) return vec
            val digest = MessageDigest.getInstance("SHA-256")
            fun accumulate(piece: String, weight: Float) {
                val bytes = digest.digest(piece.toByteArray(Charsets.UTF_8))
                val idx = abs(ByteBuffer.wrap(bytes, 0, 4).int) % dims
                val sign = if ((bytes[4].toInt() and 1) == 0) 1f else -1f
                vec[idx] += sign * weight
            }
            for (tok in HybridTokenizer.tokens(clean)) {
                accumulate("tok:$tok", 1.5f)
            }
            val bounded = " ${clean.take(1500)} "
            for (i in 0 until (bounded.length - 2).coerceAtLeast(0)) {
                accumulate("tri:${bounded.substring(i, i + 3)}", 0.5f)
            }
            return OnDeviceEmbeddingManager.normalizeMatryoshka(vec, dims)
        }
    }
}
