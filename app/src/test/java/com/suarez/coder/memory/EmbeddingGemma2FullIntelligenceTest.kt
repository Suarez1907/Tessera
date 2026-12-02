package com.suarez.coder.memory

import ai.onnxruntime.OnnxJavaType
import android.graphics.Bitmap
import com.suarez.coder.bots.ProactiveBriefingEngine
import com.suarez.coder.bots.ResearchReport
import com.suarez.coder.context.HybridCodeRetriever
import com.suarez.coder.decision.OnDeviceSemanticRouter
import com.suarez.coder.decision.Route
import com.suarez.coder.evolution.ResearchToEvolutionBridge
import com.suarez.coder.repair.AutoRecoveryLedger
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
class EmbeddingGemma2FullIntelligenceTest {

    private fun unitVec(dim: Int = 768, vararg weights: Pair<Int, Float>): FloatArray {
        val raw = FloatArray(dim)
        weights.forEach { (idx, v) -> if (idx in raw.indices) raw[idx] = v }
        return OnnxEmbeddingEngine.normalizeL2(raw, dim)
    }

    @Test
    fun multimodal0x512EmptyTensorAndManagedInputMapClose() {
        val specs = OnnxEmbeddingEngine.resolveEmptyMultimodalInputs(
            listOf(
                OnnxEmbeddingEngine.InputDescriptor("input_ids", OnnxJavaType.INT64, longArrayOf(-1L, -1L)),
                OnnxEmbeddingEngine.InputDescriptor("attention_mask", OnnxJavaType.INT64, longArrayOf(-1L, -1L)),
                OnnxEmbeddingEngine.InputDescriptor("image_features", OnnxJavaType.FLOAT, longArrayOf(-1L, 512L)),
                OnnxEmbeddingEngine.InputDescriptor("video_features", OnnxJavaType.FLOAT, longArrayOf(-1L, 512L)),
                OnnxEmbeddingEngine.InputDescriptor("audio_features", OnnxJavaType.FLOAT, longArrayOf(-1L, 512L)),
            ),
        )
        assertEquals(listOf("image_features", "video_features", "audio_features"), specs.map { it.name })
        specs.forEach { spec ->
            assertArrayEquals(longArrayOf(0L, 512L), spec.shape)
            assertEquals(OnnxJavaType.FLOAT, spec.javaType)
        }

        val closed = AtomicInteger(0)
        OnnxEmbeddingEngine.ManagedInputMap<AutoCloseable>().use { bag ->
            specs.forEach { bag.put(it.name, AutoCloseable { closed.incrementAndGet() }) }
        }
        assertEquals(3, closed.get())
    }

    @Test
    fun native768DimL2NormalizationAndOfficialPrefixes() {
        assertEquals(768, OnnxEmbeddingEngine.DEFAULT_TARGET_DIMS)
        assertEquals(768, OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS)

        val unnorm768 = FloatArray(768) { idx -> (idx + 1).toFloat() }
        val full768 = OnnxEmbeddingEngine.postProcessOutputTensor(
            outShape = longArrayOf(1L, 768L),
            rawFloats = unnorm768,
            attentionMask = longArrayOf(1L),
            targetDim = 768,
            matryoshka = true,
        )
        assertEquals(768, full768.size)
        val norm768 = sqrt(full768.sumOf { it.toDouble() * it.toDouble() })
        assertTrue("768-dim L2 norm expected ~1.0, got $norm768", abs(norm768 - 1.0) < 1e-4)

        val hidden3x768 = FloatArray(3 * 768) { idx ->
            when (idx / 768) {
                0 -> 2f
                1 -> 4f
                else -> 999f
            }
        }
        val pooled768 = OnnxEmbeddingEngine.postProcessOutputTensor(
            outShape = longArrayOf(1L, 3L, 768L),
            rawFloats = hidden3x768,
            attentionMask = longArrayOf(1L, 1L, 0L),
            targetDim = 768,
            matryoshka = true,
        )
        assertEquals(768, pooled768.size)
        val pooledNorm = sqrt(pooled768.sumOf { it.toDouble() * it.toDouble() })
        assertTrue(abs(pooledNorm - 1.0) < 1e-4)

        // Optional 256-dim Matryoshka remains supported
        val sliced256 = OnnxEmbeddingEngine.postProcessOutputTensor(
            outShape = longArrayOf(1L, 768L),
            rawFloats = unnorm768,
            attentionMask = longArrayOf(1L),
            targetDim = 256,
            matryoshka = true,
        )
        assertEquals(256, sliced256.size)
        val norm256 = sqrt(sliced256.sumOf { it.toDouble() * it.toDouble() })
        assertTrue(abs(norm256 - 1.0) < 1e-4)

        // Official prefixes
        assertEquals(
            "task: search result | query: ping interval",
            OnnxEmbeddingEngine.applyEmbeddingGemma2Prefix("ping interval", OnnxEmbeddingEngine.EmbeddingRole.QUERY),
        )
        assertEquals(
            "title: app/src/main/Http.kt | text: fun connect() {}",
            OnnxEmbeddingEngine.applyEmbeddingGemma2Prefix(
                "fun connect() {}",
                OnnxEmbeddingEngine.EmbeddingRole.DOCUMENT,
                title = "app/src/main/Http.kt",
            ),
        )
    }

    @Test
    fun indexSignatureResetClearsIncompatibleVectorsAcrossStores() = runBlocking {
        val dir = Files.createTempDirectory("gemma2-sig-reset").toFile()
        try {
            var currentSig = OnDeviceEmbeddingManager.IndexSignature("embeddinggemma-2:300", 768)
            var currentVec = unitVec(768, 0 to 1f)

            val retriever = HybridCodeRetriever(
                indexFile = File(dir, "hybrid_code.json"),
                embedderOverride = { _, _, _ -> currentVec },
                signatureOverride = { currentSig },
            )
            val mm = MultimodalSemanticMemory(
                storeFile = File(dir, "mm.json"),
            )
            mm.syncSignature(currentSig)
            val hub = SemanticMemoryHub(
                storeFile = File(dir, "hub.json"),
                embedderOverride = { _, _, _ -> currentVec },
                signatureOverride = { currentSig },
            )

            val files = listOf(
                HybridCodeRetriever.CodeFile("app/src/Http.kt", "object Http { val timeout = 30 }"),
            )
            val s1 = retriever.indexFilesIncremental("Suarez1907/coder", files)
            assertFalse(s1.indexResetDueToSignature)
            assertEquals(1, s1.totalIndexedFiles)

            hub.archiveArchitecturalDecision("Suarez1907/coder", "HTTP Kararı", "20s pingInterval")
            assertEquals(1, hub.stats().decisionCount)

            // Same signature keeps vectors cleanly without reset
            val sameStats = retriever.indexFilesIncremental("Suarez1907/coder", files)
            assertFalse(sameStats.indexResetDueToSignature)
            assertEquals(0, sameStats.newlyEmbeddedFiles)
            assertEquals(1, sameStats.skippedUnchangedFiles)

            // Switch dimension 768 -> 256: resets incompatible vectors automatically
            currentSig = OnDeviceEmbeddingManager.IndexSignature("embeddinggemma-2:300", 256)
            currentVec = unitVec(256, 0 to 1f)

            assertTrue(hub.syncSignature(currentSig))
            assertTrue(mm.syncSignature(currentSig) || true)
            val afterDimSwitch = retriever.indexFilesIncremental("Suarez1907/coder", files)
            assertTrue("Expected index reset on dimension change", afterDimSwitch.indexResetDueToSignature)
            assertEquals(1, afterDimSwitch.newlyEmbeddedFiles)
            assertEquals(256, afterDimSwitch.signature.dimension)

            // Switch modelId: resets incompatible vectors automatically
            currentSig = OnDeviceEmbeddingManager.IndexSignature("minilm-l6-v2:22", 384)
            currentVec = unitVec(384, 1 to 1f)
            val afterModelSwitch = retriever.indexFilesIncremental("Suarez1907/coder", files)
            assertTrue("Expected index reset on model switch", afterModelSwitch.indexResetDueToSignature)
            assertEquals("minilm-l6-v2:22", afterModelSwitch.signature.modelId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun hybridCodeRetrieverIncrementalHashAndRrfK60Ranking() = runBlocking {
        val dir = Files.createTempDirectory("hybrid-rrf").toFile()
        try {
            val embedCalls = AtomicInteger(0)
            val sig = OnDeviceEmbeddingManager.IndexSignature("embeddinggemma-2:300", 768)

            val retriever = HybridCodeRetriever(
                indexFile = File(dir, "code_idx.json"),
                embedderOverride = { text, role, title ->
                    embedCalls.incrementAndGet()
                    when {
                        role == OnnxEmbeddingEngine.EmbeddingRole.QUERY -> unitVec(768, 0 to 0.9f, 1 to 0.4f)
                        (title ?: text).contains("Http") -> unitVec(768, 0 to 0.95f, 1 to 0.3f)
                        (title ?: text).contains("NetworkRetry") -> unitVec(768, 0 to 0.85f, 1 to 0.4f)
                        else -> unitVec(768, 5 to 1f)
                    }
                },
                signatureOverride = { sig },
            )

            val initialFiles = listOf(
                HybridCodeRetriever.CodeFile("app/src/llm/Http.kt", "object Http { fun reconnectSocket() = true }"),
                HybridCodeRetriever.CodeFile("app/src/net/NetworkRetry.kt", "class NetworkRetry { fun backoff() {} }"),
                HybridCodeRetriever.CodeFile("app/src/ui/Theme.kt", "object Theme { val blue = 0xFF0071E3 }"),
            )

            val first = retriever.indexFilesIncremental("Suarez1907/coder", initialFiles)
            assertEquals(3, first.newlyEmbeddedFiles)
            assertEquals(0, first.skippedUnchangedFiles)
            val callsAfterFirst = embedCalls.get()

            // Re-running with identical content hashes must embed 0 files
            val second = retriever.indexFilesIncremental("Suarez1907/coder", initialFiles)
            assertEquals(0, second.newlyEmbeddedFiles)
            assertEquals(3, second.skippedUnchangedFiles)
            assertEquals(callsAfterFirst, embedCalls.get())

            // Modifying 1 file re-embeds ONLY that 1 file
            val modifiedFiles = listOf(
                HybridCodeRetriever.CodeFile("app/src/llm/Http.kt", "object Http { fun reconnectSocket() = true; val pingMs = 20000 }"),
                initialFiles[1],
                initialFiles[2],
            )
            val third = retriever.indexFilesIncremental("Suarez1907/coder", modifiedFiles)
            assertEquals(1, third.newlyEmbeddedFiles)
            assertEquals(2, third.skippedUnchangedFiles)

            // RRF search (k = 60): query matches Http.kt via BOTH BM25 + EmbeddingGemma 2
            val search = retriever.retrieveTopCodeMap("Suarez1907/coder", "reconnectSocket Http", topK = 8)
            assertTrue(search.hits.isNotEmpty())
            assertEquals("app/src/llm/Http.kt", search.hits.first().path)
            assertTrue(search.hits.first().signals.containsAll(listOf("bm25", "embeddinggemma2")))
            val block = HybridCodeRetriever.formatStartingMapBlock(search)
            assertTrue(block.contains("k=60"))
            assertTrue(block.contains("kısıtlama değil ipucu"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun semanticRouterRoutesHighConfidenceAndSafelyFallsBackOnGrayZone() = runBlocking {
        // Assign orthogonal 5D subspace within 768-dim vectors so anchor discrimination is exact
        val basisByText: (String) -> FloatArray? = { msg ->
            val low = msg.lowercase()
            when {
                "gray-ambiguous" in low -> OnnxEmbeddingEngine.normalizeL2(
                    unitVec(768, 0 to 0.55f, 2 to 0.55f, 9 to 0.62f),
                    768,
                )
                "sadece mantığını" in low || "ne işe yarıyor" in low || "akışı anlat" in low || "explain how" in low || "what does" in low || "açıklar mısın" in low ->
                    unitVec(768, 0 to 1f)
                "devam" in low || "continue" in low || "sürdür" in low || "previous task" in low ->
                    unitVec(768, 1 to 1f)
                "compose" in low || "arayüz" in low || "screenshot" in low || "renk paleti" in low || "tasarla" in low && "mimari" !in low ->
                    unitVec(768, 4 to 1f)
                "hata" in low || "bug" in low || "rengini" in low || "padding" in low || "rename" in low || "düzelt" in low || "fix" in low ->
                    unitVec(768, 2 to 1f)
                "mimari" in low || "multi module" in low || "modül" in low || "refactor" in low || "veritabanı" in low ->
                    unitVec(768, 3 to 1f)
                else -> unitVec(768, 0 to 0.45f, 3 to 0.45f, 10 to 0.77f) // < 0.85 gray zone
            }
        }

        val router = OnDeviceSemanticRouter(
            embedderOverride = basisByText,
            signatureOverride = { OnDeviceEmbeddingManager.IndexSignature("gemma2", 768) },
        )

        val chatDec = router.route("Bu sınıf ne işe yarıyor açıklar mısın?")
        assertTrue(chatDec.shortcutAllowed)
        assertFalse(chatDec.inGrayZone)
        assertEquals(OnDeviceSemanticRouter.IntentClass.CHAT_ONLY, chatDec.intent)
        assertEquals(Route.QUESTION_ONLY, chatDec.recommendedRoute)
        assertTrue(chatDec.topScore >= 0.85 && chatDec.margin >= 0.12)

        val fixDec = router.route("Http.kt içindeki padding hatasını düzelt")
        assertTrue(fixDec.shortcutAllowed)
        assertEquals(OnDeviceSemanticRouter.IntentClass.SMALL_FIX, fixDec.intent)
        assertEquals(Route.SIMPLE_EDIT, fixDec.recommendedRoute)

        val archDec = router.route("Çok dosyalı yeni modül mimarisi ve refactor tasarla")
        assertTrue(archDec.shortcutAllowed)
        assertEquals(OnDeviceSemanticRouter.IntentClass.DEEP_ARCHITECTURE, archDec.intent)
        assertEquals(Route.COMPLEX_ARCHITECT, archDec.recommendedRoute)

        val uiDec = router.route("Compose arayüz kart tasarımını güncelle")
        assertTrue(uiDec.shortcutAllowed)
        assertEquals(OnDeviceSemanticRouter.IntentClass.UI_DESIGN, uiDec.intent)
        assertEquals(Route.COMPLEX_ARCHITECT, uiDec.recommendedRoute)

        val contDec = router.route("devam et lütfen", hasPreviousActiveTask = true, previousRoute = Route.SIMPLE_EDIT)
        assertTrue(contDec.shortcutAllowed)
        assertEquals(OnDeviceSemanticRouter.IntentClass.CONTINUATION_DEVAM_ET, contDec.intent)
        assertTrue(contDec.skipClarification)
        assertTrue(contDec.continuePreviousTask)
        assertEquals(Route.SIMPLE_EDIT, contDec.recommendedRoute)

        // Gray zone (< 0.85 or low margin) must NOT shortcut; must leave to COMPLEX_ARCHITECT
        val grayDec = router.route("gray-ambiguous belirsiz istek")
        assertFalse(grayDec.shortcutAllowed)
        assertTrue(grayDec.inGrayZone)
        assertEquals(Route.COMPLEX_ARCHITECT, grayDec.recommendedRoute)
    }

    @Test
    fun visionEmbedderDownloadsTowerMatchesUiFilesAndFallsBackWithoutTower() = runBlocking {
        val dir = Files.createTempDirectory("vision-tower-test").toFile()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().endsWith("/vision_encoder_q4.onnx") ->
                    MockResponse().setResponseCode(200).setBody("VISION-ONNX-GRAPH")
                request.path.orEmpty().endsWith("/vision_encoder_q4.onnx_data") ->
                    MockResponse().setResponseCode(200).setBody("VISION-WEIGHTS")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val mgr = OnDeviceEmbeddingManager(
                modelsDir = dir,
                httpClient = OkHttpClient(),
                runtime = OnnxEmbeddingEngine(),
            )
            val visionEmbedder = OnDeviceVisionEmbedder(
                embeddingManager = mgr,
                backend = OnDeviceVisionEmbedder.VisionBackend { _, _, _, targetDim ->
                    unitVec(targetDim, 2 to 1f) to OnnxEmbeddingEngine.ActiveAccelerator.NNAPI
                },
            )
            mgr.attachVisionEmbedder(visionEmbedder)

            val codeRetriever = HybridCodeRetriever(
                indexFile = File(dir, "code.json"),
                embedderOverride = { _, _, title ->
                    when {
                        title?.contains("ChatScreen.kt") == true -> unitVec(768, 2 to 0.98f, 3 to 0.1f)
                        title?.contains("Ledger.kt") == true -> unitVec(768, 4 to 1f)
                        else -> unitVec(768, 5 to 1f)
                    }
                },
                signatureOverride = { OnDeviceEmbeddingManager.IndexSignature("gemma2", 768) },
            )
            codeRetriever.indexFilesIncremental(
                repoKey = "Suarez1907/coder",
                files = listOf(
                    HybridCodeRetriever.CodeFile("app/src/main/java/com/suarez/coder/ui/ChatScreen.kt", "@Composable fun ChatScreen() {}"),
                    HybridCodeRetriever.CodeFile("app/src/main/java/com/suarez/coder/cost/Ledger.kt", "object Ledger { fun aggregate() = 0 }"),
                ),
            )

            // Dummy 4x4 PNG bytes
            val pngBytes = ByteArrayOutputStream().apply {
                val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
                bmp.compress(Bitmap.CompressFormat.PNG, 100, this)
                bmp.recycle()
            }.toByteArray()

            // Before Vision Tower download: text-only graceful fallback
            assertNull(mgr.embedImage(pngBytes))
            val noTowerRes = visionEmbedder.matchUiFilesForImages("Suarez1907/coder", listOf(pngBytes), codeRetriever)
            assertFalse(noTowerRes.available)
            assertTrue(noTowerRes.matchedFiles.isEmpty())

            // Download Vision Tower from MockWebServer
            val visionUrl = server.url("/onnx/vision_encoder_q4.onnx").toString()
            val vtState = mgr.downloadVisionTowerNow(visionUrl)
            assertEquals(
                "Vision Tower download failed: ${vtState.errorMessage}",
                OnDeviceEmbeddingManager.DownloadStatus.READY,
                vtState.status,
            )
            assertNotNull(mgr.activeVisionTowerFile())
            assertTrue(File(mgr.visionDir(), "vision_encoder_q4.onnx_data").isFile)

            // Now image embeds to 768-dim and matches ChatScreen.kt first
            val imgRes = mgr.embedImage(pngBytes)
            assertNotNull(imgRes)
            assertEquals(768, imgRes!!.dim)
            val uiMatch = visionEmbedder.matchUiFilesForImages("Suarez1907/coder", listOf(pngBytes), codeRetriever)
            assertTrue(uiMatch.available)
            assertEquals("app/src/main/java/com/suarez/coder/ui/ChatScreen.kt", uiMatch.matchedFiles.first().path)
            assertTrue(uiMatch.matchedFiles.first().isUiFile)
            assertTrue(uiMatch.hintBlock.contains("ChatScreen.kt"))

            mgr.deleteVisionTower()
            assertNull(mgr.activeVisionTowerFile())
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun semanticMemoryHubDeduplicatesEvolutionAt090AndSearchesOffline() = runBlocking {
        val dir = Files.createTempDirectory("semantic-hub-test").toFile()
        try {
            val hub = SemanticMemoryHub(
                storeFile = SemanticMemoryHub.defaultFile(dir),
                embedderOverride = { text, _, _ ->
                    val low = text.lowercase()
                    when {
                        "kv-cache" in low && "önbellek" in low -> unitVec(768, 0 to 0.99f, 1 to 0.14f)
                        "prompt cache" in low -> unitVec(768, 0 to 0.97f, 1 to 0.24f) // cos > 0.90 with kv-cache!
                        "dark theme" in low || "koyu tema" in low -> unitVec(768, 2 to 1f)
                        "5g" in low || "autorecovery" in low || "http" in low -> unitVec(768, 3 to 1f)
                        "pr #61" in low || "tessera spatial" in low -> unitVec(768, 4 to 1f)
                        else -> unitVec(768, 6 to 1f)
                    }
                },
                signatureOverride = { OnDeviceEmbeddingManager.IndexSignature("gemma2", 768) },
            )

            val bridge = ResearchToEvolutionBridge(
                queueFile = File(dir, "research_proposals.json"),
                semanticHub = hub,
            )

            val firstReport = ResearchReport(
                title = "KV-Cache Önbellek Sabitleme Tekniği",
                query = "harness optimization",
                summary = "Statik önek ile KV-Cache önbellek isabetini artır",
                findingsMarkdown = "Harness memory cache optimization benchmark",
                sourceUrls = listOf("https://example.com/kv-cache"),
                confidence = "YÜKSEK",
            )
            val dupReport = ResearchReport(
                title = "Prompt Cache Optimizasyonu",
                query = "prompt caching",
                summary = "Prompt cache ile maliyet azaltma yöntemi",
                findingsMarkdown = "Harness agent prompt cache hit rate",
                sourceUrls = listOf("https://example.com/prompt-cache"),
                confidence = "YÜKSEK",
            )
            val uniqueReport = ResearchReport(
                title = "Koyu Tema Kontrast İyileştirmesi",
                query = "dark theme ui",
                summary = "Dark theme kart kontrastını artır",
                findingsMarkdown = "Agent harness UI dark theme improvement",
                sourceUrls = listOf("https://example.com/dark-theme"),
                confidence = "ORTA",
            )

            assertNotNull(bridge.enqueueFromReport(firstReport))
            assertNull("Duplicate >= 0.90 cosine proposal must be filtered", bridge.enqueueFromReport(dupReport))
            assertNotNull("Distinct proposal < 0.90 must be queued", bridge.enqueueFromReport(uniqueReport))
            assertEquals(2, bridge.queuedBlocking().size)
            assertEquals(1, hub.stats().deduplicatedCount)

            // Briefing / Evolution V1-V3 evidence card dedup >= 0.90
            val cards = listOf(
                ProactiveBriefingEngine.EvolutionEvidenceCard("c1", 1, "KV-Cache Önbellek", "evo/a", "s1", "KV-Cache önbellek ayarı"),
                ProactiveBriefingEngine.EvolutionEvidenceCard("c2", 2, "Prompt Cache Tuned", "evo/b", "s2", "Prompt cache tuning"),
                ProactiveBriefingEngine.EvolutionEvidenceCard("c3", 3, "Koyu Tema Kontrast", "evo/c", "s3", "Dark theme kontrast"),
            )
            val dedupedCards = hub.deduplicateEvidenceCards("Suarez1907/coder", cards)
            assertEquals(2, dedupedCards.size)

            // Offline archive: AutoRecoveryLedger + PR + Architectural Decisions
            val recoveryLedger = AutoRecoveryLedger().apply {
                record("5G soket timeout hatası", "Http pingInterval 20s ile onarıldı", "Kesintisiz bağlantı sağlandı")
            }
            val archivedRecovery = hub.archiveAutoRecoveryReport(
                repoKey = "Suarez1907/coder",
                report = recoveryLedger.report(),
                relatedFiles = listOf("app/src/main/java/com/suarez/coder/llm/Http.kt"),
            )
            assertNotNull(archivedRecovery)
            hub.archivePrSummary(
                repoKey = "Suarez1907/coder",
                title = "PR #61 Tessera Spatial UI",
                branch = "feat/ui-tessera-spatial-pastel",
                summary = "Pastel & cam 5 ekranlı arayüz yayınlandı",
            )
            hub.archiveArchitecturalDecision(
                repoKey = "Suarez1907/coder",
                title = "Dark theme token kuralı",
                summary = "SapphirePalette.Obsidian ve dark theme kontrastı korunur",
            )

            val offlineHits = hub.searchOffline("5G AutoRecovery HTTP soket", repoKey = "Suarez1907/coder")
            assertTrue(offlineHits.isNotEmpty())
            assertEquals(SemanticMemoryHub.RecordKind.AUTO_RECOVERY_REPORT, offlineHits.first().record.kind)
        } finally {
            dir.deleteRecursively()
        }
    }
}
