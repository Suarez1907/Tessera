package com.suarez.coder.wheel

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.memory.Bm25Scorer
import com.suarez.coder.memory.HybridTokenizer
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.memory.OnnxEmbeddingEngine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * L1 / L2 Semantik Sanal Bellek Yönetim Birimi (`NpuVirtualMemoryMmu`).
 *
 * - **L1 (Sıcak Tam Metin):** Son [DEFAULT_L1_RECENT_TURNS] (3) turun tüm araç çıktıları tam metin kalır.
 * - **L2 (NPU Sayfa Havuzu):** 3 turdan eski VE [DEFAULT_EVICT_MIN_CHARS] (`1.200`) karakterden uzun
 *   araç çıktıları sıkıştırma sınırında kayıpsız olarak L2 sayfa havuzuna aktarılır; L1'de yalnızca
 *   1 satırlık işaretçi kalır:
 *   `[SAYFA #N | dosya/araç | satır sayısı · read_memory_page(N) ile geri getir]`
 * - İdempotenttir: işaretçiye dönüşmüş satırlar yeniden sayfalanmaz.
 */
class NpuVirtualMemoryMmu(
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
    private val embedderOverride: (suspend (text: String, role: OnnxEmbeddingEngine.EmbeddingRole, title: String?) -> FloatArray?)? = null,
    private val targetDim: Int = OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    data class MemoryPage(
        val pageId: Int,
        val toolName: String,
        val sourceLabel: String,
        val fullContent: String,
        val lineCount: Int,
        val charCount: Int,
        val turnIndex: Int,
        val vector: FloatArray? = null,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        /** 1 satırlık L1 işaretçisi (< 140 karakter; `HistoryPruner.OLD_TOOL_RESULT_CHARS` altında). */
        fun pointerLine(): String =
            "[SAYFA #$pageId | $sourceLabel | $lineCount satır · read_memory_page($pageId) ile geri getir]"

        fun searchableText(): String = buildString {
            append(toolName).append(' ').append(sourceLabel).append(' ')
            append(fullContent.take(6_000))
        }
    }

    data class EvictionReport(
        val pagedCount: Int,
        val savedChars: Int,
        val pageIds: List<Int>,
    ) {
        val savedTokensEstimate: Int
            get() = savedChars / 4
    }

    data class PageSearchHit(
        val page: MemoryPage,
        val score: Double,
        val cosineScore: Double?,
        val snippet: String,
        val signals: List<String>,
    )

    data class MmuStats(
        val totalPages: Int,
        val totalSavedChars: Int,
        val recallHits: Int,
        val searchCalls: Int,
    )

    private val pages = ConcurrentHashMap<Int, MemoryPage>()
    private val nextPageId = AtomicInteger(1)
    private val savedCharsTotal = AtomicLong(0L)
    private val recallHitsCounter = AtomicInteger(0)
    private val searchCallsCounter = AtomicInteger(0)

    /**
     * Sıkıştırma sınırında uygun araç çıktılarını senkron olarak L2 havuzuna aktarır.
     * Son [keepRecentTurns] (3) turdaki veya `<= minChars` (`1.200` krk) çıktılar L1'de tam kalır.
     */
    fun evictEligibleToL2(
        history: MutableList<ChatMessage>,
        keepRecentTurns: Int = DEFAULT_L1_RECENT_TURNS,
        minChars: Int = DEFAULT_EVICT_MIN_CHARS,
        upToExclusive: Int = history.size,
    ): EvictionReport {
        if (history.isEmpty()) return EvictionReport(0, 0, emptyList())
        val limit = upToExclusive.coerceIn(0, history.size)
        if (limit == 0) return EvictionReport(0, 0, emptyList())

        val keep = keepRecentTurns.coerceAtLeast(1)
        val turns = assignTurns(history)
        val maxToolTurn = history.indices
            .filter { history[it] is ChatMessage.ToolResult }
            .maxOfOrNull { turns[it] } ?: 0
        if (maxToolTurn == 0) return EvictionReport(0, 0, emptyList())

        val minProtectedTurn = maxToolTurn - keep + 1
        var paged = 0
        var saved = 0
        val ids = ArrayList<Int>()

        for (i in 0 until limit) {
            val m = history[i] as? ChatMessage.ToolResult ?: continue
            if (turns[i] >= minProtectedTurn) continue
            val content = m.content
            if (content.length <= minChars) continue
            if (content.startsWith(POINTER_PREFIX)) continue

            val pageId = nextPageId.getAndIncrement()
            val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
            val label = extractSourceLabel(m.name, content)
            val page = MemoryPage(
                pageId = pageId,
                toolName = m.name,
                sourceLabel = label,
                fullContent = content,
                lineCount = lines,
                charCount = content.length,
                turnIndex = turns[i],
                vector = null,
                createdAtMs = clockMs(),
            )
            val pointer = page.pointerLine()
            if (pointer.length >= content.length) continue

            pages[pageId] = page
            history[i] = m.copy(content = pointer)
            val delta = content.length - pointer.length
            saved += delta
            paged++
            ids += pageId
        }
        if (saved > 0) savedCharsTotal.addAndGet(saved.toLong())
        return EvictionReport(pagedCount = paged, savedChars = saved, pageIds = ids)
    }

    /** L2 havuzuna aktarılan sayfaları cihaz-içi `768-dim` vektörle de indeksler (asenkron). */
    suspend fun evictEligibleToL2Async(
        history: MutableList<ChatMessage>,
        keepRecentTurns: Int = DEFAULT_L1_RECENT_TURNS,
        minChars: Int = DEFAULT_EVICT_MIN_CHARS,
        upToExclusive: Int = history.size,
    ): EvictionReport {
        val report = evictEligibleToL2(history, keepRecentTurns, minChars, upToExclusive)
        for (pid in report.pageIds) {
            val page = pages[pid] ?: continue
            val vec = embedTextInternal(
                text = page.searchableText(),
                role = OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT,
                title = page.sourceLabel,
            )
            if (vec != null) {
                pages[pid] = page.copy(vector = vec)
            }
        }
        return report
    }

    fun getPage(pageId: Int): MemoryPage? = pages[pageId]

    /** `read_memory_page(page_id)` aracı tarafından çağrılır; kayıpsız tam metni döndürür. */
    fun readMemoryPage(pageId: Int, startLine: Int? = null, endLine: Int? = null): String {
        val page = pages[pageId]
        if (page == null) {
            val available = pages.keys.sorted().take(20)
            return if (available.isEmpty()) {
                "SAYFA #$pageId bulunamadı (L2 sayfa havuzu boş)."
            } else {
                "SAYFA #$pageId bulunamadı. Mevcut sayfalar: ${available.joinToString(", ") { "#$it" }}"
            }
        }
        recallHitsCounter.incrementAndGet()
        if (startLine == null && endLine == null) {
            return "[SAYFA #${page.pageId} | ${page.sourceLabel} | ${page.lineCount} satır]\n${page.fullContent}"
        }
        val lines = page.fullContent.split('\n')
        val from = ((startLine ?: 1) - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val to = ((endLine ?: lines.size) - 1).coerceIn(from, (lines.size - 1).coerceAtLeast(0))
        val slice = lines.subList(from, to + 1).mapIndexed { idx, line -> "${from + idx + 1}: $line" }.joinToString("\n")
        return "[SAYFA #${page.pageId} | ${page.sourceLabel} | satır ${from + 1}-${to + 1}/${lines.size}]\n$slice"
    }

    /** `search_memory_pages(query, top_k)` — `768-dim` vektör + BM25 RRF ile L2 sayfalarını arar. */
    suspend fun searchMemoryPages(query: String, topK: Int = 3): List<PageSearchHit> {
        searchCallsCounter.incrementAndGet()
        val snapshot = pages.values.sortedBy { it.pageId }
        if (snapshot.isEmpty() || topK <= 0) return emptyList()

        val cleanQuery = query.trim()
        val qVec = if (cleanQuery.isNotBlank()) {
            embedTextInternal(cleanQuery, OnnxEmbeddingEngine.EmbeddingRole.QUERY, null)
        } else null

        if (qVec != null) {
            for (p in snapshot) {
                if (p.vector == null) {
                    val vec = embedTextInternal(p.searchableText(), OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT, p.sourceLabel)
                    if (vec != null) {
                        pages[p.pageId] = p.copy(vector = vec)
                    }
                }
            }
        }

        val current = pages.values.sortedBy { it.pageId }
        val cosById = HashMap<Int, Double>()
        if (qVec != null && qVec.isNotEmpty()) {
            for (p in current) {
                val pv = p.vector ?: continue
                if (pv.size != qVec.size) continue
                val cos = OnDeviceEmbeddingManager.cosine(qVec, pv)
                if (cos > 0.0) cosById[p.pageId] = cos
            }
        }
        val vectorRanking = current
            .filter { (cosById[it.pageId] ?: 0.0) > 0.0 }
            .sortedByDescending { cosById[it.pageId] ?: 0.0 }
            .map { it.pageId }

        val qTokens = HybridTokenizer.tokens(cleanQuery)
        val lexicalRanking = if (qTokens.isEmpty()) {
            emptyList()
        } else {
            val scorer = Bm25Scorer(current.map { HybridTokenizer.tokens(it.searchableText()) })
            val scores = scorer.scores(qTokens)
            current.indices
                .filter { scores[it] > 0.0 }
                .sortedByDescending { scores[it] }
                .map { current[it].pageId }
        }

        val fused = LinkedHashMap<Int, Double>()
        val rankings = listOf(vectorRanking, lexicalRanking).filter { it.isNotEmpty() }
        if (rankings.isNotEmpty()) {
            for (rankList in rankings) {
                for ((idx, id) in rankList.withIndex()) {
                    fused[id] = (fused[id] ?: 0.0) + 1.0 / (RRF_K + idx + 1)
                }
            }
        } else {
            current.sortedByDescending { it.pageId }.forEachIndexed { idx, p ->
                fused[p.pageId] = 1.0 / (RRF_K + idx + 1)
            }
        }

        val byId = current.associateBy { it.pageId }
        return fused.entries
            .sortedByDescending { it.value }
            .take(topK)
            .mapNotNull { (id, score) ->
                val page = byId[id] ?: return@mapNotNull null
                val signals = buildList {
                    if (id in vectorRanking) add("vektor")
                    if (id in lexicalRanking) add("bm25")
                    if (isEmpty()) add("zaman")
                }
                PageSearchHit(
                    page = page,
                    score = score,
                    cosineScore = cosById[id],
                    snippet = buildSnippet(page.fullContent, qTokens),
                    signals = signals,
                )
            }
    }

    suspend fun searchMemoryPagesFormatted(query: String, topK: Int = 3): String {
        val hits = searchMemoryPages(query, topK)
        if (hits.isEmpty()) return "L2 bellek havuzunda eşleşen sayfa bulunamadı."
        return buildString {
            appendLine("[L2 NPU BELLEK ARAMA SONUÇLARI (${hits.size})]")
            for (hit in hits) {
                val sigLabel = hit.signals.joinToString("+")
                appendLine(
                    "- ${hit.page.pointerLine()} (sinyal=$sigLabel, skor=${String.format(java.util.Locale.US, "%.3f", hit.score)})\n  Özet: ${hit.snippet}",
                )
            }
        }.trim()
    }

    fun stats(): MmuStats = MmuStats(
        totalPages = pages.size,
        totalSavedChars = savedCharsTotal.get().toInt().coerceAtLeast(0),
        recallHits = recallHitsCounter.get(),
        searchCalls = searchCallsCounter.get(),
    )

    fun clear() {
        pages.clear()
        nextPageId.set(1)
        savedCharsTotal.set(0L)
        recallHitsCounter.set(0)
        searchCallsCounter.set(0)
    }

    private fun assignTurns(messages: List<ChatMessage>): IntArray {
        val turns = IntArray(messages.size)
        var turn = 0
        var turnSawToolResult = false
        for (i in messages.indices) {
            when (val m = messages[i]) {
                is ChatMessage.User -> {
                    turn++
                    turnSawToolResult = false
                }
                is ChatMessage.Assistant -> {
                    if (turn == 0 || (turnSawToolResult && m.toolCalls.isNotEmpty())) {
                        turn++
                        turnSawToolResult = false
                    }
                }
                is ChatMessage.ToolResult -> {
                    if (turn == 0) turn = 1
                    turnSawToolResult = true
                }
                else -> Unit
            }
            turns[i] = turn
        }
        return turns
    }

    private fun extractSourceLabel(toolName: String, content: String): String {
        val head = content.take(1_024)
        val path = FILE_PATH_REGEX.find(head)?.value?.trim()
        val raw = when {
            !path.isNullOrBlank() && path.contains('.') -> path
            else -> toolName.trim().ifBlank { "tool" }
        }
        return if (raw.length <= MAX_LABEL_CHARS) raw else "…" + raw.takeLast(MAX_LABEL_CHARS - 1)
    }

    private fun buildSnippet(content: String, qTokens: List<String>): String {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return ""
        val hit = if (qTokens.isNotEmpty()) {
            lines.firstOrNull { line ->
                val folded = HybridTokenizer.fold(line)
                qTokens.any { tok -> tok.length >= 2 && folded.contains(tok) }
            }
        } else null
        return (hit ?: lines.first()).take(180)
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
        const val DEFAULT_L1_RECENT_TURNS = 3
        const val DEFAULT_EVICT_MIN_CHARS = 1_200
        const val POINTER_PREFIX = "[SAYFA #"
        private const val MAX_LABEL_CHARS = 44
        private const val RRF_K = 60
        private val FILE_PATH_REGEX = Regex("""[A-Za-z0-9_./-]+\.[A-Za-z0-9]{1,8}""")
    }
}
