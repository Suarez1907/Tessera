package com.suarez.coder.memory

import kotlin.math.sqrt

/**
 * Gömme (embedding) rolü: sorgu vs. doküman.
 * Eskiden `OnnxEmbeddingEngine.EmbeddingRole` idi; saf JVM çekirdeğe (aynı paket) taşındı ki
 * Wheel/MMU sınıfları Android/ONNX bağımlılığı olmadan aynı enum'u kullanabilsin.
 */
enum class EmbeddingRole {
    QUERY,
    DOCUMENT,
}

/**
 * Saf JVM gömme arka uç sözleşmesi (minimal arayüz).
 *
 * `:app` içindeki Android'e özgü `OnDeviceEmbeddingManager` (ONNX/NNAPI) bu arayüzü uygular;
 * `:core` içindeki Wheel v2 / L1-L2 MMU sınıfları yalnızca bu sözleşmeyi görür.
 * Kosinüs ve Matryoshka normalizasyonu tek kaynakta (burada) yaşar; Android tarafı delege eder.
 */
interface CoreEmbeddingBackend {

    /** Cihaz-içi gömme sonucu: yalnızca vektör (Android hızlandırıcı bilgisi :app'te kalır). */
    data class CoreVector(val vector: FloatArray)

    /** Metni gömer; motor hazır değilse null (BM25 yedeği devreye girer). */
    suspend fun embedCoreText(
        text: String,
        role: EmbeddingRole = EmbeddingRole.QUERY,
        documentTitle: String? = null,
    ): CoreVector?

    companion object {
        /** EmbeddingGemma 2 yerel boyutu (OnDeviceEmbeddingManager.NATIVE_DIMS ile aynı). */
        const val DEFAULT_TARGET_DIMS = 768

        fun normalizeMatryoshka(raw: FloatArray, dims: Int = 256): FloatArray {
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
