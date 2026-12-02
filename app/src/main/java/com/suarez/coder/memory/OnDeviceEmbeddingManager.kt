package com.suarez.coder.memory

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.suarez.coder.llm.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * Cihaz-içi tek paketli EmbeddingGemma 2 (`.litertlm`) yöneticisi (APK/assets içine ağırlık gömülmez).
 *
 * - Resmi LiteRT-LM `.litertlm` modelini `Dispatchers.IO` üzerinden `filesDir/models/embeddinggemma2/`
 *   klasörüne indirir (canlı `%` ilerleme, MB/MB sayacı ve anında iptal destekli) veya kullanıcının
 *   `OpenDocument` ile seçtiği yerel `.litertlm` dosyasını aynı klasöre kopyalar.
 * - Varsayılan paket: MediaTek Dimensity 9500 (`MT6993`) Text + Vision 440M; hafif alternatif: Text 270M.
 * - Tüm çıktılar ortak 256-dim Matryoshka L2 birim vektör uzayına gömülür.
 * - Hızlandırıcı sırası: NPU (Dimensity 9500) → GPU (OpenCL) → CPU → BM25/VPS yedek.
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

    enum class ModelPreset(
        val id: String,
        val title: String,
        val subtitle: String,
        val defaultUrl: String,
        val defaultFileName: String,
    ) {
        MT6993_440M(
            id = "mt6993_440m",
            title = "Dimensity 9500 MT6993 (Text + Vision 440M)",
            subtitle = "Varsayılan · NPU AOT · Metin + Kod + Görsel",
            defaultUrl = DEFAULT_MT6993_URL,
            defaultFileName = DEFAULT_UNIFIED_FILE_NAME,
        ),
        LITE_TEXT_270M(
            id = "text_270m",
            title = "Hafif Alternatif (Text 270M — 165 MB)",
            subtitle = "Yalnızca Metin + Kod · Düşük depolama/RAM",
            defaultUrl = DEFAULT_LITE_TEXT_URL,
            defaultFileName = LITE_TEXT_FILE_NAME,
        ),
    }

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
            paramLabel = "LiteRT-LM (.litertlm)",
            estimatedRamMb = 191,
            defaultUrl = DEFAULT_MT6993_URL,
        ),
        VISION(
            id = "vision",
            fileName = "embeddinggemma2-170m-vision.tflite",
            label = "Vision Modülü (Ortak 256-dim Uzay)",
            paramLabel = "LiteRT-LM (.litertlm)",
            estimatedRamMb = 249,
            defaultUrl = DEFAULT_MT6993_URL,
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

    data class UnifiedModelState(
        val status: DownloadStatus = DownloadStatus.NOT_DOWNLOADED,
        val fileName: String = "",
        val filePath: String = "",
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val activeAccelerator: Accelerator = Accelerator.NONE,
        val enabled: Boolean = true,
        val errorMessage: String? = null,
    ) {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else if (status == DownloadStatus.READY) 1f else 0f

        val progressPercent: Int
            get() = (progress * 100f).toInt().coerceIn(0, 100)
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
        val unifiedModel: UnifiedModelState = UnifiedModelState(),
        val lastErrorDiagnostics: String = "",
        val crashBlockedReason: String = "",
    ) {
        val activeBadgeLabel: String
            get() = LiteRtEmbeddingEngine.ActiveAccelerator.fromLegacy(activeAccelerator).badgeLabel

        val totalDownloadedBytes: Long
            get() = if (unifiedModel.downloadedBytes > 0L) unifiedModel.downloadedBytes
            else textModule.downloadedBytes + visionModule.downloadedBytes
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

    @Volatile private var unifiedDownloadJob: Job? = null
    @Volatile private var unifiedActiveCall: Call? = null
    @Volatile private var unifiedCancelled: Boolean = false
    @Volatile private var unifiedTransientState: UnifiedModelState? = null

    @Volatile private var textEnabled: Boolean = true
    @Volatile private var visionEnabled: Boolean = true
    @Volatile private var activeAccel: Accelerator = Accelerator.NONE
    @Volatile private var hwCapabilities: Set<LiteRtEmbeddingEngine.ActiveAccelerator> = emptySet()
    @Volatile private var lastBenchmarkMs: Long? = null
    @Volatile private var lastTextBenchmarkMs: Long? = null
    @Volatile private var lastVisionBenchmarkMs: Long? = null
    @Volatile private var benchmarking: Boolean = false
    @Volatile private var benchmarkSummary: String = ""
    @Volatile private var lastErrorDiagnostics: String = ""

    private val _state = MutableStateFlow(buildSnapshot())
    val state: StateFlow<ManagerState> = _state.asStateFlow()

    init {
        refreshState()
    }

    fun modelFile(kind: ModuleKind): File = File(modelsDir, kind.fileName)
    fun partFile(kind: ModuleKind): File = File(modelsDir, "${kind.fileName}.part")

    /** `filesDir/models/embeddinggemma2/` altındaki aktif birleşik `.litertlm` paketini döner. */
    fun activeUnifiedModelFile(): File? {
        if (!modelsDir.isDirectory) return null
        val files = modelsDir.listFiles { f ->
            f.isFile && f.name.endsWith(LITERTLM_EXT, ignoreCase = true) && f.length() > 0L
        } ?: return null
        return files.maxByOrNull { it.lastModified() }
    }

    fun resolveTextModelFile(): File? {
        if (!textEnabled) return null
        activeUnifiedModelFile()?.let { return it }
        return modelFile(ModuleKind.TEXT_CODE).takeIf { it.isFile && it.length() > 0L }
    }

    fun resolveVisionModelFile(): File? {
        if (!visionEnabled) return null
        activeUnifiedModelFile()?.let { return it }
        return modelFile(ModuleKind.VISION).takeIf { it.isFile && it.length() > 0L }
    }

    fun setUnifiedEnabled(enabled: Boolean) {
        textEnabled = enabled
        visionEnabled = enabled
        refreshState()
    }

    fun setModuleEnabled(kind: ModuleKind, enabled: Boolean) {
        when (kind) {
            ModuleKind.TEXT_CODE -> textEnabled = enabled
            ModuleKind.VISION -> visionEnabled = enabled
        }
        refreshState()
    }

    fun isReady(kind: ModuleKind): Boolean = when (kind) {
        ModuleKind.TEXT_CODE -> resolveTextModelFile() != null
        ModuleKind.VISION -> resolveVisionModelFile() != null
    }

    fun isUnifiedReady(): Boolean = textEnabled && activeUnifiedModelFile() != null

    fun refreshState() {
        _state.value = buildSnapshot()
    }

    /** Tek birleşik `.litertlm` paketi indirmesini `Dispatchers.IO` üzerinde başlatır. */
    fun startUnifiedDownload(url: String = DEFAULT_MT6993_URL) {
        val cleanUrl = resolveModelUrl(url)
        if (!isValidHttpUrl(cleanUrl)) {
            unifiedTransientState = UnifiedModelState(
                status = DownloadStatus.ERROR,
                fileName = deriveUnifiedFileName(cleanUrl),
                enabled = textEnabled,
                errorMessage = "Geçersiz model URL'si (http/https gerekli).",
            )
            refreshState()
            return
        }
        cancelUnifiedDownloadInternal(clearTransient = false)
        unifiedCancelled = false
        val job = scope.launch(Dispatchers.IO) {
            downloadUnifiedBlocking(cleanUrl)
        }
        unifiedDownloadJob = job
    }

    /** Testler veya eşzamanlı çağrılar için birleşik `.litertlm` indirmesini çalıştırıp bekler. */
    suspend fun downloadUnifiedNow(url: String = DEFAULT_MT6993_URL): UnifiedModelState =
        withContext(Dispatchers.IO) {
            val cleanUrl = resolveModelUrl(url)
            if (!isValidHttpUrl(cleanUrl)) {
                val errState = UnifiedModelState(
                    status = DownloadStatus.ERROR,
                    fileName = deriveUnifiedFileName(cleanUrl),
                    enabled = textEnabled,
                    errorMessage = "Geçersiz model URL'si (http/https gerekli).",
                )
                unifiedTransientState = errState
                refreshState()
                return@withContext errState
            }
            unifiedCancelled = false
            downloadUnifiedBlocking(cleanUrl)
            _state.value.unifiedModel
        }

    /** Devam eden birleşik indirmeyi anında iptal eder ve `.part` dosyasını temizler. */
    fun cancelUnifiedDownload() {
        cancelUnifiedDownloadInternal(clearTransient = true)
        refreshState()
    }

    private fun cancelUnifiedDownloadInternal(clearTransient: Boolean) {
        unifiedCancelled = true
        runCatching { unifiedActiveCall?.cancel() }
        unifiedActiveCall = null
        unifiedDownloadJob?.cancel()
        unifiedDownloadJob = null
        cleanupPartFiles()
        if (clearTransient) {
            unifiedTransientState = null
        }
    }

    /** Birleşik `.litertlm` paketini ve yarım kalmış `.part` dosyalarını siler. */
    fun deleteUnifiedModel() {
        cancelUnifiedDownloadInternal(clearTransient = true)
        runCatching {
            modelsDir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(LITERTLM_EXT, ignoreCase = true) ||
                        f.name.endsWith(".litertlm.part", ignoreCase = true))
                ) {
                    f.delete()
                }
            }
        }
        activeAccel = Accelerator.NONE
        lastErrorDiagnostics = ""
        resetCrashGuardInternal()
        refreshState()
    }

    fun resetCrashGuard() {
        resetCrashGuardInternal()
        lastErrorDiagnostics = ""
        refreshState()
    }

    private fun resetCrashGuardInternal() {
        (runtime as? LiteRtIsolatedClient)?.resetCrashGuard()
        val ver = context?.let { LiteRtCrashGuard.resolveAppVersionCode(it) } ?: 1L
        LiteRtCrashGuard(modelsDir, ver).resetBlock()
    }

    /**
     * Kullanıcının tarayıcıdan/dosya yöneticisinden seçtiği `.litertlm` dosyasını (`OpenDocument` URI)
     * `Dispatchers.IO` üzerinde `filesDir/models/embeddinggemma2/` içine kopyalar.
     */
    suspend fun importLocalModelFromUri(appContext: Context, uri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            val resolver = appContext.contentResolver
            val displayName = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) c.getString(idx) else null
                    } else null
                }
            }.getOrNull() ?: uri.lastPathSegment

            val stream = runCatching { resolver.openInputStream(uri) }.getOrNull()
            if (stream == null) {
                unifiedTransientState = UnifiedModelState(
                    status = DownloadStatus.ERROR,
                    enabled = textEnabled,
                    errorMessage = "Seçilen dosya açılamadı.",
                )
                refreshState()
                return@withContext false
            }
            stream.use { input ->
                importLocalModel(input, displayName)
            }
        }

    /**
     * Verilen akışı `Dispatchers.IO` üzerinde `filesDir/models/embeddinggemma2/` içine `.litertlm` olarak kopyalar.
     */
    suspend fun importLocalModel(source: InputStream, displayName: String?): Boolean =
        withContext(Dispatchers.IO) {
            val validationError = validateLocalModelName(displayName)
            if (validationError != null) {
                unifiedTransientState = UnifiedModelState(
                    status = DownloadStatus.ERROR,
                    fileName = displayName.orEmpty(),
                    enabled = textEnabled,
                    errorMessage = validationError,
                )
                refreshState()
                return@withContext false
            }

            cancelUnifiedDownloadInternal(clearTransient = false)
            runCatching { modelsDir.mkdirs() }

            val targetName = sanitizeImportedFileName(displayName)
            val tmpFile = File(modelsDir, "$targetName.part")
            val finalFile = File(modelsDir, targetName)
            unifiedTransientState = UnifiedModelState(
                status = DownloadStatus.DOWNLOADING,
                fileName = targetName,
                downloadedBytes = 0L,
                totalBytes = 0L,
                activeAccelerator = activeAccel,
                enabled = textEnabled,
            )
            refreshState()

            val copyResult = runCatching {
                if (tmpFile.exists()) tmpFile.delete()
                val buffer = ByteArray(32 * 1024)
                var totalWritten = 0L
                var lastEmit = 0L
                FileOutputStream(tmpFile).use { out ->
                    while (true) {
                        if (!currentCoroutineContext().isActive) {
                            throw CancellationException("İçe aktarma iptal edildi")
                        }
                        val read = source.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        totalWritten += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 100L) {
                            lastEmit = now
                            unifiedTransientState = UnifiedModelState(
                                status = DownloadStatus.DOWNLOADING,
                                fileName = targetName,
                                downloadedBytes = totalWritten,
                                totalBytes = 0L,
                                activeAccelerator = activeAccel,
                                enabled = textEnabled,
                            )
                            refreshState()
                        }
                    }
                }
                if (totalWritten <= 0L) {
                    tmpFile.delete()
                    error("Seçilen dosya boş (0 byte).")
                }
                removeOtherUnifiedModels(keepFileName = targetName)
                if (finalFile.exists()) finalFile.delete()
                if (!tmpFile.renameTo(finalFile)) {
                    tmpFile.copyTo(finalFile, overwrite = true)
                    tmpFile.delete()
                }
            }

            if (copyResult.isFailure) {
                runCatching { tmpFile.delete() }
                val err = copyResult.exceptionOrNull()
                if (err is CancellationException) {
                    unifiedTransientState = null
                    refreshState()
                    return@withContext false
                }
                unifiedTransientState = UnifiedModelState(
                    status = DownloadStatus.ERROR,
                    fileName = targetName,
                    enabled = textEnabled,
                    errorMessage = (err?.message ?: "Dosya kopyalama hatası").take(180),
                )
                refreshState()
                return@withContext false
            }

            resetEngineSessionsSafely()
            resetCrashGuardInternal()
            activeAccel = Accelerator.NONE
            unifiedTransientState = null
            refreshState()
            true
        }

    private suspend fun resetEngineSessionsSafely() {
        val engine = runtime as? LiteRtEmbeddingEngine.EmbeddingEngineDriver ?: return
        try {
            engine.resetSessions()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
    }

    fun startDownload(kind: ModuleKind, url: String = kind.defaultUrl) {
        val cleanUrl = url.trim().ifBlank { kind.defaultUrl }
        if (!isValidHttpUrl(cleanUrl)) {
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
     * Hızlandırıcı önceliği: NPU → GPU → CPU.
     * Model indirilmemişse, bellek yetersizse veya LiteRT-LM köprüsü yoksa null döner (VPS/BM25 fallback).
     */
    suspend fun embedText(text: String): EmbeddingResult? = withContext(Dispatchers.IO) {
        val clean = text.trim()
        val file = resolveTextModelFile()
        if (clean.isEmpty() || file == null) return@withContext null
        val clipped = clean.take(MAX_CONTEXT_CHARS)
        if (runtime is LiteRtEmbeddingEngine.EmbeddingEngineDriver) {
            if (!runtime.isEngineAvailable()) return@withContext null
            if (!hasEnoughMemoryFor(ModuleKind.TEXT_CODE)) {
                val msg = "Yetersiz RAM (${availableMemoryMbProvider()} MB boş); VPS/BM25 yedeğine geçildi."
                unifiedTransientState = unifiedTransientState?.copy(errorMessage = msg)
                updateModuleError(ModuleKind.TEXT_CODE, msg)
                return@withContext null
            }
            val res = runCatching { runtime.embedText(file, clipped, MATRYOSHKA_DIMS) }
                .onFailure { err ->
                    if (err is OutOfMemoryError) System.gc()
                    lastErrorDiagnostics = LiteRtEmbeddingEngine.formatThrowable(err)
                }
                .getOrNull()
            if (res == null) {
                lastErrorDiagnostics = runtime.lastError.orEmpty()
                activeAccel = Accelerator.NONE
                refreshState()
                return@withContext null
            }
            val accel = res.second.legacyAccelerator
            activeAccel = accel
            lastErrorDiagnostics = runtime.lastError.orEmpty()
            refreshState()
            return@withContext EmbeddingResult(res.first, accel, MATRYOSHKA_DIMS)
        }
        embedWithAcceleratorFallback(ModuleKind.TEXT_CODE, file) { accel, model ->
            runtime.runTextEmbedding(model, accel, clipped, MATRYOSHKA_DIMS)
        }
    }

    /**
     * Ekran görüntüsü / UI görselini Metin+Kod ile AYNI 256-dim Matryoshka uzayına gömer.
     */
    suspend fun embedImage(imageBytes: ByteArray): EmbeddingResult? = withContext(Dispatchers.IO) {
        val file = resolveVisionModelFile()
        if (imageBytes.isEmpty() || file == null) return@withContext null
        if (runtime is LiteRtEmbeddingEngine.EmbeddingEngineDriver) {
            if (!runtime.isEngineAvailable()) return@withContext null
            if (!hasEnoughMemoryFor(ModuleKind.VISION)) {
                updateModuleError(
                    ModuleKind.VISION,
                    "Yetersiz RAM (${availableMemoryMbProvider()} MB boş); VPS/BM25 yedeğine geçildi.",
                )
                return@withContext null
            }
            val res = runCatching { runtime.embedImage(file, imageBytes, MATRYOSHKA_DIMS) }
                .onFailure { err ->
                    if (err is OutOfMemoryError) System.gc()
                    lastErrorDiagnostics = LiteRtEmbeddingEngine.formatThrowable(err)
                }
                .getOrNull()
            if (res == null) {
                lastErrorDiagnostics = runtime.lastError.orEmpty()
                refreshState()
                return@withContext null
            }
            val accel = res.second.legacyAccelerator
            activeAccel = accel
            lastErrorDiagnostics = runtime.lastError.orEmpty()
            refreshState()
            return@withContext EmbeddingResult(res.first, accel, MATRYOSHKA_DIMS)
        }
        embedWithAcceleratorFallback(ModuleKind.VISION, file) { accel, model ->
            runtime.runImageEmbedding(model, accel, imageBytes, MATRYOSHKA_DIMS)
        }
    }

    /**
     * Settings ve Kokpit üzerinden tek dokunuşla çalışan canlı LiteRT-LM / BM25 gecikme testi.
     * Tüm ağır çıkarım işlemleri `Dispatchers.IO` (+ LiteRT-LM tek-thread) üzerinde yürütülür.
     */
    suspend fun runLiveBenchmark(sampleImageBytes: ByteArray? = null): LiteRtEmbeddingEngine.BenchmarkResult =
        withContext(Dispatchers.IO) {
            benchmarking = true
            refreshState()
            try {
                val textFile = resolveTextModelFile()
                val visionFile = resolveVisionModelFile()
                val res = if (runtime is LiteRtEmbeddingEngine.EmbeddingEngineDriver) {
                    runtime.benchmark(textFile, visionFile, sampleImageBytes)
                } else {
                    val t0 = System.nanoTime()
                    val tEmb = if (textFile != null) embedText("LiteRT-LM benchmark probe") else null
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
                        note = if (textFile == null) "EmbeddingGemma 2 (.litertlm) modeli indirilmedi" else "",
                    )
                }
                activeAccel = res.activeAccelerator.legacyAccelerator
                hwCapabilities = res.hardwareCapabilities
                lastBenchmarkMs = res.totalLatencyMs
                lastTextBenchmarkMs = res.textLatencyMs
                lastVisionBenchmarkMs = res.visionLatencyMs
                lastErrorDiagnostics = res.errorDiagnostics.ifBlank {
                    (runtime as? LiteRtEmbeddingEngine.EmbeddingEngineDriver)?.lastError.orEmpty()
                }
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
            cancelUnifiedDownloadInternal(clearTransient = false)
            downloadJobs.values.forEach { it.cancel() }
            downloadJobs.clear()
        }
        (runtime as? AutoCloseable)?.let { closeable ->
            runCatching { closeable.close() }
        }
    }

    private fun embedWithAcceleratorFallback(
        kind: ModuleKind,
        file: File,
        invoke: (Accelerator, File) -> FloatArray?,
    ): EmbeddingResult? {
        if (!runtime.isEngineAvailable()) return null
        if (!hasEnoughMemoryFor(kind)) {
            updateModuleError(kind, "Yetersiz RAM (${availableMemoryMbProvider()} MB boş); VPS/BM25 yedeğine geçildi.")
            return null
        }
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

    private suspend fun downloadUnifiedBlocking(url: String) {
        val fileName = deriveUnifiedFileName(url)
        val finalFile = File(modelsDir, fileName)
        val tmpFile = File(modelsDir, "$fileName.part")
        runCatching { modelsDir.mkdirs() }

        unifiedTransientState = UnifiedModelState(
            status = DownloadStatus.DOWNLOADING,
            fileName = fileName,
            filePath = finalFile.absolutePath,
            downloadedBytes = 0L,
            totalBytes = 0L,
            activeAccelerator = activeAccel,
            enabled = textEnabled,
        )
        refreshState()

        val result = runCatching {
            val req = Request.Builder().url(url).build()
            val call = httpClient.newCall(req)
            unifiedActiveCall = call
            call.execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    error("HTTP ${resp.code}")
                }
                val body = resp.body ?: error("Boş yanıt gövdesi")
                val totalBytes = body.contentLength().coerceAtLeast(0L)
                if (tmpFile.exists()) tmpFile.delete()

                val buffer = ByteArray(32 * 1024)
                var written = 0L
                var lastEmit = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tmpFile, false).use { out ->
                        while (true) {
                            if (unifiedCancelled || !currentCoroutineContext().isActive) {
                                throw CancellationException("İndirme iptal edildi")
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            out.write(buffer, 0, read)
                            written += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 100L) {
                                lastEmit = now
                                unifiedTransientState = UnifiedModelState(
                                    status = DownloadStatus.DOWNLOADING,
                                    fileName = fileName,
                                    filePath = finalFile.absolutePath,
                                    downloadedBytes = written,
                                    totalBytes = totalBytes,
                                    activeAccelerator = activeAccel,
                                    enabled = textEnabled,
                                )
                                refreshState()
                            }
                        }
                    }
                }

                if (unifiedCancelled || !currentCoroutineContext().isActive) {
                    throw CancellationException("İndirme iptal edildi")
                }

                if (written <= 0L) {
                    tmpFile.delete()
                    error("İndirilen model dosyası boş.")
                }

                removeOtherUnifiedModels(keepFileName = fileName)
                if (finalFile.exists()) finalFile.delete()
                if (!tmpFile.renameTo(finalFile)) {
                    tmpFile.copyTo(finalFile, overwrite = true)
                    tmpFile.delete()
                }
            }
        }

        unifiedActiveCall = null

        if (result.isSuccess) {
            resetEngineSessionsSafely()
            resetCrashGuardInternal()
            activeAccel = Accelerator.NONE
            unifiedTransientState = null
            refreshState()
            return
        }

        val err = result.exceptionOrNull()
        runCatching { tmpFile.delete() }
        if (err is CancellationException || unifiedCancelled) {
            unifiedTransientState = null
            refreshState()
            return
        }

        unifiedTransientState = UnifiedModelState(
            status = DownloadStatus.ERROR,
            fileName = fileName,
            downloadedBytes = 0L,
            totalBytes = 0L,
            activeAccelerator = activeAccel,
            enabled = textEnabled,
            errorMessage = (err?.message ?: "İndirme hatası").take(180),
        )
        refreshState()
    }

    private fun removeOtherUnifiedModels(keepFileName: String) {
        runCatching {
            modelsDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(LITERTLM_EXT, ignoreCase = true) && f.name != keepFileName) {
                    f.delete()
                }
            }
        }
    }

    private fun cleanupPartFiles() {
        runCatching {
            modelsDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".litertlm.part", ignoreCase = true)) {
                    f.delete()
                }
            }
        }
    }

    private suspend fun downloadModuleBlocking(kind: ModuleKind, url: String) {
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
                            if (pausedFlags[kind] == true || !currentCoroutineContext().isActive) {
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

        val unified = unifiedTransientState ?: run {
            val file = activeUnifiedModelFile()
            if (file != null) {
                val len = file.length()
                UnifiedModelState(
                    status = DownloadStatus.READY,
                    fileName = file.name,
                    filePath = file.absolutePath,
                    downloadedBytes = len,
                    totalBytes = len,
                    activeAccelerator = if (textEnabled) activeAccel else Accelerator.NONE,
                    enabled = textEnabled,
                )
            } else {
                UnifiedModelState(
                    status = DownloadStatus.NOT_DOWNLOADED,
                    enabled = textEnabled,
                )
            }
        }

        val crashBlocked = (runtime as? LiteRtIsolatedClient)?.blockedReasonFor(activeUnifiedModelFile()).orEmpty()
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
            unifiedModel = unified,
            lastErrorDiagnostics = lastErrorDiagnostics.ifBlank { crashBlocked },
            crashBlockedReason = crashBlocked,
        )
    }

    companion object {
        const val MATRYOSHKA_DIMS = 256
        const val MAX_CONTEXT_CHARS = 8_000 * 4
        const val DEFAULT_MIN_FREE_MB = 32L
        const val MODELS_SUBDIR = "models/embeddinggemma2"
        const val LITERTLM_EXT = ".litertlm"

        const val DEFAULT_MT6993_URL =
            "https://huggingface.co/litert-community/embeddinggemma-2-text-vision-440m-litert-lm/resolve/main/embeddinggemma-2-text-vision-440m_MediaTek_MT6993.litertlm"
        const val DEFAULT_LITE_TEXT_URL =
            "https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/main/embeddinggemma-2-text-270m.litertlm"

        const val DEFAULT_UNIFIED_FILE_NAME = "embeddinggemma-2-text-vision-440m_MediaTek_MT6993.litertlm"
        const val LITE_TEXT_FILE_NAME = "embeddinggemma-2-text-270m.litertlm"

        const val DEFAULT_TEXT_URL = DEFAULT_MT6993_URL
        const val DEFAULT_VISION_URL = DEFAULT_MT6993_URL

        private val LEGACY_BROKEN_URLS = setOf(
            "https://huggingface.co/litert-community/embeddinggemma-2/resolve/main/embeddinggemma-2-270m-it.tflite",
            "https://huggingface.co/litert-community/embeddinggemma-2/resolve/main/embeddinggemma-2-170m-vision.tflite",
        )

        private val UNSUPPORTED_LOCAL_EXTENSIONS = setOf("gguf", "txt", "json", "md", "zip", "apk", "pdf")

        val ACCELERATOR_PRIORITY = listOf(
            Accelerator.NPU,
            Accelerator.GPU,
            Accelerator.CPU,
        )

        /** Hatalı eski `.tflite` linklerini veya boş değerleri otomatik resmi MT6993 `.litertlm` linkine geçirir. */
        fun resolveModelUrl(rawUrl: String): String {
            val clean = rawUrl.trim()
            if (clean.isBlank() || clean in LEGACY_BROKEN_URLS) {
                return DEFAULT_MT6993_URL
            }
            return clean
        }

        fun isValidHttpUrl(url: String): Boolean {
            val clean = url.trim()
            return (clean.startsWith("https://", ignoreCase = true) ||
                clean.startsWith("http://", ignoreCase = true)) &&
                clean.substringAfter("://", "").substringBefore('/').isNotBlank()
        }

        fun deriveUnifiedFileName(url: String): String {
            val pathPart = url.trim().substringBefore('?').substringBefore('#')
            val rawSeg = pathPart.substringAfterLast('/', "").trim()
            if (rawSeg.isBlank()) return DEFAULT_UNIFIED_FILE_NAME
            val clean = rawSeg.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return if (clean.endsWith(LITERTLM_EXT, ignoreCase = true)) {
                clean
            } else {
                "$clean$LITERTLM_EXT"
            }
        }

        internal fun validateLocalModelName(displayName: String?): String? {
            val clean = displayName?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val ext = clean.substringAfterLast('.', "").lowercase()
            if (ext in UNSUPPORTED_LOCAL_EXTENSIONS) {
                return "Desteklenmeyen dosya türü (.$ext). Lütfen .litertlm paketi seçin."
            }
            return null
        }

        internal fun sanitizeImportedFileName(displayName: String?): String {
            val raw = displayName?.trim()?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
            val clean = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
                .trim('_', '.')
            if (clean.isBlank()) return "imported-$DEFAULT_UNIFIED_FILE_NAME"
            return if (clean.endsWith(LITERTLM_EXT, ignoreCase = true)) {
                clean
            } else {
                val stem = clean.substringBeforeLast('.', clean).ifBlank { "embeddinggemma-2" }
                "$stem$LITERTLM_EXT"
            }
        }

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
