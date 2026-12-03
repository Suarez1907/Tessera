package com.suarez.coder.wheel

import com.suarez.coder.memory.Bm25Scorer
import com.suarez.coder.memory.HybridTokenizer
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.memory.OnnxEmbeddingEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * 3-Vitesli Tekerlek Topolojisi (`SemanticWheelBus`):
 *
 * 1. **Çember Kablosu (Ring — En Yakın Komşu):** Düğümler arası devirde tam sohbet geçmişi yerine
 *    en fazla ~1.5k token'lık (`<= 6_000` krk) sıcak paket ([WheelHandoffPacket]) taşır.
 * 2. **Merkez NPU Kablosu (Spoke — ₺0 Uzak Bellek):** Her düğüm çıktısını (`intent`, `plan`, `patch`,
 *    `error`, `audit`) cihaz-içi NPU kara tahtasına `768-dim` vektörle (ve her zaman açık BM25 yedeğiyle)
 *    yazar; uzak düğümler (ör. `VERIFIER ↔ ROUTER/PLANNER`) [recallFromHub] ile ~800 token'lık gerçek
 *    niyet/kriter bağlamını ara düğümleri yormadan çeker.
 * 3. **Ters Geri-Akış (Backpressure):** `VERIFIER` eksik bulduğunda oturumu durdurmaz; saat yönünün
 *    tersine `VERIFIER → WORKER` kablosundan yalnızca ~1.5k token'lık **Cerrahi Hata Kapsülü**
 *    ([SurgicalErrorCapsule]) gönderip KV-Cache'i bozmadan onarım turu başlatır.
 * 4. **Otomatik Kısa Devre (Short-Circuit Bypass):** Herhangi bir düğüm (ör. `PLANNER`) 1 turda
 *    takılırsa veya zaman aşımına uğrarsa merkez NPU o düğümü sessizce atlayıp bir alt vitese düşerek
 *    tekerleği kesintisiz sürdürür.
 */
class SemanticWheelBus(
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
    private val embedderOverride: (suspend (text: String, role: OnnxEmbeddingEngine.EmbeddingRole, title: String?) -> FloatArray?)? = null,
    private val targetDim: Int = OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    enum class HubArtifactKind(val tag: String) {
        INTENT("intent"),
        PLAN("plan"),
        PATCH("patch"),
        ERROR("error"),
        AUDIT("audit"),
    }

    /** Çember komşu devri için <= ~1.5k token (~6.000 karakter) sıcak paket. */
    data class WheelHandoffPacket(
        val fromNode: WheelNode,
        val toNode: WheelNode,
        val taskSummary: String,
        val changedFiles: List<String> = emptyList(),
        val buildTestEvidence: String = "",
        val acceptanceCriteria: List<String> = emptyList(),
        val gear: WheelGear = WheelGear.GEAR_2_BALANCED,
        val isBackpressure: Boolean = false,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        fun bounded(maxChars: Int = MAX_RING_PACKET_CHARS): WheelHandoffPacket {
            val cleanFiles = changedFiles.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(24)
            val cleanCriteria = acceptanceCriteria.map { it.trim().take(160) }.filter { it.isNotBlank() }.take(8)
            val cleanSummary = taskSummary.trim().take(1_800)
            val evidenceCap = (maxChars - cleanSummary.length - 1_200).coerceIn(300, 2_600)
            val cleanEvidence = buildTestEvidence.trim().take(evidenceCap)
            return copy(
                taskSummary = cleanSummary,
                changedFiles = cleanFiles,
                acceptanceCriteria = cleanCriteria,
                buildTestEvidence = cleanEvidence,
            )
        }

        fun renderCompact(maxChars: Int = MAX_RING_PACKET_CHARS): String {
            val b = bounded(maxChars)
            return buildString {
                val arrow = if (b.isBackpressure) "⟲ GERİ-AKIŞ" else "→"
                appendLine("[HALKA DEVİR ${b.fromNode.name} $arrow ${b.toNode.name} | ${b.gear.shortLabel}]")
                if (b.taskSummary.isNotBlank()) {
                    appendLine("Görev Özeti: ${b.taskSummary}")
                }
                if (b.changedFiles.isNotEmpty()) {
                    appendLine("Değişen Dosyalar: ${b.changedFiles.joinToString(", ")}")
                }
                if (b.acceptanceCriteria.isNotEmpty()) {
                    appendLine("Kabul Ölçütleri:")
                    b.acceptanceCriteria.forEach { appendLine("- $it") }
                }
                if (b.buildTestEvidence.isNotBlank()) {
                    appendLine("Derleme/Test Kanıtı:")
                    appendLine(b.buildTestEvidence)
                }
            }.trim().take(maxChars)
        }

        fun estimatedTokens(maxChars: Int = MAX_RING_PACKET_CHARS): Int =
            (renderCompact(maxChars).length + 3) / 4
    }

    data class HubEntry(
        val id: String,
        val node: WheelNode,
        val kind: HubArtifactKind,
        val title: String,
        val content: String,
        val files: List<String> = emptyList(),
        val vector: FloatArray? = null,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        fun searchableText(): String = buildString {
            append(node.name).append(' ').append(kind.tag).append(' ')
            append(title).append(' ').append(title).append(' ')
            append(content)
            if (files.isNotEmpty()) append(' ').append(files.joinToString(" "))
        }

        fun compactLine(maxLineChars: Int = 700): String {
            val fileTag = if (files.isEmpty()) "" else " [${files.take(4).joinToString(",")}]"
            val body = content.replace('\n', ' ').trim().take(maxLineChars)
            return "- [${node.name}|${kind.tag}$fileTag] $title: $body"
        }
    }

    data class HubRecallHit(
        val entry: HubEntry,
        val score: Double,
        val cosineScore: Double?,
        val signals: List<String>,
    )

    data class HubRecallResult(
        val hits: List<HubRecallHit>,
        val renderedContext: String,
        val usedVectorBackend: Boolean,
        val latencyMs: Long,
        val estimatedTokens: Int,
    )

    /** `VERIFIER → WORKER` ters kablo Cerrahi Hata Kapsülü (~1.5k token). */
    data class SurgicalErrorCapsule(
        val fromNode: WheelNode = WheelNode.VERIFIER,
        val toNode: WheelNode = WheelNode.WORKER,
        val findings: List<String>,
        val affectedFiles: List<String>,
        val buildOrTestEvidence: String = "",
        val recalledIntentContext: String = "",
        val round: Int = 1,
        val preserveKvCache: Boolean = true,
    ) {
        fun renderCompact(maxChars: Int = MAX_RING_PACKET_CHARS): String = buildString {
            appendLine("[GERİ-AKIŞ ${fromNode.name}→${toNode.name} | TUR #$round | KV-CACHE KORUNUR]")
            if (affectedFiles.isNotEmpty()) {
                appendLine("Dosyalar: ${affectedFiles.distinct().take(12).joinToString(", ")}")
            }
            if (findings.isNotEmpty()) {
                appendLine("Cerrahi Bulgular:")
                findings.take(8).forEachIndexed { idx, f ->
                    appendLine("${idx + 1}. ${f.trim().take(320)}")
                }
            }
            if (recalledIntentContext.isNotBlank()) {
                appendLine("NPU Niyet/Kriter Hatırlama:")
                appendLine(recalledIntentContext.trim().take(1_400))
            }
            if (buildOrTestEvidence.isNotBlank()) {
                appendLine("Kanıt:")
                appendLine(buildOrTestEvidence.trim().take(1_400))
            }
        }.trim().take(maxChars)

        fun estimatedTokens(maxChars: Int = MAX_RING_PACKET_CHARS): Int =
            (renderCompact(maxChars).length + 3) / 4
    }

    data class BypassResult<T>(
        val value: T?,
        val bypassed: Boolean,
        val bypassedNode: WheelNode? = null,
        val previousGear: WheelGear,
        val effectiveGear: WheelGear,
        val reason: String = "",
    )

    data class BusStats(
        val activeNode: WheelNode,
        val hubEntriesCount: Int,
        val hubRecallCount: Int,
        val ringHandoffCount: Int,
        val backpressureCount: Int,
        val shortCircuitBypassCount: Int,
    )

    private val lock = Any()
    private val hubEntries = ArrayList<HubEntry>()
    private val ringLog = ArrayList<WheelHandoffPacket>()

    @Volatile
    var activeNode: WheelNode = WheelNode.ROUTER
        private set

    private val hubRecallCounter = AtomicInteger(0)
    private val ringHandoffCounter = AtomicInteger(0)
    private val backpressureCounter = AtomicInteger(0)
    private val bypassCounter = AtomicInteger(0)

    /** Çember kablosu: yalnızca en yakın komşuya ~1.5k token'lık sıcak paket teslim eder. */
    fun sendRingHandoff(packet: WheelHandoffPacket): WheelHandoffPacket {
        val clamped = packet.bounded(MAX_RING_PACKET_CHARS)
        synchronized(lock) {
            ringLog += clamped
            if (ringLog.size > MAX_RING_LOG) {
                ringLog.removeAt(0)
            }
            activeNode = clamped.toNode
        }
        ringHandoffCounter.incrementAndGet()
        return clamped
    }

    fun latestRingHandoff(toNode: WheelNode): WheelHandoffPacket? = synchronized(lock) {
        ringLog.lastOrNull { it.toNode == toNode }
    }

    fun ringHistory(): List<WheelHandoffPacket> = synchronized(lock) { ringLog.toList() }

    /** Merkez NPU kablosu: düğüm çıktısını `768-dim` vektör (ve BM25) ile kara tahtaya yazar. */
    suspend fun publishToHub(
        node: WheelNode,
        kind: HubArtifactKind,
        title: String,
        content: String,
        files: List<String> = emptyList(),
    ): HubEntry {
        val cleanTitle = title.trim().ifBlank { "${node.labelTr} ${kind.tag}" }.take(160)
        val cleanContent = content.trim().take(MAX_HUB_CONTENT_CHARS)
        val cleanFiles = files.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(24)
        val textToEmbed = buildString {
            append(node.name).append(' ').append(kind.tag).append(' ').append(cleanTitle).append('\n')
            append(cleanContent.take(2_400))
            if (cleanFiles.isNotEmpty()) append('\n').append(cleanFiles.joinToString(" "))
        }
        val vec = embedTextInternal(
            text = textToEmbed,
            role = OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT,
            title = cleanTitle,
        )
        val entry = HubEntry(
            id = "hub-${UUID.randomUUID().toString().take(8)}",
            node = node,
            kind = kind,
            title = cleanTitle,
            content = cleanContent,
            files = cleanFiles,
            vector = vec,
            createdAtMs = clockMs(),
        )
        synchronized(lock) {
            hubEntries += entry
            while (hubEntries.size > MAX_HUB_ENTRIES) {
                hubEntries.removeAt(0)
            }
            activeNode = node
        }
        return entry
    }

    /**
     * Merkez NPU kara tahtasından uzak bağlam hatırlama (~800 token bütçe, ₺0 API maliyeti).
     * `EmbeddingGemma 2` vektörü hazırsa `768-dim` kosinüs + BM25 RRF; değilse salt BM25 ile çalışır.
     */
    suspend fun recallFromHub(
        query: String,
        topK: Int = DEFAULT_RECALL_TOP_K,
        allowedKinds: Set<HubArtifactKind>? = null,
        allowedNodes: Set<WheelNode>? = null,
        maxChars: Int = MAX_SPOKE_RECALL_CHARS,
    ): HubRecallResult {
        val t0 = System.nanoTime()
        val snapshot = synchronized(lock) {
            hubEntries.filter { e ->
                (allowedKinds == null || e.kind in allowedKinds) &&
                    (allowedNodes == null || e.node in allowedNodes)
            }
        }
        if (snapshot.isEmpty() || topK <= 0) {
            val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            return HubRecallResult(emptyList(), "", usedVectorBackend = false, latencyMs = latencyMs, estimatedTokens = 0)
        }

        val cleanQuery = query.trim()
        val qVec = if (cleanQuery.isNotBlank()) {
            embedTextInternal(cleanQuery, OnnxEmbeddingEngine.EmbeddingRole.QUERY, null)
        } else null

        val cosById = HashMap<String, Double>()
        if (qVec != null && qVec.isNotEmpty()) {
            for (e in snapshot) {
                val ev = e.vector ?: continue
                if (ev.size != qVec.size) continue
                val cos = OnDeviceEmbeddingManager.cosine(qVec, ev)
                if (cos > 0.0) cosById[e.id] = cos
            }
        }
        val usedVector = cosById.isNotEmpty()
        val vectorRanking = snapshot
            .filter { (cosById[it.id] ?: 0.0) > 0.0 }
            .sortedByDescending { cosById[it.id] ?: 0.0 }
            .map { it.id }

        val qTokens = HybridTokenizer.tokens(cleanQuery)
        val lexicalRanking = if (qTokens.isEmpty()) {
            emptyList()
        } else {
            val scorer = Bm25Scorer(snapshot.map { HybridTokenizer.tokens(it.searchableText()) })
            val scores = scorer.scores(qTokens)
            snapshot.indices
                .filter { scores[it] > 0.0 }
                .sortedByDescending { scores[it] }
                .map { snapshot[it].id }
        }

        val fusedScores = LinkedHashMap<String, Double>()
        val rankings = listOf(vectorRanking, lexicalRanking).filter { it.isNotEmpty() }
        if (rankings.isNotEmpty()) {
            for (rankList in rankings) {
                for ((idx, id) in rankList.withIndex()) {
                    fusedScores[id] = (fusedScores[id] ?: 0.0) + 1.0 / (RRF_K + idx + 1)
                }
            }
        } else {
            snapshot.sortedByDescending { it.createdAtMs }.forEachIndexed { idx, e ->
                fusedScores[e.id] = 1.0 / (RRF_K + idx + 1)
            }
        }

        val byId = snapshot.associateBy { it.id }
        val ordered = fusedScores.entries
            .sortedByDescending { it.value }
            .mapNotNull { (id, s) -> byId[id]?.let { it to s } }

        val header = "[NPU KARA TAHTA HATIRLAMA]"
        val sb = StringBuilder(header)
        val hits = ArrayList<HubRecallHit>()
        for ((entry, score) in ordered) {
            if (hits.size >= topK) break
            val line = entry.compactLine()
            val candidate = if (sb.length + 1 + line.length <= maxChars) {
                line
            } else {
                val room = maxChars - sb.length - 1
                if (room < 64) break
                line.take(room)
            }
            sb.append('\n').append(candidate)
            val signals = buildList {
                if (entry.id in vectorRanking) add("vektor")
                if (entry.id in lexicalRanking) add("bm25")
                if (isEmpty()) add("zaman")
            }
            hits += HubRecallHit(
                entry = entry,
                score = score,
                cosineScore = cosById[entry.id],
                signals = signals,
            )
        }

        hubRecallCounter.incrementAndGet()
        val rendered = if (hits.isEmpty()) "" else sb.toString().take(maxChars)
        val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        return HubRecallResult(
            hits = hits,
            renderedContext = rendered,
            usedVectorBackend = usedVector,
            latencyMs = latencyMs,
            estimatedTokens = (rendered.length + 3) / 4,
        )
    }

    /**
     * Ters Geri-Akış (`VERIFIER → WORKER`): Oturumu durdurmadan yalnızca ~1.5k token'lık
     * [SurgicalErrorCapsule] gönderir ve `ROUTER/PLANNER` niyet bağlamını NPU merkezinden iliştirir.
     */
    suspend fun emitBackpressure(
        findings: List<String>,
        affectedFiles: List<String>,
        buildOrTestEvidence: String = "",
        round: Int = 1,
        queryForIntent: String = "",
    ): SurgicalErrorCapsule {
        val cleanQuery = queryForIntent.ifBlank {
            (affectedFiles + findings).joinToString(" ").trim()
        }
        val intentRecall = recallFromHub(
            query = cleanQuery,
            topK = DEFAULT_RECALL_TOP_K,
            allowedNodes = setOf(WheelNode.ROUTER, WheelNode.PLANNER),
            maxChars = 1_400,
        )
        val capsule = SurgicalErrorCapsule(
            fromNode = WheelNode.VERIFIER,
            toNode = WheelNode.WORKER,
            findings = findings.map { it.trim() }.filter { it.isNotBlank() }.take(8),
            affectedFiles = affectedFiles.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(16),
            buildOrTestEvidence = buildOrTestEvidence.trim(),
            recalledIntentContext = intentRecall.renderedContext,
            round = round.coerceAtLeast(1),
            preserveKvCache = true,
        )
        publishToHub(
            node = WheelNode.VERIFIER,
            kind = HubArtifactKind.AUDIT,
            title = "Geri-Akış Tur #$round",
            content = capsule.renderCompact(1_600),
            files = capsule.affectedFiles,
        )
        sendRingHandoff(
            WheelHandoffPacket(
                fromNode = WheelNode.VERIFIER,
                toNode = WheelNode.WORKER,
                taskSummary = "Cerrahi onarım turu #$round: ${capsule.findings.take(3).joinToString("; ")}",
                changedFiles = capsule.affectedFiles,
                buildTestEvidence = capsule.renderCompact(MAX_RING_PACKET_CHARS),
                isBackpressure = true,
                createdAtMs = clockMs(),
            ),
        )
        backpressureCounter.incrementAndGet()
        synchronized(lock) { activeNode = WheelNode.WORKER }
        return capsule
    }

    /**
     * Otomatik Kısa Devre (Short-Circuit Bypass):
     * Düğüm 1 tur içinde takılırsa, zaman aşımına uğrarsa veya boş dönerse merkez NPU o düğümü
     * sessizce atlayıp bir alt vitese düşerek tekerleği kesintisiz sürdürür.
     */
    suspend fun <T> executeNodeWithBypass(
        node: WheelNode,
        timeoutMs: Long = DEFAULT_PLANNER_BYPASS_TIMEOUT_MS,
        currentGear: WheelGear,
        block: suspend () -> T?,
    ): BypassResult<T> {
        synchronized(lock) { activeNode = node }
        var failureReason: String? = null
        val value: T? = try {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                block()
            }.also { out ->
                if (out == null) failureReason = "${node.labelTr} zaman aşımına uğradı veya boş yanıt döndü"
            }
        } catch (tce: TimeoutCancellationException) {
            failureReason = "${node.labelTr} ${timeoutMs} ms sınırını aştı"
            null
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            failureReason = "${node.labelTr} hatası: ${t.message?.take(160) ?: t.javaClass.simpleName}"
            null
        }

        if (value != null) {
            return BypassResult(
                value = value,
                bypassed = false,
                previousGear = currentGear,
                effectiveGear = currentGear,
            )
        }

        val reason = failureReason ?: "${node.labelTr} kısa devre ile atlandı"
        val effectiveGear = recordShortCircuitBypass(node, currentGear, reason)
        return BypassResult(
            value = null,
            bypassed = true,
            bypassedNode = node,
            previousGear = currentGear,
            effectiveGear = effectiveGear,
            reason = reason,
        )
    }

    suspend fun recordShortCircuitBypass(
        node: WheelNode,
        currentGear: WheelGear,
        reason: String,
    ): WheelGear {
        val nextGear = currentGear.stepDown()
        bypassCounter.incrementAndGet()
        publishToHub(
            node = node,
            kind = HubArtifactKind.ERROR,
            title = "Kısa Devre Bypass: ${node.labelTr}",
            content = "$reason -> ${currentGear.shortLabel} => ${nextGear.shortLabel}",
        )
        synchronized(lock) {
            activeNode = if (nextGear == WheelGear.GEAR_1_FAST) WheelNode.WORKER else WheelNode.DAG
        }
        return nextGear
    }

    fun stats(): BusStats = synchronized(lock) {
        BusStats(
            activeNode = activeNode,
            hubEntriesCount = hubEntries.size,
            hubRecallCount = hubRecallCounter.get(),
            ringHandoffCount = ringHandoffCounter.get(),
            backpressureCount = backpressureCounter.get(),
            shortCircuitBypassCount = bypassCounter.get(),
        )
    }

    fun clear() {
        synchronized(lock) {
            hubEntries.clear()
            ringLog.clear()
            activeNode = WheelNode.ROUTER
        }
        hubRecallCounter.set(0)
        ringHandoffCounter.set(0)
        backpressureCounter.set(0)
        bypassCounter.set(0)
    }

    private suspend fun embedTextInternal(
        text: String,
        role: OnnxEmbeddingEngine.EmbeddingRole,
        title: String?,
    ): FloatArray? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        embedderOverride?.let { fn ->
            return runCatching { fn(clean, role, title) }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
        val mgr = embeddingManager ?: return null
        return runCatching {
            val res = mgr.embedText(clean, role = role, documentTitle = title) ?: return@runCatching null
            if (res.vector.size >= targetDim && targetDim > 0) {
                OnDeviceEmbeddingManager.normalizeMatryoshka(res.vector, targetDim)
            } else {
                res.vector
            }
        }.getOrNull()
    }

    companion object {
        const val MAX_RING_PACKET_TOKENS = 1_500
        const val MAX_RING_PACKET_CHARS = 6_000
        const val MAX_SPOKE_RECALL_TOKENS = 800
        const val MAX_SPOKE_RECALL_CHARS = 3_200
        const val MAX_HUB_ENTRIES = 128
        const val MAX_RING_LOG = 64
        const val MAX_HUB_CONTENT_CHARS = 4_000
        const val DEFAULT_RECALL_TOP_K = 3
        const val RRF_K = 60
        const val DEFAULT_PLANNER_BYPASS_TIMEOUT_MS = 120_000L
    }
}
