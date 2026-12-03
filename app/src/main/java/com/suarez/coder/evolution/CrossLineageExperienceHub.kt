package com.suarez.coder.evolution

import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.memory.OnnxEmbeddingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * V3 Bileşen 6: Dallar Arası Deneyim Paylaşımı (`CrossLineageExperienceHub` — GEA / MGM).
 *
 * Bir soy dalında veya MAP-Elites hücresinde (`UI_VISION`, `BUGFIX`, `REFACTOR`, `ARCHITECTURE`)
 * pozitif sıçrama sağlayan her mutasyondan `EmbeddingGemma 2` NPU (veya 256-dim fallback) ile
 * etiketlenmiş kısa bir **Mekanizma Kartı** (`mechanism`, `gainDelta`, `domain`) çıkarır.
 *
 * Diğer dallardaki yeni mutasyon turlarında anlamsal olarak en alakalı 2 mekanizma kartını
 * çapraz-polenleme bağlamı olarak sunar.
 */
class CrossLineageExperienceHub(
    private val hubFile: File? = null,
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
) {
    data class MechanismCard(
        val cardId: String = "mech-" + UUID.randomUUID().toString().take(8),
        val sourceBranch: String,
        val sourceNodeId: String = "",
        val mechanism: String,
        val gainDelta: Double,
        val domain: MapElitesEvolutionArchive.TaskType,
        val embedding256: FloatArray,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("cardId", cardId)
            .put("sourceBranch", sourceBranch)
            .put("sourceNodeId", sourceNodeId)
            .put("mechanism", mechanism)
            .put("gainDelta", gainDelta)
            .put("domain", domain.name)
            .put("embedding256", JSONArray().also { arr ->
                embedding256.forEach { v -> arr.put(v.toDouble()) }
            })
            .put("createdAt", createdAt)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MechanismCard) return false
            return cardId == other.cardId &&
                sourceBranch == other.sourceBranch &&
                sourceNodeId == other.sourceNodeId &&
                mechanism == other.mechanism &&
                gainDelta == other.gainDelta &&
                domain == other.domain &&
                embedding256.contentEquals(other.embedding256) &&
                createdAt == other.createdAt
        }

        override fun hashCode(): Int {
            var res = cardId.hashCode()
            res = 31 * res + sourceBranch.hashCode()
            res = 31 * res + mechanism.hashCode()
            res = 31 * res + domain.hashCode()
            return res
        }

        companion object {
            fun fromJson(o: JSONObject): MechanismCard? {
                val id = o.optString("cardId").trim()
                val mech = o.optString("mechanism").trim()
                if (id.isBlank() || mech.isBlank()) return null
                val dom = runCatching { MapElitesEvolutionArchive.TaskType.valueOf(o.optString("domain")) }
                    .getOrDefault(MapElitesEvolutionArchive.TaskType.BUGFIX)
                val embArr = o.optJSONArray("embedding256")
                val vec = FloatArray(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) { i ->
                    embArr?.optDouble(i, 0.0)?.toFloat() ?: 0f
                }
                return MechanismCard(
                    cardId = id,
                    sourceBranch = o.optString("sourceBranch"),
                    sourceNodeId = o.optString("sourceNodeId"),
                    mechanism = mech,
                    gainDelta = o.optDouble("gainDelta", 0.0),
                    domain = dom,
                    embedding256 = OnDeviceEmbeddingManager.normalizeMatryoshka(vec),
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }
    }

    private val lock = Any()
    private val cards = ArrayList<MechanismCard>()
    private var loaded = false

    fun allCardsBlocking(): List<MechanismCard> = synchronized(lock) {
        load()
        cards.toList()
    }

    /**
     * Pozitif sıçrama (`gainDelta > 0`) sağlayan bir mutasyondan Mekanizma Kartı çıkarıp
     * `EmbeddingGemma 2` 256-dim vektörüyle etiketler ve kaydeder.
     */
    suspend fun publishIfPositiveJump(
        sourceBranch: String,
        sourceNodeId: String = "",
        domain: MapElitesEvolutionArchive.TaskType,
        gainDelta: Double,
        diffSummary: String,
        mechanismOverride: String? = null,
        explicitEmbedding256: FloatArray? = null,
    ): MechanismCard? = withContext(Dispatchers.IO) {
        if (gainDelta <= 1e-4) return@withContext null
        val mechanismText = (mechanismOverride?.takeIf { it.isNotBlank() }
            ?: summarizeMechanism(domain, diffSummary, gainDelta)).take(280)
        val embedInput = "${domain.name} $mechanismText $diffSummary"
        val vec = explicitEmbedding256?.let { OnDeviceEmbeddingManager.normalizeMatryoshka(it) }
            ?: DarwinLineageArchive.embedText256(
                embeddingManager,
                embedInput,
                com.suarez.coder.memory.EmbeddingRole.DOCUMENT,
            )

        val card = MechanismCard(
            sourceBranch = sourceBranch,
            sourceNodeId = sourceNodeId,
            mechanism = mechanismText,
            gainDelta = gainDelta,
            domain = domain,
            embedding256 = vec,
        )
        synchronized(lock) {
            load()
            cards.removeAll { it.sourceBranch == card.sourceBranch && it.mechanism == card.mechanism }
            cards.add(card)
            if (cards.size > MAX_CARDS) {
                val trimmed = cards.sortedByDescending { it.gainDelta * 0.6 + (it.createdAt / 1e13) }.take(MAX_CARDS)
                cards.clear()
                cards.addAll(trimmed)
            }
            save()
        }
        card
    }

    /**
     * Başka dallardaki yeni mutasyon turlarında en alakalı [limit] (varsayılan 2) mekanizma kartını
     * 256-dim kosinüs benzerliği + sıçrama büyüklüğüne göre çapraz-polenleme bağlamı olarak döndürür.
     */
    suspend fun queryCrossPollination(
        queryContext: String,
        currentBranch: String,
        targetDomain: MapElitesEvolutionArchive.TaskType? = null,
        limit: Int = DEFAULT_CROSS_POLLINATION_LIMIT,
    ): List<MechanismCard> = withContext(Dispatchers.IO) {
        val snapshot = synchronized(lock) {
            load()
            cards.toList()
        }
        if (snapshot.isEmpty()) return@withContext emptyList()
        val otherBranches = snapshot.filterNot { it.sourceBranch.equals(currentBranch, ignoreCase = true) }
        val pool = if (otherBranches.isNotEmpty()) otherBranches else snapshot
        val qVec = DarwinLineageArchive.embedText256(
            embeddingManager,
            queryContext,
            com.suarez.coder.memory.EmbeddingRole.QUERY,
        )

        pool.map { card ->
            val sim = OnDeviceEmbeddingManager.cosine(qVec, card.embedding256).coerceIn(0.0, 1.0)
            val gainNorm = (card.gainDelta / 0.25).coerceIn(0.0, 1.0)
            val domainBonus = if (targetDomain != null && card.domain == targetDomain) 0.05 else 0.0
            val score = (0.75 * sim) + (0.20 * gainNorm) + domainBonus
            card to score
        }
            .sortedByDescending { it.second }
            .take(limit.coerceIn(1, 5))
            .map { it.first }
    }

    fun formatCrossPollinationContext(cards: List<MechanismCard>): String {
        if (cards.isEmpty()) return ""
        return buildString {
            appendLine("## Çapraz-Polenleme Mekanizma Kartları (Diğer Dallardan En Alakalı ${cards.size})")
            cards.forEachIndexed { idx, c ->
                appendLine(
                    String.format(
                        Locale.US,
                        "%d. [%s · +%.3f] %s (kaynak: %s)",
                        idx + 1,
                        c.domain.name,
                        c.gainDelta,
                        c.mechanism,
                        c.sourceBranch.ifBlank { "evo/seed" },
                    ),
                )
            }
        }.trim()
    }

    private fun summarizeMechanism(
        domain: MapElitesEvolutionArchive.TaskType,
        diffSummary: String,
        gainDelta: Double,
    ): String {
        val clean = diffSummary.replace(Regex("\\s+"), " ").trim().take(180)
        return String.format(
            Locale.US,
            "%s (+%.3f): %s",
            domain.name,
            gainDelta,
            clean.ifBlank { "Hedefli mekanizma iyileştirmesi" },
        )
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = hubFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val arr = runCatching { JSONObject(raw).optJSONArray("cards") }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { MechanismCard.fromJson(it) }?.let { cards.add(it) }
        }
    }

    private fun save() {
        val f = hubFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            cards.forEach { arr.put(it.toJson()) }
            val body = JSONObject().put("v", 3).put("cards", arr).toString(2)
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_CROSS_POLLINATION_LIMIT = 2
        const val MAX_CARDS = 100
        const val FILE_NAME = "cross_lineage_hub_v3.json"

        fun defaultFile(evolutionDir: File): File = File(evolutionDir, FILE_NAME)
    }
}
