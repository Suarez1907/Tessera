package com.suarez.coder.wheel

import com.suarez.coder.llm.ChatMessage
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Cihaz-içi NPU'nun (EmbeddingGemma 2 + semantik çark + L2 MMU) gerçek etkisini
 * görev bazında ve kümülatif olarak ölçer.
 *
 * Kalıcılık tek bir küçük JSON dosyasıdır (`filesDir/npu_impact_telemetry.json`).
 * Süreç içinde [shared] tek örneği kullanır; böylece paralel ajanlar aynı dosyayı
 * ezmez. Birim testler kendi örneğini kurar ve paylaşılan örneğe dokunmaz.
 *
 * Tasarruf tahmini bilinçli olarak tutumludur:
 * - Bulut arama turu, yalnızca NPU turn-0'da dosya verdiyse **ve** turda
 *   `list_files` / `rg_search` (ve telefon karşılıkları `github_get_tree` /
 *   `github_search_code`) hiç çağrılmadıysa sayılır. Payda [FILES_PER_CLOUD_SEARCH_TURN]
 *   (4 dosya = 1 tur). Payda 0 ise sonuç 0'dır.
 * - Kaçınılan input token: ön-getirilen dosya başına [TOKENS_PER_PREFETCHED_FILE]
 *   (tam dosya okumasından düşük) artı L2 sayfalamanın `savedChars / 4` değeri.
 * - Ortalamalar örnek sayısı 0 iken 0.0 döner; bölme yapılmaz.
 */
class NpuImpactTelemetry(
    storeFile: File? = null,
) {
    private val lock = Any()
    private var storeFile: File? = storeFile

    private var npuPreFetchHits: Long = 0
    private var estimatedCloudSearchTurnsSaved: Long = 0
    private var estimatedInputTokensSaved: Long = 0
    private var failureChordEpisodicHits: Long = 0
    private var totalNpuLatencyMs: Long = 0
    private var npuLatencySamples: Long = 0
    private var totalKvCachePercent: Long = 0
    private var kvCacheSamples: Long = 0
    private var totalNpuEmbeddings: Long = 0
    private var embeddingsSinceSave: Int = 0

    private var open: OpenRun? = null
    private var lastRun: RunSnapshot? = null

    @Volatile
    var onChanged: ((Snapshot) -> Unit)? = null

    init {
        val file = storeFile
        if (file != null && file.isFile) {
            synchronized(lock) {
                runCatching { applyJsonLocked(file.readText()) }
            }
        }
    }

    /** Dosya henüz bağlanmadıysa JSON'u yükler. Zaten bir dosya varsa onu korur. */
    fun attachStore(file: File) {
        synchronized(lock) {
            if (storeFile != null) return
            storeFile = file
            if (file.isFile) {
                runCatching { applyJsonLocked(file.readText()) }
            }
        }
    }

    /**
     * Yeni bir görev penceresi açar. Açık pencere varsa onu bozmaz; böylece VPS ipucu
     * üretimi ile hemen ardından gelen ajan turu aynı ölçümü paylaşır.
     */
    fun beginRun() {
        mutate {
            if (open == null) open = OpenRun()
        }
    }

    /**
     * Turn-0'da NPU'nun top-K dosya / satır aralığı verdiği bir görevi kaydeder.
     * Aynı açık turda tekrar çağrı hit sayacını bir kez artırır; dosya sayısı en yükseği tutar.
     */
    fun recordTurn0PreFetch(
        fileCount: Int,
        lineRangeCount: Int = 0,
        paths: List<String> = emptyList(),
        latencyMs: Long = 0L,
        recordLatencySample: Boolean = false,
    ) {
        if (fileCount <= 0) return
        mutate(persist = true) {
            val run = open ?: OpenRun().also { open = it }
            if (!run.prefetchCommitted) {
                run.prefetchCommitted = true
                npuPreFetchHits += 1
            }
            if (fileCount > run.prefetchedFiles) run.prefetchedFiles = fileCount
            if (lineRangeCount > run.lineRanges) run.lineRanges = lineRangeCount
            val ms = latencyMs.coerceAtLeast(0L)
            if (ms > run.prefetchLatencyMs) run.prefetchLatencyMs = ms
            for (raw in paths) {
                val norm = NpuVirtualMemoryMmu.normalizeLedgerPath(raw)
                if (norm.isNotBlank()) run.paths += norm
            }
            if (recordLatencySample) addLatencyLocked(ms)
        }
    }

    /** Bir NPU işleminin duvar saati süresi. Örnek sayısı burada artar. */
    fun recordOperationLatency(latencyMs: Long) {
        val ms = if (latencyMs < 0L) 0L else latencyMs
        mutate { addLatencyLocked(ms) }
    }

    /** Başarılı cihaz-içi embedding çağrısı. */
    fun recordEmbeddings(count: Int) {
        if (count <= 0) return
        mutate(persist = false) {
            totalNpuEmbeddings += count.toLong()
            open?.embeddings = (open?.embeddings ?: 0) + count
            embeddingsSinceSave += count
            if (embeddingsSinceSave >= EMBED_SAVE_BATCH) {
                embeddingsSinceSave = 0
                persistLocked()
            }
        }
    }

    /**
     * L2 sayfalamanın kısalttığı karakterler. Token = `savedChars / 4`.
     * Kümülatife hemen yazılır; tur kapanışında ikinci kez eklenmez.
     */
    fun recordL2Paging(savedChars: Int) {
        val chars = savedChars.coerceAtLeast(0)
        if (chars <= 0) return
        mutate(persist = true) {
            estimatedInputTokensSaved += (chars / 4).toLong()
            open?.let { it.l2SavedChars += chars }
        }
    }

    /** Derleme/test hatasının geçmiş bir düzeltmeyle vektör benzerliği eşleşmesi. */
    fun recordFailureChordEpisodicHit() {
        mutate(persist = true) {
            failureChordEpisodicHits += 1
            open?.let { it.episodicHits += 1 }
        }
    }

    /**
     * `list_files` / `rg_search` (ve telefon karşılıkları) görüldüğünde açık turun
     * bulut-arama sayacını artırır. Açık tur yoksa yok sayılır.
     */
    fun noteToolCall(name: String) {
        if (!isCloudSearchTool(name)) return
        mutate {
            open?.let { it.cloudSearchCalls += 1 }
        }
    }

    /**
     * Açık turu kapatır, tutumlu tur/token tahminini kümülatife ekler ve KV-cache
     * örneğini (0..100) ortalamaya katar. İkinci çağrı yeni bir şey eklemez.
     */
    fun endRun(kvCachePercent: Int? = null): Seal {
        var fresh = false
        val snap = mutate(persist = true) {
            val run = open
            if (run == null) return@mutate
            fresh = true
            val sealed = sealOpenLocked(run, kvCachePercent)
            lastRun = sealed
            open = null
        }
        val run = if (fresh) snap.lastRun else null
        return Seal(run = run, freshlySealed = fresh)
    }

    fun save() {
        synchronized(lock) { persistLocked() }
    }

    fun snapshot(): Snapshot = synchronized(lock) { snapshotLocked() }

    fun liveSnapshot(): Snapshot = snapshot()

    private fun addLatencyLocked(ms: Long) {
        totalNpuLatencyMs += ms
        npuLatencySamples += 1
    }

    private fun sealOpenLocked(run: OpenRun, kvCachePercent: Int?): RunSnapshot {
        val sealed = run.toSnapshot()
        estimatedCloudSearchTurnsSaved += sealed.cloudTurnsSaved
        estimatedInputTokensSaved += sealed.zeroTurnTokens
        val kv = kvCachePercent?.takeIf { it in 0..100 }
        if (kv != null) {
            totalKvCachePercent += kv.toLong()
            kvCacheSamples += 1
        }
        return if (kv != null) sealed.copy(kvCachePercent = kv) else sealed
    }

    private fun snapshotLocked(): Snapshot {
        val openSnap = open?.toSnapshot()
        return Snapshot(
            npuPreFetchHits = npuPreFetchHits,
            estimatedCloudSearchTurnsSaved = estimatedCloudSearchTurnsSaved,
            estimatedInputTokensSaved = estimatedInputTokensSaved,
            failureChordEpisodicHits = failureChordEpisodicHits,
            avgNpuLatencyMs = average(totalNpuLatencyMs.toDouble(), npuLatencySamples),
            avgKvCachePercent = average(totalKvCachePercent.toDouble(), kvCacheSamples),
            totalNpuEmbeddings = totalNpuEmbeddings,
            npuLatencySamples = npuLatencySamples,
            kvCacheSamples = kvCacheSamples,
            lastRun = lastRun,
            openRun = openSnap,
        )
    }

    private fun mutate(persist: Boolean = false, block: () -> Unit): Snapshot {
        val snap = synchronized(lock) {
            block()
            if (persist) persistLocked()
            snapshotLocked()
        }
        dispatch(snap)
        return snap
    }

    private fun dispatch(snap: Snapshot) {
        val listener = onChanged ?: return
        runCatching { listener(snap) }
    }

    private fun persistLocked() {
        val file = storeFile ?: return
        val text = toJsonLocked().toString()
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }
    }

    private fun toJsonLocked(): JSONObject {
        val root = JSONObject()
            .put("v", 1)
            .put("npuPreFetchHits", npuPreFetchHits)
            .put("estimatedCloudSearchTurnsSaved", estimatedCloudSearchTurnsSaved)
            .put("estimatedInputTokensSaved", estimatedInputTokensSaved)
            .put("failureChordEpisodicHits", failureChordEpisodicHits)
            .put("totalNpuLatencyMs", totalNpuLatencyMs)
            .put("npuLatencySamples", npuLatencySamples)
            .put("totalKvCachePercent", totalKvCachePercent)
            .put("kvCacheSamples", kvCacheSamples)
            .put("totalNpuEmbeddings", totalNpuEmbeddings)
        lastRun?.let { root.put("lastRun", it.toJson()) }
        return root
    }

    private fun applyJsonLocked(raw: String) {
        val root = JSONObject(raw)
        npuPreFetchHits = root.optLong("npuPreFetchHits", 0L).coerceAtLeast(0L)
        estimatedCloudSearchTurnsSaved = root.optLong("estimatedCloudSearchTurnsSaved", 0L).coerceAtLeast(0L)
        estimatedInputTokensSaved = root.optLong("estimatedInputTokensSaved", 0L).coerceAtLeast(0L)
        failureChordEpisodicHits = root.optLong("failureChordEpisodicHits", 0L).coerceAtLeast(0L)
        totalNpuLatencyMs = root.optLong("totalNpuLatencyMs", 0L).coerceAtLeast(0L)
        npuLatencySamples = root.optLong("npuLatencySamples", 0L).coerceAtLeast(0L)
        totalKvCachePercent = root.optLong("totalKvCachePercent", 0L).coerceAtLeast(0L)
        kvCacheSamples = root.optLong("kvCacheSamples", 0L).coerceAtLeast(0L)
        totalNpuEmbeddings = root.optLong("totalNpuEmbeddings", 0L).coerceAtLeast(0L)
        lastRun = root.optJSONObject("lastRun")?.let { RunSnapshot.fromJson(it) }
        open = null
    }

    private class OpenRun {
        var prefetchCommitted: Boolean = false
        var prefetchedFiles: Int = 0
        var lineRanges: Int = 0
        var prefetchLatencyMs: Long = 0
        var cloudSearchCalls: Int = 0
        var l2SavedChars: Int = 0
        var episodicHits: Int = 0
        var embeddings: Int = 0
        val paths: MutableSet<String> = LinkedHashSet()

        fun toSnapshot(): RunSnapshot {
            val turns = estimateCloudSearchTurnsSaved(prefetchedFiles, cloudSearchCalls)
            val zero = estimateZeroTurnTokens(prefetchedFiles, cloudSearchCalls)
            val l2Tokens = (l2SavedChars.coerceAtLeast(0) / 4).toLong()
            val tokens = zero + l2Tokens
            val badge = badgeLine(
                prefetchedFiles = prefetchedFiles,
                latencyMs = prefetchLatencyMs,
                tokensSaved = tokens,
                episodicHits = episodicHits,
                l2Tokens = l2Tokens,
            )
            return RunSnapshot(
                prefetchedFiles = prefetchedFiles,
                lineRanges = lineRanges,
                latencyMs = prefetchLatencyMs,
                cloudSearchCalls = cloudSearchCalls,
                cloudTurnsSaved = turns,
                zeroTurnTokens = zero,
                l2Tokens = l2Tokens,
                episodicHits = episodicHits,
                embeddings = embeddings,
                assisted = badge != null,
                badgeLine = badge,
            )
        }
    }

    data class RunSnapshot(
        val prefetchedFiles: Int = 0,
        val lineRanges: Int = 0,
        val latencyMs: Long = 0,
        val cloudSearchCalls: Int = 0,
        val cloudTurnsSaved: Long = 0,
        val zeroTurnTokens: Long = 0,
        val l2Tokens: Long = 0,
        val episodicHits: Int = 0,
        val embeddings: Int = 0,
        val kvCachePercent: Int? = null,
        val assisted: Boolean = false,
        val badgeLine: String? = null,
    ) {
        val tokensSaved: Long get() = zeroTurnTokens + l2Tokens

        fun toJson(): JSONObject = JSONObject()
            .put("prefetchedFiles", prefetchedFiles)
            .put("lineRanges", lineRanges)
            .put("latencyMs", latencyMs)
            .put("cloudSearchCalls", cloudSearchCalls)
            .put("cloudTurnsSaved", cloudTurnsSaved)
            .put("zeroTurnTokens", zeroTurnTokens)
            .put("l2Tokens", l2Tokens)
            .put("episodicHits", episodicHits)
            .put("embeddings", embeddings)
            .put("assisted", assisted)
            .put("kvCachePercent", kvCachePercent ?: JSONObject.NULL)

        companion object {
            fun fromJson(o: JSONObject): RunSnapshot {
                val prefetched = o.optInt("prefetchedFiles", 0).coerceAtLeast(0)
                val latency = o.optLong("latencyMs", 0L).coerceAtLeast(0L)
                val zero = o.optLong("zeroTurnTokens", 0L).coerceAtLeast(0L)
                val l2 = o.optLong("l2Tokens", 0L).coerceAtLeast(0L)
                val episodic = o.optInt("episodicHits", 0).coerceAtLeast(0)
                val kv = if (o.has("kvCachePercent") && !o.isNull("kvCachePercent")) {
                    o.optInt("kvCachePercent").takeIf { it in 0..100 }
                } else null
                val badge = badgeLine(prefetched, latency, zero + l2, episodic, l2)
                return RunSnapshot(
                    prefetchedFiles = prefetched,
                    lineRanges = o.optInt("lineRanges", 0).coerceAtLeast(0),
                    latencyMs = latency,
                    cloudSearchCalls = o.optInt("cloudSearchCalls", 0).coerceAtLeast(0),
                    cloudTurnsSaved = o.optLong("cloudTurnsSaved", 0L).coerceAtLeast(0L),
                    zeroTurnTokens = zero,
                    l2Tokens = l2,
                    episodicHits = episodic,
                    embeddings = o.optInt("embeddings", 0).coerceAtLeast(0),
                    kvCachePercent = kv,
                    assisted = badge != null,
                    badgeLine = badge,
                )
            }
        }
    }

    data class Snapshot(
        val npuPreFetchHits: Long = 0,
        val estimatedCloudSearchTurnsSaved: Long = 0,
        val estimatedInputTokensSaved: Long = 0,
        val failureChordEpisodicHits: Long = 0,
        val avgNpuLatencyMs: Double = 0.0,
        val avgKvCachePercent: Double = 0.0,
        val totalNpuEmbeddings: Long = 0,
        val npuLatencySamples: Long = 0,
        val kvCacheSamples: Long = 0,
        val lastRun: RunSnapshot? = null,
        val openRun: RunSnapshot? = null,
    ) {
        /** Kapanmış turlar + açık turun henüz yazılmamış tahmini. L2 token'ı zaten kümülatiftedir. */
        val liveCloudSearchTurnsSaved: Long
            get() = estimatedCloudSearchTurnsSaved + (openRun?.cloudTurnsSaved ?: 0L)

        val liveInputTokensSaved: Long
            get() = estimatedInputTokensSaved + (openRun?.zeroTurnTokens ?: 0L)
    }

    data class Seal(
        val run: RunSnapshot?,
        val freshlySealed: Boolean,
    )

    companion object {
        const val FILES_PER_CLOUD_SEARCH_TURN = 4
        const val TOKENS_PER_PREFETCHED_FILE = 3_000L
        const val EPISODIC_COSINE_MIN = 0.72
        const val BADGE_NOTICE_PREFIX = "[[NPU_IMPACT]] "
        private const val EMBED_SAVE_BATCH = 16

        /** Bulut arama sayılan araçlar. Telefon tarafındaki ağaç/arama karşılıkları da tutumlu sayılır. */
        val CLOUD_SEARCH_TOOLS: Set<String> = setOf(
            "list_files",
            "rg_search",
            "github_get_tree",
            "github_search_code",
        )

        private val sharedLock = Any()

        @Volatile
        private var processShared: NpuImpactTelemetry? = null

        fun shared(storeFile: File?): NpuImpactTelemetry {
            processShared?.let { existing ->
                if (storeFile != null) existing.attachStore(storeFile)
                return existing
            }
            return synchronized(sharedLock) {
                processShared?.let { existing ->
                    if (storeFile != null) existing.attachStore(storeFile)
                    return existing
                }
                NpuImpactTelemetry(storeFile).also { processShared = it }
            }
        }

        fun isCloudSearchTool(name: String): Boolean = name.trim() in CLOUD_SEARCH_TOOLS

        /**
         * Örnek sayısı 0 veya payda 0 iken 0 döner. NaN/Infinity üretilmez.
         */
        fun average(total: Double, samples: Long): Double {
            if (samples <= 0L) return 0.0
            if (total.isNaN() || total.isInfinite()) return 0.0
            val value = total / samples.toDouble()
            return if (value.isNaN() || value.isInfinite()) 0.0 else value
        }

        fun estimateCloudSearchTurnsSaved(
            prefetchedFiles: Int,
            cloudSearchCalls: Int,
            filesPerTurn: Int = FILES_PER_CLOUD_SEARCH_TURN,
        ): Long {
            if (prefetchedFiles <= 0 || cloudSearchCalls > 0 || filesPerTurn <= 0) return 0L
            return prefetchedFiles.toLong() / filesPerTurn.toLong()
        }

        fun estimateZeroTurnTokens(prefetchedFiles: Int, cloudSearchCalls: Int): Long {
            if (prefetchedFiles <= 0 || cloudSearchCalls > 0) return 0L
            return prefetchedFiles.toLong() * TOKENS_PER_PREFETCHED_FILE
        }

        fun formatTokensCompact(tokens: Long): String {
            val safe = tokens.coerceAtLeast(0L)
            if (safe < 1_000L) return safe.toString()
            return "${safe / 1_000L}K"
        }

        fun formatAvg(value: Double): String {
            if (value.isNaN() || value.isInfinite() || value <= 0.0) return "0"
            return if (value >= 10.0) value.roundToInt().toString()
            else String.format(Locale.US, "%.1f", value)
        }

        fun formatPercent(value: Double): String {
            if (value.isNaN() || value.isInfinite() || value <= 0.0) return "0"
            return value.roundToInt().coerceIn(0, 100).toString()
        }

        fun badgeLine(
            prefetchedFiles: Int,
            latencyMs: Long,
            tokensSaved: Long,
            episodicHits: Int,
            l2Tokens: Long,
        ): String? {
            val assisted = prefetchedFiles > 0 || episodicHits > 0 || l2Tokens > 0 || tokensSaved > 0
            if (!assisted) return null
            val ms = latencyMs.coerceAtLeast(0L)
            val tok = formatTokensCompact(tokensSaved.coerceAtLeast(0L))
            return when {
                prefetchedFiles > 0 ->
                    "NPU: $prefetchedFiles dosya ön-getirildi · $ms ms · ~$tok token tasarruf"
                episodicHits > 0 ->
                    "NPU: $episodicHits epizodik hata eşleşmesi · $ms ms · ~$tok token tasarruf"
                else ->
                    "NPU: L2 sayfalama · $ms ms · ~$tok token tasarruf"
            }
        }

        fun badgeNotice(line: String): String = BADGE_NOTICE_PREFIX + line

        fun parseBadgeNotice(text: String): String? {
            val clean = text.trim()
            if (!clean.startsWith(BADGE_NOTICE_PREFIX)) return null
            return clean.removePrefix(BADGE_NOTICE_PREFIX).trim().ifBlank { null }
        }

        fun kvCachePercent(records: List<ChatMessage.UsageRecord>): Int? {
            val callUsages = records.filter { it.role != "cache" && it.role != "decision" }
            val totalInput = callUsages.sumOf { it.usage.input }
            if (totalInput <= 0L) return null
            val totalCached = callUsages.sumOf { it.usage.cached }.coerceIn(0L, totalInput)
            return ((totalCached * 100.0) / totalInput.toDouble()).roundToInt().coerceIn(0, 100)
        }
    }
}
