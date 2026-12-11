package com.suarez.coder.memory

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.suarez.coder.llm.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt

/**
 * Cihaz-içi ONNX embedding yöneticisi (APK içine ağırlık gömülmez).
 *
 * - 3 hazır tek-dokunuş ONNX INT8 ön-ayarı destekler:
 *   1. **Hızlı Başlangıç** (`all-MiniLM-L6-v2` INT8 ~22 MB + `vocab.txt`)
 *   2. **Çok Dilli Türkçe + Kod** (`intfloat/multilingual-e5-small` INT8 ~113 MB + `tokenizer.json`)
 *   3. **Amiral Gemisi** (`EmbeddingGemma 2` ONNX INT8 ~300 MB + `.onnx_data` + `tokenizer.json`)
 * - Model ve tokenizer dosyalarını `Dispatchers.IO` üzerinden `filesDir/models/embeddinggemma2/`
 *   klasörüne indirir (canlı `%` ilerleme, MB/MB sayacı ve iptal destekli) veya kullanıcının
 *   `OpenDocument` ile seçtiği yerel `.onnx` / `tokenizer.json` / `vocab.txt` dosyalarını kopyalar.
 * - Hızlandırıcı sırası: `ONNX • NNAPI` → `ONNX • CPU (4-thread XNNPACK)` → `BM25 / VPS`.
 */
/**
 * Model dosyaları yalnızca https üzerinden indirilir. Tek istisna aynı cihazdaki geri döngü adresi
 * (yerel geliştirme ve testler); ağ üzerinden düz http hiçbir zaman kabul edilmez.
 */
internal fun isAllowedModelUrl(url: String): Boolean {
    val u = url.trim()
    if (u.startsWith("https://", ignoreCase = true)) return true
    if (!u.startsWith("http://", ignoreCase = true)) return false
    val host = u.substring(7).substringBefore('/').substringBefore('?').substringBeforeLast(':').trim('[', ']').lowercase()
    return host == "localhost" || host == "127.0.0.1" || host == "::1"
}

class OnDeviceEmbeddingManager(
    private val modelsDir: File,
    private val httpClient: OkHttpClient = Http.client,
    private val runtime: LiteRtEmbeddingRuntime = OnnxEmbeddingEngine(),
    private val availableMemoryMbProvider: () -> Long = { defaultAvailableMemoryMb() },
    private val minRequiredFreeMb: Long = DEFAULT_MIN_FREE_MB,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val context: Context? = null,
) : AutoCloseable, CoreEmbeddingBackend {

    enum class ModelPreset(
        val id: String,
        val title: String,
        val subtitle: String,
        val defaultUrl: String,
        val defaultFileName: String,
        val tokenizerUrl: String,
        val tokenizerFileName: String,
        val externalDataUrl: String? = null,
        val externalDataFileName: String? = null,
    ) {
        MINILM_L6_V2(
            id = "minilm_l6_v2",
            title = "Hızlı Başlangıç (all-MiniLM-L6-v2 INT8 · ~22 MB)",
            subtitle = "5 sn'de iner · vocab.txt · <10 ms · %100 garantili",
            defaultUrl = DEFAULT_MINILM_URL,
            defaultFileName = MINILM_FILE_NAME,
            tokenizerUrl = DEFAULT_MINILM_VOCAB_URL,
            tokenizerFileName = "vocab.txt",
        ),
        MULTILINGUAL_E5_SMALL(
            id = "multilingual_e5_small",
            title = "Çok Dilli Türkçe + Kod (multilingual-e5-small INT8 · ~113 MB)",
            subtitle = "100+ dil (TR dahil) · Güçlü kod/metin eşleştirme",
            defaultUrl = DEFAULT_E5_SMALL_URL,
            defaultFileName = E5_SMALL_FILE_NAME,
            tokenizerUrl = DEFAULT_E5_TOKENIZER_URL,
            tokenizerFileName = "tokenizer.json",
        ),
        EMBEDDING_GEMMA_2(
            id = "embeddinggemma_2",
            title = "Amiral Gemisi (EmbeddingGemma 2 ONNX INT8 · ~300 MB)",
            subtitle = "8K bağlam · 768-dim tam kalite (opsiyonel 256-dim) · onnx-community",
            defaultUrl = DEFAULT_GEMMA2_ONNX_URL,
            defaultFileName = GEMMA2_FILE_NAME,
            tokenizerUrl = DEFAULT_GEMMA2_TOKENIZER_URL,
            tokenizerFileName = "tokenizer.json",
            externalDataUrl = DEFAULT_GEMMA2_DATA_URL,
            externalDataFileName = GEMMA2_DATA_FILE_NAME,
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
            paramLabel = "ONNX Runtime INT8",
            estimatedRamMb = 128,
            defaultUrl = DEFAULT_MINILM_URL,
        ),
        VISION(
            id = "vision",
            fileName = "embeddinggemma2-170m-vision.tflite",
            label = "Vision Modülü (Ortak Uzay)",
            paramLabel = "ONNX / VPS",
            estimatedRamMb = 128,
            defaultUrl = DEFAULT_MINILM_URL,
        ),
    }

    enum class Accelerator(val shortLabel: String, val detailLabel: String) {
        NPU("NNAPI", "ONNX NNAPI (NPU/GPU)"),
        GPU("GPU", "ONNX NNAPI/GPU"),
        CPU("CPU", "ONNX CPU (XNNPACK)"),
        NONE("BM25", "Yedek (VPS / BM25)"),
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
        val tokenizerReady: Boolean = false,
        val activeFileLabel: String = "",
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

    data class IndexSignature(
        val modelId: String,
        val dimension: Int,
    ) {
        val key: String get() = "$modelId:$dimension"
    }

    data class VisionTowerState(
        val status: DownloadStatus = DownloadStatus.NOT_DOWNLOADED,
        val fileName: String = "",
        val filePath: String = "",
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val activeAccelerator: Accelerator = Accelerator.NONE,
        val enabled: Boolean = true,
        val errorMessage: String? = null,
        val activeFileLabel: String = "",
    ) {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else if (status == DownloadStatus.READY) 1f else 0f

        val progressPercent: Int
            get() = (progress * 100f).toInt().coerceIn(0, 100)
    }

    data class ManagerState(
        val textModule: ModuleState,
        val visionModule: ModuleState,
        val activeAccelerator: Accelerator = Accelerator.NONE,
        val vectorDim: Int = DEFAULT_TARGET_DIMS,
        val modelDirPath: String = "",
        val hardwareCapabilities: Set<OnnxEmbeddingEngine.ActiveAccelerator> = emptySet(),
        val lastBenchmarkMs: Long? = null,
        val lastTextBenchmarkMs: Long? = null,
        val lastVisionBenchmarkMs: Long? = null,
        val isBenchmarking: Boolean = false,
        val benchmarkSummary: String = "",
        val unifiedModel: UnifiedModelState = UnifiedModelState(),
        val lastErrorDiagnostics: String = "",
        val lastCosineSimilarity: Double? = null,
        val targetVectorDim: Int = DEFAULT_TARGET_DIMS,
        val visionTower: VisionTowerState = VisionTowerState(),
        val indexSignatureKey: String = "",
    ) {
        val activeBadgeLabel: String
            get() = OnnxEmbeddingEngine.ActiveAccelerator.fromLegacy(activeAccelerator).badgeLabel

        val totalDownloadedBytes: Long
            get() = if (unifiedModel.downloadedBytes > 0L) unifiedModel.downloadedBytes
            else textModule.downloadedBytes + visionModule.downloadedBytes
    }

    data class EmbeddingResult(
        val vector: FloatArray,
        val accelerator: Accelerator,
        val dim: Int = DEFAULT_TARGET_DIMS,
    )

    interface LiteRtEmbeddingRuntime {
        fun isEngineAvailable(): Boolean
        fun runTextEmbedding(modelFile: File, accelerator: Accelerator, text: String, targetDim: Int): FloatArray?
        fun runImageEmbedding(modelFile: File, accelerator: Accelerator, imageBytes: ByteArray, targetDim: Int): FloatArray?
        suspend fun runTextEmbeddingAsync(
            modelFile: File,
            accelerator: Accelerator,
            text: String,
            targetDim: Int,
        ): FloatArray? = withContext(Dispatchers.IO) {
            runTextEmbedding(modelFile, accelerator, text, targetDim)
        }
    }

    private data class DownloadAsset(
        val url: String,
        val targetFileName: String,
        val required: Boolean = true,
    )

    private val downloadJobs = ConcurrentHashMap<ModuleKind, Job>()
    private val pausedFlags = ConcurrentHashMap<ModuleKind, Boolean>()
    private val signatureListeners = CopyOnWriteArrayList<(IndexSignature) -> Unit>()

    @Volatile private var unifiedDownloadJob: Job? = null
    @Volatile private var unifiedActiveCall: Call? = null
    @Volatile private var unifiedCancelled: Boolean = false
    @Volatile private var unifiedTransientState: UnifiedModelState? = null

    @Volatile private var visionTowerDownloadJob: Job? = null
    @Volatile private var visionTowerActiveCall: Call? = null
    @Volatile private var visionTowerCancelled: Boolean = false
    @Volatile private var visionTowerTransientState: VisionTowerState? = null
    @Volatile private var attachedVisionDelegate: VisionEmbeddingDelegate? = null
    @Volatile private var attachedVisionResetCallback: (() -> Unit)? = null

    @Volatile private var textEnabled: Boolean = true
    @Volatile private var visionEnabled: Boolean = true
    @Volatile private var activeAccel: Accelerator = Accelerator.NONE
    @Volatile private var targetVectorDim: Int = DEFAULT_TARGET_DIMS
    @Volatile private var activeVectorDim: Int = DEFAULT_TARGET_DIMS
    @Volatile private var hwCapabilities: Set<OnnxEmbeddingEngine.ActiveAccelerator> = emptySet()
    @Volatile private var lastBenchmarkMs: Long? = null
    @Volatile private var lastTextBenchmarkMs: Long? = null
    @Volatile private var lastVisionBenchmarkMs: Long? = null
    @Volatile private var benchmarking: Boolean = false
    @Volatile private var benchmarkSummary: String = ""
    @Volatile private var lastErrorDiagnostics: String = ""
    @Volatile private var lastCosineSimilarity: Double? = null

    private val _state = MutableStateFlow(buildSnapshot())
    val state: StateFlow<ManagerState> = _state.asStateFlow()

    init {
        refreshState()
    }

    fun modelFile(kind: ModuleKind): File = File(modelsDir, kind.fileName)
    fun partFile(kind: ModuleKind): File = File(modelsDir, "${kind.fileName}.part")

    /** `filesDir/models/embeddinggemma2/` altındaki aktif birleşik `.onnx` modelini döner. */
    fun activeUnifiedModelFile(): File? {
        if (!modelsDir.isDirectory) return null
        val files = modelsDir.listFiles { f ->
            f.isFile && f.name.endsWith(ONNX_EXT, ignoreCase = true) && f.length() > 0L
        } ?: return null
        return files.maxByOrNull { it.lastModified() }
    }

    fun hasTokenizerInDir(): Boolean {
        if (!modelsDir.isDirectory) return false
        val tokJson = File(modelsDir, "tokenizer.json")
        val vocabTxt = File(modelsDir, "vocab.txt")
        return (tokJson.isFile && tokJson.length() > 0L) || (vocabTxt.isFile && vocabTxt.length() > 0L)
    }

    fun resolveTextModelFile(): File? {
        if (!textEnabled) return null
        activeUnifiedModelFile()?.let { return it }
        return modelFile(ModuleKind.TEXT_CODE).takeIf { it.isFile && it.length() > 0L }
    }

    fun resolveVisionModelFile(): File? {
        if (!visionEnabled) return null
        return activeVisionTowerFile()
    }

    fun visionDir(): File = File(modelsDir, VISION_SUBDIR)

    fun activeVisionTowerFile(): File? {
        val vDir = visionDir()
        if (vDir.isDirectory) {
            val found = vDir.listFiles { f ->
                f.isFile && f.name.endsWith(ONNX_EXT, ignoreCase = true) && f.length() > 0L
            }?.maxByOrNull { it.lastModified() }
            if (found != null) return found
        }
        return modelFile(ModuleKind.VISION).takeIf { it.isFile && it.length() > 0L }
    }

    fun isVisionTowerReady(): Boolean = visionEnabled && activeVisionTowerFile() != null

    fun setTargetDimension(dim: Int) {
        val normalized = normalizeTargetDimension(dim)
        val changed = targetVectorDim != normalized
        targetVectorDim = normalized
        activeVectorDim = normalized
        if (changed) {
            notifySignatureChanged()
        }
        refreshState()
    }

    fun targetDimension(): Int = targetVectorDim

    fun currentIndexSignature(): IndexSignature {
        val file = activeUnifiedModelFile() ?: modelFile(ModuleKind.TEXT_CODE).takeIf { it.isFile && it.length() > 0L }
        val modelId = if (file != null) "${file.name}:${file.length()}" else "none"
        return IndexSignature(modelId = modelId, dimension = targetVectorDim)
    }

    fun registerSignatureChangeListener(listener: (IndexSignature) -> Unit) {
        if (listener !in signatureListeners) {
            signatureListeners += listener
        }
    }

    fun interface VisionEmbeddingDelegate {
        suspend fun embedImage(imageBytes: ByteArray, targetDim: Int): EmbeddingResult?
    }

    fun attachVisionEmbedder(delegate: VisionEmbeddingDelegate?) {
        attachedVisionDelegate = delegate
    }

    private fun notifySignatureChanged() {
        val sig = currentIndexSignature()
        signatureListeners.forEach { listener ->
            runCatching { listener(sig) }
        }
    }

    fun setUnifiedEnabled(enabled: Boolean) {
        textEnabled = enabled
        refreshState()
    }

    fun setVisionTowerEnabled(enabled: Boolean) {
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

    fun isUnifiedReady(): Boolean = textEnabled && activeUnifiedModelFile() != null && hasTokenizerInDir()

    fun refreshState() {
        _state.value = buildSnapshot()
    }

    /** İndirilebilir EmbeddingGemma 2 Vision Tower (`vision_encoder_q4.onnx` + `.onnx_data`) başlatır. */
    fun startVisionTowerDownload(url: String = DEFAULT_GEMMA2_VISION_ONNX_URL) {
        val cleanUrl = resolveVisionUrl(url)
        if (!isValidHttpUrl(cleanUrl)) {
            visionTowerTransientState = VisionTowerState(
                status = DownloadStatus.ERROR,
                fileName = deriveVisionFileName(cleanUrl),
                enabled = visionEnabled,
                errorMessage = "Geçersiz Vision Tower URL'si (http/https gerekli).",
            )
            refreshState()
            return
        }
        cancelVisionTowerDownloadInternal(clearTransient = false)
        visionTowerCancelled = false
        val job = scope.launch(Dispatchers.IO) {
            downloadVisionTowerBlocking(cleanUrl)
        }
        visionTowerDownloadJob = job
    }

    suspend fun downloadVisionTowerNow(url: String = DEFAULT_GEMMA2_VISION_ONNX_URL): VisionTowerState =
        withContext(Dispatchers.IO) {
            val cleanUrl = resolveVisionUrl(url)
            if (!isValidHttpUrl(cleanUrl)) {
                val err = VisionTowerState(
                    status = DownloadStatus.ERROR,
                    fileName = deriveVisionFileName(cleanUrl),
                    enabled = visionEnabled,
                    errorMessage = "Geçersiz Vision Tower URL'si (http/https gerekli).",
                )
                visionTowerTransientState = err
                refreshState()
                return@withContext err
            }
            cancelVisionTowerDownloadInternal(clearTransient = false)
            visionTowerCancelled = false
            downloadVisionTowerBlocking(cleanUrl)
            _state.value.visionTower
        }

    fun cancelVisionTowerDownload() {
        cancelVisionTowerDownloadInternal(clearTransient = true)
        refreshState()
    }

    private fun cancelVisionTowerDownloadInternal(clearTransient: Boolean) {
        visionTowerCancelled = true
        runCatching { visionTowerActiveCall?.cancel() }
        visionTowerActiveCall = null
        visionTowerDownloadJob?.cancel()
        visionTowerDownloadJob = null
        runCatching {
            visionDir().listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".part", ignoreCase = true)) f.delete()
            }
        }
        if (clearTransient) {
            visionTowerTransientState = null
        }
    }

    fun deleteVisionTower() {
        cancelVisionTowerDownloadInternal(clearTransient = true)
        runCatching {
            visionDir().listFiles()?.forEach { f -> if (f.isFile) f.delete() }
            modelFile(ModuleKind.VISION).takeIf { it.exists() }?.delete()
            partFile(ModuleKind.VISION).takeIf { it.exists() }?.delete()
        }
        attachedVisionResetCallback?.invoke()
        refreshState()
    }

    /** Seçilen ONNX modelini (+ gerekiyorsa `.onnx_data` ve `tokenizer.json`/`vocab.txt`) indirir. */
    fun startUnifiedDownload(url: String = DEFAULT_MINILM_URL) {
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
            downloadUnifiedBundleBlocking(cleanUrl)
        }
        unifiedDownloadJob = job
    }

    suspend fun downloadUnifiedNow(url: String = DEFAULT_MINILM_URL): UnifiedModelState =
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
            downloadUnifiedBundleBlocking(cleanUrl)
            _state.value.unifiedModel
        }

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

    fun deleteUnifiedModel() {
        cancelUnifiedDownloadInternal(clearTransient = true)
        runCatching {
            modelsDir.listFiles()?.forEach { f ->
                if (f.isFile && isManagedOnnxArtifact(f.name)) {
                    f.delete()
                }
            }
        }
        activeAccel = Accelerator.NONE
        lastErrorDiagnostics = ""
        lastCosineSimilarity = null
        notifySignatureChanged()
        refreshState()
    }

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
                activeFileLabel = targetName,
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
                                activeFileLabel = targetName,
                            )
                            refreshState()
                        }
                    }
                }
                if (totalWritten <= 0L) {
                    tmpFile.delete()
                    error("Seçilen dosya boş (0 byte).")
                }
                if (targetName.endsWith(ONNX_EXT, ignoreCase = true)) {
                    removeOtherOnnxFiles(keepFileName = targetName)
                } else if (targetName == "tokenizer.json") {
                    File(modelsDir, "vocab.txt").takeIf { it.exists() }?.delete()
                } else if (targetName == "vocab.txt") {
                    File(modelsDir, "tokenizer.json").takeIf { it.exists() }?.delete()
                }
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

            lastErrorDiagnostics = ""
            resetEngineSessionsSafely()
            activeAccel = Accelerator.NONE
            unifiedTransientState = null
            notifySignatureChanged()
            refreshState()
            true
        }

    fun registerVisionResetCallback(cb: () -> Unit) {
        attachedVisionResetCallback = cb
    }

    private suspend fun resetEngineSessionsSafely() {
        val engine = runtime as? OnnxEmbeddingEngine ?: return
        try {
            engine.resetSessions()
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            val detail = OnnxEmbeddingEngine.formatThrowable(err)
            activeAccel = Accelerator.NONE
            lastErrorDiagnostics = "ONNX oturum sıfırlama uyarısı: $detail"
            runCatching { Log.w(TAG, "ONNX oturumları sıfırlanamadı: $detail", err) }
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
     * Metin veya kod parçasını cihaz üzerinde ONNX Runtime (`NNAPI → CPU XNNPACK`) ile gömer.
     * Model indirilmemişse, bellek yetersizse veya native köprü yoksa null döner (VPS/BM25 fallback).
     */
    suspend fun embedText(
        text: String,
        role: EmbeddingRole = EmbeddingRole.QUERY,
        documentTitle: String? = null,
    ): EmbeddingResult? = withContext(Dispatchers.IO) {
        val clean = text.trim()
        val file = resolveTextModelFile()
        if (clean.isEmpty() || file == null) return@withContext null
        val clipped = clean.take(MAX_CONTEXT_CHARS)
        val desiredDim = targetVectorDim
        if (runtime is OnnxEmbeddingEngine) {
            if (!runtime.isEngineAvailable()) return@withContext null
            if (!hasEnoughMemoryFor(ModuleKind.TEXT_CODE)) {
                val msg = "Yetersiz RAM (${availableMemoryMbProvider()} MB boş); VPS/BM25 yedeğine geçildi."
                unifiedTransientState = unifiedTransientState?.copy(errorMessage = msg)
                updateModuleError(ModuleKind.TEXT_CODE, msg)
                return@withContext null
            }
            val res = runCatching {
                runtime.embedText(
                    modelFile = file,
                    text = clipped,
                    targetDim = desiredDim,
                    role = role,
                    documentTitle = documentTitle,
                )
            }
                .onFailure { err ->
                    if (err is OutOfMemoryError) System.gc()
                    lastErrorDiagnostics = OnnxEmbeddingEngine.formatThrowable(err)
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
            activeVectorDim = res.first.size
            lastErrorDiagnostics = runtime.lastError.orEmpty()
            refreshState()
            return@withContext EmbeddingResult(res.first, accel, res.first.size)
        }
        embedWithAcceleratorFallback(ModuleKind.TEXT_CODE, file) { accel, model ->
            runtime.runTextEmbeddingAsync(model, accel, clipped, desiredDim)
        }
    }

    suspend fun embedQuery(text: String): EmbeddingResult? =
        embedText(text, EmbeddingRole.QUERY)

    suspend fun embedDocument(text: String, title: String? = null): EmbeddingResult? =
        embedText(text, EmbeddingRole.DOCUMENT, documentTitle = title)

    /** Saf JVM :core sözleşmesi adaptörü: Wheel/MMU yalnızca vektörü görür, Android hızlandırıcısı burada kalır. */
    override suspend fun embedCoreText(
        text: String,
        role: EmbeddingRole,
        documentTitle: String?,
    ): CoreEmbeddingBackend.CoreVector? =
        embedText(text, role, documentTitle)?.let { CoreEmbeddingBackend.CoreVector(it.vector) }

    suspend fun embedImage(
        imageBytes: ByteArray,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): EmbeddingResult? = withContext(dispatcher) {
        val file = resolveVisionModelFile()
        if (imageBytes.isEmpty() || file == null) return@withContext null
        attachedVisionDelegate?.let { delegate ->
            return@withContext runCatching { delegate.embedImage(imageBytes, targetVectorDim) }.getOrNull()
        }
        if (runtime is OnnxEmbeddingEngine) return@withContext null
        embedWithAcceleratorFallback(ModuleKind.VISION, file) { accel, model ->
            runtime.runImageEmbedding(model, accel, imageBytes, targetVectorDim)
        }
    }

    /**
     * Settings ve Kokpit üzerinden tek dokunuşla çalışan canlı ONNX kosinüs benzerlik + gecikme testi.
     */
    suspend fun runLiveBenchmark(
        queryA: String = OnnxEmbeddingEngine.DEFAULT_PROBE_QUERY_A,
        queryB: String = OnnxEmbeddingEngine.DEFAULT_PROBE_QUERY_B,
    ): OnnxEmbeddingEngine.BenchmarkResult = withContext(Dispatchers.IO) {
        benchmarking = true
        refreshState()
        try {
            val modelFile = resolveTextModelFile()
            val desiredDim = targetVectorDim
            val res = if (runtime is OnnxEmbeddingEngine) {
                runtime.benchmark(modelFile, queryA, queryB, desiredDim)
            } else {
                val t0 = System.nanoTime()
                val embA = if (modelFile != null) {
                    embedText(queryA, EmbeddingRole.QUERY)
                } else null
                val embB = if (embA != null) {
                    embedText(
                        queryB,
                        EmbeddingRole.DOCUMENT,
                        documentTitle = if (queryB == OnnxEmbeddingEngine.DEFAULT_PROBE_QUERY_B) "Http.kt" else null,
                    )
                } else null
                val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val active = OnnxEmbeddingEngine.ActiveAccelerator.fromLegacy(
                    embA?.accelerator ?: Accelerator.NONE,
                )
                val cos = if (embA != null && embB != null) cosine(embA.vector, embB.vector) else null
                OnnxEmbeddingEngine.BenchmarkResult(
                    activeAccelerator = active,
                    textLatencyMs = if (embA != null) elapsedMs else null,
                    totalLatencyMs = elapsedMs,
                    textModelBytes = modelFile?.length() ?: 0L,
                    vectorDim = embA?.dim ?: desiredDim,
                    note = when {
                        modelFile == null -> "ONNX modeli (.onnx) indirilmedi"
                        cos != null -> String.format(
                            java.util.Locale.US,
                            "Kosinüs(%s): %.3f",
                            OnnxEmbeddingEngine.DEFAULT_PROBE_PAIR_LABEL,
                            cos,
                        )
                        else -> "BM25 yedeğine düştü"
                    },
                    cosineSimilarity = cos,
                )
            }
            activeAccel = res.activeAccelerator.legacyAccelerator
            activeVectorDim = res.vectorDim
            hwCapabilities = res.hardwareCapabilities
            lastBenchmarkMs = res.totalLatencyMs
            lastTextBenchmarkMs = res.textLatencyMs
            lastCosineSimilarity = res.cosineSimilarity
            lastErrorDiagnostics = res.errorDiagnostics.ifBlank {
                (runtime as? OnnxEmbeddingEngine)?.lastError.orEmpty()
            }
            benchmarkSummary = buildString {
                append(res.activeAccelerator.badgeLabel)
                append(" • ")
                append("${res.totalLatencyMs} ms")
                append(" • ${res.vectorDim}-dim")
                if (res.note.isNotBlank()) {
                    append(" • ").append(res.note)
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
            cancelVisionTowerDownloadInternal(clearTransient = false)
            downloadJobs.values.forEach { it.cancel() }
            downloadJobs.clear()
        }
        (runtime as? AutoCloseable)?.let { closeable ->
            runCatching { closeable.close() }
        }
    }

    private suspend fun embedWithAcceleratorFallback(
        kind: ModuleKind,
        file: File,
        invoke: suspend (Accelerator, File) -> FloatArray?,
    ): EmbeddingResult? {
        if (!runtime.isEngineAvailable()) return null
        if (!hasEnoughMemoryFor(kind)) {
            updateModuleError(kind, "Yetersiz RAM (${availableMemoryMbProvider()} MB boş); VPS/BM25 yedeğine geçildi.")
            return null
        }
        if (!file.isFile || file.length() == 0L) return null

        for (accel in ACCELERATOR_PRIORITY) {
            val res = try {
                invoke(accel, file)
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (err is OutOfMemoryError) System.gc()
                null
            }

            if (res != null && res.isNotEmpty()) {
                val outDim = if (res.size >= NATIVE_DIMS && targetVectorDim in 1 until res.size) {
                    targetVectorDim
                } else {
                    res.size
                }
                val normalized = normalizeMatryoshka(res, outDim)
                activeAccel = accel
                activeVectorDim = normalized.size
                refreshState()
                return EmbeddingResult(normalized, accel, normalized.size)
            }
        }
        return null
    }

    fun hasEnoughMemoryFor(kind: ModuleKind): Boolean {
        val freeMb = runCatching { availableMemoryMbProvider() }.getOrDefault(0L)
        return freeMb >= minRequiredFreeMb
    }

    private suspend fun downloadUnifiedBundleBlocking(modelUrl: String) {
        val preset = presetForUrl(modelUrl)
        val modelFileName = preset?.defaultFileName ?: deriveUnifiedFileName(modelUrl)
        val assets = buildAssetList(modelUrl, modelFileName, preset)

        runCatching { modelsDir.mkdirs() }

        unifiedTransientState = UnifiedModelState(
            status = DownloadStatus.DOWNLOADING,
            fileName = modelFileName,
            filePath = File(modelsDir, modelFileName).absolutePath,
            downloadedBytes = 0L,
            totalBytes = 0L,
            activeAccelerator = activeAccel,
            enabled = textEnabled,
            activeFileLabel = modelFileName,
        )
        refreshState()

        val tempFiles = ArrayList<Pair<File, File>>(assets.size)
        var completedBytesBefore = 0L

        val result = runCatching {
            for (asset in assets) {
                val finalFile = File(modelsDir, asset.targetFileName)
                val tmpFile = File(modelsDir, "${asset.targetFileName}.part")
                // Models are executable input for the runtime: only over HTTPS, and only a complete file is accepted.
                require(isAllowedModelUrl(asset.url)) { "${asset.targetFileName}: yalnızca https:// adresinden model indirilir" }
                val req = Request.Builder().url(asset.url).build()
                val call = httpClient.newCall(req)
                unifiedActiveCall = call
                val ok = call.execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        if (!asset.required && resp.code == 404) {
                            return@use false
                        }
                        error("${asset.targetFileName}: HTTP ${resp.code}")
                    }
                    val body = resp.body ?: error("${asset.targetFileName}: Boş yanıt gövdesi")
                    val contentLen = body.contentLength().coerceAtLeast(0L)
                    if (tmpFile.exists()) tmpFile.delete()

                    val buffer = ByteArray(32 * 1024)
                    var written = 0L
                    var lastEmit = 0L
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile, false).use { out ->
                            while (true) {
                                if (unifiedCancelled || !currentCoroutineContext().isActive) {
                                    throw CancellationException("İndirme iptal edildi")
                                }
                                val read = input.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                written += read
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 100L) {
                                    lastEmit = now
                                    unifiedTransientState = UnifiedModelState(
                                        status = DownloadStatus.DOWNLOADING,
                                        fileName = modelFileName,
                                        filePath = File(modelsDir, modelFileName).absolutePath,
                                        downloadedBytes = completedBytesBefore + written,
                                        totalBytes = if (contentLen > 0L) completedBytesBefore + contentLen else 0L,
                                        activeAccelerator = activeAccel,
                                        enabled = textEnabled,
                                        activeFileLabel = asset.targetFileName,
                                    )
                                    refreshState()
                                }
                            }
                        }
                    }
                    if (written <= 0L) {
                        tmpFile.delete()
                        if (!asset.required) return@use false
                        error("${asset.targetFileName}: Boş dosya indirildi.")
                    }
                    // A connection cut mid-way must not leave a truncated model that later counts as installed.
                    if (contentLen > 0L && resp.code != 206 && written != contentLen) {
                        tmpFile.delete()
                        error("${asset.targetFileName}: eksik indirildi ($written / $contentLen bayt)")
                    }
                    runCatching {
                        File(tmpFile.parentFile, "${asset.targetFileName}.sha256").writeText(digest.digest().joinToString("") { "%02x".format(it) })
                    }
                    completedBytesBefore += written
                    tempFiles += (tmpFile to finalFile)
                    true
                }
                if (!ok && asset.required) {
                    error("${asset.targetFileName} indirilemedi.")
                }
            }

            if (unifiedCancelled || !currentCoroutineContext().isActive) {
                throw CancellationException("İndirme iptal edildi")
            }

            // Eski preset artıklarını temizle ve yenilerini atomik taşı
            val keepNames = tempFiles.mapTo(HashSet()) { it.second.name }
            removeStaleOnnxArtifacts(keepNames)
            for ((tmp, final) in tempFiles) {
                if (final.exists()) final.delete()
                if (!tmp.renameTo(final)) {
                    tmp.copyTo(final, overwrite = true)
                    tmp.delete()
                }
            }
        }

        unifiedActiveCall = null

        if (result.isSuccess) {
            lastErrorDiagnostics = ""
            resetEngineSessionsSafely()
            activeAccel = Accelerator.NONE
            unifiedTransientState = null
            notifySignatureChanged()
            refreshState()
            return
        }

        val err = result.exceptionOrNull()
        tempFiles.forEach { (tmp, _) -> runCatching { tmp.delete() } }
        cleanupPartFiles()
        if (err is CancellationException || unifiedCancelled) {
            unifiedTransientState = null
            refreshState()
            return
        }

        unifiedTransientState = UnifiedModelState(
            status = DownloadStatus.ERROR,
            fileName = modelFileName,
            downloadedBytes = 0L,
            totalBytes = 0L,
            activeAccelerator = activeAccel,
            enabled = textEnabled,
            errorMessage = (err?.message ?: "İndirme hatası").take(180),
        )
        refreshState()
    }

    private suspend fun downloadVisionTowerBlocking(modelUrl: String) {
        val modelFileName = deriveVisionFileName(modelUrl)
        val assets = buildVisionAssetList(modelUrl, modelFileName)
        val dir = visionDir()
        runCatching { dir.mkdirs() }

        visionTowerTransientState = VisionTowerState(
            status = DownloadStatus.DOWNLOADING,
            fileName = modelFileName,
            filePath = File(dir, modelFileName).absolutePath,
            downloadedBytes = 0L,
            totalBytes = 0L,
            activeAccelerator = activeAccel,
            enabled = visionEnabled,
            activeFileLabel = modelFileName,
        )
        refreshState()

        val tempFiles = ArrayList<Pair<File, File>>(assets.size)
        var completedBytesBefore = 0L

        val result = runCatching {
            for (asset in assets) {
                val finalFile = File(dir, asset.targetFileName)
                val tmpFile = File(dir, "${asset.targetFileName}.part")
                require(isAllowedModelUrl(asset.url)) { "${asset.targetFileName}: yalnızca https:// adresinden model indirilir" }
                val call = httpClient.newCall(Request.Builder().url(asset.url).build())
                visionTowerActiveCall = call
                val ok = call.execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        if (!asset.required && resp.code == 404) return@use false
                        error("${asset.targetFileName}: HTTP ${resp.code}")
                    }
                    val body = resp.body ?: error("${asset.targetFileName}: Boş yanıt gövdesi")
                    val contentLen = body.contentLength().coerceAtLeast(0L)
                    if (tmpFile.exists()) tmpFile.delete()

                    val buffer = ByteArray(32 * 1024)
                    var written = 0L
                    var lastEmit = 0L
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile, false).use { out ->
                            while (true) {
                                if (visionTowerCancelled || !currentCoroutineContext().isActive) {
                                    throw CancellationException("Vision Tower indirmesi iptal edildi")
                                }
                                val read = input.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                written += read
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 100L) {
                                    lastEmit = now
                                    visionTowerTransientState = VisionTowerState(
                                        status = DownloadStatus.DOWNLOADING,
                                        fileName = modelFileName,
                                        filePath = File(dir, modelFileName).absolutePath,
                                        downloadedBytes = completedBytesBefore + written,
                                        totalBytes = if (contentLen > 0L) completedBytesBefore + contentLen else 0L,
                                        activeAccelerator = activeAccel,
                                        enabled = visionEnabled,
                                        activeFileLabel = asset.targetFileName,
                                    )
                                    refreshState()
                                }
                            }
                        }
                    }
                    if (written <= 0L) {
                        tmpFile.delete()
                        if (!asset.required) return@use false
                        error("${asset.targetFileName}: Boş dosya indirildi.")
                    }
                    // A connection cut mid-way must not leave a truncated model that later counts as installed.
                    if (contentLen > 0L && resp.code != 206 && written != contentLen) {
                        tmpFile.delete()
                        error("${asset.targetFileName}: eksik indirildi ($written / $contentLen bayt)")
                    }
                    runCatching {
                        File(tmpFile.parentFile, "${asset.targetFileName}.sha256").writeText(digest.digest().joinToString("") { "%02x".format(it) })
                    }
                    completedBytesBefore += written
                    tempFiles += (tmpFile to finalFile)
                    true
                }
                if (!ok && asset.required) {
                    error("${asset.targetFileName} indirilemedi.")
                }
            }

            if (visionTowerCancelled || !currentCoroutineContext().isActive) {
                throw CancellationException("Vision Tower indirmesi iptal edildi")
            }

            for ((tmp, final) in tempFiles) {
                if (final.exists()) final.delete()
                if (!tmp.renameTo(final)) {
                    tmp.copyTo(final, overwrite = true)
                    tmp.delete()
                }
            }
            val keepNames = tempFiles.mapTo(HashSet()) { it.second.name }
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name !in keepNames) f.delete()
            }
        }

        visionTowerActiveCall = null

        if (result.isSuccess) {
            attachedVisionResetCallback?.invoke()
            visionTowerTransientState = null
            refreshState()
            return
        }

        val err = result.exceptionOrNull()
        tempFiles.forEach { (tmp, _) -> runCatching { tmp.delete() } }
        runCatching {
            dir.listFiles()?.forEach { f -> if (f.isFile && f.name.endsWith(".part", true)) f.delete() }
        }
        if (err is CancellationException || visionTowerCancelled) {
            visionTowerTransientState = null
            refreshState()
            return
        }

        visionTowerTransientState = VisionTowerState(
            status = DownloadStatus.ERROR,
            fileName = modelFileName,
            downloadedBytes = 0L,
            totalBytes = 0L,
            activeAccelerator = activeAccel,
            enabled = visionEnabled,
            errorMessage = (err?.message ?: "Vision Tower indirme hatası").take(180),
        )
        refreshState()
    }

    private fun buildAssetList(
        modelUrl: String,
        modelFileName: String,
        preset: ModelPreset?,
    ): List<DownloadAsset> {
        if (preset != null) {
            val list = ArrayList<DownloadAsset>(3)
            list += DownloadAsset(preset.defaultUrl, preset.defaultFileName, required = true)
            if (preset.externalDataUrl != null && preset.externalDataFileName != null) {
                list += DownloadAsset(preset.externalDataUrl, preset.externalDataFileName, required = true)
            }
            list += DownloadAsset(preset.tokenizerUrl, preset.tokenizerFileName, required = true)
            return list
        }
        val list = ArrayList<DownloadAsset>(3)
        list += DownloadAsset(modelUrl, modelFileName, required = true)
        inferTokenizerUrls(modelUrl).forEach { (tokUrl, tokName) ->
            list += DownloadAsset(tokUrl, tokName, required = false)
        }
        return list
    }

    private fun removeOtherOnnxFiles(keepFileName: String) {
        runCatching {
            modelsDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(ONNX_EXT, ignoreCase = true) && f.name != keepFileName) {
                    f.delete()
                }
            }
        }
    }

    private fun removeStaleOnnxArtifacts(keepNames: Set<String>) {
        runCatching {
            modelsDir.listFiles()?.forEach { f ->
                if (f.isFile && isManagedOnnxArtifact(f.name) && f.name !in keepNames) {
                    f.delete()
                }
            }
        }
    }

    private fun cleanupPartFiles() {
        runCatching {
            modelsDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".part", ignoreCase = true) &&
                    !f.name.startsWith(ModuleKind.TEXT_CODE.fileName) &&
                    !f.name.startsWith(ModuleKind.VISION.fileName)
                ) {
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
            require(isAllowedModelUrl(url)) { "Yalnızca https:// adresinden model indirilir" }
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

    private fun computeTotalManagedBytes(): Long {
        if (!modelsDir.isDirectory) return 0L
        return modelsDir.listFiles()
            ?.filter { it.isFile && isManagedOnnxArtifact(it.name) }
            ?.sumOf { it.length() } ?: 0L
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

        val tokReady = hasTokenizerInDir()
        val unified = unifiedTransientState ?: run {
            val file = activeUnifiedModelFile()
            if (file != null) {
                val totalLen = computeTotalManagedBytes().coerceAtLeast(file.length())
                UnifiedModelState(
                    status = DownloadStatus.READY,
                    fileName = file.name,
                    filePath = file.absolutePath,
                    downloadedBytes = totalLen,
                    totalBytes = totalLen,
                    activeAccelerator = if (textEnabled) activeAccel else Accelerator.NONE,
                    enabled = textEnabled,
                    tokenizerReady = tokReady,
                )
            } else {
                UnifiedModelState(
                    status = DownloadStatus.NOT_DOWNLOADED,
                    enabled = textEnabled,
                    tokenizerReady = tokReady,
                )
            }
        }

        val visionTower = visionTowerTransientState ?: run {
            val vFile = activeVisionTowerFile()
            if (vFile != null) {
                val vBytes = computeTotalVisionBytes().coerceAtLeast(vFile.length())
                VisionTowerState(
                    status = DownloadStatus.READY,
                    fileName = vFile.name,
                    filePath = vFile.absolutePath,
                    downloadedBytes = vBytes,
                    totalBytes = vBytes,
                    activeAccelerator = if (visionEnabled) activeAccel else Accelerator.NONE,
                    enabled = visionEnabled,
                )
            } else {
                VisionTowerState(
                    status = DownloadStatus.NOT_DOWNLOADED,
                    enabled = visionEnabled,
                )
            }
        }

        return ManagerState(
            textModule = stateFor(ModuleKind.TEXT_CODE, textEnabled),
            visionModule = stateFor(ModuleKind.VISION, visionEnabled),
            activeAccelerator = activeAccel,
            vectorDim = activeVectorDim,
            modelDirPath = modelsDir.absolutePath,
            hardwareCapabilities = hwCapabilities,
            lastBenchmarkMs = lastBenchmarkMs,
            lastTextBenchmarkMs = lastTextBenchmarkMs,
            lastVisionBenchmarkMs = lastVisionBenchmarkMs,
            isBenchmarking = benchmarking,
            benchmarkSummary = benchmarkSummary,
            unifiedModel = unified,
            lastErrorDiagnostics = lastErrorDiagnostics,
            lastCosineSimilarity = lastCosineSimilarity,
            targetVectorDim = targetVectorDim,
            visionTower = visionTower,
            indexSignatureKey = currentIndexSignature().key,
        )
    }

    private fun computeTotalVisionBytes(): Long {
        val dir = visionDir()
        if (!dir.isDirectory) return modelFile(ModuleKind.VISION).takeIf { it.isFile }?.length() ?: 0L
        return dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    companion object {
        private const val TAG = "OnDeviceEmbeddingManager"
        const val MATRYOSHKA_DIMS = 256
        const val NATIVE_DIMS = 768
        const val DEFAULT_TARGET_DIMS = NATIVE_DIMS
        const val MAX_CONTEXT_CHARS = 8_000 * 4
        const val DEFAULT_MIN_FREE_MB = 32L
        const val MODELS_SUBDIR = "models/embeddinggemma2"
        const val VISION_SUBDIR = "vision"
        const val ONNX_EXT = ".onnx"
        const val ONNX_DATA_EXT = ".onnx_data"

        const val DEFAULT_MINILM_URL =
            "https://huggingface.co/Xenova/all-MiniLM-L6-v2/resolve/main/onnx/model_int8.onnx"
        const val DEFAULT_MINILM_VOCAB_URL =
            "https://huggingface.co/Xenova/all-MiniLM-L6-v2/resolve/main/vocab.txt"

        const val DEFAULT_E5_SMALL_URL =
            "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/onnx/model_int8.onnx"
        const val DEFAULT_E5_TOKENIZER_URL =
            "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/tokenizer.json"

        const val DEFAULT_GEMMA2_ONNX_URL =
            "https://huggingface.co/onnx-community/embeddinggemma-2-ONNX/resolve/main/onnx/model_quantized.onnx"
        const val DEFAULT_GEMMA2_DATA_URL =
            "https://huggingface.co/onnx-community/embeddinggemma-2-ONNX/resolve/main/onnx/model_quantized.onnx_data"
        const val DEFAULT_GEMMA2_TOKENIZER_URL =
            "https://huggingface.co/onnx-community/embeddinggemma-2-ONNX/resolve/main/tokenizer.json"

        const val DEFAULT_GEMMA2_VISION_ONNX_URL =
            "https://huggingface.co/onnx-community/embeddinggemma-2-ONNX/resolve/main/onnx/vision_encoder_q4.onnx"
        const val DEFAULT_GEMMA2_VISION_DATA_URL =
            "https://huggingface.co/onnx-community/embeddinggemma-2-ONNX/resolve/main/onnx/vision_encoder_q4.onnx_data"

        const val MINILM_FILE_NAME = "all-MiniLM-L6-v2-int8.onnx"
        const val E5_SMALL_FILE_NAME = "multilingual-e5-small-int8.onnx"
        const val GEMMA2_FILE_NAME = "model_quantized.onnx"
        const val GEMMA2_DATA_FILE_NAME = "model_quantized.onnx_data"
        const val GEMMA2_VISION_FILE_NAME = "vision_encoder_q4.onnx"
        const val GEMMA2_VISION_DATA_FILE_NAME = "vision_encoder_q4.onnx_data"

        const val DEFAULT_TEXT_URL = DEFAULT_MINILM_URL
        const val DEFAULT_VISION_URL = DEFAULT_GEMMA2_VISION_ONNX_URL

        fun normalizeTargetDimension(dim: Int): Int =
            if (dim <= MATRYOSHKA_DIMS) MATRYOSHKA_DIMS else NATIVE_DIMS

        fun resolveVisionUrl(rawUrl: String): String {
            val clean = rawUrl.trim()
            if (clean.isBlank() ||
                clean in LEGACY_NON_ONNX_URLS ||
                clean.endsWith(".litertlm", ignoreCase = true) ||
                clean.endsWith(".tflite", ignoreCase = true)
            ) {
                return DEFAULT_GEMMA2_VISION_ONNX_URL
            }
            return clean
        }

        fun deriveVisionFileName(url: String): String {
            val pathPart = url.trim().substringBefore('?').substringBefore('#')
            val rawSeg = pathPart.substringAfterLast('/', "").trim()
            if (rawSeg.isBlank()) return GEMMA2_VISION_FILE_NAME
            val clean = rawSeg.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return if (clean.endsWith(ONNX_EXT, ignoreCase = true)) clean else "$clean$ONNX_EXT"
        }

        private fun buildVisionAssetList(modelUrl: String, modelFileName: String): List<DownloadAsset> {
            val list = ArrayList<DownloadAsset>(2)
            list += DownloadAsset(modelUrl, modelFileName, required = true)
            if (modelUrl.trim() == DEFAULT_GEMMA2_VISION_ONNX_URL) {
                list += DownloadAsset(DEFAULT_GEMMA2_VISION_DATA_URL, GEMMA2_VISION_DATA_FILE_NAME, required = true)
            } else {
                val baseNoQuery = modelUrl.trim().substringBefore('?').substringBefore('#')
                if (baseNoQuery.endsWith(ONNX_EXT, ignoreCase = true)) {
                    list += DownloadAsset("${baseNoQuery}_data", "${modelFileName}_data", required = false)
                }
            }
            return list
        }

        private val LEGACY_NON_ONNX_URLS = setOf(
            "https://huggingface.co/litert-community/embeddinggemma-2/resolve/main/embeddinggemma-2-270m-it.tflite",
            "https://huggingface.co/litert-community/embeddinggemma-2/resolve/main/embeddinggemma-2-170m-vision.tflite",
            "https://huggingface.co/litert-community/embeddinggemma-2-text-vision-440m-litert-lm/resolve/main/embeddinggemma-2-text-vision-440m_MediaTek_MT6993.litertlm",
            "https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/main/embeddinggemma-2-text-270m.litertlm",
        )

        private val UNSUPPORTED_LOCAL_EXTENSIONS = setOf("gguf", "apk", "zip", "pdf", "litertlm", "tflite")

        val ACCELERATOR_PRIORITY = listOf(
            Accelerator.NPU,
            Accelerator.GPU,
            Accelerator.CPU,
        )

        /** Eski `.tflite` / `.litertlm` veya boş URL'leri varsayılan garantili ONNX INT8 modeline geçirir. */
        fun resolveModelUrl(rawUrl: String): String {
            val clean = rawUrl.trim()
            if (clean.isBlank() ||
                clean in LEGACY_NON_ONNX_URLS ||
                clean.endsWith(".litertlm", ignoreCase = true) ||
                clean.endsWith(".tflite", ignoreCase = true)
            ) {
                return DEFAULT_MINILM_URL
            }
            return clean
        }

        fun presetForUrl(url: String): ModelPreset? {
            val clean = url.trim()
            return ModelPreset.entries.firstOrNull { it.defaultUrl == clean }
        }

        fun isValidHttpUrl(url: String): Boolean {
            val clean = url.trim()
            return (clean.startsWith("https://", ignoreCase = true) ||
                clean.startsWith("http://", ignoreCase = true)) &&
                clean.substringAfter("://", "").substringBefore('/').isNotBlank()
        }

        fun deriveUnifiedFileName(url: String): String {
            presetForUrl(url)?.let { return it.defaultFileName }
            val pathPart = url.trim().substringBefore('?').substringBefore('#')
            val rawSeg = pathPart.substringAfterLast('/', "").trim()
            if (rawSeg.isBlank()) return MINILM_FILE_NAME
            val clean = rawSeg.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return if (clean.endsWith(ONNX_EXT, ignoreCase = true)) clean else "$clean$ONNX_EXT"
        }

        internal fun inferTokenizerUrls(modelUrl: String): List<Pair<String, String>> {
            val marker = "/resolve/"
            val idx = modelUrl.indexOf(marker)
            if (idx <= 0) return emptyList()
            val afterResolve = modelUrl.substring(idx + marker.length)
            val rev = afterResolve.substringBefore('/')
            if (rev.isBlank()) return emptyList()
            val base = "${modelUrl.substring(0, idx)}$marker$rev"
            return listOf(
                "$base/tokenizer.json" to "tokenizer.json",
                "$base/vocab.txt" to "vocab.txt",
            )
        }

        internal fun validateLocalModelName(displayName: String?): String? {
            val clean = displayName?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val ext = clean.substringAfterLast('.', "").lowercase()
            if (ext in UNSUPPORTED_LOCAL_EXTENSIONS) {
                return "Desteklenmeyen dosya türü (.$ext). Lütfen .onnx, .onnx_data, tokenizer.json veya vocab.txt seçin."
            }
            return null
        }

        internal fun sanitizeImportedFileName(displayName: String?): String {
            val raw = displayName?.trim()?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
            val clean = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.')
            if (clean.isBlank()) return "imported-model$ONNX_EXT"
            return when {
                clean.equals("vocab.txt", ignoreCase = true) || clean.endsWith(".txt", ignoreCase = true) -> "vocab.txt"
                clean.equals("tokenizer.json", ignoreCase = true) || clean.endsWith(".json", ignoreCase = true) -> "tokenizer.json"
                clean.endsWith(ONNX_DATA_EXT, ignoreCase = true) -> clean
                clean.endsWith(ONNX_EXT, ignoreCase = true) -> clean
                else -> {
                    val stem = clean.substringBeforeLast('.', clean).ifBlank { "model" }
                    "$stem$ONNX_EXT"
                }
            }
        }

        internal fun isManagedOnnxArtifact(name: String): Boolean {
            return name.endsWith(ONNX_EXT, ignoreCase = true) ||
                name.endsWith(ONNX_DATA_EXT, ignoreCase = true) ||
                name.equals("tokenizer.json", ignoreCase = true) ||
                name.equals("vocab.txt", ignoreCase = true)
        }

        fun defaultDir(filesDir: File): File = File(filesDir, MODELS_SUBDIR)

        fun defaultAvailableMemoryMb(): Long {
            val rt = Runtime.getRuntime()
            val max = rt.maxMemory()
            val used = rt.totalMemory() - rt.freeMemory()
            return ((max - used).coerceAtLeast(0L)) / (1024L * 1024L)
        }

        fun normalizeMatryoshka(raw: FloatArray, dims: Int = MATRYOSHKA_DIMS): FloatArray =
            CoreEmbeddingBackend.normalizeMatryoshka(raw, dims)

        fun cosine(a: FloatArray, b: FloatArray): Double = CoreEmbeddingBackend.cosine(a, b)
    }
}
