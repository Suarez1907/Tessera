package com.suarez.coder.vps

import com.suarez.coder.memory.CoreEmbeddingBackend
import com.suarez.coder.memory.EmbeddingRole
import com.suarez.coder.memory.HybridTokenizer

/**
 * Saf JVM, sıfır harici native bağımlılıklı deterministik 768-dim gömme arka ucu.
 *
 * `:core`'daki [HybridTokenizer] ile kod + Türkçe/İngilizce token'lara böler, FNV-1a
 * özellik-hash'leme ile sabit boyutlu vektöre dağıtır ve [CoreEmbeddingBackend.normalizeMatryoshka]
 * ile L2-normalize eder. Açılışta model dosyası / ONNX / NNAPI gerekmez; asla çökmez, asla null dönmez.
 * BM25 yedeği (`Bm25Scorer`) :core tarafında her zaman aktiftir; bu vektör RRF'e ikinci sinyal olur.
 */
class JvmCoreEmbeddingBackend(
    private val dims: Int = CoreEmbeddingBackend.DEFAULT_TARGET_DIMS,
) : CoreEmbeddingBackend {

    override suspend fun embedCoreText(
        text: String,
        role: EmbeddingRole,
        documentTitle: String?,
    ): CoreEmbeddingBackend.CoreVector {
        val raw = FloatArray(dims)
        val source = buildString {
            append(text)
            if (!documentTitle.isNullOrBlank()) append(' ').append(documentTitle)
        }
        for (token in HybridTokenizer.tokens(source)) {
            val h = fnv1a(token)
            val idx = Math.floorMod(h, dims)
            raw[idx] += 1.0f
            // İkinci yuva: çakışmaları azaltan deterministik ikincil izdüşüm.
            val idx2 = Math.floorMod(h / dims, dims)
            raw[idx2] += 0.5f
        }
        return CoreEmbeddingBackend.CoreVector(CoreEmbeddingBackend.normalizeMatryoshka(raw, dims))
    }

    private fun fnv1a(text: String): Int {
        var h = -0x7ee3623b // 0x811c9dc5
        for (c in text) {
            h = h xor c.code
            h *= 0x01000193
        }
        return h
    }
}
