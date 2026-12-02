package com.suarez.coder.memory

import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.TensorInfo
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
import java.nio.FloatBuffer
import java.nio.LongBuffer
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

    // -------------------------------------------------------------------------
    // 5. EmbeddingGemma 2 Multimodal [0, 512] Inputs, sentence_embedding & Prefixes
    // -------------------------------------------------------------------------

    @Test
    fun resolvesMultimodalEmptyFloatTensorsWith0x512ShapeAndClosesViaUse() {
        val gemma2Descriptors = listOf(
            OnnxEmbeddingEngine.InputDescriptor("input_ids", OnnxJavaType.INT64, longArrayOf(-1L, -1L)),
            OnnxEmbeddingEngine.InputDescriptor("attention_mask", OnnxJavaType.INT64, longArrayOf(-1L, -1L)),
            OnnxEmbeddingEngine.InputDescriptor("image_features", OnnxJavaType.FLOAT, longArrayOf(-1L, 512L)),
            OnnxEmbeddingEngine.InputDescriptor("video_features", OnnxJavaType.FLOAT, longArrayOf(-1L, 512L)),
            OnnxEmbeddingEngine.InputDescriptor("audio_features", OnnxJavaType.FLOAT, longArrayOf(-1L, 512L)),
        )

        val specs = OnnxEmbeddingEngine.resolveEmptyMultimodalInputs(gemma2Descriptors)
        assertEquals(3, specs.size)
        assertEquals(
            listOf("image_features", "video_features", "audio_features"),
            specs.map { it.name },
        )

        val nodeInfoMap = LinkedHashMap<String, NodeInfo>()
        nodeInfoMap["input_ids"] = NodeInfo(
            "input_ids",
            TensorInfo.constructFromBuffer(LongBuffer.allocate(2), longArrayOf(1L, 2L), OnnxJavaType.INT64),
        )
        nodeInfoMap["attention_mask"] = NodeInfo(
            "attention_mask",
            TensorInfo.constructFromBuffer(LongBuffer.allocate(2), longArrayOf(1L, 2L), OnnxJavaType.INT64),
        )

        for (spec in specs) {
            assertArrayEquals(longArrayOf(0L, 512L), spec.shape)
            assertEquals(OnnxJavaType.FLOAT, spec.javaType)

            val emptyFloatBuffer = FloatBuffer.allocate(0)
            val tensorInfo = TensorInfo.constructFromBuffer(emptyFloatBuffer, spec.shape, OnnxJavaType.FLOAT)
            assertArrayEquals(longArrayOf(0L, 512L), tensorInfo.shape)
            assertEquals(OnnxJavaType.FLOAT, tensorInfo.type)
            assertEquals(0L, tensorInfo.numElements)
            nodeInfoMap[spec.name] = NodeInfo(spec.name, tensorInfo)
        }

        val resolvedFromNodeInfo = OnnxEmbeddingEngine.resolveEmptyMultimodalInputs(nodeInfoMap)
        assertEquals(specs, resolvedFromNodeInfo)

        // Dynamic [-1, -1] falls back to 512, custom [-1, 768] preserves 768, FLOAT16 preserved
        val dynamicAndCustom = OnnxEmbeddingEngine.resolveEmptyMultimodalInputs(
            listOf(
                OnnxEmbeddingEngine.InputDescriptor("image_features", OnnxJavaType.FLOAT, longArrayOf(-1L, -1L)),
                OnnxEmbeddingEngine.InputDescriptor("audio_features", OnnxJavaType.FLOAT16, longArrayOf(-1L, 768L)),
                OnnxEmbeddingEngine.InputDescriptor("token_type_ids", OnnxJavaType.INT64, longArrayOf(-1L, -1L)),
            ),
        )
        assertEquals(2, dynamicAndCustom.size)
        assertArrayEquals(longArrayOf(0L, 512L), dynamicAndCustom[0].shape)
        assertEquals(OnnxJavaType.FLOAT, dynamicAndCustom[0].javaType)
        assertArrayEquals(longArrayOf(0L, 768L), dynamicAndCustom[1].shape)
        assertEquals(OnnxJavaType.FLOAT16, dynamicAndCustom[1].javaType)

        // Text-only MiniLM / E5 models produce zero multimodal specs
        val textOnlySpecs = OnnxEmbeddingEngine.resolveEmptyMultimodalInputs(
            listOf(
                OnnxEmbeddingEngine.InputDescriptor("input_ids", OnnxJavaType.INT64, longArrayOf(-1L, -1L)),
                OnnxEmbeddingEngine.InputDescriptor("attention_mask", OnnxJavaType.INT64, longArrayOf(-1L, -1L)),
                OnnxEmbeddingEngine.InputDescriptor("token_type_ids", OnnxJavaType.INT64, longArrayOf(-1L, -1L)),
            ),
        )
        assertTrue(textOnlySpecs.isEmpty())

        // ManagedInputMap closes every tensor via use {} on both normal and error paths
        val closedCounter = AtomicInteger(0)
        OnnxEmbeddingEngine.ManagedInputMap<AutoCloseable>().use { bag ->
            repeat(5) { idx ->
                bag.put("tensor_$idx", AutoCloseable { closedCounter.incrementAndGet() })
            }
            assertEquals(5, bag.map.size)
        }
        assertEquals(5, closedCounter.get())

        val errorClosedCounter = AtomicInteger(0)
        runCatching {
            OnnxEmbeddingEngine.ManagedInputMap<AutoCloseable>().use { bag ->
                repeat(3) { idx ->
                    bag.put("err_$idx", AutoCloseable { errorClosedCounter.incrementAndGet() })
                }
                error("ORT_FAIL simulated")
            }
        }
        assertEquals(3, errorClosedCounter.get())
    }

    @Test
    fun prefersSentenceEmbeddingWithMatryoshka256RenormalizationAndFallsBackToLastHiddenState() {
        assertEquals(
            "sentence_embedding",
            OnnxEmbeddingEngine.selectPreferredOutputName(listOf("last_hidden_state", "sentence_embedding")),
        )
        assertEquals(
            "last_hidden_state",
            OnnxEmbeddingEngine.selectPreferredOutputName(listOf("last_hidden_state", "token_embeddings")),
        )

        // [1, 768] unit-normalized vector whose first 256 dims have norm < 1.0 before Matryoshka slice
        val unnorm768 = FloatArray(768) { idx -> if (idx < 256) 0.5f else 1.0f }
        val unit768 = OnnxEmbeddingEngine.normalizeL2(unnorm768, targetDim = 768)
        val rawSliceSumSq = (0 until 256).sumOf { unit768[it].toDouble() * unit768[it].toDouble() }
        assertTrue("Expected truncated slice norm < 0.5 before re-normalization", sqrt(rawSliceSumSq) < 0.5)

        val matryoshka256 = OnnxEmbeddingEngine.postProcessOutputTensor(
            outShape = longArrayOf(1L, 768L),
            rawFloats = unit768,
            attentionMask = longArrayOf(1L, 1L),
            targetDim = 256,
            matryoshka = true,
        )
        assertEquals(256, matryoshka256.size)
        val norm256 = sqrt(matryoshka256.sumOf { it.toDouble() * it.toDouble() })
        assertTrue("Expected unit L2 norm after Matryoshka truncation, got $norm256", abs(norm256 - 1.0) < 1e-4)
        val expectedVal = (1.0 / sqrt(256.0)).toFloat()
        assertEquals(expectedVal, matryoshka256[0], 1e-4f)
        assertEquals(expectedVal, matryoshka256[255], 1e-4f)

        // [2, 768] extracts only batch row 0 before slicing & normalizing
        val twoRows = FloatArray(2 * 768) { idx -> if (idx < 768) 1f else 99f }
        val row0 = OnnxEmbeddingEngine.postProcessOutputTensor(
            outShape = longArrayOf(2L, 768L),
            rawFloats = twoRows,
            attentionMask = longArrayOf(1L),
            targetDim = 256,
            matryoshka = true,
        )
        assertEquals(256, row0.size)
        assertEquals(expectedVal, row0[0], 1e-4f)

        // Fallback to last_hidden_state [1, 3, 768] ignores masked token 2 and re-normalizes 256-dim slice
        val hidden3x768 = FloatArray(3 * 768) { idx ->
            when (idx / 768) {
                0 -> 1f
                1 -> 3f
                else -> 999f
            }
        }
        val pooled256 = OnnxEmbeddingEngine.postProcessOutputTensor(
            outShape = longArrayOf(1L, 3L, 768L),
            rawFloats = hidden3x768,
            attentionMask = longArrayOf(1L, 1L, 0L),
            targetDim = 256,
            matryoshka = true,
        )
        assertEquals(256, pooled256.size)
        val pooledNorm = sqrt(pooled256.sumOf { it.toDouble() * it.toDouble() })
        assertTrue("Expected unit L2 norm for pooled 256-dim vector, got $pooledNorm", abs(pooledNorm - 1.0) < 1e-4)
        assertEquals(expectedVal, pooled256[0], 1e-4f)

        // Non-Matryoshka 384-dim model keeps 384 dims
        val miniLm384 = OnnxEmbeddingEngine.postProcessOutputTensor(
            outShape = longArrayOf(1L, 384L),
            rawFloats = FloatArray(384) { 1f },
            attentionMask = longArrayOf(1L),
            targetDim = 256,
            matryoshka = false,
        )
        assertEquals(384, miniLm384.size)
    }

    @Test
    fun appliesEmbeddingGemma2QueryAndDocumentPrefixesOnlyWhenMissing() = runBlocking {
        assertEquals(
            "task: search result | query: 5G soket koptu",
            OnnxEmbeddingEngine.applyEmbeddingGemma2Prefix(
                "5G soket koptu",
                OnnxEmbeddingEngine.EmbeddingRole.QUERY,
            ),
        )
        assertEquals(
            "title: none | text: Http.kt pingInterval",
            OnnxEmbeddingEngine.applyEmbeddingGemma2Prefix(
                "Http.kt pingInterval",
                OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT,
            ),
        )
        assertEquals(
            "task: search result | query: mevcut",
            OnnxEmbeddingEngine.applyEmbeddingGemma2Prefix(
                "task: search result | query: mevcut",
                OnnxEmbeddingEngine.EmbeddingRole.QUERY,
            ),
        )
        assertEquals(
            "title: none | text: mevcut dokuman",
            OnnxEmbeddingEngine.applyEmbeddingGemma2Prefix(
                "title: none | text: mevcut dokuman",
                OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT,
            ),
        )
        assertEquals(
            "task: code retrieval | query: fn foo()",
            OnnxEmbeddingEngine.applyEmbeddingGemma2Prefix(
                "task: code retrieval | query: fn foo()",
                OnnxEmbeddingEngine.EmbeddingRole.QUERY,
            ),
        )
        assertEquals(
            "title: Http.kt | text: pingInterval = 30s",
            OnnxEmbeddingEngine.applyEmbeddingGemma2Prefix(
                "title: Http.kt | text: pingInterval = 30s",
                OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT,
            ),
        )

        val tempDir = Files.createTempDirectory("onnx-gemma2-prefixes").toFile()
        try {
            val bpeJson = """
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
                      "task:": 4,
                      "▁search": 5,
                      "▁result": 6,
                      "▁|": 7,
                      "▁query:": 8,
                      "▁title:": 9,
                      "▁none": 10,
                      "▁text:": 11,
                      "▁ping": 12,
                      "ping": 13,
                      "task": 14,
                      "title": 15
                    },
                    "merges": []
                  }
                }
            """.trimIndent()
            File(tempDir, "tokenizer.json").writeText(bpeJson)
            val gemmaModel = File(tempDir, "model_quantized.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val tokenizer = OnnxTokenizer.loadFromDirectory(tempDir)!!

            val capturedSequences = mutableListOf<OnnxTokenizer.EncodedSequence>()
            val capturedMatryoshka = mutableListOf<Boolean>()
            val fakeFactory = object : OnnxEmbeddingEngine.BackendFactory {
                override fun availableHardwareAccelerators(context: Context?) = setOf(
                    OnnxEmbeddingEngine.ActiveAccelerator.CPU,
                )

                override fun openSession(
                    modelFile: File,
                    accelerator: OnnxEmbeddingEngine.ActiveAccelerator,
                    context: Context?,
                ): OnnxEmbeddingEngine.ModelSession {
                    return object : OnnxEmbeddingEngine.ModelSession {
                        override val accelerator = accelerator
                        override val hasMultimodalFeatureInputs = true
                        override fun embedText(
                            encoded: OnnxTokenizer.EncodedSequence,
                            targetDim: Int,
                            matryoshka: Boolean,
                        ): FloatArray {
                            capturedSequences += encoded
                            capturedMatryoshka += matryoshka
                            return OnnxEmbeddingEngine.normalizeL2(FloatArray(targetDim) { 1f }, targetDim)
                        }

                        override fun close() {}
                    }
                }
            }

            val engine = OnnxEmbeddingEngine(backendFactory = fakeFactory)
            engine.embedText(gemmaModel, "ping", role = OnnxEmbeddingEngine.EmbeddingRole.QUERY)
            engine.embedText(gemmaModel, "ping", role = OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT)
            engine.embedText(
                gemmaModel,
                "task: search result | query: ping",
                role = OnnxEmbeddingEngine.EmbeddingRole.QUERY,
            )
            engine.benchmark(gemmaModel, queryA = "ping", queryB = "ping")

            val expectedQueryIds = tokenizer.encode("task: search result | query: ping").inputIds
            val expectedDocIds = tokenizer.encode("title: none | text: ping").inputIds
            assertEquals(5, capturedSequences.size)
            assertArrayEquals(expectedQueryIds, capturedSequences[0].inputIds)
            assertArrayEquals(expectedDocIds, capturedSequences[1].inputIds)
            assertArrayEquals(expectedQueryIds, capturedSequences[2].inputIds)
            assertArrayEquals(expectedQueryIds, capturedSequences[3].inputIds)
            assertArrayEquals(expectedDocIds, capturedSequences[4].inputIds)
            assertTrue(capturedMatryoshka.all { it })
            engine.closeAsync()

            // MiniLM (WordPiece, non-multimodal) must NOT get EmbeddingGemma 2 prefixes
            val miniLmDir = Files.createTempDirectory("onnx-minilm-noprefix").toFile()
            try {
                File(miniLmDir, "vocab.txt").writeText("[PAD]\n[UNK]\n[CLS]\n[SEP]\nping\n")
                val miniLmFile = File(miniLmDir, "all-MiniLM-L6-v2-int8.onnx").apply { writeBytes(byteArrayOf(1, 2)) }
                val miniLmTok = OnnxTokenizer.loadFromDirectory(miniLmDir)!!
                val miniLmCaptured = mutableListOf<OnnxTokenizer.EncodedSequence>()
                val miniLmEngine = OnnxEmbeddingEngine(
                    backendFactory = object : OnnxEmbeddingEngine.BackendFactory {
                        override fun availableHardwareAccelerators(context: Context?) =
                            setOf(OnnxEmbeddingEngine.ActiveAccelerator.CPU)

                        override fun openSession(
                            modelFile: File,
                            accelerator: OnnxEmbeddingEngine.ActiveAccelerator,
                            context: Context?,
                        ): OnnxEmbeddingEngine.ModelSession = object : OnnxEmbeddingEngine.ModelSession {
                            override val accelerator = accelerator
                            override fun embedText(
                                encoded: OnnxTokenizer.EncodedSequence,
                                targetDim: Int,
                                matryoshka: Boolean,
                            ): FloatArray {
                                miniLmCaptured += encoded
                                return OnnxEmbeddingEngine.normalizeL2(FloatArray(384) { 1f }, 384)
                            }

                            override fun close() {}
                        }
                    },
                )
                miniLmEngine.embedText(miniLmFile, "ping", role = OnnxEmbeddingEngine.EmbeddingRole.QUERY)
                assertArrayEquals(miniLmTok.encode("ping").inputIds, miniLmCaptured.single().inputIds)
                miniLmEngine.closeAsync()
            } finally {
                miniLmDir.deleteRecursively()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
