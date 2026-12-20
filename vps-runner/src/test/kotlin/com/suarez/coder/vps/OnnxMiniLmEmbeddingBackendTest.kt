package com.suarez.coder.vps

import com.suarez.coder.memory.CoreEmbeddingBackend
import com.suarez.coder.memory.EmbeddingRole
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

class OnnxMiniLmEmbeddingBackendTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val tinyVocab: Map<String, Int> = listOf(
        "[PAD]", "[UNK]", "[CLS]", "[SEP]", "hello", "world", "un", "##aff", "##able", ",", "!", ".",
    ).withIndex().associate { it.value to it.index }

    private fun tokenizer() = WordPieceTokenizer(tinyVocab)

    /** Sabit vektör döndüren sahte yedek; ONNX yolu başarısız olunca bu değer dönmeli. */
    private class FixedFallback(private val values: FloatArray) : CoreEmbeddingBackend {
        var calls = 0
        override suspend fun embedCoreText(
            text: String,
            role: EmbeddingRole,
            documentTitle: String?,
        ): CoreEmbeddingBackend.CoreVector {
            calls++
            return CoreEmbeddingBackend.CoreVector(values.copyOf())
        }
    }

    /** Her çağrıda 3 token x 2 boyut çıktısı üreten, çağrı sayan sahte çıkarım. */
    private class CountingInference : MiniLmInference {
        var calls = 0
        override suspend fun run(inputIds: LongArray, attentionMask: LongArray, tokenTypeIds: LongArray): Array<FloatArray> {
            calls++
            return Array(inputIds.size) { t -> floatArrayOf(t + 1f, 2f) }
        }
    }

    private class ThrowingInference : MiniLmInference {
        override suspend fun run(inputIds: LongArray, attentionMask: LongArray, tokenTypeIds: LongArray): Array<FloatArray> =
            throw IllegalStateException("boom")
    }

    private fun env(map: Map<String, String>): (String) -> String? = { map[it] }

    // --- Fallback kararları ---

    @Test
    fun eksik_dizin_jvm_yedegine_doner() {
        val logs = mutableListOf<String>()
        val backend = OnnxMiniLmEmbeddingBackend.createOrFallback(
            env(mapOf(OnnxMiniLmEmbeddingBackend.ENV_MODEL_DIR to File(tmp.root, "yok").path)),
            onLog = logs::add,
        )
        assertTrue(backend is JvmCoreEmbeddingBackend)
        assertTrue(logs.any { it.contains("eksik") })
    }

    @Test
    fun dizin_ayarsiz_jvm_yedegine_doner() {
        val backend = OnnxMiniLmEmbeddingBackend.createOrFallback(env(emptyMap()), onLog = {})
        assertTrue(backend is JvmCoreEmbeddingBackend)
    }

    @Test
    fun sağlama_toplami_uyusmazsa_model_yuklenmez() {
        val dir = tmp.newFolder("model")
        File(dir, "model.onnx").writeBytes("bu bir model değil".toByteArray())
        File(dir, "vocab.txt").writeText(tinyVocab.entries.sortedBy { it.value }.joinToString("\n") { it.key })
        val logs = mutableListOf<String>()
        val wrong = "0".repeat(64)
        val backend = OnnxMiniLmEmbeddingBackend.createOrFallback(
            env(
                mapOf(
                    OnnxMiniLmEmbeddingBackend.ENV_MODEL_DIR to dir.path,
                    OnnxMiniLmEmbeddingBackend.ENV_MODEL_SHA256 to wrong,
                ),
            ),
            onLog = logs::add,
        )
        assertTrue(backend is JvmCoreEmbeddingBackend)
        assertTrue(logs.any { it.contains("SHA-256 uyuşmuyor") })
    }

    @Test
    fun sağlama_toplami_dogruysa_hash_eslesir() {
        val dir = tmp.newFolder("model2")
        val model = File(dir, "model.onnx").apply { writeBytes("abc".toByteArray()) }
        val digest = OnnxMiniLmEmbeddingBackend.sha256Hex(model)
        // "abc" SHA-256 bilinen değeri: ba7816bf...
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", digest)
    }

    @Test
    fun injected_inference_hata_atarsa_yedege_doner() = runBlocking {
        val fallback = FixedFallback(floatArrayOf(0.5f, 0.25f))
        val backend = OnnxMiniLmEmbeddingBackend(
            tokenizer = tokenizer(),
            inference = ThrowingInference(),
            fallback = fallback,
            dims = 2,
            onWarn = {},
        )
        val vec = backend.embedCoreText("hello world", EmbeddingRole.QUERY, null)
        assertNotNull(vec)
        assertArrayEquals(floatArrayOf(0.5f, 0.25f), vec!!.vector, 0f)
        assertEquals(1, fallback.calls)
    }

    @Test
    fun zaman_asimi_yedege_doner() = runBlocking {
        val fallback = FixedFallback(floatArrayOf(1f, 0f))
        val slow = object : MiniLmInference {
            override suspend fun run(inputIds: LongArray, attentionMask: LongArray, tokenTypeIds: LongArray): Array<FloatArray> {
                delay(60_000)
                error("erişilmemeli")
            }
        }
        val backend = OnnxMiniLmEmbeddingBackend(
            tokenizer = tokenizer(),
            inference = slow,
            fallback = fallback,
            dims = 2,
            timeoutMs = 50,
            onWarn = {},
        )
        val vec = backend.embedCoreText("hello", EmbeddingRole.DOCUMENT, "başlık")
        assertArrayEquals(floatArrayOf(1f, 0f), vec!!.vector, 0f)
        assertEquals(1, fallback.calls)
    }

    // --- Önbellek ---

    @Test
    fun onbellek_isabeti_ayni_vektoru_ikinci_cikarim_olmadan_dondurur() = runBlocking {
        val inference = CountingInference()
        val fallback = FixedFallback(floatArrayOf(9f, 9f))
        val backend = OnnxMiniLmEmbeddingBackend(
            tokenizer = tokenizer(),
            inference = inference,
            fallback = fallback,
            dims = 2,
            onWarn = {},
        )
        val first = backend.embedCoreText("hello world", EmbeddingRole.QUERY, null)!!.vector
        val second = backend.embedCoreText("hello world", EmbeddingRole.QUERY, null)!!.vector
        assertEquals(1, inference.calls)
        assertEquals(0, fallback.calls)
        assertArrayEquals(first, second, 0f)
        // Dönen dizi önbelleği bozmamalı.
        second[0] = 42f
        assertArrayEquals(first, backend.embedCoreText("hello world", EmbeddingRole.QUERY, null)!!.vector, 0f)
    }

    @Test
    fun lru_en_eski_girisi_atar() {
        val cache = LruVectorCache(2)
        cache.put("a", floatArrayOf(1f))
        cache.put("b", floatArrayOf(2f))
        cache.get("a") // a en yeni olur
        cache.put("c", floatArrayOf(3f))
        assertEquals(2, cache.size())
        assertNull(cache.get("b"))
        assertNotNull(cache.get("a"))
        assertNotNull(cache.get("c"))
    }

    // --- Tokenizer ---

    @Test
    fun wordpiece_kucuk_sozlukte_dogru_token_dizisi() {
        val enc = tokenizer().encode("Unaffable, HELLO!", maxLength = 256)
        // [CLS] un ##aff ##able , hello ! [SEP]
        assertArrayEquals(longArrayOf(2, 6, 7, 8, 9, 4, 10, 3), enc.ids)
        assertArrayEquals(LongArray(8) { 1L }, enc.mask)
        assertArrayEquals(LongArray(8), enc.typeIds)
    }

    @Test
    fun wordpiece_bilinmeyen_kelime_unk_olur_ve_uzunluk_kesilir() {
        val tok = tokenizer()
        val enc = tok.encode("zzz hello world", maxLength = 4)
        // maxLength 4 → [CLS] + 2 içerik + [SEP]; "zzz" → [UNK]
        assertArrayEquals(longArrayOf(2, 1, 4, 3), enc.ids)
    }

    @Test
    fun vocab_dosyasi_satir_numarasi_id_olur() {
        val file = tmp.newFile("vocab.txt")
        file.writeText("[PAD]\n[UNK]\n[CLS]\n[SEP]\nhello\n")
        val enc = WordPieceTokenizer.fromVocabFile(file).encode("hello")
        assertArrayEquals(longArrayOf(2, 4, 3), enc.ids)
    }

    // --- Havuzlama ve normalizasyon ---

    @Test
    fun mean_pool_maskeli_satirlari_ortalar_ve_normalize_eder() {
        val hidden = arrayOf(floatArrayOf(1f, 0f), floatArrayOf(3f, 0f), floatArrayOf(0f, 5f))
        val out = OnnxMiniLmEmbeddingBackend.meanPoolNormalize(hidden, longArrayOf(1, 1, 0), dims = 2)
        // ortalama (2, 0) → normalize (1, 0)
        assertArrayEquals(floatArrayOf(1f, 0f), out, 1e-6f)
    }

    @Test
    fun mean_pool_uc_satir_birim_vektor_uretir() {
        val hidden = arrayOf(floatArrayOf(1f, 2f), floatArrayOf(3f, 4f), floatArrayOf(5f, 6f))
        val out = OnnxMiniLmEmbeddingBackend.meanPoolNormalize(hidden, longArrayOf(1, 1, 1), dims = 2)
        // ortalama (3, 4) → norm 5 → (0.6, 0.8)
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), out, 1e-6f)
        val norm = sqrt(out.sumOf { (it * it).toDouble() })
        assertTrue(abs(norm - 1.0) < 1e-6)
    }

    @Test
    fun mean_pool_hedef_boyuta_sigdirir() {
        val hidden = arrayOf(floatArrayOf(3f, 4f, 0f, 0f))
        val out = OnnxMiniLmEmbeddingBackend.meanPoolNormalize(hidden, longArrayOf(1), dims = 2)
        assertEquals(2, out.size)
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), out, 1e-6f)
    }

    @Test
    fun sifir_vektor_hata_sayilir() {
        val hidden = arrayOf(floatArrayOf(0f, 0f))
        val failed = runCatching { OnnxMiniLmEmbeddingBackend.meanPoolNormalize(hidden, longArrayOf(1), dims = 2) }
        assertTrue(failed.isFailure)
    }

    @Test
    fun cikarim_sonucu_dims_boyutunda_ve_birim_norm() = runBlocking {
        val backend = OnnxMiniLmEmbeddingBackend(
            tokenizer = tokenizer(),
            inference = CountingInference(),
            fallback = FixedFallback(floatArrayOf(1f)),
            dims = 2,
            onWarn = {},
        )
        val v = backend.embedCoreText("hello", EmbeddingRole.QUERY, null)!!.vector
        assertEquals(2, v.size)
        assertEquals(1.0, sqrt(v.sumOf { (it * it).toDouble() }), 1e-5)
    }
}
