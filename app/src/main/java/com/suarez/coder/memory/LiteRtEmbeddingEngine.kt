package com.suarez.coder.memory

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.ModelType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Resmi Google LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android:0.18.0` +
 * `litert-npu-runtime-mediatek:2.3.0`) tabanlı, tek-iş-parçacıklı
 * NPU (MediaTek Dimensity 9500 `MT6993`) → GPU → CPU → BM25 çıkarım motoru.
 *
 * - `.litertlm` paketi `EmbeddingEngine` + `EmbeddingEngineConfig` ile `Dispatchers.IO.limitedParallelism(1)`
 *   üzerinde başlatılır; `initialize()` ve `close()` asla Android main thread'de çalışmaz.
 * - `Backend.NPU(nativeLibraryDir)` hata verirse `Backend.GPU()` → `Backend.CPU()` → `FALLBACK_BM25`
 *   sırasıyla çökmeden düşüş (fallback) yapar ve her aşamanın gerçek istisna sınıfını/mesajını korur.
 * - Çıktı vektörleri daima 256-dim Matryoshka L2 birim normalizasyonuna indirgenir.
 * - `close()` yalnızca bir kez güvenli şekilde çağrılır.
 */
class LiteRtEmbeddingEngine(
    private val context: Context? = null,
    private val backendFactory: BackendFactory = GoogleLiteRtLmBackendFactory(),
    @OptIn(ExperimentalCoroutinesApi::class)
    internal val inferenceDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) : LiteRtEmbeddingEngine.EmbeddingEngineDriver, AutoCloseable, Closeable {

    interface EmbeddingEngineDriver : OnDeviceEmbeddingManager.LiteRtEmbeddingRuntime, AutoCloseable {
        val lastError: String?
        suspend fun embedText(
            modelFile: File,
            text: String,
            targetDim: Int = MATRYOSHKA_DIMS,
        ): Pair<FloatArray, ActiveAccelerator>?
        suspend fun embedImage(
            modelFile: File,
            imageBytes: ByteArray,
            targetDim: Int = MATRYOSHKA_DIMS,
        ): Pair<FloatArray, ActiveAccelerator>?
        suspend fun benchmark(
            textModelFile: File?,
            visionModelFile: File?,
            sampleImageBytes: ByteArray? = null,
        ): BenchmarkResult
        suspend fun resetSessions()
    }

    init {
        context?.applicationInfo?.nativeLibraryDir?.takeIf { it.isNotBlank() }?.let {
            defaultNativeLibraryDir = it
        }
        context?.cacheDir?.let { cache ->
            runCatching { cache.mkdirs() }
            defaultCacheDir = cache.absolutePath
        }
    }

    enum class ActiveAccelerator(
        val badgeLabel: String,
        val shortLabel: String,
        val legacyAccelerator: OnDeviceEmbeddingManager.Accelerator,
    ) {
        NPU("NPU • Dimensity 9500", "NPU", OnDeviceEmbeddingManager.Accelerator.NPU),
        GPU("GPU • OpenCL", "GPU", OnDeviceEmbeddingManager.Accelerator.GPU),
        CPU("CPU", "CPU", OnDeviceEmbeddingManager.Accelerator.CPU),
        FALLBACK_BM25("BM25 Yedek", "BM25", OnDeviceEmbeddingManager.Accelerator.NONE);

        companion object {
            fun fromLegacy(acc: OnDeviceEmbeddingManager.Accelerator): ActiveAccelerator = when (acc) {
                OnDeviceEmbeddingManager.Accelerator.NPU -> NPU
                OnDeviceEmbeddingManager.Accelerator.GPU -> GPU
                OnDeviceEmbeddingManager.Accelerator.CPU -> CPU
                OnDeviceEmbeddingManager.Accelerator.NONE -> FALLBACK_BM25
            }
        }
    }

    data class BenchmarkResult(
        val activeAccelerator: ActiveAccelerator,
        val textLatencyMs: Long?,
        val visionLatencyMs: Long?,
        val totalLatencyMs: Long,
        val textModelBytes: Long,
        val visionModelBytes: Long,
        val vectorDim: Int = MATRYOSHKA_DIMS,
        val hardwareCapabilities: Set<ActiveAccelerator> = emptySet(),
        val timestampMs: Long = System.currentTimeMillis(),
        val note: String = "",
        val errorDiagnostics: String = "",
    )

    /** LiteRT-LM oturum arayüzü: üretimde gerçek `EmbeddingEngine`, testte sahte sürücü. */
    interface ModelSession : AutoCloseable {
        val accelerator: ActiveAccelerator
        val supportsVision: Boolean get() = true
        fun embedText(text: String, targetDim: Int): FloatArray
        fun embedImage(imageBytes: ByteArray, targetDim: Int): FloatArray
    }

    interface BackendFactory {
        fun availableHardwareAccelerators(context: Context?): Set<ActiveAccelerator>
        fun openSession(
            modelFile: File,
            accelerator: ActiveAccelerator,
            context: Context?,
        ): ModelSession
    }

    private data class SessionKey(
        val path: String,
        val length: Long,
        val lastModified: Long,
        val accelerator: ActiveAccelerator,
    )

    private data class PreparedSession(
        val key: SessionKey,
        val session: ModelSession,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { session.close() }
            }
        }
    }

    private val closed = AtomicBoolean(false)
    private val sessions = LinkedHashMap<String, PreparedSession>()

    @Volatile
    var activeAccelerator: ActiveAccelerator = ActiveAccelerator.FALLBACK_BM25
        private set

    @Volatile
    override var lastError: String? = null
        private set

    override fun isEngineAvailable(): Boolean {
        if (closed.get()) return false
        return runCatching {
            if (backendFactory !is GoogleLiteRtLmBackendFactory) return true
            Class.forName(
                "com.google.ai.edge.litertlm.EmbeddingEngine",
                false,
                LiteRtEmbeddingEngine::class.java.classLoader,
            )
            true
        }.getOrDefault(false)
    }

    /** İstenen hızlandırıcı ile metin embedding'i çalıştırır (tek-iş-parçacıklı executor üzerinde). */
    override fun runTextEmbedding(
        modelFile: File,
        accelerator: OnDeviceEmbeddingManager.Accelerator,
        text: String,
        targetDim: Int,
    ): FloatArray? {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return null
        }
        val mapped = ActiveAccelerator.fromLegacy(accelerator)
        if (mapped == ActiveAccelerator.FALLBACK_BM25) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return null
        }
        return runOnEngineThreadBlocking {
            val errors = LinkedHashMap<ActiveAccelerator, String>()
            val vec = runTextInternal(modelFile, mapped, text, targetDim, errors)
            if (vec == null && errors.isNotEmpty()) {
                lastError = formatDiagnostics(errors)
            }
            vec
        }
    }

    /** İstenen hızlandırıcı ile görsel embedding'i çalıştırır. */
    override fun runImageEmbedding(
        modelFile: File,
        accelerator: OnDeviceEmbeddingManager.Accelerator,
        imageBytes: ByteArray,
        targetDim: Int,
    ): FloatArray? {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L || imageBytes.isEmpty()) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return null
        }
        val mapped = ActiveAccelerator.fromLegacy(accelerator)
        if (mapped == ActiveAccelerator.FALLBACK_BM25) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return null
        }
        return runOnEngineThreadBlocking {
            val errors = LinkedHashMap<ActiveAccelerator, String>()
            val vec = runImageInternal(modelFile, mapped, imageBytes, targetDim, errors)
            if (vec == null && errors.isNotEmpty()) {
                lastError = formatDiagnostics(errors)
            }
            vec
        }
    }

    /** NPU → GPU → CPU öncelik sırasıyla doğrudan metin çıkarımı (suspend). */
    override suspend fun embedText(
        modelFile: File,
        text: String,
        targetDim: Int,
    ): Pair<FloatArray, ActiveAccelerator>? = withContext(inferenceDispatcher) {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            lastError = "Model dosyası yok veya boş: ${modelFile.name}"
            return@withContext null
        }
        val attemptErrors = LinkedHashMap<ActiveAccelerator, String>()
        for (accel in PRIORITY_ORDER) {
            val vec = runTextInternal(modelFile, accel, text, targetDim, attemptErrors)
            if (vec != null && vec.isNotEmpty()) {
                lastError = if (attemptErrors.isEmpty()) null else formatDiagnostics(attemptErrors)
                return@withContext vec to accel
            }
        }
        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        lastError = formatDiagnostics(attemptErrors).ifBlank { "Tüm donanım motorları boş vektör döndü" }
        null
    }

    /** NPU → GPU → CPU öncelik sırasıyla doğrudan görsel çıkarımı (suspend). */
    override suspend fun embedImage(
        modelFile: File,
        imageBytes: ByteArray,
        targetDim: Int,
    ): Pair<FloatArray, ActiveAccelerator>? = withContext(inferenceDispatcher) {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L || imageBytes.isEmpty()) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return@withContext null
        }
        val attemptErrors = LinkedHashMap<ActiveAccelerator, String>()
        for (accel in PRIORITY_ORDER) {
            val vec = runImageInternal(modelFile, accel, imageBytes, targetDim, attemptErrors)
            if (vec != null && vec.isNotEmpty()) {
                lastError = if (attemptErrors.isEmpty()) null else formatDiagnostics(attemptErrors)
                return@withContext vec to accel
            }
        }
        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        if (attemptErrors.isNotEmpty()) {
            lastError = formatDiagnostics(attemptErrors)
        }
        null
    }

    /** Cihazın desteklediği donanım hızlandırıcılarını güvenle sorgular (çökmeden). */
    suspend fun probeHardwareCapabilities(): Set<ActiveAccelerator> = withContext(inferenceDispatcher) {
        runCatching { backendFactory.availableHardwareAccelerators(context) }
            .getOrDefault(emptySet())
    }

    /** Eski veya değiştirilmiş model oturumlarını tek-thread üzerinde güvenli kapatır. */
    override suspend fun resetSessions() = withContext(inferenceDispatcher) {
        sessions.values.toList().forEach { runCatching { it.close() } }
        sessions.clear()
        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        lastError = null
    }

    /**
     * Yüklü `.litertlm` paketi üzerinde canlı çıkarım + gecikme (ms) benchmark'ı çalıştırır.
     * Model indirilmemiş veya native kütüphane yoksa çökmeden BM25 fallback ölçümünü ve
     * her hızlandırıcı (`NPU`, `GPU`, `CPU`) için yakalanan gerçek hata teşhisini döner.
     */
    override suspend fun benchmark(
        textModelFile: File?,
        visionModelFile: File?,
        sampleImageBytes: ByteArray?,
    ): BenchmarkResult = withContext(inferenceDispatcher) {
        val hwCaps = runCatching { backendFactory.availableHardwareAccelerators(context) }
            .getOrDefault(emptySet())
        val textBytes = textModelFile?.takeIf { it.isFile }?.length() ?: 0L
        val visionBytes = visionModelFile?.takeIf { it.isFile }?.length() ?: 0L

        var bestAccel = ActiveAccelerator.FALLBACK_BM25
        var textLatencyMs: Long? = null
        var visionLatencyMs: Long? = null
        val notes = mutableListOf<String>()
        val textErrors = LinkedHashMap<ActiveAccelerator, String>()
        val visionErrors = LinkedHashMap<ActiveAccelerator, String>()

        if (textModelFile != null && textBytes > 0L) {
            val t0 = System.nanoTime()
            var succeeded: ActiveAccelerator? = null
            for (accel in PRIORITY_ORDER) {
                val vec = runTextInternal(
                    textModelFile,
                    accel,
                    "LiteRT-LM Dimensity 9500 embedding benchmark check",
                    MATRYOSHKA_DIMS,
                    textErrors,
                )
                if (vec != null && vec.isNotEmpty()) {
                    succeeded = accel
                    break
                }
            }
            val dt = max(1L, (System.nanoTime() - t0) / 1_000_000L)
            if (succeeded != null) {
                textLatencyMs = dt
                bestAccel = succeeded
            } else {
                notes += "Metin çıkarımı BM25 yedeğine düştü"
            }
        } else {
            notes += "EmbeddingGemma 2 (.litertlm) modeli seçilmedi/indirilmedi"
        }

        if (visionModelFile != null && visionBytes > 0L) {
            val probeBytes = sampleImageBytes?.takeIf { it.isNotEmpty() } ?: createSyntheticRgbProbePng()
            if (probeBytes.isNotEmpty()) {
                val t0 = System.nanoTime()
                var succeeded: ActiveAccelerator? = null
                for (accel in PRIORITY_ORDER) {
                    val vec = runImageInternal(visionModelFile, accel, probeBytes, MATRYOSHKA_DIMS, visionErrors)
                    if (vec != null && vec.isNotEmpty()) {
                        succeeded = accel
                        break
                    }
                }
                val dt = max(1L, (System.nanoTime() - t0) / 1_000_000L)
                if (succeeded != null) {
                    visionLatencyMs = dt
                    if (bestAccel == ActiveAccelerator.FALLBACK_BM25) {
                        bestAccel = succeeded
                    }
                } else if (textLatencyMs != null && visionModelFile.absolutePath == textModelFile?.absolutePath) {
                    notes += if (visionErrors.isEmpty()) {
                        "Yalnızca metin paketi (vision yok)"
                    } else {
                        "Vision atlandı"
                    }
                } else if (textLatencyMs == null) {
                    notes += "Vision çıkarımı BM25 yedeğine düştü"
                }
            }
        }

        val combinedErrors = if (textErrors.isNotEmpty()) textErrors else visionErrors
        val diagnostics = formatDiagnostics(combinedErrors)
        lastError = diagnostics.ifBlank { null }

        val totalMs = if (textLatencyMs == null && visionLatencyMs == null) {
            val t0 = System.nanoTime()
            OnDeviceEmbeddingManager.normalizeMatryoshka(
                FloatArray(MATRYOSHKA_DIMS) { ((it * 31 + 7) % 19) / 19f },
                MATRYOSHKA_DIMS,
            )
            max(1L, (System.nanoTime() - t0) / 1_000_000L)
        } else {
            (textLatencyMs ?: 0L) + (visionLatencyMs ?: 0L)
        }

        activeAccelerator = bestAccel
        BenchmarkResult(
            activeAccelerator = bestAccel,
            textLatencyMs = textLatencyMs,
            visionLatencyMs = visionLatencyMs,
            totalLatencyMs = totalMs,
            textModelBytes = textBytes,
            visionModelBytes = visionBytes,
            vectorDim = MATRYOSHKA_DIMS,
            hardwareCapabilities = hwCaps,
            note = notes.joinToString(" • "),
            errorDiagnostics = diagnostics,
        )
    }

    private fun runTextInternal(
        modelFile: File,
        accelerator: ActiveAccelerator,
        text: String,
        targetDim: Int,
        attemptErrors: MutableMap<ActiveAccelerator, String>,
    ): FloatArray? {
        return try {
            val prepared = getOrCreateSession(modelFile, accelerator)
            val raw = prepared.session.embedText(text, targetDim)
            if (raw.isEmpty()) {
                attemptErrors[accelerator] = "EmptyEmbedding: model boş vektör döndürdü"
                return null
            }
            activeAccelerator = accelerator
            normalizeMatryoshka(raw, targetDim)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            attemptErrors[accelerator] = formatThrowable(t)
            invalidateSessionFor(modelFile, accelerator)
            null
        }
    }

    private fun runImageInternal(
        modelFile: File,
        accelerator: ActiveAccelerator,
        imageBytes: ByteArray,
        targetDim: Int,
        attemptErrors: MutableMap<ActiveAccelerator, String>,
    ): FloatArray? {
        return try {
            val prepared = getOrCreateSession(modelFile, accelerator)
            if (!prepared.session.supportsVision) {
                return null
            }
            val raw = prepared.session.embedImage(imageBytes, targetDim)
            if (raw.isEmpty()) {
                attemptErrors[accelerator] = "EmptyVisionEmbedding: boş vektör"
                return null
            }
            activeAccelerator = accelerator
            normalizeMatryoshka(raw, targetDim)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            attemptErrors[accelerator] = formatThrowable(t)
            null
        }
    }

    private fun getOrCreateSession(
        modelFile: File,
        accelerator: ActiveAccelerator,
    ): PreparedSession {
        val mapKey = "${modelFile.absolutePath}:${accelerator.name}"
        val desired = SessionKey(
            path = modelFile.absolutePath,
            length = modelFile.length(),
            lastModified = modelFile.lastModified(),
            accelerator = accelerator,
        )
        val existing = sessions[mapKey]
        if (existing != null && existing.key == desired) {
            return existing
        }
        if (existing != null) {
            runCatching { existing.close() }
            sessions.remove(mapKey)
        }

        val session = backendFactory.openSession(modelFile, accelerator, context)
        val prepared = PreparedSession(
            key = desired,
            session = session,
        )
        sessions[mapKey] = prepared
        return prepared
    }

    private fun invalidateSessionFor(modelFile: File, accelerator: ActiveAccelerator) {
        val mapKey = "${modelFile.absolutePath}:${accelerator.name}"
        sessions.remove(mapKey)?.let { runCatching { it.close() } }
    }

    private fun <T> runOnEngineThreadBlocking(block: () -> T): T {
        if (isMainThread()) {
            throw IllegalStateException("LiteRtEmbeddingEngine cannot execute synchronously on the Android main thread")
        }
        return runBlocking(inferenceDispatcher) { block() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val closer = {
            sessions.values.toList().forEach { runCatching { it.close() } }
            sessions.clear()
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        }
        if (isMainThread()) {
            CoroutineScope(SupervisorJob() + inferenceDispatcher).launch {
                closer()
            }
        } else {
            runCatching { runBlocking(inferenceDispatcher) { closer() } }
        }
    }

    suspend fun closeAsync() = withContext(inferenceDispatcher) {
        if (!closed.compareAndSet(false, true)) return@withContext
        sessions.values.toList().forEach { runCatching { it.close() } }
        sessions.clear()
        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
    }

    /**
     * Resmi Google LiteRT-LM 0.18.0 (`EmbeddingEngine` + `EmbeddingEngineConfig`) ve
     * `litert-npu-runtime-mediatek:2.3.0` (`libLiteRtDispatch_MediaTek.so`) üretici fabrikası.
     *
     * MediaTek Dimensity 9500 (`MT6993`) NPU için `Backend.NPU(nativeLibraryDir)` kullanır;
     * başarısız olursa `Backend.GPU()` ve `Backend.CPU(threadCount = 4)` ile devam eder.
     */
    class GoogleLiteRtLmBackendFactory : BackendFactory {

        override fun availableHardwareAccelerators(context: Context?): Set<ActiveAccelerator> {
            val nativeLoaded = runCatching {
                System.loadLibrary("litertlm_jni")
                true
            }.getOrDefault(false)
            if (!nativeLoaded) return emptySet()

            val out = LinkedHashSet<ActiveAccelerator>()
            val nativeLibDir = resolveNativeLibDir(context)
            if (nativeLibDir != null && File(nativeLibDir, MEDIATEK_DISPATCH_SO).isFile) {
                out += ActiveAccelerator.NPU
            }
            out += ActiveAccelerator.GPU
            out += ActiveAccelerator.CPU
            return out
        }

        override fun openSession(
            modelFile: File,
            accelerator: ActiveAccelerator,
            context: Context?,
        ): ModelSession {
            if (isMainThread()) {
                throw IllegalStateException("EmbeddingEngine.initialize() must run on a background thread")
            }
            val nativeLibDir = resolveNativeLibDir(context)
            val cacheDir = resolveWritableCacheDir(context)
            val modelMeta = inspectModelCompatibility(modelFile)
            if (modelMeta != null && modelMeta.modelType != ModelType.EMBEDDING) {
                throw UnsupportedOperationException(
                    "Bu .litertlm paketi '${modelMeta.modelType}' tipinde (generative LLM / uyumsuz); " +
                        "litertlm-android:0.18.0 embedding desteklemiyor. VPS EmbeddingGemma 2 veya " +
                        "embeddinggemma-300M_seq2048_mixed-precision.mediatek.mt6993.tflite (+ CompiledModel) kullanın.",
                )
            }
            val includeVision = modelMeta?.supportsVision ?: true
            val mainBackend = buildBackend(accelerator, nativeLibDir)
            // visionBackend için NPU yerine önce GPU, sonra CPU, sonra metin-yalnız (null) dene
            val visionCandidates: List<Pair<Backend?, Boolean>> = if (!includeVision) {
                listOf(null to false)
            } else {
                when (accelerator) {
                    ActiveAccelerator.NPU, ActiveAccelerator.GPU -> listOf(
                        Backend.GPU() to true,
                        Backend.CPU(threadCount = DEFAULT_CPU_THREADS) to true,
                        null to false,
                    )
                    ActiveAccelerator.CPU, ActiveAccelerator.FALLBACK_BM25 -> listOf(
                        Backend.CPU(threadCount = DEFAULT_CPU_THREADS) to true,
                        null to false,
                    )
                }
            }

            var firstError: Throwable? = null
            for ((vBackend, supportsVis) in visionCandidates) {
                try {
                    return initializeEngine(
                        modelPath = modelFile.absolutePath,
                        accelerator = accelerator,
                        mainBackend = mainBackend,
                        visionBackend = vBackend,
                        cacheDir = cacheDir,
                        supportsVision = supportsVis,
                    )
                } catch (t: Throwable) {
                    if (firstError == null) firstError = t
                }
            }
            throw (firstError ?: IllegalStateException("EmbeddingEngine başlatılamadı"))
        }

        private fun initializeEngine(
            modelPath: String,
            accelerator: ActiveAccelerator,
            mainBackend: Backend,
            visionBackend: Backend?,
            cacheDir: String?,
            supportsVision: Boolean,
        ): LiteRtLmEmbeddingSession {
            val config = EmbeddingEngineConfig(
                modelPath = modelPath,
                backend = mainBackend,
                visionBackend = visionBackend,
                cacheDir = cacheDir,
            )
            val engine = EmbeddingEngine(config)
            val closedFlag = AtomicBoolean(false)
            try {
                engine.initialize()
                return LiteRtLmEmbeddingSession(
                    accelerator = accelerator,
                    engine = engine,
                    supportsVision = supportsVision,
                    closedFlag = closedFlag,
                )
            } catch (t: Throwable) {
                // Başarısız olan Engine üzerinde yalnızca gerçekten initialized ise ve tek kez close() çağır.
                if (engine.isInitialized() && closedFlag.compareAndSet(false, true)) {
                    runCatching { engine.close() }
                }
                throw t
            }
        }

        private data class ModelMeta(
            val modelType: ModelType,
            val supportsVision: Boolean,
        )

        private fun inspectModelCompatibility(modelFile: File): ModelMeta? {
            return runCatching {
                ModelInfo.from(modelFile.absolutePath).use { info ->
                    ModelMeta(
                        modelType = info.modelType,
                        supportsVision = info.inputModalities().vision,
                    )
                }
            }.getOrNull()
        }

        private fun resolveNativeLibDir(context: Context?): String? {
            return context?.applicationInfo?.nativeLibraryDir?.takeIf { it.isNotBlank() }
                ?: defaultNativeLibraryDir
        }

        private fun resolveWritableCacheDir(context: Context?): String? {
            return context?.cacheDir?.let { cache ->
                runCatching { cache.mkdirs() }
                cache.absolutePath
            } ?: defaultCacheDir
        }

        private fun buildBackend(
            accelerator: ActiveAccelerator,
            nativeLibDir: String?,
        ): Backend = when (accelerator) {
            ActiveAccelerator.NPU -> {
                if (nativeLibDir != null) Backend.NPU(nativeLibraryDir = nativeLibDir)
                else Backend.NPU()
            }
            ActiveAccelerator.GPU -> Backend.GPU()
            ActiveAccelerator.CPU, ActiveAccelerator.FALLBACK_BM25 -> {
                Backend.CPU(threadCount = DEFAULT_CPU_THREADS)
            }
        }
    }

    /** Tek bir `EmbeddingEngine` örneğini saran, `close()` çağrısını bir kezle sınırlayan oturum. */
    private class LiteRtLmEmbeddingSession(
        override val accelerator: ActiveAccelerator,
        private val engine: EmbeddingEngine,
        override val supportsVision: Boolean,
        private val closedFlag: AtomicBoolean = AtomicBoolean(false),
    ) : ModelSession {

        override fun embedText(text: String, targetDim: Int): FloatArray {
            check(!closedFlag.get()) { "LiteRT-LM EmbeddingEngine session is closed" }
            val response = engine.computeEmbedding(
                listOf(InputData.Text(text)),
                EmbeddingOptions(normalize = true),
            )
            return response.embedding
        }

        override fun embedImage(imageBytes: ByteArray, targetDim: Int): FloatArray {
            check(!closedFlag.get()) { "LiteRT-LM EmbeddingEngine session is closed" }
            if (!supportsVision) return FloatArray(0)
            val response = engine.computeEmbedding(
                listOf(InputData.Image(imageBytes)),
                EmbeddingOptions(normalize = true),
            )
            return response.embedding
        }

        override fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            if (engine.isInitialized()) {
                runCatching { engine.close() }
            }
        }
    }

    companion object {
        const val MATRYOSHKA_DIMS = 256
        const val DEFAULT_CPU_THREADS = 4
        const val MEDIATEK_DISPATCH_SO = "libLiteRtDispatch_MediaTek.so"

        @Volatile
        internal var defaultNativeLibraryDir: String? = null

        @Volatile
        internal var defaultCacheDir: String? = null

        val PRIORITY_ORDER = listOf(
            ActiveAccelerator.NPU,
            ActiveAccelerator.GPU,
            ActiveAccelerator.CPU,
        )

        internal fun formatThrowable(t: Throwable): String {
            val root = (t as? InvocationTargetException)?.targetException ?: t
            val cls = root.javaClass.simpleName.ifBlank { root.javaClass.name }
            val msg = root.message?.replace('\n', ' ')?.trim().orEmpty()
            return if (msg.isNotBlank()) {
                "$cls: ${msg.take(200)}"
            } else {
                cls
            }
        }

        internal fun formatDiagnostics(errors: Map<ActiveAccelerator, String>): String {
            if (errors.isEmpty()) return ""
            return errors.entries.joinToString(" | ") { (acc, msg) ->
                "${acc.shortLabel}: $msg"
            }
        }

        /** 256 boyuta Matryoshka dilimleme + L2 birim normalizasyonu. */
        fun normalizeMatryoshka(raw: FloatArray, targetDim: Int = MATRYOSHKA_DIMS): FloatArray {
            val dim = max(1, targetDim)
            val sliced = FloatArray(dim)
            val copyLen = minOf(dim, raw.size)
            var sumSq = 0.0
            for (i in 0 until copyLen) {
                val v = raw[i].takeIf { it.isFinite() } ?: 0f
                sliced[i] = v
                sumSq += v.toDouble() * v.toDouble()
            }
            val norm = sqrt(sumSq).toFloat()
            if (norm > 1e-8f) {
                for (i in 0 until dim) {
                    sliced[i] /= norm
                }
            }
            return sliced
        }

        private fun isMainThread(): Boolean = runCatching {
            Looper.getMainLooper()?.thread === Thread.currentThread()
        }.getOrDefault(false)

        private fun createSyntheticRgbProbePng(): ByteArray {
            val bmp = runCatching { Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888) }.getOrNull()
                ?: return ByteArray(16 * 16 * 3) { 64 }
            return try {
                bmp.eraseColor(0xFF3B82F6.toInt())
                val baos = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 90, baos)
                baos.toByteArray()
            } finally {
                runCatching { bmp.recycle() }
            }
        }
    }
}
