package com.suarez.coder.wheel

import com.suarez.coder.memory.Bm25Scorer
import com.suarez.coder.policy.HarnessThresholds
import com.suarez.coder.memory.HybridTokenizer
import com.suarez.coder.memory.CoreEmbeddingBackend
import com.suarez.coder.memory.EmbeddingRole
import com.suarez.coder.mesh.FailureRootCauseExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * 3-Vitesli Eşmerkezli Çift Halka + Hiperçark Tekerlek Topolojisi (`SemanticWheelBus` v2):
 *
 * 1. **Çember Kablosu (Ring — En Yakın Komşu):** Düğümler arası devirde tam sohbet geçmişi yerine
 *    en fazla ~1.5k token'lık (`<= 6_000` krk) sıcak paket ([WheelHandoffPacket]) taşır.
 * 2. **Merkez NPU Kablosu (Spoke — ₺0 Uzak Bellek):** Her düğüm çıktısını (`intent`, `plan`, `patch`,
 *    `error`, `audit`) cihaz-içi NPU kara tahtasına `768-dim` vektörle (ve her zaman açık BM25 yedeğiyle)
 *    yazar; uzak düğümler [recallFromHub] ile ~800 token'lık gerçek niyet/kriter bağlamını çeker.
 * 3. **Ters Geri-Akış & Hata Kirişi (Backpressure & Chordal Failure Back-Edge):**
 *    - `LOCAL_DEFECT` (syntax, import, tek dosya tip/test hatası): Çember kenarından `VERIFIER → WORKER`.
 *    - `ARCHITECTURAL_DEFECT` (sözleşme uyumsuzluğu, çoklu dosya tasarım çakışması, ardışık 2 başarısız
 *      yerel düzeltme): `ROUTER`'ı atlayarak doğrudan `VERIFIER ⇢ PLANNER` [FailureChordPacket] yollar ve
 *      kök nedeni aynı anda NPU `L2` belleğine indeksler.
 * 4. **Hiperçark Paylaşımlı Önek Yayını (Hyper-Wheel Immutable Prefix Broadcast):**
 *    Dış halka işçileri ve Kör Denetçi başlatılmadan önce dondurulmuş, bayt-seviyesinde deterministik
 *    [WheelContextSnapshot] üretilerek aynı `prefixSha256` tüm paralel katılımcılara yayınlanır.
 * 5. **Otomatik Kısa Devre (Short-Circuit Bypass):** Takılan düğümü sessizce atlayıp bir alt vitese düşer.
 */
class SemanticWheelBus(
    private val embeddingManager: CoreEmbeddingBackend? = null,
    private val embedderOverride: (suspend (text: String, role: EmbeddingRole, title: String?) -> FloatArray?)? = null,
    private val targetDim: Int = CoreEmbeddingBackend.DEFAULT_TARGET_DIMS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    @Volatile var memoryMmu: NpuVirtualMemoryMmu? = null,
    @Volatile var impactTelemetry: NpuImpactTelemetry? = null,
    private val thresholds: HarnessThresholds = HarnessThresholds.DEFAULT,
) {

    enum class VerifierDefectClass {
        LOCAL_DEFECT,
        ARCHITECTURAL_DEFECT,
    }

    /** `VERIFIER ⇢ PLANNER` doğrudan Hata Kirişi paketi (`ROUTER` atlanır). */
    data class FailureChordPacket(
        val fromNode: WheelNode = WheelNode.VERIFIER,
        val toNode: WheelNode = WheelNode.PLANNER,
        val bypassedRouter: Boolean = true,
        val defectClass: VerifierDefectClass = VerifierDefectClass.ARCHITECTURAL_DEFECT,
        val brokenContract: String,
        val diffSummary: String,
        val fullErrorOrStacktrace: String,
        val affectedFiles: List<String>,
        val consecutiveLocalFailures: Int = 0,
        val rootCauseDigest: String = "",
        val l2HubEntryId: String? = null,
        val l2MemoryPageId: Int? = null,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        fun renderCompact(maxChars: Int = MAX_CHORD_PACKET_CHARS): String = buildString {
            appendLine("[HATA KİRİŞİ ${fromNode.name} ⇢ ${toNode.name} | ${defectClass.name} | YÖNLENDİRİCİ ATLANDI]")
            appendLine("Başarısız Sözleşme: ${brokenContract.trim().take(400)}")
            if (affectedFiles.isNotEmpty()) {
                appendLine("Etkilenen Dosyalar: ${affectedFiles.distinct().take(16).joinToString(", ")}")
            }
            if (consecutiveLocalFailures > 0) {
                appendLine("Ardışık Yerel Düzeltme Başarısızlığı: $consecutiveLocalFailures")
            }
            if (rootCauseDigest.isNotBlank()) {
                appendLine("Kök Neden Özeti:")
                appendLine(rootCauseDigest.trim().take(1_200))
            }
            if (diffSummary.isNotBlank()) {
                appendLine("Özet Diff:")
                appendLine(diffSummary.trim().take(1_800))
            }
            if (fullErrorOrStacktrace.isNotBlank()) {
                appendLine("Tam Hata / Stacktrace:")
                appendLine(fullErrorOrStacktrace.trim().take(2_800))
            }
        }.trim().take(maxChars)
    }

    sealed class VerifierFailureResolution {
        data class LocalBackEdge(
            val defectClass: VerifierDefectClass = VerifierDefectClass.LOCAL_DEFECT,
            val targetNode: WheelNode = WheelNode.WORKER,
            val capsule: SurgicalErrorCapsule,
        ) : VerifierFailureResolution()

        data class ArchitecturalChord(
            val defectClass: VerifierDefectClass = VerifierDefectClass.ARCHITECTURAL_DEFECT,
            val targetNode: WheelNode = WheelNode.PLANNER,
            val bypassedRouter: Boolean = true,
            val packet: FailureChordPacket,
        ) : VerifierFailureResolution()
    }

    /** Hiperçark dondurulmuş, bayt-kararlı önek anlık görüntüsü (KV-Cache uyumlu). */
    data class WheelContextSnapshot(
        val roundId: Int,
        val staticAgentPrefix: String,
        val deterministicL1ContractSummary: String,
        val deterministicTopKL2Hits: List<String>,
        val renderedSharedPrefix: String,
        val prefixSha256: String,
    ) {
        val estimatedTokens: Int
            get() = (renderedSharedPrefix.length + 3) / 4
    }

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
        val failureChordCount: Int = 0,
        val activePrefixHash: String = "",
        val snapshotBroadcastCount: Int = 0,
        val snapshotDeliveryCount: Int = 0,
        val snapshotReuseCount: Int = 0,
        val prefixCacheReuseRate: Double = 0.0,
    )

    private val lock = Any()
    private val hubEntries = ArrayList<HubEntry>()
    private val ringLog = ArrayList<WheelHandoffPacket>()
    private val chordLog = ArrayList<FailureChordPacket>()
    private var currentBroadcastSnapshot: WheelContextSnapshot? = null
    private val currentSnapshotRecipients = LinkedHashSet<String>()
    private val currentRecipientHashes = LinkedHashMap<String, String>()

    @Volatile
    var activeNode: WheelNode = WheelNode.ROUTER
        private set

    private val hubRecallCounter = AtomicInteger(0)
    private val ringHandoffCounter = AtomicInteger(0)
    private val backpressureCounter = AtomicInteger(0)
    private val bypassCounter = AtomicInteger(0)
    private val failureChordCounter = AtomicInteger(0)
    private val consecutiveLocalFailureCounter = AtomicInteger(0)
    private val snapshotRoundSeq = AtomicInteger(0)
    private val snapshotBroadcastCounter = AtomicInteger(0)
    private val snapshotDeliveryCounter = AtomicInteger(0)
    private val snapshotReuseCounter = AtomicInteger(0)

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
            role = EmbeddingRole.DOCUMENT,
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
            impactTelemetry?.recordOperationLatency(latencyMs)
            return HubRecallResult(emptyList(), "", usedVectorBackend = false, latencyMs = latencyMs, estimatedTokens = 0)
        }

        val cleanQuery = query.trim()
        val qVec = if (cleanQuery.isNotBlank()) {
            embedTextInternal(cleanQuery, EmbeddingRole.QUERY, null)
        } else null

        val cosById = HashMap<String, Double>()
        if (qVec != null && qVec.isNotEmpty()) {
            for (e in snapshot) {
                val ev = e.vector ?: continue
                if (ev.size != qVec.size) continue
                val cos = CoreEmbeddingBackend.cosine(qVec, ev)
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
        impactTelemetry?.recordOperationLatency(latencyMs)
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
            if (t is CancellationException) throw t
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

    /**
     * Kör Denetçi (`VERIFIER`) başarısızlığını iki sınıfa ayırır:
     * - [VerifierDefectClass.LOCAL_DEFECT]: syntax, import, tek dosya tip/test hatası.
     * - [VerifierDefectClass.ARCHITECTURAL_DEFECT]: sözleşme uyumsuzluğu, çoklu dosya tasarım çakışması
     *   veya ardışık 2+ başarısız yerel düzeltme turu.
     */
    fun classifyVerifierDefect(
        findings: List<String>,
        affectedFiles: List<String>,
        brokenContract: String = "",
        fullErrorOrStacktrace: String = "",
        consecutiveLocalFailures: Int = 0,
    ): VerifierDefectClass {
        if (consecutiveLocalFailures >= thresholds.semanticChordThreshold) {
            return VerifierDefectClass.ARCHITECTURAL_DEFECT
        }
        if (brokenContract.isNotBlank()) {
            return VerifierDefectClass.ARCHITECTURAL_DEFECT
        }
        // Only failure lines decide the class. Plain Gradle output also carries generic words such as "dependency"
        // or "interface" in task headers and progress lines, which made every red build look architectural.
        val combined = (findings + parsedErrorLines(fullErrorOrStacktrace)).joinToString("\n")
        if (CONTRACT_DEFECT_REGEX.containsMatchIn(combined)) {
            return VerifierDefectClass.ARCHITECTURAL_DEFECT
        }
        val distinctFiles = affectedFiles.map { NpuVirtualMemoryMmu.normalizeLedgerPath(it) }
            .filter { it.isNotBlank() }
            .distinct()
        if (distinctFiles.size >= 2 && MULTI_FILE_DESIGN_REGEX.containsMatchIn(combined)) {
            return VerifierDefectClass.ARCHITECTURAL_DEFECT
        }
        return VerifierDefectClass.LOCAL_DEFECT
    }

    /**
     * Geri Dönüş Hata Kirişi (Chordal Failure Back-Edge):
     * - `LOCAL_DEFECT` → Çember kenarından `VERIFIER → WORKER` [SurgicalErrorCapsule].
     * - `ARCHITECTURAL_DEFECT` → `ROUTER`'ı atlayarak **doğrudan `VERIFIER ⇢ PLANNER`**
     *   yapılandırılmış [FailureChordPacket] yollar ve aynı anda kök nedeni NPU `L2` belleğine indeksler.
     */
    suspend fun routeVerifierFailure(
        findings: List<String>,
        affectedFiles: List<String>,
        diffSummary: String = "",
        fullErrorOrStacktrace: String = "",
        brokenContract: String = "",
        consecutiveLocalFailures: Int? = null,
        round: Int = 1,
        queryForIntent: String = "",
    ): VerifierFailureResolution {
        val cleanFindings = findings.map { it.trim() }.filter { it.isNotBlank() }.take(12)
        val cleanFiles = affectedFiles.map { NpuVirtualMemoryMmu.normalizeLedgerPath(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .take(24)
        recordEpisodicFailureMatch(
            query = (cleanFindings + listOf(fullErrorOrStacktrace, brokenContract, queryForIntent))
                .joinToString("\n"),
        )
        val effectiveStreak = consecutiveLocalFailures ?: consecutiveLocalFailureCounter.get()
        val defectClass = classifyVerifierDefect(
            findings = cleanFindings,
            affectedFiles = cleanFiles,
            brokenContract = brokenContract,
            fullErrorOrStacktrace = fullErrorOrStacktrace,
            consecutiveLocalFailures = effectiveStreak,
        )

        if (defectClass == VerifierDefectClass.LOCAL_DEFECT) {
            consecutiveLocalFailureCounter.incrementAndGet()
            val capsule = emitBackpressure(
                findings = cleanFindings,
                affectedFiles = cleanFiles,
                buildOrTestEvidence = fullErrorOrStacktrace,
                round = round,
                queryForIntent = queryForIntent,
            )
            return VerifierFailureResolution.LocalBackEdge(
                defectClass = VerifierDefectClass.LOCAL_DEFECT,
                targetNode = WheelNode.WORKER,
                capsule = capsule,
            )
        }

        consecutiveLocalFailureCounter.set(0)
        val diagnosticSource = fullErrorOrStacktrace.ifBlank { cleanFindings.joinToString("\n") }
        val digest = FailureRootCauseExtractor.extract(diagnosticSource)
        val contractText = brokenContract.trim()
            .ifBlank { cleanFindings.firstOrNull().orEmpty().ifBlank { "Mimari / sözleşme uyumsuzluğu" } }
            .take(400)
        val cleanDiff = diffSummary.trim().take(2_400)
        val cleanTrace = fullErrorOrStacktrace.trim().take(4_000)

        val l2Body = buildString {
            appendLine("[ARCHITECTURAL_DEFECT]")
            appendLine("Başarısız Sözleşme: $contractText")
            if (cleanFiles.isNotEmpty()) appendLine("Dosyalar: ${cleanFiles.joinToString(", ")}")
            appendLine(digest)
            if (cleanDiff.isNotBlank()) appendLine("Diff Özeti:\n${cleanDiff.take(1_200)}")
            if (cleanTrace.isNotBlank()) appendLine("Stacktrace:\n${cleanTrace.take(2_000)}")
        }.trim()

        val hubEntry = publishToHub(
            node = WheelNode.VERIFIER,
            kind = HubArtifactKind.ERROR,
            title = "FailureChord: ${contractText.take(96)}",
            content = l2Body,
            files = cleanFiles,
        )
        val l2Page = memoryMmu?.indexArchitecturalFailureToL2(
            sourceLabel = cleanFiles.firstOrNull() ?: "FailureChord",
            rootCauseContent = l2Body,
            affectedFiles = cleanFiles,
            turnIndex = round,
        )

        val packet = FailureChordPacket(
            fromNode = WheelNode.VERIFIER,
            toNode = WheelNode.PLANNER,
            bypassedRouter = true,
            defectClass = VerifierDefectClass.ARCHITECTURAL_DEFECT,
            brokenContract = contractText,
            diffSummary = cleanDiff,
            fullErrorOrStacktrace = cleanTrace,
            affectedFiles = cleanFiles,
            consecutiveLocalFailures = effectiveStreak,
            rootCauseDigest = digest,
            l2HubEntryId = hubEntry.id,
            l2MemoryPageId = l2Page?.pageId,
            createdAtMs = clockMs(),
        )
        synchronized(lock) {
            chordLog += packet
            if (chordLog.size > MAX_RING_LOG) chordLog.removeAt(0)
            activeNode = WheelNode.PLANNER
        }
        failureChordCounter.incrementAndGet()
        return VerifierFailureResolution.ArchitecturalChord(
            defectClass = VerifierDefectClass.ARCHITECTURAL_DEFECT,
            targetNode = WheelNode.PLANNER,
            bypassedRouter = true,
            packet = packet,
        )
    }

    fun markVerifierPassed() {
        consecutiveLocalFailureCounter.set(0)
    }

    fun latestFailureChord(): FailureChordPacket? = synchronized(lock) { chordLog.lastOrNull() }

    fun chordHistory(): List<FailureChordPacket> = synchronized(lock) { chordLog.toList() }

    /**
     * Hiperçark Paylaşımlı Önek Yayını (`WheelContextSnapshot`):
     * Dış halkadaki paralel işçiler ve Kör Denetçi başlatılmadan önce dondurulmuş, bayt seviyesinde
     * deterministik bir önek (sabit `AgentPrompts` öneki + deterministik sıralı `L1` sözleşme özeti +
     * sabit sıralı Top-K NPU `L2` isabetleri) üretir.
     */
    suspend fun broadcastContextSnapshot(
        staticAgentPrefix: String,
        mmu: NpuVirtualMemoryMmu? = memoryMmu,
        query: String = "",
        topK: Int = DEFAULT_RECALL_TOP_K,
        explicitRoundId: Int? = null,
    ): WheelContextSnapshot {
        val cleanStatic = staticAgentPrefix.replace("\r\n", "\n").trimEnd()
        val effectiveMmu = mmu ?: memoryMmu
        val l1Summary = effectiveMmu?.ledger
            ?.renderDeterministicContractSummary(includeActiveLocks = false)
            .orEmpty()
            .replace("\r\n", "\n")
            .trim()

        val candidates = ArrayList<Pair<Long, String>>()
        val hubTotal = synchronized(lock) { hubEntries.size }
        if (hubTotal > 0 && topK > 0) {
            val hubRes = recallFromHub(
                query = query,
                topK = hubTotal,
                allowedKinds = setOf(
                    HubArtifactKind.INTENT,
                    HubArtifactKind.PLAN,
                    HubArtifactKind.ERROR,
                    HubArtifactKind.AUDIT,
                ),
                maxChars = MAX_SPOKE_RECALL_CHARS * 4,
            )
            for (hit in hubRes.hits) {
                val e = hit.entry
                val filesTag = if (e.files.isEmpty()) "" else " [${e.files.map { NpuVirtualMemoryMmu.normalizeLedgerPath(it) }.sorted().take(4).joinToString(",")}]"
                val cleanBody = e.content.replace("\r\n", "\n").replace('\n', ' ').trim().take(360)
                val line = "[${e.node.name}|${e.kind.tag}$filesTag] ${e.title}: $cleanBody"
                val quantized = if ("zaman" in hit.signals && hit.signals.size == 1) 0L else (hit.score * 1_000_000.0).toLong()
                candidates += quantized to line
            }
        }
        if (effectiveMmu != null && topK > 0) {
            val pageCount = effectiveMmu.stats().totalPages
            if (pageCount > 0) {
                val pageHits = effectiveMmu.searchMemoryPages(query = query, topK = pageCount)
                for (hit in pageHits) {
                    val cleanSnippet = hit.snippet.replace("\r\n", "\n").replace('\n', ' ').trim().take(240)
                    val line = "[L2-SAYFA|${hit.page.sourceLabel}|${hit.page.lineCount} satır] $cleanSnippet"
                    val quantized = if ("zaman" in hit.signals && hit.signals.size == 1) 0L else (hit.score * 1_000_000.0).toLong()
                    candidates += quantized to line
                }
            }
        }

        val sortedL2Lines = candidates
            .distinctBy { it.second }
            .sortedWith(compareByDescending<Pair<Long, String>> { it.first }.thenBy { it.second })
            .take(topK.coerceAtLeast(0))
            .map { it.second }

        val rendered = buildString {
            if (cleanStatic.isNotEmpty()) {
                append(cleanStatic)
                append("\n\n")
            }
            append("[HYPER-WHEEL SHARED CONTEXT SNAPSHOT v2]\n")
            if (l1Summary.isNotEmpty()) {
                append(l1Summary).append('\n')
            }
            append("[L2 NPU SABİT SIRALI ANLAMSAL HATIRLAMA]\n")
            if (sortedL2Lines.isEmpty()) {
                append("(boş)")
            } else {
                sortedL2Lines.forEachIndexed { idx, line ->
                    if (idx > 0) append('\n')
                    append(idx + 1).append(". ").append(line)
                }
            }
        }

        val sha = sha256Hex(rendered)
        val roundId = explicitRoundId ?: snapshotRoundSeq.incrementAndGet()
        val snapshot = WheelContextSnapshot(
            roundId = roundId,
            staticAgentPrefix = cleanStatic,
            deterministicL1ContractSummary = l1Summary,
            deterministicTopKL2Hits = sortedL2Lines,
            renderedSharedPrefix = rendered,
            prefixSha256 = sha,
        )
        synchronized(lock) {
            currentBroadcastSnapshot = snapshot
            currentSnapshotRecipients.clear()
            currentRecipientHashes.clear()
        }
        snapshotBroadcastCounter.incrementAndGet()
        return snapshot
    }

    /** Aynı turdaki paralel işçilere ve Kör Denetçi'ye dondurulmuş özdeş öneki teslim eder. */
    fun consumeBroadcastSnapshot(recipientId: String): WheelContextSnapshot? {
        val cleanRecipient = recipientId.trim().ifBlank { "worker" }
        synchronized(lock) {
            val snap = currentBroadcastSnapshot ?: return null
            snapshotDeliveryCounter.incrementAndGet()
            if (currentSnapshotRecipients.isNotEmpty()) {
                snapshotReuseCounter.incrementAndGet()
            }
            currentSnapshotRecipients += cleanRecipient
            currentRecipientHashes[cleanRecipient] = snap.prefixSha256
            return snap
        }
    }

    fun currentContextSnapshot(): WheelContextSnapshot? = synchronized(lock) { currentBroadcastSnapshot }

    fun recipientPrefixHashesForCurrentRound(): Map<String, String> = synchronized(lock) {
        LinkedHashMap(currentRecipientHashes)
    }

    fun stats(): BusStats = synchronized(lock) {
        val broadcasts = snapshotBroadcastCounter.get()
        val deliveries = snapshotDeliveryCounter.get()
        val reuses = snapshotReuseCounter.get()
        val reuseDenom = (deliveries - broadcasts).coerceAtLeast(0)
        val reuseRate = if (reuseDenom > 0) (reuses.toDouble() / reuseDenom.toDouble()).coerceIn(0.0, 1.0) else 0.0
        BusStats(
            activeNode = activeNode,
            hubEntriesCount = hubEntries.size,
            hubRecallCount = hubRecallCounter.get(),
            ringHandoffCount = ringHandoffCounter.get(),
            backpressureCount = backpressureCounter.get(),
            shortCircuitBypassCount = bypassCounter.get(),
            failureChordCount = failureChordCounter.get(),
            activePrefixHash = currentBroadcastSnapshot?.prefixSha256.orEmpty(),
            snapshotBroadcastCount = broadcasts,
            snapshotDeliveryCount = deliveries,
            snapshotReuseCount = reuses,
            prefixCacheReuseRate = reuseRate,
        )
    }

    fun clear() {
        synchronized(lock) {
            hubEntries.clear()
            ringLog.clear()
            chordLog.clear()
            currentBroadcastSnapshot = null
            currentSnapshotRecipients.clear()
            currentRecipientHashes.clear()
            activeNode = WheelNode.ROUTER
        }
        hubRecallCounter.set(0)
        ringHandoffCounter.set(0)
        backpressureCounter.set(0)
        bypassCounter.set(0)
        failureChordCounter.set(0)
        consecutiveLocalFailureCounter.set(0)
        snapshotRoundSeq.set(0)
        snapshotBroadcastCounter.set(0)
        snapshotDeliveryCounter.set(0)
        snapshotReuseCounter.set(0)
    }

    /**
     * Yeni hata metnini, kara tahtadaki geçmiş PATCH/ERROR vektörleriyle karşılaştırır.
     * Eşleşme yalnızca kosinüs [NpuImpactTelemetry.EPISODIC_COSINE_MIN] eşiğini geçerse sayılır.
     * Mevcut hub sayaçlarını artırmaz.
     */
    private suspend fun recordEpisodicFailureMatch(query: String) {
        val clean = query.trim()
        if (clean.isBlank() || impactTelemetry == null) return
        try {
            val t0 = System.nanoTime()
            val qVec = embedTextInternal(clean, EmbeddingRole.QUERY, null)
            val best = if (qVec == null || qVec.isEmpty()) {
                0.0
            } else {
                synchronized(lock) {
                    hubEntries.asSequence()
                        .filter {
                            it.kind == HubArtifactKind.PATCH || it.kind == HubArtifactKind.ERROR
                        }
                        .mapNotNull { entry ->
                            val vec = entry.vector ?: return@mapNotNull null
                            if (vec.size != qVec.size) return@mapNotNull null
                            CoreEmbeddingBackend.cosine(qVec, vec)
                        }
                        .maxOrNull() ?: 0.0
                }
            }
            val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
            impactTelemetry?.recordOperationLatency(latencyMs)
            if (best >= NpuImpactTelemetry.EPISODIC_COSINE_MIN) {
                impactTelemetry?.recordFailureChordEpisodicHit()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Telemetri tekerleği durdurmaz.
        }
    }

    private suspend fun embedTextInternal(
        text: String,
        role: EmbeddingRole,
        title: String?,
    ): FloatArray? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val overrideFn = embedderOverride
        val vec: FloatArray? = if (overrideFn != null) {
            runCatching { overrideFn(clean, role, title) }.getOrNull()?.takeIf { it.isNotEmpty() }
        } else {
            val mgr = embeddingManager
            if (mgr == null) {
                null
            } else {
                runCatching {
                    val res = mgr.embedCoreText(clean, role = role, documentTitle = title) ?: return@runCatching null
                    if (res.vector.size >= targetDim && targetDim > 0) {
                        CoreEmbeddingBackend.normalizeMatryoshka(res.vector, targetDim)
                    } else {
                        res.vector
                    }
                }.getOrNull()
            }
        }
        if (vec != null && vec.isNotEmpty()) impactTelemetry?.recordEmbeddings(1)
        return vec
    }

    companion object {
        const val MAX_RING_PACKET_TOKENS = 1_500
        const val MAX_RING_PACKET_CHARS = 6_000
        const val MAX_CHORD_PACKET_CHARS = 6_000
        const val MAX_SPOKE_RECALL_TOKENS = 800
        const val MAX_SPOKE_RECALL_CHARS = 3_200
        const val MAX_HUB_ENTRIES = 128
        const val MAX_RING_LOG = 64
        const val MAX_HUB_CONTENT_CHARS = 4_000
        const val DEFAULT_RECALL_TOP_K = 3
        const val RRF_K = 60
        const val DEFAULT_PLANNER_BYPASS_TIMEOUT_MS = 120_000L

        private val CONTRACT_DEFECT_REGEX = Regex(
            """SymbolContractGuard|imza/sembol ihlali|sözleşme|contract\s+mismatch|signature\s+mismatch|overrides\s+nothing|does\s+not\s+implement|ProofCarryingPatchGate|Değişmez\s+Kapısı|kırmızı\s+çizgi|allowAutoMerge|architectModel""",
            RegexOption.IGNORE_CASE,
        )
        private val MULTI_FILE_DESIGN_REGEX = Regex(
            """tasarım|design|mimari|architect|arayüz|interface|uyumsuz|mismatch|incompatib|çakış|conflict|bağımlılık|dependency|protocol|schema|şema|cross[- ]?file|çoklu\s+dosya""",
            RegexOption.IGNORE_CASE,
        )

        private val TASK_FAILED_LINE_REGEX = Regex("""> Task .+ FAILED""")

        /**
         * The failure lines of compiler or Gradle output: `e: ...`, `error:`, `FAILED`, `Caused by:`,
         * `> Task ... FAILED`, and any line naming an exception. Every other line is not a failure.
         */
        fun parsedErrorLines(output: String): List<String> =
            output.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && isFailureLine(it) }
                .toList()

        private fun isFailureLine(line: String): Boolean =
            line.startsWith("e: ") ||
                line.startsWith("error:") ||
                line.startsWith("FAILED") ||
                line.startsWith("Caused by:") ||
                TASK_FAILED_LINE_REGEX.matches(line) ||
                line.contains("Exception")

        fun sha256Hex(text: String): String =
            com.suarez.coder.util.Sha256.hex(text)
    }
}
