package com.suarez.coder.memory

import com.suarez.coder.context.RepoDependencyGraph
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

/**
 * Zero-API-key tokenizer for code + Turkish/English prose. Splits snake_case and camelCase and folds Turkish
 * letters to ASCII so `Turn0ContextPacker`, `turn0_context_packer` and `turn0ContextPacker` meet on the same terms.
 */
object HybridTokenizer {
    private val WORD = Regex("[^\\p{L}\\p{N}_]+")

    fun words(text: String): List<String> = text.split(WORD).filter { it.isNotBlank() }

    fun foldChar(c: Char): Char = when (c) {
        'İ', 'I', 'ı', 'i' -> 'i'
        'Ş', 'ş' -> 's'
        'Ğ', 'ğ' -> 'g'
        'Ü', 'ü' -> 'u'
        'Ö', 'ö' -> 'o'
        'Ç', 'ç' -> 'c'
        else -> c.lowercaseChar()
    }

    fun fold(word: String): String {
        val sb = StringBuilder(word.length)
        for (c in word) {
            val f = foldChar(c)
            if (f.isLetterOrDigit() || f == '_') sb.append(f)
        }
        return sb.toString()
    }

    fun tokens(text: String): List<String> {
        val out = LinkedHashSet<String>()
        for (w in words(text)) {
            val whole = fold(w)
            if (whole.length > 1) out += whole
            if (w.contains('_')) {
                for (p in w.split('_')) if (p.length > 1) out += fold(p)
            }
            val camel = camelParts(w)
            if (camel.size > 1) for (p in camel) if (p.length > 1) out += fold(p)
        }
        return out.toList()
    }

    private fun camelParts(w: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var prev: Char? = null
        for (c in w) {
            if (prev != null && sb.isNotEmpty() && c.isUpperCase() && (prev.isLowerCase() || prev.isDigit())) {
                out += sb.toString()
                sb.setLength(0)
            }
            sb.append(c)
            prev = c
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return out
    }
}

/** Classic Okapi BM25 over the memory rows. Lexical only: no network, no embedding, no key. */
class Bm25Scorer(
    private val docs: List<List<String>>,
    private val k1: Double = 1.2,
    private val b: Double = 0.75,
) {
    private val tf: List<Map<String, Int>> = docs.map { d -> d.groupingBy { it }.eachCount() }
    private val df: Map<String, Int> = HashMap<String, Int>().also { m ->
        for (t in tf) for (term in t.keys) m.merge(term, 1, Int::plus)
    }
    private val lens: List<Int> = docs.map { it.size }
    private val avg: Double = if (lens.isEmpty()) 0.0 else lens.average()
    private val n: Int = docs.size

    fun idf(term: String): Double {
        val d = df[term] ?: 0
        return ln(1.0 + (n - d + 0.5) / (d + 0.5))
    }

    fun scores(query: List<String>): DoubleArray {
        val out = DoubleArray(n)
        if (n == 0 || avg <= 0.0) return out
        val terms = query.distinct()
        for (i in 0 until n) {
            var sum = 0.0
            val len = lens[i]
            for (term in terms) {
                val f = tf[i][term] ?: 0
                if (f == 0) continue
                sum += idf(term) * (f * (k1 + 1.0)) / (f + k1 * (1.0 - b + b * len / avg))
            }
            out[i] = sum
        }
        return out
    }
}

/**
 * Hybrid recall: BM25 (always on, $0) + optional vector signal + local code-graph proximity, fused with
 * Reciprocal Rank Fusion (k = 60). Only ACTIVE rows of the active repo survive, capped to topK and a char budget.
 */
object HybridMemorySearch {
    const val RRF_K = 60
    const val TOP_K = 5
    const val MAX_CHARS = 1800

    data class Hit(val entry: MemoryEntry, val score: Double, val signals: List<String>)

    fun kindShort(kind: MemoryKind): String = when (kind) {
        MemoryKind.ARCHITECTURAL_DECISION -> "KARAR"
        MemoryKind.BUG_TRAP_ROOT_CAUSE -> "TUZAK"
        MemoryKind.REPO_CONVENTION -> "KURAL"
        MemoryKind.USER_PREFERENCE -> "TERCİH"
    }

    fun search(
        entries: List<MemoryEntry>,
        repoKey: String,
        query: String,
        graph: RepoDependencyGraph? = null,
        activePaths: List<String> = emptyList(),
        vectorScores: Map<String, Double> = emptyMap(),
        now: Long = System.currentTimeMillis(),
        topK: Int = TOP_K,
        maxChars: Int = MAX_CHARS,
    ): List<Hit> {
        val key = HybridMemoryStore.normRepo(repoKey)
        val scope = entries.filter {
            HybridMemoryStore.normRepo(it.repoKey) == key && it.status == MemoryStatus.ACTIVE
        }
        if (scope.isEmpty()) return emptyList()

        val qTokens = HybridTokenizer.tokens(query)
        val lexical: List<String> = if (qTokens.isEmpty()) emptyList() else {
            val scorer = Bm25Scorer(scope.map { HybridTokenizer.tokens(indexText(it)) })
            val s = scorer.scores(qTokens)
            scope.indices.filter { s[it] > 0.0 }.sortedByDescending { s[it] }.map { scope[it].id }
        }
        val vector: List<String> = scope.map { it.id }
            .filter { (vectorScores[it] ?: 0.0) > 0.0 }
            .sortedByDescending { vectorScores[it] ?: 0.0 }
        val graphIds: List<String> = if (activePaths.isEmpty() && graph == null) emptyList() else {
            val scored = scope
                .map { it to (0.7 * proximity(it, activePaths, graph) + 0.3 * recency(it, now)) }
                .filter { it.second > 0.0 }
                .sortedByDescending { it.second }
                .map { it.first.id }
            scored
        }

        val rankings = listOf(lexical, vector, graphIds).filter { it.isNotEmpty() }
        val fused: Map<String, Double> = if (rankings.isEmpty()) {
            scope.sortedByDescending { it.createdAt }
                .mapIndexed { i, e -> e.id to 1.0 / (RRF_K + i + 1) }
                .toMap()
        } else rrf(rankings)

        val byId = scope.associateBy { it.id }
        val ordered = fused.entries
            .sortedByDescending { it.value }
            .mapNotNull { (id, score) -> byId[id]?.let { e -> e to score } }

        val out = ArrayList<Hit>()
        var used = 0
        for ((entry, score) in ordered) {
            if (out.size >= topK) break
            val line = render(entry, now)
            val need = line.length + if (out.isEmpty()) 0 else 1
            if (used + need <= maxChars) {
                out += Hit(entry, score, signalsOf(entry.id, lexical, vector, graphIds))
                used += need
                continue
            }
            // Sığmayan satır bütçeyi aşacağı için hiç eklenmez.
            break
        }
        return out
    }

    fun rrf(rankings: List<List<String>>, k: Int = RRF_K): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        for (list in rankings) {
            for ((i, id) in list.withIndex()) {
                out[id] = (out[id] ?: 0.0) + 1.0 / (k + i + 1)
            }
        }
        return out
    }

    /** Compact one-line form injected into the Turn-0 block. Never goes into the static system prefix. */
    fun render(entry: MemoryEntry, now: Long = System.currentTimeMillis()): String {
        val date = runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(entry.createdAt))
        }.getOrDefault("")
        val where = entry.relatedFiles.firstOrNull()
            ?: entry.tags.firstOrNull()
            ?: "-"
        val summary = if (entry.createdAt == 0L || entry.createdAt > now) entry.summary else entry.summary
        return "- [${kindShort(entry.kind)}|$date|$where] ${entry.title} — $summary"
    }

    fun indexText(e: MemoryEntry): String = buildString {
        append(e.title).append(' ').append(e.title).append(' ')
        append(e.summary).append(' ')
        if (e.tags.isNotEmpty()) append(e.tags.joinToString(" ")).append(' ')
        append(e.relatedFiles.joinToString(" "))
    }

    private fun signalsOf(id: String, lexical: List<String>, vector: List<String>, graph: List<String>): List<String> {
        val out = ArrayList<String>(3)
        if (id in lexical) out += "bm25"
        if (id in vector) out += "vektor"
        if (id in graph) out += "graf"
        return out
    }

    private fun proximity(entry: MemoryEntry, activePaths: List<String>, graph: RepoDependencyGraph?): Double {
        if (activePaths.isEmpty()) return 0.0
        val act = activePaths.map { HybridMemoryStore.normPath(it) }.filter { it.isNotBlank() }
        if (act.isEmpty()) return 0.0
        val actSet = act.toSet()
        val actDirs = act.map { it.substringBeforeLast('/', "") }.toSet()
        val actStems = act.map { it.substringAfterLast('/').substringBeforeLast('.') }.toSet()
        var best = 0.0
        for (raw in entry.relatedFiles) {
            val p = HybridMemoryStore.normPath(raw)
            if (p in actSet) {
                best = 1.0
                continue
            }
            val stem = p.substringAfterLast('/').substringBeforeLast('.')
            if (stem.isNotBlank() && stem in actStems) {
                if (best < 0.8) best = 0.8
                continue
            }
            if (p.substringBeforeLast('/', "") in actDirs && best < 0.5) best = 0.5
            else if (graph != null && graph.source(p) != null && best < 0.3) best = 0.3
        }
        return best
    }

    private fun recency(entry: MemoryEntry, now: Long): Double {
        val stamp = if (entry.lastRecalledAt > 0L) entry.lastRecalledAt else entry.createdAt
        if (stamp <= 0L) return 0.0
        val ageDays = ((now - stamp).coerceAtLeast(0L)).toDouble() / 86_400_000.0
        return exp(-ageDays / 30.0)
    }
}

/**
 * Turn-0 injection helper. The block is appended to the first user turn only (see `Turn0ContextPacker`); it is never
 * placed in the static system prefix, so the KV/prompt cache prefix stays byte-identical.
 */
object MemoryInjector {
    const val HEADER = "## Hafıza (bu repo)"
    const val MAX_ITEMS = 5
    const val MAX_CHARS = HybridMemorySearch.MAX_CHARS

    fun recall(
        store: HybridMemoryStore,
        repoKey: String,
        task: String,
        graph: RepoDependencyGraph? = null,
        activePaths: List<String> = emptyList(),
        vectorScores: Map<String, Double> = emptyMap(),
        now: Long = System.currentTimeMillis(),
        maxChars: Int = MAX_CHARS,
    ): List<String> {
        val hits = HybridMemorySearch.search(
            entries = store.entries(repoKey),
            repoKey = repoKey,
            query = task,
            graph = graph,
            activePaths = activePaths,
            vectorScores = vectorScores,
            now = now,
            topK = MAX_ITEMS,
            maxChars = maxChars,
        )
        if (hits.isEmpty()) return emptyList()
        store.recall(hits.map { it.entry.id }, now)
        return hits.map { HybridMemorySearch.render(it.entry, now) }
    }

    /**
     * Çapraz-modal Turn-0 hatırlama (0 API maliyeti):
     * Kullanıcı sohbete ekran görüntüsü yüklediğinde veya metin sorduğunda [MultimodalSemanticMemory]
     * üzerinden aynı 256-dim Matryoshka uzayında ilgili Kotlin/Compose dosyalarını, geçmiş UI hatalarını
     * ve tasarım kararlarını bulup `matchedFiles` + hatırlama satırları olarak döndürür.
     */
    suspend fun recallMultimodal(
        store: HybridMemoryStore,
        multimodal: MultimodalSemanticMemory?,
        repoKey: String,
        task: String,
        imageBytesList: List<ByteArray> = emptyList(),
        graph: RepoDependencyGraph? = null,
        activePaths: List<String> = emptyList(),
        now: Long = System.currentTimeMillis(),
        maxChars: Int = MAX_CHARS,
    ): Pair<List<String>, List<String>> {
        if (multimodal == null) {
            return recall(store, repoKey, task, graph, activePaths, emptyMap(), now, maxChars) to emptyList()
        }
        val entries = store.entries(repoKey)
        val cross = multimodal.searchCrossModal(
            repoKey = repoKey,
            queryText = task,
            queryImagesBytes = imageBytesList,
            memoryEntries = entries,
            graph = graph,
            topK = MAX_ITEMS,
        )
        val combinedPaths = (activePaths + cross.matchedFiles).distinct()
        val recalled = recall(
            store = store,
            repoKey = repoKey,
            task = task,
            graph = graph,
            activePaths = combinedPaths,
            vectorScores = cross.vectorScoresById,
            now = now,
            maxChars = maxChars,
        ).toMutableList()

        // Evrensel (UNIVERSAL) çapraz-repo prensipleri Turn-0 listesine otomatik aktar
        for (hit in cross.hits) {
            if (recalled.size >= MAX_ITEMS) break
            if (hit.item.scope != MultimodalSemanticMemory.MemoryScope.UNIVERSAL || hit.item.superseded) continue
            val line = "- [UNIVERSAL|${hit.item.relatedFiles.firstOrNull() ?: "genel"}] ${hit.item.title} — ${hit.item.summary.take(160)}"
            if (recalled.none { it.contains(hit.item.title) }) {
                recalled += line
            }
        }

        // Ekran görüntüsü eşleşen görsel/UI regresyon kayıtları varsa Turn-0 listesine ekle
        if (imageBytesList.isNotEmpty()) {
            for (hit in cross.hits) {
                if (recalled.size >= MAX_ITEMS) break
                val isVisualOrUi = hit.item.modality == MultimodalSemanticMemory.Modality.VISUAL_QA ||
                    hit.item.modality == MultimodalSemanticMemory.Modality.IMAGE ||
                    hit.item.relatedFiles.any { it.contains("/ui/") || it.endsWith("Screen.kt") }
                if (!isVisualOrUi) continue
                val line = "- [GÖRSEL|${hit.item.relatedFiles.firstOrNull() ?: "-"}] ${hit.item.title} — ${hit.item.summary.take(160)}"
                if (recalled.none { it.contains(hit.item.title) }) {
                    recalled += line
                }
            }
        }
        return recalled.take(MAX_ITEMS) to cross.matchedFiles
    }

    fun block(items: List<String>, maxChars: Int = MAX_CHARS): String {
        val lines = items.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(MAX_ITEMS)
        if (lines.isEmpty()) return ""
        var used = HEADER.length + 1
        val kept = ArrayList<String>()
        for (line in lines) {
            if (used + line.length + 1 > maxChars) break
            kept += line
            used += line.length + 1
        }
        if (kept.isEmpty()) return ""
        return (listOf(HEADER) + kept).joinToString("\n")
    }

    /**
     * Kendi kendini iyileştiren ders kaydı: mükerrer ve kapasite tavanını aşmayan tek satırlık
     * soyut kuralları [HybridMemoryStore] içine işler (Turn-0 hatırlamasında doğrudan görünür).
     */
    fun recordLesson(
        store: HybridMemoryStore,
        repoKey: String,
        title: String,
        summary: String,
        relatedFiles: List<String> = emptyList(),
        maxActivePerRepo: Int = 40,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val cleanRepo = repoKey.trim()
        val cleanTitle = MemoryEntry.clampSummary(title).take(90)
        val cleanSummary = MemoryEntry.clampSummary(summary)
        if (cleanRepo.isBlank() || cleanTitle.isBlank() || cleanSummary.isBlank()) return false

        val existing = store.entries(cleanRepo).filter { it.status == MemoryStatus.ACTIVE }
        val normNew = cleanSummary.lowercase().replace(Regex("[^a-z0-9çğıöşü ]"), " ").trim()
        if (existing.any { it.summary.lowercase().replace(Regex("[^a-z0-9çğıöşü ]"), " ").trim() == normNew }) {
            return false
        }
        if (existing.size >= maxActivePerRepo && existing.none { it.title.equals(cleanTitle, ignoreCase = true) }) {
            return false
        }
        store.upsertWithSupersede(
            MemoryEntry(
                id = "",
                repoKey = cleanRepo,
                kind = MemoryKind.BUG_TRAP_ROOT_CAUSE,
                title = cleanTitle,
                summary = cleanSummary,
                relatedFiles = relatedFiles.distinct().take(6),
                tags = listOf("post-mortem", "harness-v5"),
                confidence = 0.85,
                createdAt = now,
            ),
        )
        return true
    }
}
