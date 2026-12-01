package com.suarez.coder.memory

import android.content.Context
import com.suarez.coder.llm.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * Cihaz-içi modüler EmbeddingGemma 2 yöneticisi (APK'ya ağırlık gömülmez).
 *
 * - Çekirdek (270M Metin+Kod, ~191 MB RAM, Google LiteRT 2.3.0) ve Vision (+170M, toplam 440M)
 *   modüllerini `Dispatchers.IO` üzerinden `filesDir/models/embeddinggemma2/` klasörüne indirir (duraklat/sil destekli).
 * - İki modül de aynı 256-dim Matryoshka vektör uzayına gömer; Vision açılıp kapatıldığında metin indeksi bozulmaz.
 * - Hızlandırıcı sırası (MediaTek Dimensity 9500): Accelerator.NPU (NeuroPilot) -> Accelerator.GPU (OpenCL) -> Accelerator.CPU.
 */
class OnDeviceEmbeddingManager(
    private val modelsDir: File,
    private val httpClient: OkHttpClient = Http.client,
    private val runtime: LiteRtEmbeddingRuntime = LiteRtEmbeddingEngine(),
    private val availableMemoryMbProvider: () -> Long = { defaultAvailableMemoryMb() },
    private val minRequiredFreeMb: Long = DEFAULT_MIN_FREE_MB,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val context: Context? = null,
) : AutoCloseable {
    enum class ModuleKind(
        val id: String,
        val fileName: String,
        val label: String,
        val paramLabel: String,
        val estimatedRamMb: Int,
        val defaultUrl: String,
    ) {
        TEXT_CODE(
            id = "text_code",
            fileName = "embeddinggemma2-270m-text-code.tflite",
            label = "Metin + Kod Çekirdeği",
            paramLabel = "270M · ~191 MB RAM · LiteRT",
            estimatedRamMb = 191,
            defaultUrl = DEFAULT_TEXT_URL,
        ),
        VISION(
            id = "vision",
            fileName = "embeddinggemma2-170m-vision.tflite",
            label = "Vision Modülü (Ortak 256-dim Uzay)",
            paramLabel = "+170M (toplam 440M) · LiteRT",
            estimatedRamMb = 249,
            defaultUrl = DEFAULT_VISION_URL,
        ),
    }

    enum class Accelerator(val shortLabel: String, val detailLabel: String) {
        NPU("NPU", "NPU (MediaTek NeuroPilot)"),
        GPU("GPU", "GPU (OpenCL)"),
        CPU("CPU", "CPU"),
        NONE("NONE", "Yedek (VPS / BM25)"),
    }

    enum class DownloadStatus {
        NOT_DOWNLOADED,
        DOWNLOADING,
        PAUSED,
        READY,
        ERROR,
    }

    data class ModuleState(
        val kind: ModuleKind,
        val status: DownloadStatus,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val activeAccelerator: Accelerator = Accelerator.NONE,
        val enabled: Boolean = true,
        val errorMessage: String? = null,
    ) {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else if (status == DownloadStatus.READY) 1f else 0f
    }

    data class ManagerState(
        val textModule: ModuleState,
        val visionModule: ModuleState,
        val activeAccelerator: Accelerator = Accelerator.NONE,
        val vectorDim: Int = MATRYOSHKA_DIMS,
        val modelDirPath: String = "",
        val hardwareCapabilities: Set<LiteRtEmbeddingEngine.ActiveAccelerator> = emptySet(),
        val lastBenchmarkMs: Long? = null,
        val lastTextBenchmarkMs: Long? = null,
        val lastVisionBenchmarkMs: Long? = null,
        val isBenchmarking: Boolean = false,
        val benchmarkSummary: String = "",
    ) {
        val activeBadgeLabel: String
            get() = LiteRtEmbeddingEngine.ActiveAccelerator.fromLegacy(activeAccelerator).badgeLabel

        val totalDownloadedBytes: Long
            get() = textModule.downloadedBytes + visionModule.downloadedBytes
    }

    data class EmbeddingResult(
        val vector: FloatArray,
        val accelerator: Accelerator,
        val dim: Int = MATRYOSHKA_DIMS,
    )

    interface LiteRtEmbeddingRuntime {
        fun isEngineAvailable(): Boolean
        fun runTextEmbedding(modelFile: File, accelerator: Accelerator, text: String, targetDim: Int): FloatArray?
        fun runImageEmbedding(modelFile: File, accelerator: Accelerator, imageBytes: ByteArray, targetDim: Int): FloatArray?
    }

    private val downloadJobs = ConcurrentHashMap<ModuleKind, Job>()
    private val pausedFlags = ConcurrentHashMap<ModuleKind, Boolean>()

    @Volatile private var textEnabled: Boolean = true
    @Volatile private var visionEnabled: Boolean = true
    @Volatile private var activeAccel: Accelerator = Accelerator.NONE
    @Volatile private var hwCapabilities: Set<LiteRtEmbeddingEngine.ActiveAccelerator> = emptySet()
    @Volatile private var lastBenchmarkMs: Long? = null
    @Volatile private var lastTextBenchmarkMs: Long? = null
    @Volatile private var lastVisionBenchmarkMs: Long? = null
    @Volatile private var benchmarking: Boolean = false
    @Volatile private var benchmarkSummary: String = ""

    private val _state = MutableStateFlow(buildSnapshot())
    val state: StateFlow<ManagerState> = _state.asStateFlow()

    init {
        refreshState()
    }

    fun modelFile(kind: ModuleKind): File = File(modelsDir, kind.fileName)
    fun partFile(kind: ModuleKind): File = File(modelsDir, "${kind.fileName}.part")

    fun setModuleEnabled(kind: ModuleKind, enabled: Boolean) {
        when (kind) {
            ModuleKind.TEXT_CODE -> textEnabled = enabled
            ModuleKind.VISION -> visionEnabled = enabled
        }
        refreshState()
    }

    fun isReady(kind: ModuleKind): Boolean {
        val enabled = if (kind == ModuleKind.TEXT_CODE) textEnabled else visionEnabled
        val f = modelFile(kind)
        return enabled && f.isFile && f.length() > 0L
    }

    fun refreshState() {
        _state.value = buildSnapshot()
    }

    fun startDownload(kind: ModuleKind, url: String = kind.defaultUrl) {
        val cleanUrl = url.trim().ifBlank { kind.defaultUrl }
        if (!cleanUrl.startsWith("https://", ignoreCase = true) && !cleanUrl.startsWith("http://", ignoreCase = true)) {
            updateModuleError(kind, "Geçersiz model URL'si (http/https gerekli).")
            return
        }
        downloadJobs[kind]?.cancel()
        pausedFlags[kind] = false
        val job = scope.launch(Dispatchers.IO) {
            downloadModuleBlocking(kind, cleanUrl)
        }
        downloadJobs[kind] = job
    }

    suspend fun downloadModuleNow(kind: ModuleKind, url: String = kind.defaultUrl): ModuleState =
        withContext(Dispatchers.IO) {
            pausedFlags[kind] = false
            downloadModuleBlocking(kind, url.trim().ifBlank { kind.defaultUrl })
            val cur = _state.value
            if (kind == ModuleKind.TEXT_CODE) cur.textModule else cur.visionModule
        }

    fun pauseDownload(kind: ModuleKind) {
        pausedFlags[kind] = true
        downloadJobs.remove(kind)?.cancel()
        val partial = partFile(kind)
        val bytes = if (partial.isFile) partial.length() else 0L
        updateModuleState(
            kind,
            ModuleState(
                kind = kind,
                status = if (modelFile(kind).isFile) DownloadStatus.READY else DownloadStatus.PAUSED,
                downloadedBytes = bytes,
                totalBytes = 0L,
                activeAccelerator = activeAccel,
                enabled = if (kind == ModuleKind.TEXT_CODE) textEnabled else visionEnabled,
            ),
        )
    }

    fun deleteModule(kind: ModuleKind) {
        pausedFlags[kind] = false
        downloadJobs.remove(kind)?.cancel()
        runCatching {
            modelFile(kind).delete()
            partFile(kind).delete()
        }
        if (kind == ModuleKind.TEXT_CODE) {
            activeAccel = Accelerator.NONE
        }
        refreshState()
    }

    /**
     * Metin veya kod parçasını cihaz üzerinde 256-dim Matryoshka vektörüne gömer.
     * Hızlandırıcı önceliği: Accelerator.NPU -> Accelerator.GPU -> Accelerator.CPU.
     * Model indirilmemişse, bellek yetersizse veya LiteRT köprüsü yoksa null döner (VPS/BM25 fallback).
     */
    suspend fun embedText(text: String): EmbeddingResult? = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isEmpty() || !isReady(ModuleKind.TEXT_CODE)) return@withContext null
        val clipped = clean.take(MAX_CONTEXT_CHARS)
        if (runtime is LiteRtEmbeddingEngine) {
            if (!runtime.isEngineAvailable()) return@withContext null
            if (!hasEnoughMemoryFor(ModuleKind.TEXT_CODE)) {
                updateModuleError(
                    ModuleKind.TEXT_CODE,
                    "Yetersiz RAM (${availableMemoryMbProvider()} MB boş); VPS/BM25 yedeğine geçildi.",
                )
                return@withContext null
            }
            val file = modelFile(ModuleKind.TEXT_CODE)
            if (!file.isFile || file.length() == 0L) return@withContext null
            val res = runCatching { runtime.embedText(file, clipped, MATRYOSHKA_DIMS) }
                .onFailure { err ->
                    if (err is OutOfMemoryError) System.gc()
                }
                .getOrNull() ?: return@withContext null
            val accel = res.second.legacyAccelerator
            activeAccel = accel
            refreshState()
            return@withContext EmbeddingResult(res.first, accel, MATRYOSHKA_DIMS)
        }
        embedWithAcceleratorFallback(ModuleKind.TEXT_CODE) { accel, file ->
            runtime.runTextEmbedding(file, accel, clipped, MATRYOSHKA_DIMS)
        }
    }

    /**
     * Ekran görüntüsü / UI görselini Metin+Kod ile AYNI 256-dim Matryoshka uzayına gömer.
     * Vision modülü sonradan açılıp kapatıldığında metin indeksi yeniden kurulmaz.
     */
    suspend fun embedImage(imageBytes: ByteArray): EmbeddingResult? = withContext(Dispatchers.IO) {
        if (imageBytes.isEmpty() || !isReady(ModuleKind.VISION)) return@withContext null
        if (runtime is LiteRtEmbeddingEngine) {
            if (!runtime.isEngineAvailable()) return@withContext null
            if (!hasEnoughMemoryFor(ModuleKind.VISION)) {
                updateModuleError(
                    ModuleKind.VISION,
                    "Yetersiz RAM (${availableMemoryMbProvider()} MB boş); VPS/BM25 yedeğine geçildi.",
                )
                return@withContext null
            }
            val file = modelFile(ModuleKind.VISION)
            if (!file.isFile || file.length() == 0L) return@withContext null
            val res = runCatching { runtime.embedImage(file, imageBytes, MATRYOSHKA_DIMS) }
                .onFailure { err ->
                    if (err is OutOfMemoryError) System.gc()
                }
                .getOrNull() ?: return@withContext null
            val accel = res.second.legacyAccelerator
            activeAccel = accel
            refreshState()
            return@withContext EmbeddingResult(res.first, accel, MATRYOSHKA_DIMS)
        }
        embedWithAcceleratorFallback(ModuleKind.VISION) { accel, file ->
            runtime.runImageEmbedding(file, accel, imageBytes, MATRYOSHKA_DIMS)
        }
    }

    /**
     * Settings ve Kokpit üzerinden tek dokunuşla çalışan canlı LiteRT / BM25 gecikme testi.
     * Tüm ağır çıkarım işlemleri `Dispatchers.IO` (+ LiteRT tek-thread) üzerinde yürütülür.
     */
    suspend fun runLiveBenchmark(sampleImageBytes: ByteArray? = null): LiteRtEmbeddingEngine.BenchmarkResult =
        withContext(Dispatchers.IO) {
            benchmarking = true
            refreshState()
            try {
                val textFile = modelFile(ModuleKind.TEXT_CODE).takeIf { textEnabled && it.isFile && it.length() > 0L }
                val visionFile = modelFile(ModuleKind.VISION).takeIf { visionEnabled && it.isFile && it.length() > 0L }
                val res = if (runtime is LiteRtEmbeddingEngine) {
                    runtime.benchmark(textFile, visionFile, sampleImageBytes)
                } else {
                    val t0 = System.nanoTime()
                    val tEmb = if (textFile != null) embedText("LiteRT benchmark probe") else null
                    val textMs = if (textFile != null) {
                        ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    } else null
                    val active = LiteRtEmbeddingEngine.ActiveAccelerator.fromLegacy(
                        tEmb?.accelerator ?: Accelerator.NONE,
                    )
                    LiteRtEmbeddingEngine.BenchmarkResult(
                        activeAccelerator = active,
                        textLatencyMs = textMs,
                        visionLatencyMs = null,
                        totalLatencyMs = textMs ?: 1L,
                        textModelBytes = textFile?.length() ?: 0L,
                        visionModelBytes = visionFile?.length() ?: 0L,
                        note = if (textFile == null) "270M Metin modeli indirilmedi" else "",
                    )
                }
                activeAccel = res.activeAccelerator.legacyAccelerator
                hwCapabilities = res.hardwareCapabilities
                lastBenchmarkMs = res.totalLatencyMs
                lastTextBenchmarkMs = res.textLatencyMs
                lastVisionBenchmarkMs = res.visionLatencyMs
                benchmarkSummary = buildString {
                    append(res.activeAccelerator.badgeLabel)
                    append(" • ")
                    append("${res.totalLatencyMs} ms")
                    if (res.note.isNotBlank()) {
                        append(" (").append(res.note).append(")")
                    }
                }
                res
            } finally {
                benchmarking = false
                refreshState()
            }
        }

    override fun close() {
        runCatching {
            downloadJobs.values.forEach { it.cancel() }
            downloadJobs.clear()
        }
        (runtime as? AutoCloseable)?.let { closeable ->
            runCatching { closeable.close() }
        }
    }

    /**
     * Belirtilen hızlandırıcıyı öncelik sırasına göre dener; her çağrıda `runCatching` + RAM koruması uygular.
     */
    private fun embedWithAcceleratorFallback(
        kind: ModuleKind,
        invoke: (Accelerator, File) -> FloatArray?,
    ): EmbeddingResult? {
        if (!runtime.isEngineAvailable()) return null
        if (!hasEnoughMemoryFor(kind)) {
            updateModuleError(kind, "Yetersiz RAM (${availableMemoryMbProvider()} MB boş); VPS/BM25 yedeğine geçildi.")
            return null
        }
        val file = modelFile(kind)
        if (!file.isFile || file.length() == 0L) return null

        for (accel in ACCELERATOR_PRIORITY) {
            val res = runCatching {
                invoke(accel, file)
            }.onFailure { err ->
                if (err is OutOfMemoryError) {
                    System.gc()
                }
            }.getOrNull()

            if (res != null && res.isNotEmpty()) {
                val normalized = normalizeMatryoshka(res, MATRYOSHKA_DIMS)
                activeAccel = accel
                refreshState()
                return EmbeddingResult(normalized, accel, MATRYOSHKA_DIMS)
            }
        }
        return null
    }

    fun hasEnoughMemoryFor(kind: ModuleKind): Boolean {
        val freeMb = runCatching { availableMemoryMbProvider() }.getOrDefault(0L)
        return freeMb >= minRequiredFreeMb
    }

    private fun downloadModuleBlocking(kind: ModuleKind, url: String) {
        val finalFile = modelFile(kind)
        val tmpFile = partFile(kind)
        runCatching { modelsDir.mkdirs() }

        val existingBytes = if (tmpFile.isFile) tmpFile.length() else 0L
        updateModuleState(
            kind,
            ModuleState(
                kind = kind,
                status = DownloadStatus.DOWNLOADING,
                downloadedBytes = existingBytes,
                totalBytes = 0L,
                activeAccelerator = activeAccel,
                enabled = if (kind == ModuleKind.TEXT_CODE) textEnabled else visionEnabled,
            ),
        )

        val result = runCatching {
            val reqBuilder = Request.Builder().url(url)
            if (existingBytes > 0L) {
                reqBuilder.header("Range", "bytes=$existingBytes-")
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    error("HTTP ${resp.code}")
                }
                val append = resp.code == 206 && existingBytes > 0L
                val body = resp.body ?: error("Boş yanıt gövdesi")
                val contentLength = body.contentLength().coerceAtLeast(0L)
                val totalBytes = if (contentLength > 0L) {
                    if (append) existingBytes + contentLength else contentLength
                } else 0L
                var written = if (append) existingBytes else 0L
                if (!append && tmpFile.exists()) tmpFile.delete()

                val buffer = ByteArray(16 * 1024)
                var lastEmit = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tmpFile, append).use { out ->
                        while (true) {
                            if (pausedFlags[kind] == true || !scope.isActive) {
                                return@use
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            out.write(buffer, 0, read)
                            written += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L) {
                                lastEmit = now
                                updateModuleState(
                                    kind,
                                    ModuleState(
                                        kind = kind,
                                        status = DownloadStatus.DOWNLOADING,
                                        downloadedBytes = written,
                                        totalBytes = totalBytes,
                                        activeAccelerator = activeAccel,
                                        enabled = if (kind == ModuleKind.TEXT_CODE) textEnabled else visionEnabled,
                                    ),
                                )
                            }
                        }
                    }
                }

                if (pausedFlags[kind] == true) {
                    updateModuleState(
                        kind,
                        ModuleState(
                            kind = kind,
                            status = DownloadStatus.PAUSED,
                            downloadedBytes = tmpFile.length(),
                            totalBytes = totalBytes,
                            activeAccelerator = activeAccel,
                            enabled = if (kind == ModuleKind.TEXT_CODE) textEnabled else visionEnabled,
                        ),
                    )
                    return@runCatching
                }

                if (finalFile.exists()) finalFile.delete()
                if (!tmpFile.renameTo(finalFile)) {
                    tmpFile.copyTo(finalFile, overwrite = true)
                    tmpFile.delete()
                }
                refreshState()
            }
        }

        result.onFailure { err ->
            if (err is CancellationException) {
                if (pausedFlags[kind] == true) {
                    updateModuleState(
                        kind,
                        ModuleState(
                            kind = kind,
                            status = DownloadStatus.PAUSED,
                            downloadedBytes = if (tmpFile.isFile) tmpFile.length() else 0L,
                            totalBytes = 0L,
                            activeAccelerator = activeAccel,
                            enabled = if (kind == ModuleKind.TEXT_CODE) textEnabled else visionEnabled,
                        ),
                    )
                }
                return
            }
            updateModuleError(kind, err.message ?: "İndirme hatası")
        }
    }

    private fun updateModuleError(kind: ModuleKind, message: String) {
        val partial = partFile(kind)
        updateModuleState(
            kind,
            ModuleState(
                kind = kind,
                status = DownloadStatus.ERROR,
                downloadedBytes = if (partial.isFile) partial.length() else 0L,
                totalBytes = 0L,
                activeAccelerator = activeAccel,
                enabled = if (kind == ModuleKind.TEXT_CODE) textEnabled else visionEnabled,
                errorMessage = message.take(180),
            ),
        )
    }

    private fun updateModuleState(kind: ModuleKind, next: ModuleState) {
        val cur = _state.value
        _state.value = when (kind) {
            ModuleKind.TEXT_CODE -> cur.copy(textModule = next, activeAccelerator = activeAccel)
            ModuleKind.VISION -> cur.copy(visionModule = next, activeAccelerator = activeAccel)
        }
    }

    private fun buildSnapshot(): ManagerState {
        fun stateFor(kind: ModuleKind, enabled: Boolean): ModuleState {
            val file = modelFile(kind)
            val part = partFile(kind)
            val status = when {
                file.isFile && file.length() > 0L -> DownloadStatus.READY
                part.isFile && part.length() > 0L -> DownloadStatus.PAUSED
                else -> DownloadStatus.NOT_DOWNLOADED
            }
            val bytes = when (status) {
                DownloadStatus.READY -> file.length()
                DownloadStatus.PAUSED -> part.length()
                else -> 0L
            }
            return ModuleState(
                kind = kind,
                status = status,
                downloadedBytes = bytes,
                totalBytes = if (status == DownloadStatus.READY) bytes else 0L,
                activeAccelerator = if (status == DownloadStatus.READY && enabled) activeAccel else Accelerator.NONE,
                enabled = enabled,
            )
        }
        return ManagerState(
            textModule = stateFor(ModuleKind.TEXT_CODE, textEnabled),
            visionModule = stateFor(ModuleKind.VISION, visionEnabled),
            activeAccelerator = activeAccel,
            vectorDim = MATRYOSHKA_DIMS,
            modelDirPath = modelsDir.absolutePath,
            hardwareCapabilities = hwCapabilities,
            lastBenchmarkMs = lastBenchmarkMs,
            lastTextBenchmarkMs = lastTextBenchmarkMs,
            lastVisionBenchmarkMs = lastVisionBenchmarkMs,
            isBenchmarking = benchmarking,
            benchmarkSummary = benchmarkSummary,
        )
    }

    companion object {
        const val MATRYOSHKA_DIMS = 256
        const val MAX_CONTEXT_CHARS = 8_000 * 4
        const val DEFAULT_MIN_FREE_MB = 32L
        const val MODELS_SUBDIR = "models/embeddinggemma2"
        const val DEFAULT_TEXT_URL =
            "https://huggingface.co/litert-community/embeddinggemma-2/resolve/main/embeddinggemma-2-270m-it.tflite"
        const val DEFAULT_VISION_URL =
            "https://huggingface.co/litert-community/embeddinggemma-2/resolve/main/embeddinggemma-2-170m-vision.tflite"

        val ACCELERATOR_PRIORITY = listOf(
            Accelerator.NPU,
            Accelerator.GPU,
            Accelerator.CPU,
        )

        fun defaultDir(filesDir: File): File = File(filesDir, MODELS_SUBDIR)

        fun defaultAvailableMemoryMb(): Long {
            val rt = Runtime.getRuntime()
            val max = rt.maxMemory()
            val used = rt.totalMemory() - rt.freeMemory()
            return ((max - used).coerceAtLeast(0L)) / (1024L * 1024L)
        }

        fun normalizeMatryoshka(raw: FloatArray, dims: Int = MATRYOSHKA_DIMS): FloatArray {
            val out = FloatArray(dims)
            val n = minOf(raw.size, dims)
            var sumSq = 0.0
            for (i in 0 until n) {
                val v = if (raw[i].isFinite()) raw[i] else 0f
                out[i] = v
                sumSq += v * v
            }
            val norm = sqrt(sumSq)
            if (norm > 1e-12) {
                for (i in 0 until dims) {
                    out[i] = (out[i] / norm).toFloat()
                }
            }
            return out
        }

        fun cosine(a: FloatArray, b: FloatArray): Double {
            val n = minOf(a.size, b.size)
            if (n == 0) return 0.0
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in 0 until n) {
                val va = a[i].toDouble()
                val vb = b[i].toDouble()
                dot += va * vb
                na += va * va
                nb += vb * vb
            }
            return if (na <= 1e-12 || nb <= 1e-12) 0.0 else (dot / (sqrt(na) * sqrt(nb))).coerceIn(-1.0, 1.0)
        }
    }
}
