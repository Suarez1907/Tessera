package com.suarez.coder.memory

import android.content.Context
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
class OnnxEmbeddingEngineTest {

    // -------------------------------------------------------------------------
    // 1. OnnxTokenizer: WordPiece, Unigram, BPE (both string & 2-element array)
    // -------------------------------------------------------------------------

    @Test
    fun wordPieceVocabTxtEncodesKnownSubwordsAndPads() {
        val vocab = listOf(
            "[PAD]",
            "[UNK]",
            "[CLS]",
            "[SEP]",
            "5",
            "##g",
            "soket",
            "koptu",
            "http",
            ".",
            "kt",
        ).joinToString("\n")

        val tokenizer = OnnxTokenizer.fromVocabTxt(
            ByteArrayInputStream(vocab.toByteArray()),
            lowercase = true,
            maxSeqLength = 16,
        )

        assertEquals(OnnxTokenizer.Kind.WORD_PIECE, tokenizer.kind)
        val encoded = tokenizer.encode("5G Soket koptu")
        // [CLS]=2, "5"=4, "##g"=5, "soket"=6, "koptu"=7, [SEP]=3
        assertArrayEquals(longArrayOf(2L, 4L, 5L, 6L, 7L, 3L), encoded.inputIds)
        assertArrayEquals(longArrayOf(1L, 1L, 1L, 1L, 1L, 1L), encoded.attentionMask)
        assertEquals(encoded.inputIds.size, encoded.tokenTypeIds.size)
        assertTrue(encoded.tokenTypeIds.all { it == 0L })
    }

    @Test
    fun unigramTokenizerJsonEncodesMetaspaceWithViterbi() {
        val unigramJson = """
            {
              "added_tokens": [
                {"id": 0, "content": "<s>", "special": true},
                {"id": 1, "content": "<pad>", "special": true},
                {"id": 2, "content": "</s>", "special": true},
                {"id": 3, "content": "<unk>", "special": true}
              ],
              "model": {
                "type": "Unigram",
                "unk_id": 3,
                "vocab": [
                  ["<s>", 0.0],
                  ["<pad>", 0.0],
                  ["</s>", 0.0],
                  ["<unk>", -10.0],
                  ["▁", -5.0],
                  ["▁merhaba", -1.2],
                  ["▁dünya", -1.5],
                  ["mer", -3.0],
                  ["haba", -3.0]
                ]
              }
            }
        """.trimIndent()

        val tokenizer = OnnxTokenizer.fromTokenizerJson(ByteArrayInputStream(unigramJson.toByteArray()))
        assertEquals(OnnxTokenizer.Kind.UNIGRAM, tokenizer.kind)

        val encoded = tokenizer.encode("merhaba dünya")
        // <s>=0, "▁merhaba"=5, "▁dünya"=6, </s>=2
        assertArrayEquals(longArrayOf(0L, 5L, 6L, 2L), encoded.inputIds)
        assertArrayEquals(longArrayOf(1L, 1L, 1L, 1L), encoded.attentionMask)
    }

    @Test
    fun bpeTokenizerJsonSupportsArrayAndStringMerges() {
        // EmbeddingGemma 2 / modern HuggingFace BPE uses [["a","b"], ...] array merges
        val bpeArrayJson = """
            {
              "added_tokens": [
                {"id": 0, "content": "<pad>", "special": true},
                {"id": 1, "content": "<eos>", "special": true},
                {"id": 2, "content": "<bos>", "special": true},
                {"id": 3, "content": "<unk>", "special": true}
              ],
              "model": {
                "type": "BPE",
                "vocab": {
                  "<pad>": 0,
                  "<eos>": 1,
                  "<bos>": 2,
                  "<unk>": 3,
                  "▁": 4,
                  "p": 5,
                  "i": 6,
                  "n": 7,
                  "g": 8,
                  "pi": 9,
                  "ng": 10,
                  "ping": 11,
                  "▁ping": 12
                },
                "merges": [
                  ["p", "i"],
                  ["n", "g"],
                  ["pi", "ng"],
                  ["▁", "ping"]
                ]
              }
            }
        """.trimIndent()

        val arrayTok = OnnxTokenizer.fromTokenizerJson(ByteArrayInputStream(bpeArrayJson.toByteArray()))
        assertEquals(OnnxTokenizer.Kind.BPE, arrayTok.kind)
        val arrayEncoded = arrayTok.encode("ping")
        assertTrue(arrayEncoded.inputIds.isNotEmpty())
        assertTrue(arrayEncoded.inputIds.contains(12L) || arrayEncoded.inputIds.contains(11L))

        // Legacy string merges ("a b")
        val bpeStringJson = """
            {
              "added_tokens": [
                {"id": 0, "content": "<bos>", "special": true},
                {"id": 1, "content": "<eos>", "special": true}
              ],
              "model": {
                "type": "BPE",
                "vocab": {
                  "<bos>": 0,
                  "<eos>": 1,
                  "▁": 2,
                  "o": 3,
                  "k": 4,
                  "ok": 5,
                  "▁ok": 6
                },
                "merges": ["o k", "▁ ok"]
              }
            }
        """.trimIndent()

        val strTok = OnnxTokenizer.fromTokenizerJson(ByteArrayInputStream(bpeStringJson.toByteArray()))
        assertEquals(OnnxTokenizer.Kind.BPE, strTok.kind)
        val strEncoded = strTok.encode("ok")
        assertTrue(strEncoded.inputIds.contains(6L) || strEncoded.inputIds.contains(5L))
    }

    // -------------------------------------------------------------------------
    // 2. meanPool, L2 normalization & Matryoshka 256-dim slicing
    // -------------------------------------------------------------------------

    @Test
    fun meanPoolRespectsAttentionMaskAndNormalizesTo256Dims() {
        // seqLen=3, hidden=4; token 2 has attentionMask=0 and must be ignored
        val flat = floatArrayOf(
            1f, 3f, 5f, 7f,       // active
            3f, 5f, 7f, 9f,       // active
            999f, 999f, 999f, 999f, // padded -> ignored
        )
        val pooled = OnnxEmbeddingEngine.meanPool(
            flatHidden = flat,
            seqLen = 3,
            hiddenDim = 4,
            attentionMask = longArrayOf(1L, 1L, 0L),
        )
        assertArrayEquals(floatArrayOf(2f, 4f, 6f, 8f), pooled, 1e-5f)

        val large = FloatArray(768) { idx -> (idx + 1).toFloat() }
        val sliced = OnnxEmbeddingEngine.normalizeL2(large, targetDim = 256)
        assertEquals(256, sliced.size)
        var normSq = 0.0
        for (v in sliced) normSq += v * v
        assertTrue("Unit L2 norm expected, got ${sqrt(normSq)}", abs(sqrt(normSq) - 1.0) < 1e-4)

        val zeroed = OnnxEmbeddingEngine.normalizeL2(floatArrayOf(0f, Float.NaN, 0f), targetDim = 4)
        assertEquals(4, zeroed.size)
        assertTrue(zeroed.all { it == 0f })
    }

    // -------------------------------------------------------------------------
    // 3. Backend fallback: NNAPI -> CPU -> BM25 + worker thread + safe close
    // -------------------------------------------------------------------------

    @Test
    fun engineFallsBackFromNnapiToCpuReusesSessionAndComputesCosine() = runBlocking {
        val tempDir = Files.createTempDirectory("onnx-engine-fallback").toFile()
        try {
            val modelFile = File(tempDir, "all-MiniLM-L6-v2-int8.onnx").apply {
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            File(tempDir, "vocab.txt").writeText(
                "[PAD]\n[UNK]\n[CLS]\n[SEP]\n5\n##g\nsoket\nkoptu\nhttp\n.\nkt\npinginterval\n",
            )

            val openedAccelerators = mutableListOf<OnnxEmbeddingEngine.ActiveAccelerator>()
            val closedCount = AtomicInteger(0)
            val inferenceThreads = mutableSetOf<String>()
            val callerThread = Thread.currentThread().name

            val fakeFactory = object : OnnxEmbeddingEngine.BackendFactory {
                override fun availableHardwareAccelerators(context: Context?) = setOf(
                    OnnxEmbeddingEngine.ActiveAccelerator.NNAPI,
                    OnnxEmbeddingEngine.ActiveAccelerator.CPU,
                )

                override fun openSession(
                    modelFile: File,
                    accelerator: OnnxEmbeddingEngine.ActiveAccelerator,
                    context: Context?,
                ): OnnxEmbeddingEngine.ModelSession {
                    openedAccelerators += accelerator
                    inferenceThreads += Thread.currentThread().name
                    if (accelerator == OnnxEmbeddingEngine.ActiveAccelerator.NNAPI) {
                        throw IllegalStateException("NNAPI operator unsupported on emulator")
                    }
                    return object : OnnxEmbeddingEngine.ModelSession {
                        override val accelerator = accelerator
                        override fun embedText(
                            encoded: OnnxTokenizer.EncodedSequence,
                            targetDim: Int,
                            matryoshka: Boolean,
                        ): FloatArray {
                            inferenceThreads += Thread.currentThread().name
                            // Semantic-aligned deterministic vectors for the two benchmark strings
                            val raw = FloatArray(targetDim) { d ->
                                when (d) {
                                    0 -> 0.90f
                                    1 -> if (encoded.inputIds.contains(6L)) 0.42f else 0.35f // soket vs pingInterval
                                    else -> 0.01f
                                }
                            }
                            return OnnxEmbeddingEngine.normalizeL2(raw, targetDim)
                        }

                        override fun close() {
                            closedCount.incrementAndGet()
                        }
                    }
                }
            }

            val engine = OnnxEmbeddingEngine(backendFactory = fakeFactory)
            val bench = engine.benchmark(modelFile)

            assertEquals(
                listOf(
                    OnnxEmbeddingEngine.ActiveAccelerator.NNAPI,
                    OnnxEmbeddingEngine.ActiveAccelerator.CPU,
                ),
                openedAccelerators,
            )
            assertEquals(OnnxEmbeddingEngine.ActiveAccelerator.CPU, bench.activeAccelerator)
            assertNotNull(bench.textLatencyMs)
            assertNotNull(bench.cosineSimilarity)
            assertTrue("Expected positive cosine score, got ${bench.cosineSimilarity}", bench.cosineSimilarity!! > 0.9)
            assertTrue(bench.errorDiagnostics.contains("NNAPI"))
            assertFalse("Inference must not run on caller thread", inferenceThreads.contains(callerThread))

            // Second call reuses already opened CPU session
            val pair = engine.embedText(modelFile, "5G soket koptu")
            assertNotNull(pair)
            assertEquals(OnnxEmbeddingEngine.ActiveAccelerator.CPU, pair!!.second)
            assertEquals(1, openedAccelerators.count { it == OnnxEmbeddingEngine.ActiveAccelerator.CPU })

            // Idempotent close (closeAsync awaits inferenceDispatcher under Robolectric main thread)
            engine.closeAsync()
            engine.close()
            assertEquals(1, closedCount.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun jvmFallbackToBm25WhenNativeRuntimeUnavailableDoesNotCrash() = runBlocking {
        val tempDir = Files.createTempDirectory("onnx-jvm-fallback").toFile()
        try {
            val modelFile = File(tempDir, "model.onnx").apply { writeBytes(byteArrayOf(0x08, 0x01)) }
            File(tempDir, "vocab.txt").writeText("[PAD]\n[UNK]\n[CLS]\n[SEP]\ntest\n")

            val manager = OnDeviceEmbeddingManager(
                modelsDir = tempDir,
                runtime = OnnxEmbeddingEngine(),
            )
            val result = manager.runLiveBenchmark()
            assertEquals(OnnxEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25, result.activeAccelerator)
            assertNull(result.textLatencyMs)

            // Uncaught native library errors must fall back cleanly to null/BM25 without crashing
            val emb = manager.embedText("5G soket koptu reconnect")
            assertNull(emb)
            assertEquals(OnDeviceEmbeddingManager.Accelerator.NONE, manager.state.value.activeAccelerator)
            assertTrue(
                manager.state.value.lastErrorDiagnostics.isNotBlank() ||
                    result.errorDiagnostics.isNotBlank(),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 4. OnDeviceEmbeddingManager: Presets, URL migration, Bundle download & File Picker
    // -------------------------------------------------------------------------

    @Test
    fun resolvesPresetsAndMigratesLegacyLitertUrls() {
        assertEquals(3, OnDeviceEmbeddingManager.ModelPreset.entries.size)
        assertEquals(
            OnDeviceEmbeddingManager.DEFAULT_MINILM_URL,
            OnDeviceEmbeddingManager.resolveModelUrl(
                "https://huggingface.co/litert-community/embeddinggemma-2-text-vision-440m-litert-lm/resolve/main/embeddinggemma-2-text-vision-440m_MediaTek_MT6993.litertlm",
            ),
        )
        assertEquals(
            OnDeviceEmbeddingManager.DEFAULT_MINILM_URL,
            OnDeviceEmbeddingManager.resolveModelUrl("   "),
        )
        assertEquals(
            OnDeviceEmbeddingManager.ModelPreset.EMBEDDING_GEMMA_2,
            OnDeviceEmbeddingManager.presetForUrl(OnDeviceEmbeddingManager.DEFAULT_GEMMA2_ONNX_URL),
        )
    }

    @Test
    fun downloadsOnnxAndTokenizerBundleFromMockServerAndImportsLocalFiles() = runBlocking {
        val tempDir = Files.createTempDirectory("onnx-mgr-bundle").toFile()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when {
                    request.path.orEmpty().endsWith("/onnx/model_quantized.onnx") ->
                        MockResponse().setResponseCode(200).setBody("ONNX-MODEL-BYTES")
                    request.path.orEmpty().endsWith("/vocab.txt") ->
                        MockResponse().setResponseCode(200).setBody("[PAD]\n[UNK]\n[CLS]\n[SEP]\n5g\nsoket\n")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/repo/resolve/main").toString()
            val modelUrl = "$baseUrl/onnx/model_quantized.onnx"

            val manager = OnDeviceEmbeddingManager(
                modelsDir = tempDir,
                httpClient = OkHttpClient(),
                runtime = OnnxEmbeddingEngine(),
            )
            val state = manager.downloadUnifiedNow(modelUrl)
            assertEquals(OnDeviceEmbeddingManager.DownloadStatus.READY, state.status)
            assertTrue(File(tempDir, "model_quantized.onnx").isFile)
            assertTrue(File(tempDir, "vocab.txt").isFile)
            assertTrue(state.tokenizerReady)

            // Reject unsupported .litertlm/.gguf extensions on file picker import
            val rejected = manager.importLocalModel(
                ByteArrayInputStream("bad".toByteArray()),
                "old_model.litertlm",
            )
            assertFalse(rejected)
            assertEquals(OnDeviceEmbeddingManager.DownloadStatus.ERROR, manager.state.value.unifiedModel.status)

            // Reject 0-byte .onnx files
            val emptyRejected = manager.importLocalModel(
                ByteArrayInputStream(ByteArray(0)),
                "empty.onnx",
            )
            assertFalse(emptyRejected)

            // Accept valid custom .onnx + tokenizer.json
            val importedModel = manager.importLocalModel(
                ByteArrayInputStream("NEW-ONNX".toByteArray()),
                "custom-embed.onnx",
            )
            val importedTok = manager.importLocalModel(
                ByteArrayInputStream("""{"model":{"type":"BPE","vocab":{},"merges":[]}}""".toByteArray()),
                "tokenizer.json",
            )
            assertTrue(importedModel)
            assertTrue(importedTok)
            assertTrue(File(tempDir, "custom-embed.onnx").isFile)
            assertTrue(File(tempDir, "tokenizer.json").isFile)
            assertFalse(File(tempDir, "model_quantized.onnx").exists())
            assertFalse(File(tempDir, "vocab.txt").exists())
        } finally {
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }
}
