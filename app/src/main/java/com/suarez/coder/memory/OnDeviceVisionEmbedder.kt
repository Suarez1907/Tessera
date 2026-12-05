package com.suarez.coder.memory

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.suarez.coder.context.HybridCodeRetriever
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.ShortBuffer
import java.util.Locale
import kotlin.math.min

/**
 * Multimodal Görsel → Kod Eşleştirici (`OnDeviceVisionEmbedder`).
 *
 * - İndirilebilir `EmbeddingGemma 2 Vision Tower` (`vision_encoder_q4.onnx` + `.onnx_data`) üzerine çalışır;
 *   APK içine model ağırlığı gömülmez.
 * - Vision Tower indirilmediyse sorunsuz şekilde metin-only akışa devam edilmesini sağlar.
 * - Kullanıcı sohbete ekran görüntüsü / UI tasarımı attığında görseli aynı `768-dim` ortak vektör
 *   uzayına gömüp [HybridCodeRetriever] içindeki Compose/UI dosyalarıyla eşleştirir ve Turn-0'a ipucu ekler.
 */
class OnDeviceVisionEmbedder(
    private val embeddingManager: OnDeviceEmbeddingManager,
    private val onnxEngine: OnnxEmbeddingEngine? = null,
    private val context: Context? = null,
    private val backend: VisionBackend = onnxEngine?.let { OrtVisionBackend(it, context) }
        ?: NoOpVisionBackend,
) : OnDeviceEmbeddingManager.VisionEmbeddingDelegate {

    fun interface VisionBackend {
        suspend fun embedVision(
            visionModelFile: File,
            textModelFile: File?,
            imageBytes: ByteArray,
            targetDim: Int,
        ): Pair<FloatArray, OnnxEmbeddingEngine.ActiveAccelerator>?
    }

    data class VisualFileMatch(
        val path: String,
        val cosineScore: Double,
        val adjustedScore: Double,
        val isUiFile: Boolean,
        val symbols: List<String>,
    )

    data class VisualCodeMatchResult(
        val available: Boolean,
        val accelerator: OnDeviceEmbeddingManager.Accelerator = OnDeviceEmbeddingManager.Accelerator.NONE,
        val matchedFiles: List<VisualFileMatch> = emptyList(),
        val hintBlock: String = "",
        val reason: String = "",
    )

    object NoOpVisionBackend : VisionBackend {
        override suspend fun embedVision(
            visionModelFile: File,
            textModelFile: File?,
            imageBytes: ByteArray,
            targetDim: Int,
        ): Pair<FloatArray, OnnxEmbeddingEngine.ActiveAccelerator>? = null
    }

    override suspend fun embedImage(
        imageBytes: ByteArray,
        targetDim: Int,
    ): OnDeviceEmbeddingManager.EmbeddingResult? {
        // Çağıranın dağıtıcısında kalır (NpuVisualCodeMatcher → Dispatchers.Default).
        // ONNX oturumu OrtVisionBackend içinde kendi çıkarım dağıtıcısına geçer.
        if (imageBytes.isEmpty()) return null
        val visionFile = embeddingManager.resolveVisionModelFile() ?: return null
        val pair = runCatching {
            backend.embedVision(
                visionModelFile = visionFile,
                textModelFile = embeddingManager.resolveTextModelFile(),
                imageBytes = imageBytes,
                targetDim = targetDim,
            )
        }.getOrNull() ?: return null

        val rawVec = pair.first
        if (rawVec.isEmpty()) return null
        val outDim = if (rawVec.size >= OnnxEmbeddingEngine.NATIVE_DIMS && targetDim in 1 until rawVec.size) {
            targetDim
        } else {
            rawVec.size
        }
        val normalized = OnnxEmbeddingEngine.normalizeL2(rawVec, outDim)
        return OnDeviceEmbeddingManager.EmbeddingResult(
            vector = normalized,
            accelerator = pair.second.legacyAccelerator,
            dim = normalized.size,
        )
    }

    /**
     * Sohbetteki ekran görüntüsü / tasarım eklerini ortak `768-dim` vektör uzayında
     * repodaki Compose/UI dosyalarıyla eşleştirir. Vision Tower yoksa text-only akış bozulmaz.
     */
    suspend fun matchUiFilesForImages(
        repoKey: String,
        imageBytesList: List<ByteArray>,
        codeRetriever: HybridCodeRetriever,
        topK: Int = DEFAULT_TOP_UI_MATCHES,
    ): VisualCodeMatchResult = withContext(Dispatchers.IO) {
        if (imageBytesList.isEmpty()) {
            return@withContext VisualCodeMatchResult(
                available = false,
                reason = "Görsel ek yok — metin-only devam",
            )
        }
        if (embeddingManager.resolveVisionModelFile() == null) {
            return@withContext VisualCodeMatchResult(
                available = false,
                reason = "Vision Tower indirilmedi veya devre dışı — sorunsuz metin-only devam",
            )
        }

        val targetDim = embeddingManager.targetDimension()
        val embeddings = ArrayList<OnDeviceEmbeddingManager.EmbeddingResult>(min(3, imageBytesList.size))
        for (bytes in imageBytesList.take(3)) {
            embedImage(bytes, targetDim)?.let { embeddings += it }
        }
        if (embeddings.isEmpty()) {
            return@withContext VisualCodeMatchResult(
                available = false,
                reason = "Vision çıkarımı vektör üretemedi — metin-only devam",
            )
        }

        val bestByPath = LinkedHashMap<String, VisualFileMatch>()
        for (emb in embeddings) {
            val hits = codeRetriever.searchByVector(
                repoKey = repoKey,
                queryVec = emb.vector,
                topK = topK * 4,
            )
            for ((hit, cos) in hits) {
                val uiFile = isUiSourcePath(hit.path)
                val adjusted = cos + if (uiFile && cos > 0.0) UI_FILE_TIE_BOOST else 0.0
                val prev = bestByPath[hit.path]
                if (prev == null || adjusted > prev.adjustedScore) {
                    bestByPath[hit.path] = VisualFileMatch(
                        path = hit.path,
                        cosineScore = cos,
                        adjustedScore = adjusted,
                        isUiFile = uiFile,
                        symbols = hit.symbols,
                    )
                }
            }
        }

        val sorted = bestByPath.values
            .sortedWith(compareByDescending<VisualFileMatch> { it.adjustedScore }.thenByDescending { it.isUiFile })
            .take(topK.coerceIn(1, 10))

        val hintBlock = if (sorted.isEmpty()) {
            ""
        } else {
            buildString {
                appendLine("## Görsel → Compose/UI Kod Eşleştirmesi (Vision Tower ${embeddings.first().dim}-dim)")
                appendLine("Ekran görüntüsüyle ortak vektör uzayında en yakın arayüz/Compose dosyaları (ipucu):")
                sorted.forEach { m ->
                    val tag = if (m.isUiFile) "Compose/UI" else "Kod"
                    val syms = if (m.symbols.isNotEmpty()) " · semboller: ${m.symbols.take(4).joinToString(", ")}" else ""
                    append("- `").append(m.path).append("` [$tag | cos=")
                    append(String.format(Locale.US, "%.3f", m.cosineScore))
                    append(']').append(syms).append('\n')
                }
            }.trimEnd()
        }

        VisualCodeMatchResult(
            available = true,
            accelerator = embeddings.first().accelerator,
            matchedFiles = sorted,
            hintBlock = hintBlock,
            reason = if (sorted.isEmpty()) "İndekste eşleşen kod parçası henüz yok" else "${sorted.size} UI dosyası eşleşti",
        )
    }

    /**
     * Gerçek `OrtSession` Vision Tower sürücüsü (`vision_encoder_q4.onnx` → opsiyonel omurga birleştirme).
     */
    class OrtVisionBackend(
        private val onnxEngine: OnnxEmbeddingEngine,
        private val context: Context? = null,
    ) : VisionBackend {

        private data class CachedVisionSession(
            val path: String,
            val length: Long,
            val lastModified: Long,
            val accelerator: OnnxEmbeddingEngine.ActiveAccelerator,
            val session: OrtSession,
        )

        private var cached: CachedVisionSession? = null

        fun reset() {
            runCatching { cached?.session?.close() }
            cached = null
        }

        override suspend fun embedVision(
            visionModelFile: File,
            textModelFile: File?,
            imageBytes: ByteArray,
            targetDim: Int,
        ): Pair<FloatArray, OnnxEmbeddingEngine.ActiveAccelerator>? = withContext(onnxEngine.inferenceDispatcher) {
            if (!visionModelFile.isFile || visionModelFile.length() <= 0L || imageBytes.isEmpty()) {
                return@withContext null
            }
            val bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                ?: return@withContext null

            val env = runCatching { OrtEnvironment.getEnvironment() }.getOrNull() ?: return@withContext null
            try {
                for (accel in OnnxEmbeddingEngine.PRIORITY_ORDER) {
                    val out = try {
                        val session = getOrOpenSession(env, visionModelFile, accel)
                        runVisionInference(env, session, bitmap)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        reset()
                        null
                    }
                    if (out != null && out.rawFloats.isNotEmpty()) {
                        if (out.numTokens > 1 && out.featureDim == OnnxEmbeddingEngine.DEFAULT_MULTIMODAL_FEATURE_DIM.toInt() && textModelFile != null) {
                            val merged = onnxEngine.embedImageFeaturesThroughBackbone(
                                textModelFile = textModelFile,
                                imageFeatures = out.rawFloats,
                                numTokens = out.numTokens,
                                featureDim = out.featureDim,
                                targetDim = targetDim,
                            )
                            if (merged != null) return@withContext merged
                        }
                        val vec = if (out.numTokens > 1 && out.featureDim > 0) {
                            val mask = LongArray(out.numTokens) { 1L }
                            OnnxEmbeddingEngine.meanPool(out.rawFloats, out.numTokens, out.featureDim, mask)
                        } else {
                            out.rawFloats
                        }
                        val outDim = if (vec.size >= OnnxEmbeddingEngine.NATIVE_DIMS && targetDim in 1 until vec.size) {
                            targetDim
                        } else {
                            vec.size
                        }
                        return@withContext OnnxEmbeddingEngine.normalizeL2(vec, outDim) to accel
                    }
                }
                null
            } finally {
                runCatching { bitmap.recycle() }
            }
        }

        private data class RawVisionOutput(
            val rawFloats: FloatArray,
            val numTokens: Int,
            val featureDim: Int,
        )

        private fun getOrOpenSession(
            env: OrtEnvironment,
            modelFile: File,
            accelerator: OnnxEmbeddingEngine.ActiveAccelerator,
        ): OrtSession {
            val cur = cached
            if (cur != null &&
                cur.path == modelFile.absolutePath &&
                cur.length == modelFile.length() &&
                cur.lastModified == modelFile.lastModified() &&
                cur.accelerator == accelerator
            ) {
                return cur.session
            }
            reset()
            val options = OrtSession.SessionOptions()
            try {
                options.setIntraOpNumThreads(OnnxEmbeddingEngine.DEFAULT_CPU_THREADS)
                options.setInterOpNumThreads(1)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                when (accelerator) {
                    OnnxEmbeddingEngine.ActiveAccelerator.NNAPI -> options.addNnapi()
                    OnnxEmbeddingEngine.ActiveAccelerator.CPU,
                    OnnxEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25 -> {
                        runCatching {
                            options.addXnnpack(mapOf("intra_op_num_threads" to OnnxEmbeddingEngine.DEFAULT_CPU_THREADS.toString()))
                        }
                    }
                }
                val session = env.createSession(modelFile.absolutePath, options)
                cached = CachedVisionSession(
                    path = modelFile.absolutePath,
                    length = modelFile.length(),
                    lastModified = modelFile.lastModified(),
                    accelerator = accelerator,
                    session = session,
                )
                return session
            } finally {
                runCatching { options.close() }
            }
        }

        private fun runVisionInference(
            env: OrtEnvironment,
            session: OrtSession,
            bitmap: Bitmap,
        ): RawVisionOutput? {
            val inputInfoMap = runCatching { session.inputInfo }.getOrDefault(emptyMap())
            val orderedNames = LinkedHashSet<String>(8).apply {
                addAll(inputInfoMap.keys)
                addAll(session.inputNames)
            }
            if (orderedNames.isEmpty()) return null

            val primaryName = orderedNames.firstOrNull {
                val low = it.lowercase(Locale.ROOT)
                "pixel" in low || "image" in low
            } ?: orderedNames.first()
            val primaryInfo = inputInfoMap[primaryName]?.info as? TensorInfo
            val primaryShape = primaryInfo?.shape

            return OnnxEmbeddingEngine.ManagedInputMap<OnnxTensor>().use { bag ->
                if (primaryShape != null && primaryShape.size == 3) {
                    // Gemma4 patchified görsel girişi: [1, numPatches, patchSize^2 * 3]
                    val gridSide = DEFAULT_PATCH_GRID_SIDE
                    val patchSize = DEFAULT_PATCH_SIZE
                    val imgSize = gridSide * patchSize
                    val numPatches = gridSide * gridSide
                    val patchDim = patchSize * patchSize * 3
                    val patchData = bitmapToPatches(bitmap, gridSide, patchSize)
                    bag.put(
                        primaryName,
                        createFloatTensor(
                            env = env,
                            data = patchData,
                            shape = longArrayOf(1L, numPatches.toLong(), patchDim.toLong()),
                            type = primaryInfo.type,
                        ),
                    )
                    if ("pixel_position_ids" in orderedNames) {
                        val posIds = LongArray(numPatches * 2)
                        var idx = 0
                        for (y in 0 until gridSide) {
                            for (x in 0 until gridSide) {
                                posIds[idx++] = x.toLong()
                                posIds[idx++] = y.toLong()
                            }
                        }
                        bag.put(
                            "pixel_position_ids",
                            OnnxTensor.createTensor(env, LongBuffer.wrap(posIds), longArrayOf(1L, numPatches.toLong(), 2L)),
                        )
                    }
                    if ("attention_mask" in orderedNames || "pixel_attention_mask" in orderedNames) {
                        val maskName = if ("pixel_attention_mask" in orderedNames) "pixel_attention_mask" else "attention_mask"
                        val maskData = LongArray(numPatches) { 1L }
                        bag.put(maskName, OnnxTensor.createTensor(env, LongBuffer.wrap(maskData), longArrayOf(1L, numPatches.toLong())))
                    }
                } else {
                    // Standart NCHW [1, 3, H, W]
                    val h = primaryShape?.getOrNull(2)?.toInt()?.takeIf { it in 32..1024 } ?: DEFAULT_IMAGE_SIDE
                    val w = primaryShape?.getOrNull(3)?.toInt()?.takeIf { it in 32..1024 } ?: DEFAULT_IMAGE_SIDE
                    val nchw = bitmapToNchw(bitmap, w, h)
                    bag.put(
                        primaryName,
                        createFloatTensor(
                            env = env,
                            data = nchw,
                            shape = longArrayOf(1L, 3L, h.toLong(), w.toLong()),
                            type = primaryInfo?.type,
                        ),
                    )
                }

                session.run(bag.map).use { res ->
                    val outTensor = (if (res.size() > 0) res.get(0) else null) as? OnnxTensor ?: return@use null
                    val outShape = outTensor.info.shape
                    val fb = outTensor.floatBuffer ?: return@use null
                    val floats = FloatArray(fb.remaining())
                    fb.get(floats)
                    when {
                        outShape.size >= 3 -> RawVisionOutput(
                            rawFloats = floats,
                            numTokens = outShape[1].toInt().coerceAtLeast(1),
                            featureDim = outShape[2].toInt().coerceAtLeast(1),
                        )
                        outShape.size == 2 -> RawVisionOutput(
                            rawFloats = floats,
                            numTokens = 1,
                            featureDim = outShape[1].toInt().coerceAtLeast(1),
                        )
                        else -> RawVisionOutput(floats, 1, floats.size)
                    }
                }
            }
        }

        private fun createFloatTensor(
            env: OrtEnvironment,
            data: FloatArray,
            shape: LongArray,
            type: OnnxJavaType?,
        ): OnnxTensor = when (type) {
            OnnxJavaType.FLOAT16 -> {
                val halfs = ShortArray(data.size) { OnnxEmbeddingEngine.floatToHalfBits(data[it]) }
                OnnxTensor.createTensor(env, ShortBuffer.wrap(halfs), shape, OnnxJavaType.FLOAT16)
            }
            else -> OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
        }

        private fun bitmapToNchw(src: Bitmap, width: Int, height: Int): FloatArray {
            val scaled = if (src.width == width && src.height == height) src else Bitmap.createScaledBitmap(src, width, height, true)
            try {
                val pixels = IntArray(width * height)
                scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                val out = FloatArray(3 * width * height)
                val plane = width * height
                for (i in pixels.indices) {
                    val c = pixels[i]
                    out[i] = ((c ushr 16) and 0xFF) / 255f
                    out[plane + i] = ((c ushr 8) and 0xFF) / 255f
                    out[2 * plane + i] = (c and 0xFF) / 255f
                }
                return out
            } finally {
                if (scaled !== src) runCatching { scaled.recycle() }
            }
        }

        private fun bitmapToPatches(src: Bitmap, gridSide: Int, patchSize: Int): FloatArray {
            val side = gridSide * patchSize
            val scaled = if (src.width == side && src.height == side) src else Bitmap.createScaledBitmap(src, side, side, true)
            try {
                val pixels = IntArray(side * side)
                scaled.getPixels(pixels, 0, side, 0, 0, side, side)
                val patchDim = patchSize * patchSize * 3
                val out = FloatArray(gridSide * gridSide * patchDim)
                var patchIdx = 0
                for (py in 0 until gridSide) {
                    for (px in 0 until gridSide) {
                        var offset = patchIdx * patchDim
                        for (dy in 0 until patchSize) {
                            val y = py * patchSize + dy
                            for (dx in 0 until patchSize) {
                                val x = px * patchSize + dx
                                val c = pixels[y * side + x]
                                out[offset++] = ((c ushr 16) and 0xFF) / 255f
                                out[offset++] = ((c ushr 8) and 0xFF) / 255f
                                out[offset++] = (c and 0xFF) / 255f
                            }
                        }
                        patchIdx++
                    }
                }
                return out
            } finally {
                if (scaled !== src) runCatching { scaled.recycle() }
            }
        }
    }

    companion object {
        const val DEFAULT_TOP_UI_MATCHES = 5
        const val DEFAULT_IMAGE_SIDE = 448
        const val DEFAULT_PATCH_SIZE = 16
        const val DEFAULT_PATCH_GRID_SIDE = 21
        private const val UI_FILE_TIE_BOOST = 0.05

        fun isUiSourcePath(path: String): Boolean {
            val low = path.lowercase(Locale.ROOT)
            return "/ui/" in low ||
                "/res/layout/" in low ||
                low.endsWith("screen.kt") ||
                low.endsWith("theme.kt") ||
                low.endsWith("components.kt") ||
                low.endsWith("sheet.kt") ||
                low.endsWith("card.kt") ||
                low.endsWith("activity.kt") ||
                (low.contains("compose") && low.endsWith(".kt"))
        }
    }
}
