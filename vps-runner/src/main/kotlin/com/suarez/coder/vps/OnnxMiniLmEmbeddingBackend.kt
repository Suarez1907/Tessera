package com.suarez.coder.vps

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.suarez.coder.memory.CoreEmbeddingBackend
import com.suarez.coder.memory.EmbeddingRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest

/** Model girdisi çıkarımı: `last_hidden_state` (satır = token, sütun = gizli boyut). */
fun interface MiniLmInference {
    suspend fun run(inputIds: LongArray, attentionMask: LongArray, tokenTypeIds: LongArray): Array<FloatArray>
}

/**
 * all-MiniLM-L6-v2 (384 boyut) ile CPU üzerinde ONNX gömme arka ucu.
 *
 * Mean-pool (dikkat maskesiyle) → [CoreEmbeddingBackend.normalizeMatryoshka] ile [dims] boyuta
 * sığdırma ve L2 normalizasyonu. Sorgu ve doküman aynı yolu izler (rol yok sayılır).
 * Her hata ya da zaman aşımı, o çağrı için [fallback] (JvmCoreEmbeddingBackend) ile yanıtlanır; iş asla düşmez.
 * İçerik özeti → vektör LRU önbelleği tekrar eden çıkarımları atlar.
 */
class OnnxMiniLmEmbeddingBackend internal constructor(
    private val tokenizer: WordPieceTokenizer,
    private val inference: MiniLmInference,
    private val fallback: CoreEmbeddingBackend,
    val dims: Int = MODEL_DIMS,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    cacheCapacity: Int = CACHE_CAPACITY,
    private val onWarn: (String) -> Unit = { System.err.println(it) },
) : CoreEmbeddingBackend {

    private val cache = LruVectorCache(cacheCapacity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val warned = java.util.concurrent.atomic.AtomicBoolean(false)

    override suspend fun embedCoreText(
        text: String,
        role: EmbeddingRole,
        documentTitle: String?,
    ): CoreEmbeddingBackend.CoreVector? {
        val key = cacheKey(text, documentTitle)
        cache.get(key)?.let { return CoreEmbeddingBackend.CoreVector(it.copyOf()) }

        val vector = try {
            // Çıkarım bloklayıcı olabilir; zaman aşımında çağıran hemen döner, hesap arka planda biter.
            val job = scope.async { embedWithModel(text, documentTitle) }
            withTimeoutOrNull(timeoutMs) { job.await() } ?: run {
                job.cancel()
                throw IllegalStateException("gömme zaman aşımı (${timeoutMs}ms)")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            warnOnce("ONNX gömme başarısız, JVM yedeğine dönülüyor: ${e.javaClass.simpleName}: ${e.message}")
            return fallback.embedCoreText(text, role, documentTitle)
        }
        cache.put(key, vector)
        return CoreEmbeddingBackend.CoreVector(vector.copyOf())
    }

    internal suspend fun embedWithModel(text: String, documentTitle: String?): FloatArray {
        val source = if (documentTitle.isNullOrBlank()) text else "$text $documentTitle"
        val enc = tokenizer.encode(source, WordPieceTokenizer.DEFAULT_MAX_LENGTH)
        val hidden = inference.run(enc.ids, enc.mask, enc.typeIds)
        return meanPoolNormalize(hidden, enc.mask, dims)
    }

    private fun warnOnce(message: String) {
        if (warned.compareAndSet(false, true)) onWarn("WARN [OnnxMiniLmEmbeddingBackend] $message")
    }

    companion object {
        const val ENV_MODEL_DIR = "TESSERA_EMBEDDING_MODEL_DIR"
        const val ENV_MODEL_SHA256 = "TESSERA_EMBEDDING_MODEL_SHA256"
        const val MODEL_FILE = "model.onnx"
        const val VOCAB_FILE = "vocab.txt"
        const val MODEL_DIMS = 384
        const val CACHE_CAPACITY = 2_000
        const val DEFAULT_TIMEOUT_MS = 5_000L

        private val sharedLock = Any()
        private var sharedKey: String? = null
        private var sharedBackend: CoreEmbeddingBackend? = null

        /**
         * İş başına çağrılır; model dosyası ve sağlama toplamı değişmediği sürece tek örneği paylaşır
         * (model her iş için yeniden hashlenip yüklenmez) ve kararı süreç başına bir kez loglar.
         */
        fun sharedOrFallback(
            envProvider: (String) -> String? = System::getenv,
            onLog: (String) -> Unit = { System.err.println(it) },
        ): CoreEmbeddingBackend {
            val key = listOf(envProvider(ENV_MODEL_DIR), envProvider(ENV_MODEL_SHA256)).joinToString("|")
            synchronized(sharedLock) {
                sharedBackend?.takeIf { sharedKey == key }?.let { return it }
                val created = createOrFallback(envProvider, onLog)
                sharedKey = key
                sharedBackend = created
                return created
            }
        }

        /**
         * Ortamdan ONNX arka ucunu kurar. Dizin, dosyalar, sağlama toplamı veya yükleme uygun değilse
         * [JvmCoreEmbeddingBackend] döner ve nedenini loglar. Modeli asla indirmez.
         */
        fun createOrFallback(
            envProvider: (String) -> String? = System::getenv,
            onLog: (String) -> Unit = { System.err.println(it) },
        ): CoreEmbeddingBackend {
            fun fallback(reason: String): CoreEmbeddingBackend {
                onLog("INFO [OnnxMiniLmEmbeddingBackend] $reason; JvmCoreEmbeddingBackend kullanılıyor")
                return JvmCoreEmbeddingBackend()
            }

            val dirPath = envProvider(ENV_MODEL_DIR)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return fallback("$ENV_MODEL_DIR ayarlı değil")
            val dir = File(dirPath)
            val modelFile = File(dir, MODEL_FILE)
            val vocabFile = File(dir, VOCAB_FILE)
            if (!modelFile.isFile || !vocabFile.isFile) {
                return fallback("$dirPath içinde $MODEL_FILE/$VOCAB_FILE eksik")
            }
            val expected = envProvider(ENV_MODEL_SHA256)?.trim()?.lowercase()
            if (expected == null || !SHA256_HEX.matches(expected)) {
                return fallback("$ENV_MODEL_SHA256 geçerli bir SHA-256 değil")
            }
            val actual = try {
                sha256Hex(modelFile)
            } catch (e: java.io.IOException) {
                return fallback("model okunamadı (${e.message})")
            }
            if (actual != expected) {
                return fallback("model SHA-256 uyuşmuyor; model yüklenmedi")
            }
            return try {
                val tokenizer = WordPieceTokenizer.fromVocabFile(vocabFile)
                val session = OrtMiniLmInference(modelFile)
                onLog("INFO [OnnxMiniLmEmbeddingBackend] ONNX gömme etkin ($MODEL_DIMS boyut, CPU)")
                OnnxMiniLmEmbeddingBackend(
                    tokenizer = tokenizer,
                    inference = session,
                    fallback = JvmCoreEmbeddingBackend(MODEL_DIMS),
                )
            } catch (e: Throwable) {
                fallback("model yüklenemedi (${e.javaClass.simpleName}: ${e.message})")
            }
        }

        internal fun cacheKey(text: String, title: String?): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(text.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            digest.update((title ?: "").toByteArray(Charsets.UTF_8))
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        internal fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private val SHA256_HEX = Regex("[0-9a-f]{64}")

        /**
         * Mean-pool (yalnızca maskesi 1 olan satırlar) → normalizeMatryoshka(dims).
         * normalizeMatryoshka L2-normalize eder; sıfır/sonlu olmayan çıktı hata sayılır.
         */
        internal fun meanPoolNormalize(hidden: Array<FloatArray>, mask: LongArray, dims: Int): FloatArray {
            require(hidden.isNotEmpty() && hidden.size == mask.size) { "çıktı satır sayısı girdiyle uyuşmuyor" }
            val width = hidden[0].size
            require(width > 0 && hidden.all { it.size == width }) { "çıktı boyutu tutarsız" }
            val pooled = FloatArray(width)
            var count = 0
            for (t in hidden.indices) {
                if (mask[t] == 0L) continue
                count++
                val row = hidden[t]
                for (i in 0 until width) pooled[i] += row[i]
            }
            require(count > 0) { "dikkat maskesi boş" }
            for (i in 0 until width) pooled[i] /= count.toFloat()
            val out = CoreEmbeddingBackend.normalizeMatryoshka(pooled, dims)
            require(out.any { it != 0f }) { "sıfır vektör üretildi" }
            return out
        }
    }
}

/** Basit, iş parçacığı güvenli LRU vektör önbelleği (en eski giriş sınır aşılınca atılır). */
internal class LruVectorCache(private val capacity: Int) {
    private val map = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean =
            size > capacity
    }

    @Synchronized
    fun get(key: String): FloatArray? = map[key]

    @Synchronized
    fun put(key: String, value: FloatArray) {
        map[key] = value
    }

    @Synchronized
    fun size(): Int = map.size
}

/** Gerçek ONNX Runtime çıkarımı (CPU). Model dosyası zaten sağlama toplamıyla doğrulanmış olmalı. */
internal class OrtMiniLmInference(modelFile: File) : MiniLmInference, AutoCloseable {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(
        modelFile.absolutePath,
        OrtSession.SessionOptions().apply { setIntraOpNumThreads(1) },
    )
    private val inputNames: Set<String> = session.inputNames

    override suspend fun run(inputIds: LongArray, attentionMask: LongArray, tokenTypeIds: LongArray): Array<FloatArray> {
        val tensors = LinkedHashMap<String, OnnxTensor>()
        try {
            tensors["input_ids"] = OnnxTensor.createTensor(env, arrayOf(inputIds))
            tensors["attention_mask"] = OnnxTensor.createTensor(env, arrayOf(attentionMask))
            if ("token_type_ids" in inputNames) {
                tensors["token_type_ids"] = OnnxTensor.createTensor(env, arrayOf(tokenTypeIds))
            }
            session.run(tensors).use { result ->
                @Suppress("UNCHECKED_CAST")
                val out = result.get(0).value as Array<Array<FloatArray>>
                return out[0]
            }
        } finally {
            tensors.values.forEach { it.close() }
        }
    }

    override fun close() {
        session.close()
    }
}
