package com.suarez.coder.context

import com.suarez.coder.memory.Bm25Scorer
import com.suarez.coder.memory.HybridMemorySearch
import com.suarez.coder.memory.HybridMemoryStore
import com.suarez.coder.memory.HybridTokenizer
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.memory.OnnxEmbeddingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.max

/**
 * Hibrit Başlangıç Kod Haritası (`BM25 + EmbeddingGemma 2 768-dim RRF k = 60`).
 *
 * - Dosyaları içerik SHA-256 hash'i / değişen dosya listesi üzerinden artımlı (incremental) indeksler;
 *   değişmeyen dosyaları asla tekrar embed etmez.
 * - Aktif model veya vektör boyutu (`modelId + dimension` imzası) değiştiğinde uyumsuz eski vektörleri
 *   otomatik temizleyip yeni imzayla yeniden kurar.
 * - Yeni görevde ajana en ilgili **Top-8** dosya/sembol özetini kısıtlama değil başlangıç ipucu olarak sunar.
 */
class HybridCodeRetriever(
    private val indexFile: File?,
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
    private val embedderOverride: (suspend (text: String, role: com.suarez.coder.memory.EmbeddingRole, title: String?) -> FloatArray?)? = null,
    private val signatureOverride: (() -> OnDeviceEmbeddingManager.IndexSignature)? = null,
) {
    /** Turn-0 ön-getirme ve embedding sayacı. Paylaşılan retriever'da ajan açıkça da geçirebilir. */
    @Volatile var impactTelemetry: com.suarez.coder.wheel.NpuImpactTelemetry? = null

    data class CodeFile(
        val path: String,
        val content: String,
        val contentHash: String = sha256Hex(content),
    )

    data class IndexedChunk(
        val startLine: Int,
        val endLine: Int,
        val text: String,
        val vector: FloatArray?,
    )

    private data class StoredFileEntry(
        val repoKey: String,
        val path: String,
        val contentHash: String,
        val symbols: List<String>,
        val summary: String,
        val chunks: List<IndexedChunk>,
        val updatedAt: Long,
    )

    data class IndexStats(
        val totalIndexedFiles: Int,
        val totalChunks: Int,
        val newlyEmbeddedFiles: Int,
        val skippedUnchangedFiles: Int,
        val indexResetDueToSignature: Boolean,
        val signature: OnDeviceEmbeddingManager.IndexSignature,
    )

    /** İndekslenmiş parçanın 1-tabanlı satır aralığı (windowed read_file ipucu). */
    data class LineRange(val startLine: Int, val endLine: Int)

    data class CodeMapHit(
        val path: String,
        val rrfScore: Double,
        val bm25Rank: Int?,
        val vectorRank: Int?,
        val cosineScore: Double?,
        val symbols: List<String>,
        val summary: String,
        val signals: List<String>,
        val matchedLineRanges: List<LineRange> = emptyList(),
    )

    data class RetrievalResult(
        val hits: List<CodeMapHit>,
        val indexedFiles: Int,
        val backendUsed: String,
        val latencyMs: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, StoredFileEntry>()
    private var loaded = false
    private var storedModelId: String = ""
    private var storedDim: Int = 0

    private fun entryKey(repoKey: String, path: String): String =
        "${HybridMemoryStore.normRepo(repoKey)}::${HybridMemoryStore.normPath(path)}"

    fun currentSignature(): OnDeviceEmbeddingManager.IndexSignature {
        signatureOverride?.let { return it() }
        embeddingManager?.let { return it.currentIndexSignature() }
        return OnDeviceEmbeddingManager.IndexSignature(
            modelId = "local",
            dimension = OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS,
        )
    }

    /**
     * Aktif `modelId + dimension` imzası değiştiyse uyumsuz eski vektörleri temizler.
     * @return temizleme yapıldıysa `true`.
     */
    fun syncSignature(sig: OnDeviceEmbeddingManager.IndexSignature = currentSignature()): Boolean = synchronized(lock) {
        load()
        resetIfSignatureChangedLocked(sig, forceSave = true)
    }

    private fun resetIfSignatureChangedLocked(
        sig: OnDeviceEmbeddingManager.IndexSignature,
        forceSave: Boolean,
    ): Boolean {
        val signatureMismatch = storedModelId.isNotBlank() &&
            (storedModelId != sig.modelId || (storedDim > 0 && storedDim != sig.dimension))
        val vectorDimMismatch = entries.values.any { entry ->
            entry.chunks.any { c -> c.vector != null && c.vector.isNotEmpty() && c.vector.size != sig.dimension }
        }
        storedModelId = sig.modelId
        storedDim = sig.dimension
        if (!signatureMismatch && !vectorDimMismatch) {
            if (forceSave) save()
            return false
        }
        entries.clear()
        if (forceSave) save()
        return true
    }

    /**
     * Yalnızca içeriği değişen veya yeni dosyaları embed eder; değişmeyen dosyaları atlar.
     */
    suspend fun indexFilesIncremental(
        repoKey: String,
        files: List<CodeFile>,
        changedPathsHint: Set<String> = emptySet(),
        pruneMissing: Boolean = true,
    ): IndexStats = withContext(Dispatchers.IO) {
        val normRepo = HybridMemoryStore.normRepo(repoKey)
        val normalizedHint = changedPathsHint.mapTo(HashSet()) { HybridMemoryStore.normPath(it) }
        val sig = currentSignature()
        val wasReset: Boolean
        val workList = ArrayList<CodeFile>()
        var skipped = 0
        var pruned = false

        synchronized(lock) {
            load()
            wasReset = resetIfSignatureChangedLocked(sig, forceSave = false)
            val normalizedFiles = files
                .map { it.copy(path = HybridMemoryStore.normPath(it.path)) }
                .filter { it.path.isNotBlank() && it.content.isNotBlank() }
                .take(MAX_INDEXABLE_FILES)

            val liveKeys = normalizedFiles.mapTo(HashSet()) { entryKey(normRepo, it.path) }
            if (pruneMissing && normRepo.isNotBlank()) {
                val iter = entries.entries.iterator()
                while (iter.hasNext()) {
                    val (k, v) = iter.next()
                    if (v.repoKey == normRepo && k !in liveKeys) {
                        iter.remove()
                        pruned = true
                    }
                }
            }

            for (file in normalizedFiles) {
                val key = entryKey(normRepo, file.path)
                val prev = entries[key]
                val hintChanged = file.path in normalizedHint
                val sameHash = prev != null && prev.contentHash == file.contentHash && !hintChanged
                val vecDimOk = prev != null && prev.chunks.all { it.vector == null || it.vector.size == sig.dimension }
                if (sameHash && vecDimOk) {
                    skipped++
                } else {
                    workList += file
                }
            }
            if (wasReset || pruned) save()
        }

        var newlyEmbedded = 0
        val newEntries = ArrayList<Pair<String, StoredFileEntry>>(workList.size)
        for (file in workList) {
            currentCoroutineContext().ensureActive()
            val symbols = SymbolParse.symbols(file.path, file.content)
                .map { it.name }
                .distinct()
                .take(MAX_SYMBOLS_PER_FILE)
            val summary = buildFileSummary(file.path, file.content, symbols)
            val rawChunks = SemanticIndex.chunks(file.path, file.content).take(MAX_CHUNKS_PER_FILE)
            val builtChunks = ArrayList<IndexedChunk>(rawChunks.size)
            for ((start, end, body) in rawChunks) {
                val clipped = body.take(MAX_CHUNK_CHARS)
                val vec = embedTextInternal(clipped, com.suarez.coder.memory.EmbeddingRole.DOCUMENT, file.path)
                builtChunks += IndexedChunk(
                    startLine = start,
                    endLine = end,
                    text = clipped.take(MAX_STORED_TEXT_CHARS),
                    vector = vec,
                )
            }
            if (builtChunks.isNotEmpty()) {
                newlyEmbedded++
                newEntries += entryKey(normRepo, file.path) to StoredFileEntry(
                    repoKey = normRepo,
                    path = file.path,
                    contentHash = file.contentHash,
                    symbols = symbols,
                    summary = summary,
                    chunks = builtChunks,
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }

        val totalFilesCount: Int
        val totalChunksCount: Int
        synchronized(lock) {
            load()
            for ((k, v) in newEntries) {
                entries[k] = v
            }
            enforceRepoCapLocked(normRepo)
            if (newEntries.isNotEmpty() || wasReset || pruned) {
                storedModelId = sig.modelId
                storedDim = sig.dimension
                save()
            }
            val scoped = entries.values.filter { normRepo.isBlank() || it.repoKey == normRepo }
            totalFilesCount = scoped.size
            totalChunksCount = scoped.sumOf { it.chunks.size }
        }

        IndexStats(
            totalIndexedFiles = totalFilesCount,
            totalChunks = totalChunksCount,
            newlyEmbeddedFiles = newlyEmbedded,
            skippedUnchangedFiles = skipped,
            indexResetDueToSignature = wasReset,
            signature = sig,
        )
    }

    /** `git diff` sonucunda silinen dosyaları artımlı olarak temizler. */
    fun removeFiles(repoKey: String, deletedPaths: Collection<String>): Int = synchronized(lock) {
        load()
        val normRepo = HybridMemoryStore.normRepo(repoKey)
        var removed = 0
        for (p in deletedPaths) {
            if (entries.remove(entryKey(normRepo, p)) != null) removed++
        }
        if (removed > 0) save()
        removed
    }

    /**
     * BM25 (kesin sembol/dosya eşleşmesi) + EmbeddingGemma 2 (`768-dim` anlamsal eşleşme)
     * + opsiyonel görsel sorgu vektörünü **RRF (`k = 60`)** ile birleştirip **Top-8** başlangıç kod haritasını döner.
     */
    suspend fun retrieveTopCodeMap(
        repoKey: String,
        query: String,
        topK: Int = DEFAULT_TOP_K,
        extraImageVectors: List<FloatArray> = emptyList(),
        attributeToTurnZero: Boolean = false,
        impactTelemetry: com.suarez.coder.wheel.NpuImpactTelemetry? = null,
    ): RetrievalResult = withContext(Dispatchers.IO) {
        val tel = impactTelemetry ?: this@HybridCodeRetriever.impactTelemetry
        val t0 = System.nanoTime()
        val normRepo = HybridMemoryStore.normRepo(repoKey)
        val sig = currentSignature()
        val scope = synchronized(lock) {
            load()
            resetIfSignatureChangedLocked(sig, forceSave = true)
            entries.values.filter { normRepo.isBlank() || it.repoKey == normRepo }.toList()
        }
        if (scope.isEmpty()) {
            return@withContext RetrievalResult(
                hits = emptyList(),
                indexedFiles = 0,
                backendUsed = "EMPTY",
                latencyMs = max(1L, (System.nanoTime() - t0) / 1_000_000L),
            )
        }

        var backendUsed = "BM25"
        val queryVec = if (query.isNotBlank()) {
            embedTextInternal(query, com.suarez.coder.memory.EmbeddingRole.QUERY, null, telemetry = tel)?.also {
                val accel = embeddingManager?.state?.value?.activeAccelerator?.shortLabel ?: "NPU"
                backendUsed = "BM25 + $accel (${it.size}-dim RRF)"
            }
        } else null

        // 1. BM25 sıralaması (sembol + dosya yolu + parça metni)
        val qTokens = HybridTokenizer.tokens(query)
        val bm25Rank: List<String> = if (qTokens.isEmpty()) emptyList() else {
            val docs = scope.map { entry ->
                val raw = buildString {
                    append(entry.path).append(' ').append(entry.path).append(' ')
                    if (entry.symbols.isNotEmpty()) {
                        val syms = entry.symbols.joinToString(" ")
                        append(syms).append(' ').append(syms).append(' ')
                    }
                    append(entry.summary).append(' ')
                    entry.chunks.forEach { append(it.text).append(' ') }
                }
                HybridTokenizer.tokens(raw)
            }
            val scores = Bm25Scorer(docs).scores(qTokens)
            scope.indices
                .filter { scores[it] > 0.0 }
                .sortedByDescending { scores[it] }
                .map { scope[it].path }
        }

        // 2. EmbeddingGemma 2 yoğun vektör sıralaması
        val cosineScores = LinkedHashMap<String, Double>()
        if (queryVec != null) {
            for (entry in scope) {
                val bestCos = entry.chunks.mapNotNull { c -> c.vector?.let { v -> OnDeviceEmbeddingManager.cosine(queryVec, v) } }
                    .maxOrNull() ?: continue
                if (bestCos > 0.0) {
                    cosineScores[entry.path] = bestCos
                }
            }
        }
        val vecRank: List<String> = cosineScores.entries
            .sortedByDescending { it.value }
            .map { it.key }

        // 3. Opsiyonel görsel vektör sıralaması
        val visualScores = LinkedHashMap<String, Double>()
        if (extraImageVectors.isNotEmpty()) {
            for (entry in scope) {
                val bestImg = extraImageVectors.maxOfOrNull { iv ->
                    entry.chunks.mapNotNull { c -> c.vector?.let { v -> OnDeviceEmbeddingManager.cosine(iv, v) } }
                        .maxOrNull() ?: 0.0
                } ?: 0.0
                if (bestImg > 0.0) visualScores[entry.path] = bestImg
            }
        }
        val visualRank: List<String> = visualScores.entries
            .sortedByDescending { it.value }
            .map { it.key }

        val rankings = listOf(bm25Rank, vecRank, visualRank).filter { it.isNotEmpty() }
        val fused: Map<String, Double> = if (rankings.isEmpty()) {
            scope.take(topK).mapIndexed { i, e -> e.path to (1.0 / (RRF_K + i + 1)) }.toMap()
        } else {
            HybridMemorySearch.rrf(rankings, k = RRF_K)
        }

        val bm25RankIdx = bm25Rank.withIndex().associate { it.value to (it.index + 1) }
        val vecRankIdx = vecRank.withIndex().associate { it.value to (it.index + 1) }
        val byPath = scope.associateBy { it.path }

        val hits = fused.entries
            .sortedByDescending { it.value }
            .take(topK.coerceIn(1, 16))
            .mapNotNull { (path, score) ->
                val entry = byPath[path] ?: return@mapNotNull null
                val signals = buildList {
                    if (path in bm25RankIdx) add("bm25")
                    if (path in vecRankIdx) add("embeddinggemma2")
                    if (path in visualScores) add("vision")
                }
                CodeMapHit(
                    path = path,
                    rrfScore = score,
                    bm25Rank = bm25RankIdx[path],
                    vectorRank = vecRankIdx[path],
                    cosineScore = cosineScores[path] ?: visualScores[path],
                    symbols = entry.symbols,
                    summary = entry.summary,
                    signals = signals,
                    matchedLineRanges = bestMatchedLineRanges(entry.chunks, queryVec),
                )
            }

        val result = RetrievalResult(
            hits = hits,
            indexedFiles = scope.size,
            backendUsed = backendUsed,
            latencyMs = max(1L, (System.nanoTime() - t0) / 1_000_000L),
        )
        if (tel != null && (query.isNotBlank() || attributeToTurnZero)) {
            tel.recordOperationLatency(result.latencyMs)
            if (attributeToTurnZero && result.hits.isNotEmpty()) {
                tel.recordTurn0PreFetch(
                    fileCount = result.hits.size,
                    lineRangeCount = result.hits.sumOf { it.matchedLineRanges.size },
                    paths = result.hits.map { it.path },
                    latencyMs = result.latencyMs,
                    recordLatencySample = false,
                )
            }
        }
        result
    }

    /** Verilen yoğun sorgu vektörüyle (ör. Vision Tower ekran görüntüsü vektörü) kod dosyalarını arar. */
    fun searchByVector(
        repoKey: String,
        queryVec: FloatArray,
        topK: Int = DEFAULT_TOP_K,
        pathFilter: ((String) -> Boolean)? = null,
    ): List<Pair<CodeMapHit, Double>> = synchronized(lock) {
        load()
        if (queryVec.isEmpty()) return emptyList()
        val normRepo = HybridMemoryStore.normRepo(repoKey)
        val scope = entries.values.filter {
            (normRepo.isBlank() || it.repoKey == normRepo) &&
                (pathFilter == null || pathFilter(it.path))
        }
        scope.mapNotNull { entry ->
            val best = entry.chunks
                .mapNotNull { c -> c.vector?.let { v -> OnDeviceEmbeddingManager.cosine(queryVec, v) } }
                .maxOrNull() ?: return@mapNotNull null
            val hit = CodeMapHit(
                path = entry.path,
                rrfScore = best,
                bm25Rank = null,
                vectorRank = null,
                cosineScore = best,
                symbols = entry.symbols,
                summary = entry.summary,
                signals = listOf("vision"),
                matchedLineRanges = bestMatchedLineRanges(entry.chunks, queryVec),
            )
            hit to best
        }.sortedByDescending { it.second }.take(topK)
    }

    fun stats(repoKey: String? = null): IndexStats = synchronized(lock) {
        load()
        val normRepo = repoKey?.let { HybridMemoryStore.normRepo(it) }.orEmpty()
        val scope = entries.values.filter { normRepo.isBlank() || it.repoKey == normRepo }
        IndexStats(
            totalIndexedFiles = scope.size,
            totalChunks = scope.sumOf { it.chunks.size },
            newlyEmbeddedFiles = 0,
            skippedUnchangedFiles = 0,
            indexResetDueToSignature = false,
            signature = currentSignature(),
        )
    }

    private suspend fun embedTextInternal(
        text: String,
        role: com.suarez.coder.memory.EmbeddingRole,
        title: String?,
        telemetry: com.suarez.coder.wheel.NpuImpactTelemetry? = impactTelemetry,
    ): FloatArray? {
        val overrideFn = embedderOverride
        val vec = if (overrideFn != null) {
            runCatching { overrideFn(text, role, title) }.getOrNull()
        } else {
            runCatching {
                embeddingManager?.embedText(text, role, documentTitle = title)?.vector
            }.getOrNull()
        }
        if (vec != null && vec.isNotEmpty()) telemetry?.recordEmbeddings(1)
        return vec
    }

    private fun enforceRepoCapLocked(normRepo: String) {
        if (normRepo.isBlank()) return
        val repoEntries = entries.values
            .filter { it.repoKey == normRepo }
            .sortedBy { it.updatedAt }
        val excess = repoEntries.size - MAX_INDEXABLE_FILES
        if (excess > 0) {
            repoEntries.take(excess).forEach { entries.remove(entryKey(normRepo, it.path)) }
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = indexFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        storedModelId = root.optString("modelId", "")
        storedDim = root.optInt("dim", 0)
        val arr = root.optJSONArray("files") ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = o.optString("path").trim()
            val repo = o.optString("repoKey")
            val hash = o.optString("hash")
            if (path.isBlank()) continue
            val symsArr = o.optJSONArray("symbols")
            val syms = if (symsArr == null) emptyList() else (0 until symsArr.length()).mapNotNull {
                symsArr.optString(it).takeIf { s -> s.isNotBlank() }
            }
            val chunksArr = o.optJSONArray("chunks")
            val chunks = if (chunksArr == null) emptyList() else (0 until chunksArr.length()).mapNotNull { idx ->
                val co = chunksArr.optJSONObject(idx) ?: return@mapNotNull null
                val vecRaw = co.optString("v", "").takeIf { it.isNotBlank() && it != "null" }
                IndexedChunk(
                    startLine = co.optInt("s", 1),
                    endLine = co.optInt("e", 1),
                    text = co.optString("t"),
                    vector = vecRaw?.let(::unpackVector),
                )
            }
            entries[entryKey(repo, path)] = StoredFileEntry(
                repoKey = repo,
                path = path,
                contentHash = hash,
                symbols = syms,
                summary = o.optString("summary"),
                chunks = chunks,
                updatedAt = o.optLong("updatedAt", 0L),
            )
        }
    }

    private fun save() {
        val f = indexFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val filesArr = JSONArray()
            entries.values.forEach { entry ->
                val chunksArr = JSONArray()
                entry.chunks.forEach { c ->
                    chunksArr.put(
                        JSONObject()
                            .put("s", c.startLine)
                            .put("e", c.endLine)
                            .put("t", c.text)
                            .put("v", c.vector?.let(::packVector) ?: JSONObject.NULL),
                    )
                }
                filesArr.put(
                    JSONObject()
                        .put("repoKey", entry.repoKey)
                        .put("path", entry.path)
                        .put("hash", entry.contentHash)
                        .put("symbols", JSONArray(entry.symbols))
                        .put("summary", entry.summary)
                        .put("chunks", chunksArr)
                        .put("updatedAt", entry.updatedAt),
                )
            }
            val body = JSONObject()
                .put("v", 1)
                .put("modelId", storedModelId)
                .put("dim", storedDim)
                .put("files", filesArr)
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
        const val RRF_K = 60
        const val DEFAULT_TOP_K = 8
        const val MAX_MATCHED_LINE_RANGES = 3

        /** Sorgu vektörüne en yakın parçaların satır aralıkları (vektör yoksa indeks sırasıyla ilk parçalar). */
        internal fun bestMatchedLineRanges(chunks: List<IndexedChunk>, queryVec: FloatArray?): List<LineRange> {
            if (chunks.isEmpty()) return emptyList()
            val ordered = if (queryVec != null && queryVec.isNotEmpty()) {
                chunks.sortedByDescending { c ->
                    c.vector?.let { OnDeviceEmbeddingManager.cosine(queryVec, it) } ?: Double.NEGATIVE_INFINITY
                }
            } else {
                chunks
            }
            return ordered.take(MAX_MATCHED_LINE_RANGES)
                .map { LineRange(it.startLine.coerceAtLeast(1), it.endLine.coerceAtLeast(it.startLine.coerceAtLeast(1))) }
        }
        const val MAX_INDEXABLE_FILES = 450
        const val MAX_CHUNKS_PER_FILE = 4
        const val MAX_SYMBOLS_PER_FILE = 12
        const val MAX_CHUNK_CHARS = 3_000
        const val MAX_STORED_TEXT_CHARS = 800
        const val DEFAULT_FILE_NAME = "hybrid_code_index.json"

        fun defaultFile(filesDir: File): File = File(File(filesDir, "memory"), DEFAULT_FILE_NAME)

        fun sha256Hex(text: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun formatStartingMapBlock(result: RetrievalResult): String {
            if (result.hits.isEmpty()) return ""
            return buildString {
                appendLine("## Hibrit Başlangıç Kod Haritası (Top-${result.hits.size} · BM25 + EmbeddingGemma 2 RRF k=$RRF_K, kısıtlama değil ipucu)")
                appendLine("Not: Bu liste hızlandırma amaçlı başlangıç haritasıdır; gerekirse repodaki diğer dosyaları da okuyabilirsin.")
                result.hits.forEach { hit ->
                    val sigText = if (hit.signals.isEmpty()) "bm25" else hit.signals.joinToString("+")
                    val symsText = if (hit.symbols.isNotEmpty()) " · semboller: ${hit.symbols.take(5).joinToString(", ")}" else ""
                    val cosText = hit.cosineScore?.let { " · cos=%.2f".format(java.util.Locale.US, it) } ?: ""
                    append("- `").append(hit.path).append("` [").append(sigText)
                    append(" | rrf=").append("%.3f".format(java.util.Locale.US, hit.rrfScore))
                    append(cosText).append(']').append(symsText).append('\n')
                    if (hit.summary.isNotBlank()) {
                        append("  ").append(hit.summary.take(160)).append('\n')
                    }
                }
            }.trimEnd()
        }

        private fun buildFileSummary(path: String, content: String, symbols: List<String>): String {
            val firstNonEmpty = content.lines()
                .map { it.trim() }
                .firstOrNull { line ->
                    line.isNotBlank() &&
                        !line.startsWith("package ") &&
                        !line.startsWith("import ") &&
                        !line.startsWith("/*") &&
                        !line.startsWith("*") &&
                        !line.startsWith("//")
                } ?: path
            val symPrefix = if (symbols.isNotEmpty()) "Semboller: ${symbols.take(5).joinToString(", ")} — " else ""
            return (symPrefix + firstNonEmpty).take(180)
        }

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
