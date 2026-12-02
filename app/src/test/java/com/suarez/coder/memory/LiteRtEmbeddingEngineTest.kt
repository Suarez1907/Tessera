package com.suarez.coder.memory

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.evolution.MapElitesEvolutionArchive
import com.suarez.coder.mesh.SemanticDecisionCache
import com.suarez.coder.ui.EvolutionVelocitySnapshot
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiteRtEmbeddingEngineTest {

    @Test
    fun `hardware fallback sequence tries NPU then GPU then CPU then FALLBACK_BM25`() = runBlocking {
        val dir = Files.createTempDirectory("litertlm-fallback").toFile()
        val modelFile = File(dir, OnDeviceEmbeddingManager.DEFAULT_UNIFIED_FILE_NAME).apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }

        // 1. NPU başarısız, GPU başarısız -> CPU seçilmeli
        val attempts1 = mutableListOf<LiteRtEmbeddingEngine.ActiveAccelerator>()
        val factoryCpu = FakeBackendFactory(
            failingAccelerators = setOf(
                LiteRtEmbeddingEngine.ActiveAccelerator.NPU,
                LiteRtEmbeddingEngine.ActiveAccelerator.GPU,
            ),
            recordedAttempts = attempts1,
            rawOutput = FloatArray(768) { i -> (i + 1) * 0.01f },
        )
        val engineCpu = LiteRtEmbeddingEngine(backendFactory = factoryCpu)
        val cpuResult = engineCpu.embedText(modelFile, "fun fibonacci(n: Int): Int", 256)
        assertNotNull(cpuResult)
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.CPU, cpuResult!!.second)
        assertEquals("CPU", engineCpu.activeAccelerator.badgeLabel)
        assertEquals(
            listOf(
                LiteRtEmbeddingEngine.ActiveAccelerator.NPU,
                LiteRtEmbeddingEngine.ActiveAccelerator.GPU,
                LiteRtEmbeddingEngine.ActiveAccelerator.CPU,
            ),
            attempts1,
        )
        assertEquals(256, cpuResult.first.size)
        val norm = sqrt(cpuResult.first.sumOf { it.toDouble() * it.toDouble() })
        assertTrue("Expected unit L2 norm, got $norm", abs(norm - 1.0) < 1e-4)
        engineCpu.closeAsync()
        // İkinci close() çağrısı güvenli ve no-op olmalı
        engineCpu.close()
        assertEquals(1, factoryCpu.sessionsClosed.get())

        // 2. NPU başarısız -> GPU (OpenCL) seçilmeli
        val factoryGpu = FakeBackendFactory(
            failingAccelerators = setOf(LiteRtEmbeddingEngine.ActiveAccelerator.NPU),
            recordedAttempts = mutableListOf(),
        )
        val engineGpu = LiteRtEmbeddingEngine(backendFactory = factoryGpu)
        val gpuResult = engineGpu.embedText(modelFile, "OpenCL fallback test", 256)
        assertNotNull(gpuResult)
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.GPU, gpuResult!!.second)
        assertEquals("GPU • OpenCL", engineGpu.activeAccelerator.badgeLabel)
        engineGpu.closeAsync()
        engineGpu.close()
        assertEquals(1, factoryGpu.sessionsClosed.get())

        // 3. Tümü başarısız -> çökmeden null, FALLBACK_BM25 ve her motorun gerçek hatasını koru
        val factoryAllFail = FakeBackendFactory(
            failingAccelerators = setOf(
                LiteRtEmbeddingEngine.ActiveAccelerator.NPU,
                LiteRtEmbeddingEngine.ActiveAccelerator.GPU,
                LiteRtEmbeddingEngine.ActiveAccelerator.CPU,
            ),
            recordedAttempts = mutableListOf(),
        )
        val engineBm25 = LiteRtEmbeddingEngine(backendFactory = factoryAllFail)
        val failed = engineBm25.embedText(modelFile, "bm25 yedek", 256)
        assertNull(failed)
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25, engineBm25.activeAccelerator)
        assertEquals("BM25 Yedek", engineBm25.activeAccelerator.badgeLabel)
        val diag = engineBm25.lastError.orEmpty()
        assertTrue("Expected NPU diagnostic in '$diag'", diag.contains("NPU: IllegalStateException: Simulated NPU unavailable"))
        assertTrue("Expected GPU diagnostic in '$diag'", diag.contains("GPU: IllegalStateException: Simulated GPU unavailable"))
        assertTrue("Expected CPU diagnostic in '$diag'", diag.contains("CPU: IllegalStateException: Simulated CPU unavailable"))

        val mgr = OnDeviceEmbeddingManager(
            modelsDir = dir,
            runtime = engineBm25,
            availableMemoryMbProvider = { 512L },
        )
        val bench = mgr.runLiveBenchmark()
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25, bench.activeAccelerator)
        assertTrue(bench.errorDiagnostics.contains("NPU:") && bench.errorDiagnostics.contains("GPU:") && bench.errorDiagnostics.contains("CPU:"))
        assertEquals(bench.errorDiagnostics, mgr.state.value.lastErrorDiagnostics)
        mgr.close()
    }

    @Test
    fun `reuses session across runs executes off caller thread and closes once`() = runBlocking {
        val dir = Files.createTempDirectory("litertlm-reuse").toFile()
        val modelFile = File(dir, OnDeviceEmbeddingManager.DEFAULT_UNIFIED_FILE_NAME).apply {
            writeBytes(byteArrayOf(7, 8, 9))
        }
        val factory = FakeBackendFactory(
            failingAccelerators = emptySet(),
            recordedAttempts = mutableListOf(),
        )
        val engine = LiteRtEmbeddingEngine(backendFactory = factory)
        val callerThreadName = Thread.currentThread().name

        repeat(6) { idx ->
            val vec = engine.embedText(modelFile, "iteration-$idx query", 256)
            assertNotNull(vec)
            assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.NPU, vec!!.second)
            assertEquals("NPU • Dimensity 9500", vec.second.badgeLabel)
        }

        // Aynı model + hızlandırıcı için oturum yalnızca 1 kez açılıp yeniden kullanılır
        assertEquals(1, factory.sessionsOpened.get())
        assertEquals(6, factory.inferenceRuns.get())
        assertTrue(factory.executionThreadNames.isNotEmpty())
        assertTrue(
            "LiteRT-LM execution should run on background worker dispatcher, not $callerThreadName",
            factory.executionThreadNames.all { it != callerThreadName },
        )

        engine.closeAsync()
        engine.closeAsync()
        assertEquals(1, factory.sessionsClosed.get())
    }

    @Test
    fun `unified 440M model handles vision embedding and text-only 270M skips vision safely`() = runBlocking {
        val dir = Files.createTempDirectory("litertlm-vision").toFile()
        val unified440m = File(dir, OnDeviceEmbeddingManager.DEFAULT_UNIFIED_FILE_NAME).apply {
            writeBytes(byteArrayOf(11, 22, 33))
        }
        val factoryMultimodal = FakeBackendFactory(
            failingAccelerators = emptySet(),
            recordedAttempts = mutableListOf(),
            supportsVision = true,
        )
        val engine = LiteRtEmbeddingEngine(backendFactory = factoryMultimodal)

        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF2080E0.toInt())
        }
        val pngBytes = ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
            out.toByteArray()
        }
        bmp.recycle()

        val res = engine.embedImage(unified440m, pngBytes, 256)
        assertNotNull(res)
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.NPU, res!!.second)
        assertEquals(256, res.first.size)
        val norm = sqrt(res.first.sumOf { it.toDouble() * it.toDouble() })
        assertTrue("Expected unit norm for vision embedding, got $norm", abs(norm - 1.0) < 1e-4)
        engine.close()

        // Text-only 270M paketinde benchmark metni NPU'da ölçer, vision'da çökmez
        val liteText = File(dir, OnDeviceEmbeddingManager.LITE_TEXT_FILE_NAME).apply {
            writeBytes(byteArrayOf(44, 55, 66))
        }
        val factoryTextOnly = FakeBackendFactory(
            failingAccelerators = emptySet(),
            recordedAttempts = mutableListOf(),
            supportsVision = false,
        )
        val textEngine = LiteRtEmbeddingEngine(backendFactory = factoryTextOnly)
        val bench = textEngine.benchmark(liteText, liteText, pngBytes)
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.NPU, bench.activeAccelerator)
        assertNotNull(bench.textLatencyMs)
        assertNull(bench.visionLatencyMs)
        assertTrue(bench.note.contains("vision yok"))
        textEngine.close()
    }

    @Test
    fun `normalizeMatryoshka handles short oversized zero and NaN vectors safely`() {
        val zero = LiteRtEmbeddingEngine.normalizeMatryoshka(floatArrayOf(0f, Float.NaN, Float.POSITIVE_INFINITY), 256)
        assertEquals(256, zero.size)
        assertTrue(zero.all { it == 0f })

        val truncated = LiteRtEmbeddingEngine.normalizeMatryoshka(FloatArray(512) { if (it < 256) 3f else 99f }, 256)
        assertEquals(256, truncated.size)
        val norm = sqrt(truncated.sumOf { it.toDouble() * it.toDouble() })
        assertTrue(abs(norm - 1.0) < 1e-4)
    }

    @Test
    fun `default GoogleLiteRtLmBackendFactory safely falls back without native so in Robolectric`() = runBlocking {
        val dir = Files.createTempDirectory("litertlm-no-native").toFile()
        val mgr = OnDeviceEmbeddingManager(
            modelsDir = dir,
            runtime = LiteRtEmbeddingEngine(),
        )
        // Model dosyası henüz indirilmemişken çökmeden null / BM25 yedek döner
        assertNull(mgr.embedText("crash-free check without model file"))

        // Bozuk/sahte .litertlm dosyası olsa bile native .so olmayan JVM/Robolectric'te çökmez
        File(dir, OnDeviceEmbeddingManager.DEFAULT_UNIFIED_FILE_NAME).writeBytes(byteArrayOf(1, 2, 3, 4))
        mgr.refreshState()
        assertNull(mgr.embedText("crash-free check with corrupt litertlm"))

        val bench = mgr.runLiveBenchmark()
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25, bench.activeAccelerator)
        assertTrue(bench.totalLatencyMs >= 1L)

        val state = mgr.state.value
        assertEquals("BM25 Yedek", state.activeBadgeLabel)
        assertEquals(OnDeviceEmbeddingManager.DownloadStatus.READY, state.unifiedModel.status)
        assertNotNull(state.lastBenchmarkMs)
        assertFalse(state.isBenchmarking)
        assertTrue(state.totalDownloadedBytes >= 4L)

        val snapshot = EvolutionVelocitySnapshot.collect(
            paretoEvals = emptyList(),
            cacheStats = SemanticDecisionCache.CacheStats(0, 0, 0L, 0, 0L),
            consolidationStats = MemoryConsolidator.ConsolidationStats(0, 0, 0, 0),
            mapOccupancy = MapElitesEvolutionArchive.OccupancyStats(0, 12, 0.0),
            embeddingState = state,
        )
        assertEquals("BM25 Yedek", snapshot.acceleratorBadge)
        assertEquals(bench.totalLatencyMs, snapshot.lastBenchmarkMs)
        mgr.close()
    }

    @Test
    fun `unified URL resolution migrates legacy tflite links and validates presets`() {
        assertEquals(
            "https://huggingface.co/litert-community/embeddinggemma-2-text-vision-440m-litert-lm/resolve/main/embeddinggemma-2-text-vision-440m_MediaTek_MT6993.litertlm",
            OnDeviceEmbeddingManager.DEFAULT_MT6993_URL,
        )
        assertEquals(
            "https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/main/embeddinggemma-2-text-270m.litertlm",
            OnDeviceEmbeddingManager.DEFAULT_LITE_TEXT_URL,
        )
        // Eski hatalı .tflite URL'leri otomatik resmi MT6993 .litertlm linkine geçirilmeli
        assertEquals(
            OnDeviceEmbeddingManager.DEFAULT_MT6993_URL,
            OnDeviceEmbeddingManager.resolveModelUrl(
                "https://huggingface.co/litert-community/embeddinggemma-2/resolve/main/embeddinggemma-2-270m-it.tflite",
            ),
        )
        assertEquals(
            OnDeviceEmbeddingManager.DEFAULT_MT6993_URL,
            OnDeviceEmbeddingManager.resolveModelUrl("   "),
        )
        assertEquals(
            OnDeviceEmbeddingManager.DEFAULT_LITE_TEXT_URL,
            OnDeviceEmbeddingManager.resolveModelUrl(OnDeviceEmbeddingManager.DEFAULT_LITE_TEXT_URL),
        )
        assertEquals(
            "embeddinggemma-2-text-270m.litertlm",
            OnDeviceEmbeddingManager.deriveUnifiedFileName(OnDeviceEmbeddingManager.DEFAULT_LITE_TEXT_URL),
        )
    }

    @Test
    fun `unified download and local OpenDocument file import copy to models dir and replace old package`() = runBlocking {
        val dir = Files.createTempDirectory("litertlm-unified-mgr").toFile()
        val server = MockWebServer()
        server.start()
        try {
            val payload = ByteArray(4096) { (it % 127).toByte() }
            server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))

            val mgr = OnDeviceEmbeddingManager(
                modelsDir = dir,
                httpClient = OkHttpClient(),
                runtime = LiteRtEmbeddingEngine(
                    backendFactory = FakeBackendFactory(emptySet(), mutableListOf()),
                ),
                availableMemoryMbProvider = { 512L },
            )

            // 1. URL'den tek birleşik .litertlm indir
            val dlUrl = server.url("/embeddinggemma-2-text-vision-440m_MediaTek_MT6993.litertlm").toString()
            val dlState = mgr.downloadUnifiedNow(dlUrl)
            assertEquals(OnDeviceEmbeddingManager.DownloadStatus.READY, dlState.status)
            assertEquals("embeddinggemma-2-text-vision-440m_MediaTek_MT6993.litertlm", dlState.fileName)
            assertEquals(4096L, dlState.downloadedBytes)
            assertTrue(File(dir, "embeddinggemma-2-text-vision-440m_MediaTek_MT6993.litertlm").isFile)

            // 2. Telefondan dosya seçici ile yeni yerel .litertlm içe aktar -> eskisini temizler
            val localBytes = ByteArray(2048) { 42 }
            val okImport = mgr.importLocalModel(
                source = ByteArrayInputStream(localBytes),
                displayName = "custom-embeddinggemma-2.litertlm",
            )
            assertTrue(okImport)
            assertFalse(File(dir, "embeddinggemma-2-text-vision-440m_MediaTek_MT6993.litertlm").exists())
            val importedFile = File(dir, "custom-embeddinggemma-2.litertlm")
            assertTrue(importedFile.isFile)
            assertEquals(2048L, importedFile.length())
            assertEquals(OnDeviceEmbeddingManager.DownloadStatus.READY, mgr.state.value.unifiedModel.status)

            // 3. Desteklenmeyen .gguf ve 0-byte dosya reddedilir
            assertFalse(mgr.importLocalModel(ByteArrayInputStream(byteArrayOf(1, 2)), "bad-model.gguf"))
            assertEquals(OnDeviceEmbeddingManager.DownloadStatus.ERROR, mgr.state.value.unifiedModel.status)
            assertFalse(mgr.importLocalModel(ByteArrayInputStream(ByteArray(0)), "empty.litertlm"))
            assertEquals(OnDeviceEmbeddingManager.DownloadStatus.ERROR, mgr.state.value.unifiedModel.status)

            // 4. Silme işlemi .litertlm paketini temizler
            mgr.deleteUnifiedModel()
            assertFalse(importedFile.exists())
            assertEquals(OnDeviceEmbeddingManager.DownloadStatus.NOT_DOWNLOADED, mgr.state.value.unifiedModel.status)
            mgr.close()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `crash guard detects stale probe flag and clears block on version bump or reset`() {
        val dir = Files.createTempDirectory("litert-crash-guard").toFile()
        val model = File(dir, OnDeviceEmbeddingManager.DEFAULT_UNIFIED_FILE_NAME).apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }

        val guardV1 = LiteRtCrashGuard(stateDir = dir, appVersionCode = 445L)
        assertNull(guardV1.blockedReasonFor(model))

        // Başarılı probe flag'i temizler
        guardV1.beginProbe(model, "benchmark")
        assertTrue(guardV1.isProbeInProgress())
        guardV1.finishProbeSuccess()
        assertFalse(guardV1.isProbeInProgress())
        assertNull(guardV1.blockedReasonFor(model))

        // SIGABRT sonrası yarım kalan flag sonraki okumada otomatik crash kaydına dönüşür
        guardV1.beginProbe(model, "benchmark")
        assertTrue(guardV1.isProbeInProgress())
        val recoveredGuard = LiteRtCrashGuard(stateDir = dir, appVersionCode = 445L)
        val blocked = recoveredGuard.blockedReasonFor(model)
        assertNotNull(blocked)
        assertTrue(blocked!!.contains("izole süreç durdu"))
        assertFalse(recoveredGuard.isProbeInProgress())

        // APK sürümü yükselirse engel otomatik kalkar
        val guardV2 = LiteRtCrashGuard(stateDir = dir, appVersionCode = 446L)
        assertNull(guardV2.blockedReasonFor(model))

        // Manuel resetBlock() engeli kaldırır
        guardV2.recordNativeCrash(model, "test-crash")
        assertNotNull(guardV2.blockedReasonFor(model))
        guardV2.resetBlock()
        assertNull(guardV2.blockedReasonFor(model))
    }

    @Test
    fun `isolated client survives SIGABRT disconnect falls back to BM25 and prevents automatic relaunch`() = runBlocking {
        val appCtx = ApplicationProvider.getApplicationContext<Context>()
        val dir = Files.createTempDirectory("litert-isolated-sigabrt").toFile()
        val model = File(dir, OnDeviceEmbeddingManager.DEFAULT_UNIFIED_FILE_NAME).apply {
            writeBytes(byteArrayOf(9, 8, 7, 6))
        }
        val ipcCalls = AtomicInteger(0)
        val guard = LiteRtCrashGuard(stateDir = dir, appVersionCode = 1L)

        val dyingTransport = object : LiteRtIsolatedClient.IpcTransport {
            override suspend fun sendRequest(what: Int, payload: Bundle, timeoutMs: Long): Bundle {
                ipcCalls.incrementAndGet()
                throw LiteRtIsolatedClient.IsolatedProcessDiedException(
                    LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE,
                )
            }
            override fun close() {}
        }

        val client = LiteRtIsolatedClient(
            context = appCtx,
            stateDir = dir,
            crashGuard = guard,
            ipcTransport = dyingTransport,
        )
        val mgr = OnDeviceEmbeddingManager(
            modelsDir = dir,
            runtime = client,
            availableMemoryMbProvider = { 512L },
            context = appCtx,
        )

        // 1. İlk Canlı Test sırasında :litert SIGABRT ile ölür -> ana süreç çökmez, BM25 yedeğine düşer
        val bench1 = mgr.runLiveBenchmark()
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25, bench1.activeAccelerator)
        assertEquals(1, ipcCalls.get())
        assertTrue(bench1.note.contains("izole süreç durdu"))
        assertTrue(mgr.state.value.crashBlockedReason.contains("izole süreç durdu"))

        // 2. Bir sonraki otomatik embedText ve Canlı Test çağrısında :litert tekrar açılmaz!
        assertNull(mgr.embedText("should skip blocked isolated process"))
        val bench2 = mgr.runLiveBenchmark()
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25, bench2.activeAccelerator)
        assertEquals(1, ipcCalls.get())

        // 3. CrashGuard sıfırlandıktan sonra tekrar denenebilir
        mgr.resetCrashGuard()
        assertEquals("", mgr.state.value.crashBlockedReason)
        assertTrue(model.isFile)
        mgr.close()
    }

    private class FakeBackendFactory(
        private val failingAccelerators: Set<LiteRtEmbeddingEngine.ActiveAccelerator>,
        private val recordedAttempts: MutableList<LiteRtEmbeddingEngine.ActiveAccelerator>,
        private val supportsVision: Boolean = true,
        private val rawOutput: FloatArray = FloatArray(384) { i -> if (i % 2 == 0) 0.5f else -0.25f },
    ) : LiteRtEmbeddingEngine.BackendFactory {
        val sessionsOpened = AtomicInteger(0)
        val sessionsClosed = AtomicInteger(0)
        val inferenceRuns = AtomicInteger(0)
        val executionThreadNames = mutableListOf<String>()

        override fun availableHardwareAccelerators(context: Context?): Set<LiteRtEmbeddingEngine.ActiveAccelerator> {
            return setOf(
                LiteRtEmbeddingEngine.ActiveAccelerator.NPU,
                LiteRtEmbeddingEngine.ActiveAccelerator.GPU,
                LiteRtEmbeddingEngine.ActiveAccelerator.CPU,
            ) - failingAccelerators
        }

        override fun openSession(
            modelFile: File,
            accelerator: LiteRtEmbeddingEngine.ActiveAccelerator,
            context: Context?,
        ): LiteRtEmbeddingEngine.ModelSession {
            recordedAttempts += accelerator
            executionThreadNames += Thread.currentThread().name
            if (accelerator in failingAccelerators) {
                throw IllegalStateException("Simulated $accelerator unavailable")
            }
            sessionsOpened.incrementAndGet()
            return object : LiteRtEmbeddingEngine.ModelSession {
                override val accelerator = accelerator
                override val supportsVision = this@FakeBackendFactory.supportsVision
                override fun embedText(text: String, targetDim: Int): FloatArray {
                    inferenceRuns.incrementAndGet()
                    executionThreadNames += Thread.currentThread().name
                    return rawOutput
                }

                override fun embedImage(imageBytes: ByteArray, targetDim: Int): FloatArray {
                    inferenceRuns.incrementAndGet()
                    executionThreadNames += Thread.currentThread().name
                    return if (supportsVision) rawOutput else FloatArray(0)
                }

                override fun close() {
                    sessionsClosed.incrementAndGet()
                }
            }
        }
    }
}
