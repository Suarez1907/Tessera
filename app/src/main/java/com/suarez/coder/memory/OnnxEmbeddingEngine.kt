package com.suarez.coder.memory

import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.nio.ShortBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Microsoft ONNX Runtime Android (`1.32.0`) tabanlı, tek-iş-parçacıklı cihaz-içi embedding motoru.
 *
 * - Tüm `OrtSession` başlatma, tokenizasyon, çıkarım ve `close()` çağrıları
 *   `Dispatchers.IO.limitedParallelism(1)` üzerinde çalışır (main thread asla bloklanmaz).
 * - Öncelik sırası: `ActiveAccelerator.NNAPI` (`sessionOptions.addNnapi()`, Android NNAPI / MediaTek NPU/GPU)
 *   → `ActiveAccelerator.CPU` (4 iş parçacıklı XNNPACK CPU) → `ActiveAccelerator.FALLBACK_BM25`.
 * - EmbeddingGemma 2 gibi multimodal grafiklerde (`image_features`, `video_features`, `audio_features`)
 *   `session.inputInfo` üzerinden eksik float tensörler tespit edilip `[0, 512]` boş tensör beslenir.
 * - Çıktıda `sentence_embedding` varsa doğrudan okunur (yoksa `last_hidden_state` dikkat-maskeli
 *   **mean-pooling** uygulanır); Matryoshka `256-dim` kırpmasından sonra L2 birim normalizasyonu yapılır.
 * - Tüm `OnnxTensor`, `OrtSession.Result`, `SessionOptions` ve `OrtSession` nesneleri `use {}` ile
 *   sızıntısız kapatılır; JVM/Robolectric testlerinde native `.so` yoksa çökmeden BM25 yedeğine düşer.
 */
class OnnxEmbeddingEngine(
    private val context: Context? = null,
    private val backendFactory: BackendFactory = OrtAndroidBackendFactory(),
    @OptIn(ExperimentalCoroutinesApi::class)
    internal val inferenceDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) : OnDeviceEmbeddingManager.LiteRtEmbeddingRuntime, AutoCloseable, Closeable {

    enum class ActiveAccelerator(
        val badgeLabel: String,
        val shortLabel: String,
        val legacyAccelerator: OnDeviceEmbeddingManager.Accelerator,
    ) {
        NNAPI("ONNX • NNAPI", "NNAPI", OnDeviceEmbeddingManager.Accelerator.NPU),
        CPU("ONNX • CPU", "CPU", OnDeviceEmbeddingManager.Accelerator.CPU),
        FALLBACK_BM25("BM25 Yedek", "BM25", OnDeviceEmbeddingManager.Accelerator.NONE);

        companion object {
            fun fromLegacy(acc: OnDeviceEmbeddingManager.Accelerator): ActiveAccelerator = when (acc) {
                OnDeviceEmbeddingManager.Accelerator.NPU -> NNAPI
                OnDeviceEmbeddingManager.Accelerator.GPU,
                OnDeviceEmbeddingManager.Accelerator.CPU -> CPU
                OnDeviceEmbeddingManager.Accelerator.NONE -> FALLBACK_BM25
            }
        }
    }

    data class BenchmarkResult(
        val activeAccelerator: ActiveAccelerator,
        val textLatencyMs: Long?,
        val visionLatencyMs: Long? = null,
        val totalLatencyMs: Long,
        val textModelBytes: Long,
        val visionModelBytes: Long = 0L,
        val vectorDim: Int = DEFAULT_TARGET_DIMS,
        val hardwareCapabilities: Set<ActiveAccelerator> = emptySet(),
        val timestampMs: Long = System.currentTimeMillis(),
        val note: String = "",
        val errorDiagnostics: String = "",
        val cosineSimilarity: Double? = null,
        val probePairLabel: String = DEFAULT_PROBE_PAIR_LABEL,
    )

    enum class EmbeddingRole {
        QUERY,
        DOCUMENT,
    }

    interface ModelSession : AutoCloseable {
        val accelerator: ActiveAccelerator
        val hasMultimodalFeatureInputs: Boolean
            get() = false
        fun embedText(encoded: OnnxTokenizer.EncodedSequence, targetDim: Int, matryoshka: Boolean): FloatArray
        fun embedWithImageFeatures(
            imageFeatures: FloatArray,
            numTokens: Int,
            featureDim: Int,
            targetDim: Int,
            matryoshka: Boolean,
        ): FloatArray = FloatArray(0)
    }

    internal class ManagedInputMap<T : AutoCloseable> : AutoCloseable {
        val map = LinkedHashMap<String, T>(8)

        fun put(name: String, tensor: T) {
            map.put(name, tensor)?.let { previous -> runCatching { previous.close() } }
        }

        override fun close() {
            val tensors = map.values.toList()
            map.clear()
            tensors.forEach { tensor -> runCatching { tensor.close() } }
        }
    }

    internal data class InputDescriptor(
        val name: String,
        val type: OnnxJavaType?,
        val shape: LongArray?,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is InputDescriptor) return false
            return name == other.name && type == other.type && shape.contentEquals(other.shape)
        }

        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + (type?.hashCode() ?: 0)
            result = 31 * result + (shape?.contentHashCode() ?: 0)
            return result
        }
    }

    internal data class EmptyFloatTensorSpec(
        val name: String,
        val shape: LongArray,
        val javaType: OnnxJavaType = OnnxJavaType.FLOAT,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is EmptyFloatTensorSpec) return false
            return name == other.name && shape.contentEquals(other.shape) && javaType == other.javaType
        }

        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + shape.contentHashCode()
            result = 31 * result + javaType.hashCode()
            return result
        }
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

    private data class TokenizerKey(
        val dirPath: String,
        val fileName: String,
        val length: Long,
        val lastModified: Long,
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
    private val backgroundScope = CoroutineScope(SupervisorJob() + inferenceDispatcher)
    private val sessions = LinkedHashMap<String, PreparedSession>()

    @Volatile
    private var cachedTokenizer: Pair<TokenizerKey, OnnxTokenizer>? = null

    @Volatile
    var activeAccelerator: ActiveAccelerator = ActiveAccelerator.FALLBACK_BM25
        private set

    @Volatile
    var lastError: String? = null
        private set

    override fun isEngineAvailable(): Boolean {
        if (closed.get()) return false
        return runCatching {
            if (backendFactory !is OrtAndroidBackendFactory) return true
            Class.forName(
                "ai.onnxruntime.OrtEnvironment",
                false,
                OnnxEmbeddingEngine::class.java.classLoader,
            )
            true
        }.getOrDefault(false)
    }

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
        return runOnEngineThreadOffMain {
            val errors = LinkedHashMap<ActiveAccelerator, String>()
            val vec = runTextInternal(modelFile, mapped, text, targetDim, errors, EmbeddingRole.QUERY)
            if (vec == null && errors.isNotEmpty()) {
                lastError = formatDiagnostics(errors)
            }
            vec
        }
    }

    /** Ana iş parçacığını asla bloklamadan tek-iş-parçacıklı ONNX motorunda metin çıkarımı yapar. */
    override suspend fun runTextEmbeddingAsync(
        modelFile: File,
        accelerator: OnDeviceEmbeddingManager.Accelerator,
        text: String,
        targetDim: Int,
    ): FloatArray? = withContext(inferenceDispatcher) {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return@withContext null
        }
        val mapped = ActiveAccelerator.fromLegacy(accelerator)
        if (mapped == ActiveAccelerator.FALLBACK_BM25) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return@withContext null
        }
        val errors = LinkedHashMap<ActiveAccelerator, String>()
        val vec = runTextInternal(modelFile, mapped, text, targetDim, errors, EmbeddingRole.QUERY)
        if (vec == null && errors.isNotEmpty()) {
            lastError = formatDiagnostics(errors)
        }
        vec
    }

    override fun runImageEmbedding(
        modelFile: File,
        accelerator: OnDeviceEmbeddingManager.Accelerator,
        imageBytes: ByteArray,
        targetDim: Int,
    ): FloatArray? = null

    /** NNAPI → CPU (XNNPACK) öncelik sırasıyla doğrudan metin çıkarımı (suspend). */
    suspend fun embedText(
        modelFile: File,
        text: String,
        targetDim: Int = DEFAULT_TARGET_DIMS,
        role: EmbeddingRole = EmbeddingRole.QUERY,
        documentTitle: String? = null,
    ): Pair<FloatArray, ActiveAccelerator>? = withContext(inferenceDispatcher) {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            lastError = "ONNX model dosyası yok veya boş: ${modelFile.name}"
            return@withContext null
        }
        val attemptErrors = LinkedHashMap<ActiveAccelerator, String>()
        for (accel in PRIORITY_ORDER) {
            val vec = runTextInternal(modelFile, accel, text, targetDim, attemptErrors, role, documentTitle)
            if (vec != null && vec.isNotEmpty()) {
                lastError = if (attemptErrors.isEmpty()) null else formatDiagnostics(attemptErrors)
                return@withContext vec to accel
            }
        }
        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        lastError = formatDiagnostics(attemptErrors).ifBlank { "Tüm ONNX motorları başarısız oldu" }
        null
    }

    /** Vision Tower çıktısı (`[numTokens, 512]` yumuşak görsel belirteçleri) metin omurgasından ortak `768-dim` uzaya gömer. */
    suspend fun embedImageFeaturesThroughBackbone(
        textModelFile: File,
        imageFeatures: FloatArray,
        numTokens: Int,
        featureDim: Int,
        targetDim: Int = DEFAULT_TARGET_DIMS,
    ): Pair<FloatArray, ActiveAccelerator>? = withContext(inferenceDispatcher) {
        if (closed.get() || !textModelFile.isFile || textModelFile.length() <= 0L || imageFeatures.isEmpty() || numTokens <= 0 || featureDim <= 0) {
            return@withContext null
        }
        val attemptErrors = LinkedHashMap<ActiveAccelerator, String>()
        for (accel in PRIORITY_ORDER) {
            val vec = try {
                val prepared = getOrCreateSession(textModelFile, accel)
                val raw = prepared.session.embedWithImageFeatures(
                    imageFeatures = imageFeatures,
                    numTokens = numTokens,
                    featureDim = featureDim,
                    targetDim = targetDim,
                    matryoshka = true,
                )
                if (raw.isEmpty()) {
                    attemptErrors[accel] = "EmptyImageEmbedding: omurga boş görsel vektör döndürdü"
                    null
                } else {
                    activeAccelerator = accel
                    raw
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                attemptErrors[accel] = formatThrowable(t)
                invalidateSessionFor(textModelFile, accel)
                null
            }
            if (vec != null && vec.isNotEmpty()) {
                lastError = if (attemptErrors.isEmpty()) null else formatDiagnostics(attemptErrors)
                return@withContext vec to accel
            }
        }
        lastError = formatDiagnostics(attemptErrors).ifBlank { "Multimodal omurga görüntü çıkarımı başarısız oldu" }
        null
    }

    suspend fun resetSessions() = withContext(inferenceDispatcher) {
        sessions.values.toList().forEach { runCatching { it.close() } }
        sessions.clear()
        cachedTokenizer = null
        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        lastError = null
    }

    /**
     * Yüklü `.onnx` + tokenizer üzerinde gerçek kosinüs benzerliği ve gecikme (ms) testi çalıştırır.
     * Varsayılan test çifti: `"5G soket koptu"` vs `"Http.kt pingInterval"`.
     */
    suspend fun benchmark(
        modelFile: File?,
        queryA: String = DEFAULT_PROBE_QUERY_A,
        queryB: String = DEFAULT_PROBE_QUERY_B,
        targetDim: Int = DEFAULT_TARGET_DIMS,
    ): BenchmarkResult = withContext(inferenceDispatcher) {
        val hwCaps = runCatching { backendFactory.availableHardwareAccelerators(context) }
            .getOrDefault(emptySet())
        val modelBytes = modelFile?.takeIf { it.isFile }?.length() ?: 0L

        if (modelFile == null || modelBytes <= 0L) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return@withContext BenchmarkResult(
                activeAccelerator = ActiveAccelerator.FALLBACK_BM25,
                textLatencyMs = null,
                totalLatencyMs = 1L,
                textModelBytes = 0L,
                vectorDim = targetDim,
                hardwareCapabilities = hwCaps,
                note = "ONNX modeli (.onnx) seçilmedi/indirilmedi — BM25/VPS yedeği aktif",
            )
        }

        val attemptErrors = LinkedHashMap<ActiveAccelerator, String>()
        val t0 = System.nanoTime()
        var succeededAccel: ActiveAccelerator? = null
        var vecA: FloatArray? = null
        var vecB: FloatArray? = null

        for (accel in PRIORITY_ORDER) {
            val a = runTextInternal(modelFile, accel, queryA, targetDim, attemptErrors, EmbeddingRole.QUERY)
            if (a != null && a.isNotEmpty()) {
                val b = runTextInternal(
                    modelFile = modelFile,
                    accelerator = accel,
                    text = queryB,
                    targetDim = targetDim,
                    attemptErrors = attemptErrors,
                    role = EmbeddingRole.DOCUMENT,
                    documentTitle = if (queryB == DEFAULT_PROBE_QUERY_B) "Http.kt" else null,
                )
                if (b != null && b.isNotEmpty()) {
                    vecA = a
                    vecB = b
                    succeededAccel = accel
                    break
                }
            }
        }

        val elapsedMs = max(1L, (System.nanoTime() - t0) / 1_000_000L)
        val diagnostics = formatDiagnostics(attemptErrors)
        lastError = diagnostics.ifBlank { null }

        if (succeededAccel != null && vecA != null && vecB != null) {
            val cos = OnDeviceEmbeddingManager.cosine(vecA, vecB)
            activeAccelerator = succeededAccel
            return@withContext BenchmarkResult(
                activeAccelerator = succeededAccel,
                textLatencyMs = elapsedMs,
                totalLatencyMs = elapsedMs,
                textModelBytes = modelBytes,
                vectorDim = vecA.size,
                hardwareCapabilities = hwCaps,
                note = String.format(
                    java.util.Locale.US,
                    "Kosinüs(%s): %.3f",
                    DEFAULT_PROBE_PAIR_LABEL,
                    cos,
                ),
                errorDiagnostics = diagnostics,
                cosineSimilarity = cos,
                probePairLabel = DEFAULT_PROBE_PAIR_LABEL,
            )
        }

        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        BenchmarkResult(
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25,
            textLatencyMs = null,
            totalLatencyMs = elapsedMs,
            textModelBytes = modelBytes,
            vectorDim = targetDim,
            hardwareCapabilities = hwCaps,
            note = "ONNX çıkarımı BM25 yedeğine düştü",
            errorDiagnostics = diagnostics,
        )
    }

    private fun runTextInternal(
        modelFile: File,
        accelerator: ActiveAccelerator,
        text: String,
        targetDim: Int,
        attemptErrors: MutableMap<ActiveAccelerator, String>,
        role: EmbeddingRole = EmbeddingRole.QUERY,
        documentTitle: String? = null,
    ): FloatArray? {
        return try {
            val tokenizer = resolveTokenizer(modelFile)
                ?: throw IllegalStateException(
                    "Tokenizer (tokenizer.json / vocab.txt) bulunamadı: ${modelFile.parentFile?.absolutePath ?: "."}",
                )
            val prepared = getOrCreateSession(modelFile, accelerator)
            val isGemma2 = isEmbeddingGemma2Model(
                modelFile = modelFile,
                tokenizerKind = tokenizer.kind,
                hasMultimodalInputs = prepared.session.hasMultimodalFeatureInputs,
            )
            val preparedText = if (isGemma2) {
                applyEmbeddingGemma2Prefix(text, role, documentTitle)
            } else {
                text
            }
            val encoded = tokenizer.encode(preparedText)
            val raw = prepared.session.embedText(encoded, targetDim, isGemma2)
            if (raw.isEmpty()) {
                attemptErrors[accelerator] = "EmptyEmbedding: model boş vektör döndürdü"
                return null
            }
            activeAccelerator = accelerator
            raw
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            attemptErrors[accelerator] = formatThrowable(t)
            invalidateSessionFor(modelFile, accelerator)
            null
        }
    }

    private fun resolveTokenizer(modelFile: File): OnnxTokenizer? {
        val dir = modelFile.parentFile ?: return null
        val tokJson = File(dir, "tokenizer.json").takeIf { it.isFile && it.length() > 0L }
        val vocabTxt = File(dir, "vocab.txt").takeIf { it.isFile && it.length() > 0L }
        val chosen = when {
            tokJson != null && vocabTxt != null ->
                if (tokJson.lastModified() >= vocabTxt.lastModified()) tokJson else vocabTxt
            tokJson != null -> tokJson
            vocabTxt != null -> vocabTxt
            else -> return null
        }
        val key = TokenizerKey(
            dirPath = dir.absolutePath,
            fileName = chosen.name,
            length = chosen.length(),
            lastModified = chosen.lastModified(),
        )
        cachedTokenizer?.let { (cachedKey, tok) ->
            if (cachedKey == key) return tok
        }
        val loaded = OnnxTokenizer.loadFromDirectory(dir) ?: return null
        cachedTokenizer = key to loaded
        return loaded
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
        val prepared = PreparedSession(key = desired, session = session)
        sessions[mapKey] = prepared
        return prepared
    }

    private fun invalidateSessionFor(modelFile: File, accelerator: ActiveAccelerator) {
        val mapKey = "${modelFile.absolutePath}:${accelerator.name}"
        sessions.remove(mapKey)?.let { runCatching { it.close() } }
    }

    private fun <T> runOnEngineThreadOffMain(block: () -> T): T? {
        if (isMainThread()) {
            lastError = "Ana iş parçacığında senkron ONNX çıkarımı engellendi (ANR koruması); suspend embedText kullanın."
            return null
        }
        val future = CompletableFuture<T>()
        backgroundScope.launch {
            try {
                future.complete(block())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        return try {
            future.get(30L, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(true)
            null
        } catch (_: TimeoutException) {
            future.cancel(true)
            lastError = "ONNX çıkarımı zaman aşımına uğradı (30 sn)."
            null
        } catch (_: Throwable) {
            null
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        backgroundScope.launch {
            sessions.values.toList().forEach { runCatching { it.close() } }
            sessions.clear()
            cachedTokenizer = null
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        }
    }

    suspend fun closeAsync() = withContext(inferenceDispatcher) {
        if (!closed.compareAndSet(false, true)) return@withContext
        sessions.values.toList().forEach { runCatching { it.close() } }
        sessions.clear()
        cachedTokenizer = null
        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
    }

    /**
     * Gerçek `OrtEnvironment` + `OrtSession` fabrikası (Android NNAPI → 4-thread CPU XNNPACK).
     */
    class OrtAndroidBackendFactory : BackendFactory {

        override fun availableHardwareAccelerators(context: Context?): Set<ActiveAccelerator> {
            val loaded = runCatching {
                OrtEnvironment.getEnvironment()
                true
            }.getOrDefault(false)
            if (!loaded) return emptySet()
            return linkedSetOf(ActiveAccelerator.NNAPI, ActiveAccelerator.CPU)
        }

        override fun openSession(
            modelFile: File,
            accelerator: ActiveAccelerator,
            context: Context?,
        ): ModelSession {
            if (isMainThread()) {
                throw IllegalStateException("OrtSession creation must run on a background thread")
            }
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions()
            try {
                options.setIntraOpNumThreads(DEFAULT_CPU_THREADS)
                options.setInterOpNumThreads(1)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)

                when (accelerator) {
                    ActiveAccelerator.NNAPI -> {
                        options.addNnapi()
                    }
                    ActiveAccelerator.CPU, ActiveAccelerator.FALLBACK_BM25 -> {
                        runCatching {
                            options.addXnnpack(mapOf("intra_op_num_threads" to DEFAULT_CPU_THREADS.toString()))
                        }
                    }
                }

                // Dosya yolu ile aç: EmbeddingGemma 2 gibi harici .onnx_data dosyaları otomatik çözümlenir.
                val session = env.createSession(modelFile.absolutePath, options)
                return OrtModelSession(
                    accelerator = accelerator,
                    env = env,
                    session = session,
                )
            } finally {
                runCatching { options.close() }
            }
        }
    }

    private class OrtModelSession(
        override val accelerator: ActiveAccelerator,
        private val env: OrtEnvironment,
        private val session: OrtSession,
    ) : ModelSession {

        private val sessionClosed = AtomicBoolean(false)
        private val inputInfoMap = runCatching { session.inputInfo }.getOrDefault(emptyMap())
        private val inputNames = session.inputNames
        private val outputNames = session.outputNames
        private val emptyMultimodalInputs: List<EmptyFloatTensorSpec> =
            resolveEmptyMultimodalInputs(inputInfoMap, inputNames)

        override val hasMultimodalFeatureInputs: Boolean
            get() = emptyMultimodalInputs.isNotEmpty()

        override fun embedText(
            encoded: OnnxTokenizer.EncodedSequence,
            targetDim: Int,
            matryoshka: Boolean,
        ): FloatArray {
            check(!sessionClosed.get()) { "ONNX OrtSession is closed" }
            val seqLen = encoded.inputIds.size
            val shape = longArrayOf(1L, seqLen.toLong())
            val orderedInputNames = LinkedHashSet<String>(8).apply {
                addAll(inputInfoMap.keys)
                addAll(inputNames)
            }

            return ManagedInputMap<OnnxTensor>().use { inputBag ->
                for (name in orderedInputNames) {
                    val info = inputInfoMap[name]?.info as? TensorInfo
                    val isInt32 = info?.type == OnnxJavaType.INT32
                    val tensor = when (name) {
                        "input_ids" -> createLongOrIntTensor(encoded.inputIds, shape, isInt32)
                        "attention_mask" -> createLongOrIntTensor(encoded.attentionMask, shape, isInt32)
                        "token_type_ids" -> createLongOrIntTensor(encoded.tokenTypeIds, shape, isInt32)
                        "position_ids" -> {
                            val pos = LongArray(seqLen) { it.toLong() }
                            createLongOrIntTensor(pos, shape, isInt32)
                        }
                        else -> continue
                    }
                    inputBag.put(name, tensor)
                }

                for (spec in emptyMultimodalInputs) {
                    inputBag.put(spec.name, createEmptyMultimodalTensor(spec))
                }

                session.run(inputBag.map).use { result ->
                    val tensor = resolvePreferredOutputTensor(result) ?: return@use FloatArray(0)
                    val info = tensor.info
                    val outShape = info.shape
                    val fb = tensor.floatBuffer ?: return@use FloatArray(0)
                    val rawFloats = FloatArray(fb.remaining())
                    fb.get(rawFloats)

                    postProcessOutputTensor(
                        outShape = outShape,
                        rawFloats = rawFloats,
                        attentionMask = encoded.attentionMask,
                        targetDim = targetDim,
                        matryoshka = matryoshka,
                    )
                }
            }
        }

        override fun embedWithImageFeatures(
            imageFeatures: FloatArray,
            numTokens: Int,
            featureDim: Int,
            targetDim: Int,
            matryoshka: Boolean,
        ): FloatArray {
            check(!sessionClosed.get()) { "ONNX OrtSession is closed" }
            if (imageFeatures.isEmpty() || numTokens <= 0 || featureDim <= 0) return FloatArray(0)
            val needed = numTokens * featureDim
            val paddedFeatures = if (imageFeatures.size >= needed) {
                imageFeatures.copyOf(needed)
            } else {
                FloatArray(needed).also { dst -> imageFeatures.copyInto(dst) }
            }

            // EmbeddingGemma 2 görsel sekansı: [BOS, BOI, IMAGE_TOKEN × N, EOI, EOS]
            val seqLen = numTokens + 4
            val inputIds = LongArray(seqLen)
            inputIds[0] = GEMMA2_BOS_TOKEN_ID
            inputIds[1] = GEMMA2_BOI_TOKEN_ID
            for (i in 0 until numTokens) inputIds[2 + i] = GEMMA2_IMAGE_TOKEN_ID
            inputIds[2 + numTokens] = GEMMA2_EOI_TOKEN_ID
            inputIds[3 + numTokens] = GEMMA2_EOS_TOKEN_ID
            val attentionMask = LongArray(seqLen) { 1L }
            val tokenTypeIds = LongArray(seqLen) { 0L }
            val seqShape = longArrayOf(1L, seqLen.toLong())

            val orderedInputNames = LinkedHashSet<String>(8).apply {
                addAll(inputInfoMap.keys)
                addAll(inputNames)
            }

            return ManagedInputMap<OnnxTensor>().use { inputBag ->
                for (name in orderedInputNames) {
                    val info = inputInfoMap[name]?.info as? TensorInfo
                    val isInt32 = info?.type == OnnxJavaType.INT32
                    val tensor = when (name) {
                        "input_ids" -> createLongOrIntTensor(inputIds, seqShape, isInt32)
                        "attention_mask" -> createLongOrIntTensor(attentionMask, seqShape, isInt32)
                        "token_type_ids" -> createLongOrIntTensor(tokenTypeIds, seqShape, isInt32)
                        "position_ids" -> {
                            val pos = LongArray(seqLen) { it.toLong() }
                            createLongOrIntTensor(pos, seqShape, isInt32)
                        }
                        else -> continue
                    }
                    inputBag.put(name, tensor)
                }

                if ("image_features" in orderedInputNames) {
                    val info = inputInfoMap["image_features"]?.info as? TensorInfo
                    val imgShape = if (info?.shape?.size == 3) {
                        longArrayOf(1L, numTokens.toLong(), featureDim.toLong())
                    } else {
                        longArrayOf(numTokens.toLong(), featureDim.toLong())
                    }
                    val imgTensor = createFloatOrHalfTensor(paddedFeatures, imgShape, info?.type)
                    inputBag.put("image_features", imgTensor)
                }

                for (spec in emptyMultimodalInputs) {
                    if (spec.name == "image_features") continue
                    inputBag.put(spec.name, createEmptyMultimodalTensor(spec))
                }

                session.run(inputBag.map).use { result ->
                    val tensor = resolvePreferredOutputTensor(result) ?: return@use FloatArray(0)
                    val info = tensor.info
                    val outShape = info.shape
                    val fb = tensor.floatBuffer ?: return@use FloatArray(0)
                    val rawFloats = FloatArray(fb.remaining())
                    fb.get(rawFloats)

                    postProcessOutputTensor(
                        outShape = outShape,
                        rawFloats = rawFloats,
                        attentionMask = attentionMask,
                        targetDim = targetDim,
                        matryoshka = matryoshka,
                    )
                }
            }
        }

        private fun resolvePreferredOutputTensor(result: OrtSession.Result): OnnxTensor? {
            for (preferredName in PREFERRED_OUTPUT_NAMES) {
                if (preferredName in outputNames) {
                    val tensor = result.get(preferredName).orElse(null) as? OnnxTensor
                    if (tensor != null) return tensor
                }
            }
            return if (result.size() > 0) result.get(0) as? OnnxTensor else null
        }

        private fun createEmptyMultimodalTensor(spec: EmptyFloatTensorSpec): OnnxTensor {
            val lastDim = spec.shape.lastOrNull()?.takeIf { it > 0L } ?: DEFAULT_MULTIMODAL_FEATURE_DIM
            val emptyShape = longArrayOf(0L, lastDim)
            return when (spec.javaType) {
                OnnxJavaType.FLOAT16, OnnxJavaType.BFLOAT16 ->
                    OnnxTensor.createTensor(env, ShortBuffer.allocate(0), emptyShape, spec.javaType)
                else ->
                    OnnxTensor.createTensor(env, FloatBuffer.allocate(0), emptyShape)
            }
        }

        private fun createFloatOrHalfTensor(
            data: FloatArray,
            shape: LongArray,
            type: OnnxJavaType?,
        ): OnnxTensor = when (type) {
            OnnxJavaType.FLOAT16 -> {
                val halfs = ShortArray(data.size) { floatToHalfBits(data[it]) }
                OnnxTensor.createTensor(env, ShortBuffer.wrap(halfs), shape, OnnxJavaType.FLOAT16)
            }
            OnnxJavaType.BFLOAT16 -> {
                val bfs = ShortArray(data.size) { (java.lang.Float.floatToRawIntBits(data[it]) ushr 16).toShort() }
                OnnxTensor.createTensor(env, ShortBuffer.wrap(bfs), shape, OnnxJavaType.BFLOAT16)
            }
            else -> OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
        }

        private fun createLongOrIntTensor(
            data: LongArray,
            shape: LongArray,
            asInt32: Boolean,
        ): OnnxTensor {
            return if (asInt32) {
                val ints = IntArray(data.size) { data[it].toInt() }
                OnnxTensor.createTensor(env, IntBuffer.wrap(ints), shape)
            } else {
                OnnxTensor.createTensor(env, LongBuffer.wrap(data), shape)
            }
        }

        override fun close() {
            if (!sessionClosed.compareAndSet(false, true)) return
            runCatching { session.close() }
        }
    }

    companion object {
        const val MATRYOSHKA_DIMS = 256
        const val NATIVE_DIMS = 768
        const val DEFAULT_TARGET_DIMS = NATIVE_DIMS
        const val GEMMA2_BOS_TOKEN_ID = 2L
        const val GEMMA2_EOS_TOKEN_ID = 1L
        const val GEMMA2_BOI_TOKEN_ID = 255999L
        const val GEMMA2_EOI_TOKEN_ID = 258882L
        const val GEMMA2_IMAGE_TOKEN_ID = 258880L
        const val DEFAULT_MULTIMODAL_FEATURE_DIM = 512L
        const val DEFAULT_CPU_THREADS = 4
        const val DEFAULT_PROBE_QUERY_A = "5G soket koptu"
        const val DEFAULT_PROBE_QUERY_B = "Http.kt pingInterval"
        const val DEFAULT_PROBE_PAIR_LABEL = "\"5G soket koptu\" ↔ \"Http.kt pingInterval\""
        const val GEMMA2_QUERY_PREFIX = "task: search result | query: "
        const val GEMMA2_DOCUMENT_PREFIX = "title: none | text: "

        val STANDARD_TEXT_INPUT_NAMES = setOf(
            "input_ids",
            "attention_mask",
            "token_type_ids",
            "position_ids",
        )

        val MULTIMODAL_FEATURE_INPUT_NAMES = setOf(
            "image_features",
            "video_features",
            "audio_features",
        )

        val PREFERRED_OUTPUT_NAMES = listOf(
            "sentence_embedding",
            "last_hidden_state",
            "token_embeddings",
        )

        private val FLOAT_LIKE_TYPES = setOf(
            OnnxJavaType.FLOAT,
            OnnxJavaType.FLOAT16,
            OnnxJavaType.BFLOAT16,
        )

        val PRIORITY_ORDER = listOf(
            ActiveAccelerator.NNAPI,
            ActiveAccelerator.CPU,
        )

        internal fun floatToHalfBits(value: Float): Short {
            val bits = java.lang.Float.floatToIntBits(value)
            val sign = (bits ushr 16) and 0x8000
            var mantissa = bits and 0x007FFFFF
            val exp = (bits ushr 23) and 0xFF
            if (exp == 0xFF) {
                return (sign or 0x7C00 or if (mantissa != 0) 0x0200 else 0).toShort()
            }
            val newExp = exp - 127 + 15
            if (newExp >= 31) return (sign or 0x7C00).toShort()
            if (newExp <= 0) {
                if (newExp < -10) return sign.toShort()
                mantissa = (mantissa or 0x00800000) ushr (1 - newExp)
                return (sign or ((mantissa + 0x1000) ushr 13)).toShort()
            }
            return (sign or (newExp shl 10) or ((mantissa + 0x1000) ushr 13)).toShort()
        }

        internal fun isExtraMultimodalFloatInput(name: String, type: OnnxJavaType?): Boolean {
            if (name in STANDARD_TEXT_INPUT_NAMES) return false
            if (name in MULTIMODAL_FEATURE_INPUT_NAMES) {
                return type == null || type in FLOAT_LIKE_TYPES
            }
            return type in FLOAT_LIKE_TYPES && name.endsWith("_features", ignoreCase = true)
        }

        internal fun resolveEmptyMultimodalInputs(
            inputInfoMap: Map<String, NodeInfo>,
            inputNames: Collection<String> = inputInfoMap.keys,
        ): List<EmptyFloatTensorSpec> {
            val orderedNames = LinkedHashSet<String>(inputInfoMap.size + inputNames.size).apply {
                addAll(inputInfoMap.keys)
                addAll(inputNames)
            }
            val descriptors = orderedNames.map { name ->
                val tensorInfo = inputInfoMap[name]?.info as? TensorInfo
                InputDescriptor(
                    name = name,
                    type = tensorInfo?.type,
                    shape = tensorInfo?.shape,
                )
            }
            return resolveEmptyMultimodalInputs(descriptors)
        }

        internal fun resolveEmptyMultimodalInputs(
            descriptors: List<InputDescriptor>,
        ): List<EmptyFloatTensorSpec> {
            val out = ArrayList<EmptyFloatTensorSpec>(descriptors.size)
            for (desc in descriptors) {
                if (!isExtraMultimodalFloatInput(desc.name, desc.type)) continue
                val lastDim = desc.shape?.lastOrNull()?.takeIf { it > 0L } ?: DEFAULT_MULTIMODAL_FEATURE_DIM
                val resolvedType = when (desc.type) {
                    OnnxJavaType.FLOAT16, OnnxJavaType.BFLOAT16 -> desc.type
                    else -> OnnxJavaType.FLOAT
                }
                out += EmptyFloatTensorSpec(
                    name = desc.name,
                    shape = longArrayOf(0L, lastDim),
                    javaType = resolvedType,
                )
            }
            return out
        }

        internal fun selectPreferredOutputName(availableOutputNames: Collection<String>): String? {
            for (preferred in PREFERRED_OUTPUT_NAMES) {
                if (preferred in availableOutputNames) return preferred
            }
            return availableOutputNames.firstOrNull()
        }

        internal fun postProcessOutputTensor(
            outShape: LongArray,
            rawFloats: FloatArray,
            attentionMask: LongArray,
            targetDim: Int,
            matryoshka: Boolean,
        ): FloatArray {
            if (rawFloats.isEmpty()) return FloatArray(0)
            val pooled = when {
                outShape.size >= 3 -> {
                    val outSeq = outShape[1].toInt().coerceAtLeast(1)
                    val hidden = outShape[2].toInt().coerceAtLeast(1)
                    meanPool(rawFloats, outSeq, hidden, attentionMask)
                }
                outShape.size == 2 -> {
                    val hidden = outShape[1].toInt()
                    if (hidden > 0 && rawFloats.size > hidden) rawFloats.copyOf(hidden) else rawFloats
                }
                else -> rawFloats
            }

            val outDim = if ((matryoshka || pooled.size >= NATIVE_DIMS) && targetDim in 1 until pooled.size) {
                targetDim
            } else {
                pooled.size
            }
            return normalizeL2(pooled, outDim)
        }

        internal fun isEmbeddingGemma2Model(
            modelFile: File,
            tokenizerKind: OnnxTokenizer.Kind,
            hasMultimodalInputs: Boolean = false,
        ): Boolean {
            return hasMultimodalInputs ||
                modelFile.name.contains("embeddinggemma", ignoreCase = true) ||
                modelFile.name.contains("gemma", ignoreCase = true) ||
                tokenizerKind == OnnxTokenizer.Kind.BPE
        }

        fun hasEmbeddingGemma2Prefix(text: String): Boolean {
            val firstLine = text.trimStart().substringBefore('\n')
            return firstLine.startsWith(GEMMA2_QUERY_PREFIX, ignoreCase = true) ||
                firstLine.startsWith(GEMMA2_DOCUMENT_PREFIX, ignoreCase = true) ||
                (firstLine.startsWith("task:", ignoreCase = true) &&
                    firstLine.contains("| query:", ignoreCase = true)) ||
                (firstLine.startsWith("title:", ignoreCase = true) &&
                    firstLine.contains("| text:", ignoreCase = true))
        }

        fun applyEmbeddingGemma2Prefix(
            text: String,
            role: EmbeddingRole = EmbeddingRole.QUERY,
            title: String? = null,
        ): String {
            val clean = text.trim()
            if (clean.isEmpty() || hasEmbeddingGemma2Prefix(clean)) return clean
            val prefix = when (role) {
                EmbeddingRole.QUERY -> GEMMA2_QUERY_PREFIX
                EmbeddingRole.DOCUMENT -> {
                    val resolvedTitle = title?.trim()?.replace('\n', ' ')?.takeIf { it.isNotBlank() } ?: "none"
                    "title: $resolvedTitle | text: "
                }
            }
            return prefix + clean
        }

        /** Dikkat-maskesi ağırlıklı ortalama havuzlama (`[1, seqLen, hidden] -> [hidden]`). */
        fun meanPool(
            flatHidden: FloatArray,
            seqLen: Int,
            hiddenDim: Int,
            attentionMask: LongArray,
        ): FloatArray {
            if (seqLen <= 0 || hiddenDim <= 0 || flatHidden.isEmpty()) return FloatArray(0)
            val pooled = FloatArray(hiddenDim)
            val safeSeq = minOf(seqLen, flatHidden.size / hiddenDim)
            var validTokens = 0
            for (t in 0 until safeSeq) {
                val mask = if (t < attentionMask.size) attentionMask[t] else 1L
                if (mask == 0L) continue
                val base = t * hiddenDim
                for (d in 0 until hiddenDim) {
                    val v = flatHidden[base + d]
                    if (v.isFinite()) pooled[d] += v
                }
                validTokens++
            }
            if (validTokens > 0) {
                val inv = 1.0f / validTokens.toFloat()
                for (d in 0 until hiddenDim) {
                    pooled[d] *= inv
                }
            }
            return pooled
        }

        /** Verilen boyuta dilimleyip L2 birim vektörüne normalleştirir (Matryoshka uyumlu). */
        fun normalizeL2(raw: FloatArray, targetDim: Int = raw.size): FloatArray {
            if (raw.isEmpty() || targetDim <= 0) return FloatArray(0)
            val dim = targetDim.coerceAtLeast(1)
            val out = FloatArray(dim)
            val copyLen = minOf(dim, raw.size)
            var sumSq = 0.0
            for (i in 0 until copyLen) {
                val v = raw[i].takeIf { it.isFinite() } ?: 0f
                out[i] = v
                sumSq += v.toDouble() * v.toDouble()
            }
            val norm = sqrt(sumSq).toFloat()
            if (norm > 1e-8f) {
                for (i in 0 until dim) {
                    out[i] /= norm
                }
            }
            return out
        }

        internal fun formatThrowable(t: Throwable): String {
            val root = (t as? InvocationTargetException)?.targetException ?: t
            val cls = root.javaClass.simpleName.ifBlank { root.javaClass.name }
            val msg = root.message?.replace('\n', ' ')?.trim().orEmpty()
            return if (msg.isNotBlank()) "$cls: ${msg.take(200)}" else cls
        }

        internal fun formatDiagnostics(errors: Map<ActiveAccelerator, String>): String {
            if (errors.isEmpty()) return ""
            return errors.entries.joinToString(" | ") { (acc, msg) ->
                "${acc.shortLabel}: $msg"
            }
        }

        private fun isMainThread(): Boolean = runCatching {
            Looper.getMainLooper()?.thread === Thread.currentThread()
        }.getOrDefault(false)
    }
}
