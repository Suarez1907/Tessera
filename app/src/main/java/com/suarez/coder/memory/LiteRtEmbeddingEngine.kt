package com.suarez.coder.memory

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Looper
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.google.ai.edge.litert.TensorType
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
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Google LiteRT 2.3.0 (`CompiledModel`) tabanlı, tek iş parçacıklı NPU → GPU → CPU çıkarım motoru.
 *
 * - Donanım önceliği: [ActiveAccelerator.NPU] (MediaTek Dimensity 9500 NeuroPilot)
 *   → [ActiveAccelerator.GPU] (OpenCL) → [ActiveAccelerator.CPU] (4 iş parçacığı) → [ActiveAccelerator.FALLBACK_BM25].
 * - Tüm `CompiledModel.create`, `model.run(inputList, outputList)` ve `close()` çağrıları
 *   `Dispatchers.IO.limitedParallelism(1)` üzerinde çalıştırılır; main thread asla kullanılmaz.
 * - `TensorBuffer` ve primitif giriş dizileri ön-tahsis edilip yeniden kullanılır; `close()` ile
 *   tüm C++ JNI tutamaçları güvenli şekilde serbest bırakılır.
 */
class LiteRtEmbeddingEngine(
    private val context: Context? = null,
    private val backendFactory: BackendFactory = GoogleLiteRtBackendFactory(),
    @OptIn(ExperimentalCoroutinesApi::class)
    internal val inferenceDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) : OnDeviceEmbeddingManager.LiteRtEmbeddingRuntime, AutoCloseable, Closeable {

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

    enum class TensorInputKind {
        INT32,
        FLOAT32,
        INT8,
        INT64,
    }

    data class TensorInputMeta(
        val kind: TensorInputKind,
        val elementCount: Int,
        val dimensions: List<Int> = emptyList(),
    )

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
    )

    /** LiteRT yerel oturum arayüzü: üretimde gerçek `CompiledModel` + `TensorBuffer`, testte sahte sürücü. */
    interface ModelSession : AutoCloseable {
        val accelerator: ActiveAccelerator
        fun inputCount(): Int
        fun inputMeta(index: Int): TensorInputMeta
        fun writeInputInts(index: Int, data: IntArray)
        fun writeInputFloats(index: Int, data: FloatArray)
        fun writeInputBytes(index: Int, data: ByteArray)
        fun writeInputLongs(index: Int, data: LongArray)
        fun runAndReadOutputFloats(): FloatArray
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
        val intScratch: Array<IntArray?>,
        val floatScratch: Array<FloatArray?>,
        val byteScratch: Array<ByteArray?>,
        val longScratch: Array<LongArray?>,
        var pixelScratch: IntArray? = null,
    ) : AutoCloseable {
        override fun close() {
            runCatching { session.close() }
        }
    }

    private val closed = AtomicBoolean(false)
    private val sessions = LinkedHashMap<String, PreparedSession>()

    @Volatile
    var activeAccelerator: ActiveAccelerator = ActiveAccelerator.FALLBACK_BM25
        private set

    @Volatile
    var lastError: String? = null
        private set

    override fun isEngineAvailable(): Boolean {
        if (closed.get()) return false
        return runCatching {
            // Sınıf yüklenebiliyor mu (compile-time bağlı Google LiteRT 2.3.0) veya özel factory enjekte mi?
            if (backendFactory !is GoogleLiteRtBackendFactory) return true
            Class.forName("com.google.ai.edge.litert.CompiledModel")
            true
        }.getOrDefault(false)
    }

    /** İstenen hızlandırıcı ile metin embedding'i çalıştırır (çağıran dışarıdan fallback döngüsü kursa da tek-thread güvenli). */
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
            runTextInternal(modelFile, mapped, text, targetDim)
        }
    }

    /** İstenen hızlandırıcı ile görsel (Bitmap) embedding'i çalıştırır. */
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
            runImageInternal(modelFile, mapped, imageBytes, targetDim)
        }
    }

    /** NPU → GPU → CPU öncelik sırasıyla doğrudan metin çıkarımı (suspend). */
    suspend fun embedText(
        modelFile: File,
        text: String,
        targetDim: Int = MATRYOSHKA_DIMS,
    ): Pair<FloatArray, ActiveAccelerator>? = withContext(inferenceDispatcher) {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return@withContext null
        }
        for (accel in PRIORITY_ORDER) {
            val vec = runTextInternal(modelFile, accel, text, targetDim)
            if (vec != null && vec.isNotEmpty()) {
                return@withContext vec to accel
            }
        }
        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        null
    }

    /** NPU → GPU → CPU öncelik sırasıyla doğrudan görsel çıkarımı (suspend). */
    suspend fun embedImage(
        modelFile: File,
        imageBytes: ByteArray,
        targetDim: Int = MATRYOSHKA_DIMS,
    ): Pair<FloatArray, ActiveAccelerator>? = withContext(inferenceDispatcher) {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L || imageBytes.isEmpty()) {
            activeAccelerator = ActiveAccelerator.FALLBACK_BM25
            return@withContext null
        }
        for (accel in PRIORITY_ORDER) {
            val vec = runImageInternal(modelFile, accel, imageBytes, targetDim)
            if (vec != null && vec.isNotEmpty()) {
                return@withContext vec to accel
            }
        }
        activeAccelerator = ActiveAccelerator.FALLBACK_BM25
        null
    }

    /** Cihazın desteklediği donanım hızlandırıcılarını güvenle sorgular (çökmeden). */
    suspend fun probeHardwareCapabilities(): Set<ActiveAccelerator> = withContext(inferenceDispatcher) {
        runCatching { backendFactory.availableHardwareAccelerators(context) }
            .getOrDefault(emptySet())
    }

    /**
     * Yüklü modeller üzerinde canlı çıkarım + gecikme (ms) benchmark'ı çalıştırır.
     * Model indirilmemiş veya native kütüphane yoksa çökmeden BM25 fallback ölçümünü döner.
     */
    suspend fun benchmark(
        textModelFile: File?,
        visionModelFile: File?,
        sampleImageBytes: ByteArray? = null,
    ): BenchmarkResult = withContext(inferenceDispatcher) {
        val hwCaps = runCatching { backendFactory.availableHardwareAccelerators(context) }
            .getOrDefault(emptySet())
        val textBytes = textModelFile?.takeIf { it.isFile }?.length() ?: 0L
        val visionBytes = visionModelFile?.takeIf { it.isFile }?.length() ?: 0L

        var bestAccel = ActiveAccelerator.FALLBACK_BM25
        var textLatencyMs: Long? = null
        var visionLatencyMs: Long? = null
        val notes = mutableListOf<String>()

        if (textModelFile != null && textBytes > 0L) {
            val t0 = System.nanoTime()
            var succeeded: ActiveAccelerator? = null
            for (accel in PRIORITY_ORDER) {
                val vec = runTextInternal(
                    textModelFile,
                    accel,
                    "LiteRT Dimensity 9500 embedding benchmark check",
                    MATRYOSHKA_DIMS,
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
                notes += "Metin modeli yerel çıkarımı BM25 yedeğine düştü"
            }
        } else {
            notes += "270M Metin modeli indirilmedi"
        }

        if (visionModelFile != null && visionBytes > 0L) {
            val probeBytes = sampleImageBytes?.takeIf { it.isNotEmpty() } ?: createSyntheticRgbProbePng()
            if (probeBytes.isNotEmpty()) {
                val t0 = System.nanoTime()
                var succeeded: ActiveAccelerator? = null
                for (accel in PRIORITY_ORDER) {
                    val vec = runImageInternal(visionModelFile, accel, probeBytes, MATRYOSHKA_DIMS)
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
                } else {
                    notes += "Vision modeli BM25/L1 yedeğine düştü"
                }
            }
        }

        // Ne metin ne vision modeli çalışmadıysa BM25/Fletcher yedeği ölçülür
        val fallbackMs = if (textLatencyMs == null && visionLatencyMs == null) {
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
            totalLatencyMs = fallbackMs,
            textModelBytes = textBytes,
            visionModelBytes = visionBytes,
            vectorDim = MATRYOSHKA_DIMS,
            hardwareCapabilities = hwCaps,
            note = notes.joinToString(" • "),
        )
    }

    private fun runTextInternal(
        modelFile: File,
        accelerator: ActiveAccelerator,
        text: String,
        targetDim: Int,
    ): FloatArray? {
        return try {
            val prepared = getOrCreateSession(modelFile, accelerator) ?: return null
            val inputCount = prepared.session.inputCount()
            if (inputCount <= 0) return null

            val tokens = tokenizeText(text)
            for (idx in 0 until inputCount) {
                val meta = prepared.session.inputMeta(idx)
                when (meta.kind) {
                    TensorInputKind.INT32 -> {
                        val buf = prepared.intScratch[idx] ?: IntArray(meta.elementCount).also {
                            prepared.intScratch[idx] = it
                        }
                        if (idx == 0) {
                            fillTokenIds(tokens, buf)
                        } else {
                            // İkinci girdi genellikle attention_mask'tir
                            fillAttentionMask(tokens.size, buf)
                        }
                        prepared.session.writeInputInts(idx, buf)
                    }
                    TensorInputKind.INT64 -> {
                        val buf = prepared.longScratch[idx] ?: LongArray(meta.elementCount).also {
                            prepared.longScratch[idx] = it
                        }
                        if (idx == 0) {
                            fillTokenIdsLong(tokens, buf)
                        } else {
                            fillAttentionMaskLong(tokens.size, buf)
                        }
                        prepared.session.writeInputLongs(idx, buf)
                    }
                    TensorInputKind.FLOAT32 -> {
                        val buf = prepared.floatScratch[idx] ?: FloatArray(meta.elementCount).also {
                            prepared.floatScratch[idx] = it
                        }
                        fillFloatFeatures(text, buf)
                        prepared.session.writeInputFloats(idx, buf)
                    }
                    TensorInputKind.INT8 -> {
                        val buf = prepared.byteScratch[idx] ?: ByteArray(meta.elementCount).also {
                            prepared.byteScratch[idx] = it
                        }
                        fillByteTokens(text, buf)
                        prepared.session.writeInputBytes(idx, buf)
                    }
                }
            }

            val raw = prepared.session.runAndReadOutputFloats()
            if (raw.isEmpty()) return null
            activeAccelerator = accelerator
            lastError = null
            normalizeMatryoshka(raw, targetDim)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            lastError = "${accelerator.shortLabel}: ${t.message ?: t.javaClass.simpleName}"
            invalidateSessionFor(modelFile, accelerator)
            null
        }
    }

    private fun runImageInternal(
        modelFile: File,
        accelerator: ActiveAccelerator,
        imageBytes: ByteArray,
        targetDim: Int,
    ): FloatArray? {
        return try {
            val prepared = getOrCreateSession(modelFile, accelerator) ?: return null
            val inputCount = prepared.session.inputCount()
            if (inputCount <= 0) return null

            val meta = prepared.session.inputMeta(0)
            val (width, height) = resolveImageDims(meta)
            val decoded = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
            val written = if (decoded != null) {
                var scaled: Bitmap? = null
                try {
                    scaled = if (decoded.width == width && decoded.height == height) {
                        decoded
                    } else {
                        Bitmap.createScaledBitmap(decoded, width, height, true)
                    }
                    val pixelCount = width * height
                    val pixels = prepared.pixelScratch?.takeIf { it.size >= pixelCount }
                        ?: IntArray(pixelCount).also { prepared.pixelScratch = it }
                    scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                    writePixelsToInput(prepared, 0, meta, pixels, pixelCount)
                    true
                } finally {
                    if (scaled != null && scaled !== decoded) {
                        runCatching { scaled.recycle() }
                    }
                    runCatching { decoded.recycle() }
                }
            } else {
                // Robolectric/test ortamında ham piksel veya sentetik byte akışı varsa güvenli doldur
                writeRawImageBytesFallback(prepared, 0, meta, imageBytes)
            }
            if (!written) return null

            val raw = prepared.session.runAndReadOutputFloats()
            if (raw.isEmpty()) return null
            activeAccelerator = accelerator
            lastError = null
            normalizeMatryoshka(raw, targetDim)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            lastError = "${accelerator.shortLabel}: ${t.message ?: t.javaClass.simpleName}"
            invalidateSessionFor(modelFile, accelerator)
            null
        }
    }

    private fun writePixelsToInput(
        prepared: PreparedSession,
        index: Int,
        meta: TensorInputMeta,
        pixels: IntArray,
        pixelCount: Int,
    ) {
        when (meta.kind) {
            TensorInputKind.FLOAT32 -> {
                val buf = prepared.floatScratch[index] ?: FloatArray(meta.elementCount).also {
                    prepared.floatScratch[index] = it
                }
                val limit = minOf(pixelCount, buf.size / 3)
                var dst = 0
                for (i in 0 until limit) {
                    val argb = pixels[i]
                    val r = (argb shr 16) and 0xFF
                    val g = (argb shr 8) and 0xFF
                    val b = argb and 0xFF
                    buf[dst++] = (r / 127.5f) - 1.0f
                    buf[dst++] = (g / 127.5f) - 1.0f
                    buf[dst++] = (b / 127.5f) - 1.0f
                }
                for (i in dst until buf.size) buf[i] = 0f
                prepared.session.writeInputFloats(index, buf)
            }
            TensorInputKind.INT8 -> {
                val buf = prepared.byteScratch[index] ?: ByteArray(meta.elementCount).also {
                    prepared.byteScratch[index] = it
                }
                val limit = minOf(pixelCount, buf.size / 3)
                var dst = 0
                for (i in 0 until limit) {
                    val argb = pixels[i]
                    buf[dst++] = (((argb shr 16) and 0xFF) - 128).toByte()
                    buf[dst++] = (((argb shr 8) and 0xFF) - 128).toByte()
                    buf[dst++] = ((argb and 0xFF) - 128).toByte()
                }
                for (i in dst until buf.size) buf[i] = 0
                prepared.session.writeInputBytes(index, buf)
            }
            TensorInputKind.INT32 -> {
                val buf = prepared.intScratch[index] ?: IntArray(meta.elementCount).also {
                    prepared.intScratch[index] = it
                }
                val limit = minOf(pixelCount, buf.size / 3)
                var dst = 0
                for (i in 0 until limit) {
                    val argb = pixels[i]
                    buf[dst++] = (argb shr 16) and 0xFF
                    buf[dst++] = (argb shr 8) and 0xFF
                    buf[dst++] = argb and 0xFF
                }
                for (i in dst until buf.size) buf[i] = 0
                prepared.session.writeInputInts(index, buf)
            }
            TensorInputKind.INT64 -> {
                val buf = prepared.longScratch[index] ?: LongArray(meta.elementCount).also {
                    prepared.longScratch[index] = it
                }
                val limit = minOf(pixelCount, buf.size / 3)
                var dst = 0
                for (i in 0 until limit) {
                    val argb = pixels[i]
                    buf[dst++] = ((argb shr 16) and 0xFF).toLong()
                    buf[dst++] = ((argb shr 8) and 0xFF).toLong()
                    buf[dst++] = (argb and 0xFF).toLong()
                }
                for (i in dst until buf.size) buf[i] = 0L
                prepared.session.writeInputLongs(index, buf)
            }
        }
    }

    private fun writeRawImageBytesFallback(
        prepared: PreparedSession,
        index: Int,
        meta: TensorInputMeta,
        imageBytes: ByteArray,
    ): Boolean {
        if (imageBytes.isEmpty()) return false
        when (meta.kind) {
            TensorInputKind.FLOAT32 -> {
                val buf = prepared.floatScratch[index] ?: FloatArray(meta.elementCount).also {
                    prepared.floatScratch[index] = it
                }
                for (i in buf.indices) {
                    val v = imageBytes[i % imageBytes.size].toInt() and 0xFF
                    buf[i] = (v / 127.5f) - 1.0f
                }
                prepared.session.writeInputFloats(index, buf)
            }
            TensorInputKind.INT8 -> {
                val buf = prepared.byteScratch[index] ?: ByteArray(meta.elementCount).also {
                    prepared.byteScratch[index] = it
                }
                for (i in buf.indices) {
                    buf[i] = imageBytes[i % imageBytes.size]
                }
                prepared.session.writeInputBytes(index, buf)
            }
            TensorInputKind.INT32 -> {
                val buf = prepared.intScratch[index] ?: IntArray(meta.elementCount).also {
                    prepared.intScratch[index] = it
                }
                for (i in buf.indices) {
                    buf[i] = imageBytes[i % imageBytes.size].toInt() and 0xFF
                }
                prepared.session.writeInputInts(index, buf)
            }
            TensorInputKind.INT64 -> {
                val buf = prepared.longScratch[index] ?: LongArray(meta.elementCount).also {
                    prepared.longScratch[index] = it
                }
                for (i in buf.indices) {
                    buf[i] = (imageBytes[i % imageBytes.size].toInt() and 0xFF).toLong()
                }
                prepared.session.writeInputLongs(index, buf)
            }
        }
        return true
    }

    private fun getOrCreateSession(
        modelFile: File,
        accelerator: ActiveAccelerator,
    ): PreparedSession? {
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
        val count = max(1, session.inputCount())
        val prepared = PreparedSession(
            key = desired,
            session = session,
            intScratch = arrayOfNulls(count),
            floatScratch = arrayOfNulls(count),
            byteScratch = arrayOfNulls(count),
            longScratch = arrayOfNulls(count),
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
            // Asla main thread üzerinde LiteRT native çağrısı çalıştırma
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

    /** Üretim Google LiteRT 2.3.0 `Environment` + `CompiledModel` + ön-tahsisli `List<TensorBuffer>` fabrikası. */
    class GoogleLiteRtBackendFactory : BackendFactory {

        private fun createEnvironment(context: Context?): Environment {
            val nativeLibDir = context?.applicationInfo?.nativeLibraryDir?.takeIf { it.isNotBlank() }
            return if (context != null && nativeLibDir != null) {
                Environment.create(
                    context,
                    mapOf(
                        Environment.Option.CompilerPluginLibraryDir to nativeLibDir,
                        Environment.Option.DispatchLibraryDir to nativeLibDir,
                    ),
                )
            } else if (context != null) {
                Environment.create(context)
            } else {
                Environment.create()
            }
        }

        override fun availableHardwareAccelerators(context: Context?): Set<ActiveAccelerator> {
            return createEnvironment(context).use { env ->
                env.getAvailableAccelerators().mapNotNullTo(LinkedHashSet()) { accel ->
                    when (accel) {
                        Accelerator.NPU -> ActiveAccelerator.NPU
                        Accelerator.GPU -> ActiveAccelerator.GPU
                        Accelerator.CPU -> ActiveAccelerator.CPU
                        else -> null
                    }
                }
            }
        }

        override fun openSession(
            modelFile: File,
            accelerator: ActiveAccelerator,
            context: Context?,
        ): ModelSession {
            val env = createEnvironment(context)
            try {
                val options = buildOptions(accelerator)
                val model = CompiledModel.create(modelFile.absolutePath, options, env)
                val inputBuffers = try {
                    model.createInputBuffers()
                } catch (t: Throwable) {
                    runCatching { model.close() }
                    throw t
                }
                val outputBuffers = try {
                    model.createOutputBuffers()
                } catch (t: Throwable) {
                    inputBuffers.forEach { runCatching { it.close() } }
                    runCatching { model.close() }
                    throw t
                }
                return GoogleCompiledModelSession(
                    accelerator = accelerator,
                    environment = env,
                    model = model,
                    inputBuffers = inputBuffers,
                    outputBuffers = outputBuffers,
                )
            } catch (t: Throwable) {
                runCatching { env.close() }
                throw t
            }
        }

        private fun buildOptions(accelerator: ActiveAccelerator): CompiledModel.Options {
            return when (accelerator) {
                ActiveAccelerator.NPU -> CompiledModel.Options(Accelerator.NPU)
                ActiveAccelerator.GPU -> CompiledModel.Options(Accelerator.GPU).apply {
                    gpuOptions = CompiledModel.GpuOptions(
                        null,
                        null,
                        null,
                        CompiledModel.GpuOptions.Precision.FP16,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        CompiledModel.GpuOptions.Backend.OPENCL,
                        null,
                        null,
                    )
                }
                ActiveAccelerator.CPU, ActiveAccelerator.FALLBACK_BM25 ->
                    CompiledModel.Options(Accelerator.CPU).apply {
                        cpuOptions = CompiledModel.CpuOptions(DEFAULT_CPU_THREADS, null, null)
                    }
            }
        }
    }

    /** Tek bir `CompiledModel` + ön-tahsis edilmiş `List<TensorBuffer>` çifti. */
    private class GoogleCompiledModelSession(
        override val accelerator: ActiveAccelerator,
        private val environment: Environment,
        private val model: CompiledModel,
        private val inputBuffers: List<TensorBuffer>,
        private val outputBuffers: List<TensorBuffer>,
    ) : ModelSession {

        private val inputMetas: List<TensorInputMeta> = inputBuffers.mapIndexed { idx, buf ->
            detectMeta(idx, buf)
        }

        private fun detectMeta(index: Int, buf: TensorBuffer): TensorInputMeta {
            val probedType: TensorType? = runCatching {
                val candidates = if (index == 0) {
                    listOf("input_ids", "tokens", "images", "image", "pixel_values", "args_0")
                } else {
                    listOf("attention_mask", "args_1")
                }
                candidates.firstNotNullOfOrNull { name ->
                    runCatching { model.getInputTensorType("serving_default", name) }.getOrNull()
                }
            }.getOrNull()

            if (probedType != null) {
                val dims = probedType.layout?.dimensions ?: emptyList()
                val count = if (dims.isNotEmpty()) dims.fold(1) { acc, d -> acc * max(1, abs(d)) } else 0
                val kind = when (probedType.elementType) {
                    TensorType.ElementType.FLOAT -> TensorInputKind.FLOAT32
                    TensorType.ElementType.INT8 -> TensorInputKind.INT8
                    TensorType.ElementType.INT64 -> TensorInputKind.INT64
                    else -> TensorInputKind.INT32
                }
                if (count > 0) {
                    return TensorInputMeta(kind, count, dims)
                }
            }

            // İsim bilinmiyorsa mevcut ön-tahsisli TensorBuffer üzerinden tip/uzunluk yokla (yalnız 1 kez açılışta)
            runCatching { buf.readFloat() }.getOrNull()?.let { arr ->
                if (arr.isNotEmpty()) return TensorInputMeta(TensorInputKind.FLOAT32, arr.size)
            }
            runCatching { buf.readInt() }.getOrNull()?.let { arr ->
                if (arr.isNotEmpty()) return TensorInputMeta(TensorInputKind.INT32, arr.size)
            }
            runCatching { buf.readLong() }.getOrNull()?.let { arr ->
                if (arr.isNotEmpty()) return TensorInputMeta(TensorInputKind.INT64, arr.size)
            }
            runCatching { buf.readInt8() }.getOrNull()?.let { arr ->
                if (arr.isNotEmpty()) return TensorInputMeta(TensorInputKind.INT8, arr.size)
            }
            return TensorInputMeta(TensorInputKind.INT32, DEFAULT_TEXT_SEQ_LEN)
        }

        override fun inputCount(): Int = inputBuffers.size

        override fun inputMeta(index: Int): TensorInputMeta = inputMetas[index]

        override fun writeInputInts(index: Int, data: IntArray) {
            inputBuffers[index].writeInt(data)
        }

        override fun writeInputFloats(index: Int, data: FloatArray) {
            inputBuffers[index].writeFloat(data)
        }

        override fun writeInputBytes(index: Int, data: ByteArray) {
            inputBuffers[index].writeInt8(data)
        }

        override fun writeInputLongs(index: Int, data: LongArray) {
            inputBuffers[index].writeLong(data)
        }

        override fun runAndReadOutputFloats(): FloatArray {
            if (outputBuffers.isEmpty()) return FloatArray(0)
            // Kesinlikle Map yerine List<TensorBuffer> imzasını kullan
            model.run(inputBuffers, outputBuffers)
            return outputBuffers[0].readFloat()
        }

        override fun close() {
            inputBuffers.forEach { runCatching { it.close() } }
            outputBuffers.forEach { runCatching { it.close() } }
            runCatching { model.close() }
            runCatching { environment.close() }
        }
    }

    companion object {
        const val MATRYOSHKA_DIMS = 256
        const val DEFAULT_CPU_THREADS = 4
        const val DEFAULT_TEXT_SEQ_LEN = 256
        const val DEFAULT_VISION_SIZE = 224
        private const val BOS_TOKEN_ID = 2
        private const val EOS_TOKEN_ID = 1
        private const val VOCAB_MOD = 255_900

        val PRIORITY_ORDER = listOf(
            ActiveAccelerator.NPU,
            ActiveAccelerator.GPU,
            ActiveAccelerator.CPU,
        )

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

        internal fun resolveImageDims(meta: TensorInputMeta): Pair<Int, Int> {
            val dims = meta.dimensions
            if (dims.size >= 4) {
                // NHWC [1, H, W, 3] veya NCHW [1, 3, H, W]
                val h = if (dims[3] == 3) abs(dims[1]) else abs(dims[2])
                val w = if (dims[3] == 3) abs(dims[2]) else abs(dims[3])
                if (h in 16..1024 && w in 16..1024) return w to h
            }
            val pixels = max(1, meta.elementCount / 3)
            val side = sqrt(pixels.toDouble()).toInt()
            return if (side * side * 3 == meta.elementCount && side in 16..1024) {
                side to side
            } else {
                DEFAULT_VISION_SIZE to DEFAULT_VISION_SIZE
            }
        }

        internal fun tokenizeText(text: String): IntArray {
            val clean = text.trim()
            if (clean.isEmpty()) return intArrayOf(BOS_TOKEN_ID, EOS_TOKEN_ID)
            val words = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val ids = ArrayList<Int>(words.size * 2 + 2)
            ids += BOS_TOKEN_ID
            for (w in words) {
                val bytes = w.lowercase().toByteArray(StandardCharsets.UTF_8)
                var h = 2166136261.toInt()
                for (b in bytes) {
                    h = (h xor (b.toInt() and 0xFF)) * 16777619
                }
                val token = ((h and 0x7FFF_FFFF) % VOCAB_MOD) + 16
                ids += token
            }
            ids += EOS_TOKEN_ID
            return ids.toIntArray()
        }

        private fun fillTokenIds(tokens: IntArray, dst: IntArray) {
            dst.fill(0)
            val n = minOf(tokens.size, dst.size)
            for (i in 0 until n) dst[i] = tokens[i]
        }

        private fun fillAttentionMask(tokenLen: Int, dst: IntArray) {
            dst.fill(0)
            val n = minOf(tokenLen, dst.size)
            for (i in 0 until n) dst[i] = 1
        }

        private fun fillTokenIdsLong(tokens: IntArray, dst: LongArray) {
            dst.fill(0L)
            val n = minOf(tokens.size, dst.size)
            for (i in 0 until n) dst[i] = tokens[i].toLong()
        }

        private fun fillAttentionMaskLong(tokenLen: Int, dst: LongArray) {
            dst.fill(0L)
            val n = minOf(tokenLen, dst.size)
            for (i in 0 until n) dst[i] = 1L
        }

        private fun fillFloatFeatures(text: String, dst: FloatArray) {
            dst.fill(0f)
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            for (i in dst.indices) {
                if (bytes.isEmpty()) break
                dst[i] = ((bytes[i % bytes.size].toInt() and 0xFF) / 127.5f) - 1.0f
            }
        }

        private fun fillByteTokens(text: String, dst: ByteArray) {
            dst.fill(0)
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            val n = minOf(bytes.size, dst.size)
            for (i in 0 until n) dst[i] = bytes[i]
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
