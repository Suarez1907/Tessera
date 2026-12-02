package com.suarez.coder.memory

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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.IntBuffer
import java.nio.LongBuffer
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
 * - Çıktı tensörü üzerinde dikkat-maskeli **mean-pooling** + **L2 birim normalizasyonu** uygulanır
 *   (EmbeddingGemma 2 gibi `>= 768` boyutlu Matryoshka modellerde `256-dim` dilimleme yapılır).
 * - Tüm `OnnxTensor`, `OrtSession.Result`, `SessionOptions` ve `OrtSession` nesneleri sızıntısız kapatılır;
 *   JVM/Robolectric testlerinde native `.so` yoksa çökmeden BM25 yedeğine düşer.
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
        val vectorDim: Int = MATRYOSHKA_DIMS,
        val hardwareCapabilities: Set<ActiveAccelerator> = emptySet(),
        val timestampMs: Long = System.currentTimeMillis(),
        val note: String = "",
        val errorDiagnostics: String = "",
        val cosineSimilarity: Double? = null,
        val probePairLabel: String = DEFAULT_PROBE_PAIR_LABEL,
    )

    interface ModelSession : AutoCloseable {
        val accelerator: ActiveAccelerator
        fun embedText(encoded: OnnxTokenizer.EncodedSequence, targetDim: Int, matryoshka: Boolean): FloatArray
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
        return runOnEngineThreadBlocking {
            val errors = LinkedHashMap<ActiveAccelerator, String>()
            val vec = runTextInternal(modelFile, mapped, text, targetDim, errors)
            if (vec == null && errors.isNotEmpty()) {
                lastError = formatDiagnostics(errors)
            }
            vec
        }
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
        targetDim: Int = MATRYOSHKA_DIMS,
    ): Pair<FloatArray, ActiveAccelerator>? = withContext(inferenceDispatcher) {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            lastError = "ONNX model dosyası yok veya boş: ${modelFile.name}"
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
        lastError = formatDiagnostics(attemptErrors).ifBlank { "Tüm ONNX motorları başarısız oldu" }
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
            val a = runTextInternal(modelFile, accel, queryA, MATRYOSHKA_DIMS, attemptErrors)
            if (a != null && a.isNotEmpty()) {
                val b = runTextInternal(modelFile, accel, queryB, MATRYOSHKA_DIMS, attemptErrors)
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
            vectorDim = MATRYOSHKA_DIMS,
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
    ): FloatArray? {
        return try {
            val tokenizer = resolveTokenizer(modelFile)
                ?: throw IllegalStateException(
                    "Tokenizer (tokenizer.json / vocab.txt) bulunamadı: ${modelFile.parentFile?.absolutePath ?: "."}",
                )
            val prepared = getOrCreateSession(modelFile, accelerator)
            val encoded = tokenizer.encode(text)
            val isMatryoshka = tokenizer.kind == OnnxTokenizer.Kind.BPE ||
                modelFile.name.contains("embeddinggemma", ignoreCase = true)
            val raw = prepared.session.embedText(encoded, targetDim, isMatryoshka)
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

    private fun <T> runOnEngineThreadBlocking(block: () -> T): T {
        if (isMainThread()) {
            throw IllegalStateException("OnnxEmbeddingEngine cannot execute synchronously on the Android main thread")
        }
        return runBlocking(inferenceDispatcher) { block() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val closer = {
            sessions.values.toList().forEach { runCatching { it.close() } }
            sessions.clear()
            cachedTokenizer = null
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

        override fun embedText(
            encoded: OnnxTokenizer.EncodedSequence,
            targetDim: Int,
            matryoshka: Boolean,
        ): FloatArray {
            check(!sessionClosed.get()) { "ONNX OrtSession is closed" }
            val seqLen = encoded.inputIds.size
            val shape = longArrayOf(1L, seqLen.toLong())
            val inputs = LinkedHashMap<String, OnnxTensor>(4)

            try {
                for (name in inputNames) {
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
                    inputs[name] = tensor
                }

                session.run(inputs).use { result ->
                    val preferredOutput = when {
                        "sentence_embedding" in outputNames -> result.get("sentence_embedding").orElse(null)
                        "last_hidden_state" in outputNames -> result.get("last_hidden_state").orElse(null)
                        "token_embeddings" in outputNames -> result.get("token_embeddings").orElse(null)
                        else -> if (result.size() > 0) result.get(0) else null
                    } ?: return FloatArray(0)

                    val tensor = preferredOutput as? OnnxTensor ?: return FloatArray(0)
                    val info = tensor.info
                    val outShape = info.shape
                    val fb = tensor.floatBuffer ?: return FloatArray(0)
                    val rawFloats = FloatArray(fb.remaining())
                    fb.get(rawFloats)

                    val pooled = when {
                        outShape.size >= 3 -> {
                            val outSeq = outShape[1].toInt().coerceAtLeast(1)
                            val hidden = outShape[2].toInt().coerceAtLeast(1)
                            meanPool(rawFloats, outSeq, hidden, encoded.attentionMask)
                        }
                        outShape.size == 2 -> rawFloats
                        else -> rawFloats
                    }

                    val outDim = if (matryoshka || pooled.size >= 768) {
                        minOf(targetDim.coerceAtLeast(1), pooled.size)
                    } else {
                        pooled.size
                    }
                    return normalizeL2(pooled, outDim)
                }
            } finally {
                inputs.values.forEach { tensor -> runCatching { tensor.close() } }
            }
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
        const val DEFAULT_CPU_THREADS = 4
        const val DEFAULT_PROBE_QUERY_A = "5G soket koptu"
        const val DEFAULT_PROBE_QUERY_B = "Http.kt pingInterval"
        const val DEFAULT_PROBE_PAIR_LABEL = "\"5G soket koptu\" ↔ \"Http.kt pingInterval\""

        val PRIORITY_ORDER = listOf(
            ActiveAccelerator.NNAPI,
            ActiveAccelerator.CPU,
        )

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
