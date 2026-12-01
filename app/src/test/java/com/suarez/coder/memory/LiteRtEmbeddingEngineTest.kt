package com.suarez.coder.memory

import android.content.Context
import android.graphics.Bitmap
import com.suarez.coder.evolution.MapElitesEvolutionArchive
import com.suarez.coder.mesh.SemanticDecisionCache
import com.suarez.coder.ui.EvolutionVelocitySnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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
        val dir = Files.createTempDirectory("litert-fallback").toFile()
        val modelFile = File(dir, "embeddinggemma2-270m-text-code.tflite").apply {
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
        assertTrue(factoryCpu.sessionsClosed.get() >= 1)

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
        engineGpu.close()

        // 3. Tümü başarısız -> çökmeden null ve FALLBACK_BM25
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
        engineBm25.close()
    }

    @Test
    fun `reuses preallocated session across runs executes off caller thread and cleans up on close`() = runBlocking {
        val dir = Files.createTempDirectory("litert-reuse").toFile()
        val textFile = File(dir, "embeddinggemma2-270m-text-code.tflite").apply {
            writeBytes(byteArrayOf(7, 8, 9))
        }
        val factory = FakeBackendFactory(
            failingAccelerators = emptySet(),
            recordedAttempts = mutableListOf(),
        )
        val engine = LiteRtEmbeddingEngine(backendFactory = factory)
        val callerThreadName = Thread.currentThread().name

        repeat(6) { idx ->
            val vec = engine.embedText(textFile, "iteration-$idx query", 256)
            assertNotNull(vec)
            assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.NPU, vec!!.second)
            assertEquals("NPU • Dimensity 9500", vec.second.badgeLabel)
        }

        // Aynı model + hızlandırıcı için oturum/TensorBuffer yalnızca 1 kez açılıp yeniden kullanılır
        assertEquals(1, factory.sessionsOpened.get())
        assertEquals(6, factory.inferenceRuns.get())
        assertTrue(factory.executionThreadNames.isNotEmpty())
        assertTrue(
            "LiteRT execution should run on background worker dispatcher, not $callerThreadName",
            factory.executionThreadNames.all { it != callerThreadName },
        )

        engine.closeAsync()
        assertEquals(1, factory.sessionsClosed.get())
    }

    @Test
    fun `vision 170M preprocesses bitmap into RGB tensor and yields 256-dim L2 embedding`() = runBlocking {
        val dir = Files.createTempDirectory("litert-vision").toFile()
        val visionFile = File(dir, "embeddinggemma2-170m-vision.tflite").apply {
            writeBytes(byteArrayOf(11, 22, 33))
        }
        val factory = FakeBackendFactory(
            failingAccelerators = emptySet(),
            recordedAttempts = mutableListOf(),
            inputKind = LiteRtEmbeddingEngine.TensorInputKind.FLOAT32,
            inputElementCount = 1 * 32 * 32 * 3,
            inputDims = listOf(1, 32, 32, 3),
        )
        val engine = LiteRtEmbeddingEngine(backendFactory = factory)

        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF2080E0.toInt())
        }
        val pngBytes = ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
            out.toByteArray()
        }
        bmp.recycle()

        val res = engine.embedImage(visionFile, pngBytes, 256)
        assertNotNull(res)
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.NPU, res!!.second)
        assertEquals(256, res.first.size)
        val norm = sqrt(res.first.sumOf { it.toDouble() * it.toDouble() })
        assertTrue("Expected unit norm for vision embedding, got $norm", abs(norm - 1.0) < 1e-4)
        val writtenFloats = factory.lastWrittenFloats
        assertNotNull(writtenFloats)
        assertEquals(32 * 32 * 3, writtenFloats!!.size)
        // [-1f, 1f] normalize edilmiş piksel aralığı
        assertTrue(writtenFloats.all { it in -1.01f..1.01f })
        engine.close()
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
    fun `default GoogleLiteRtBackendFactory safely falls back without native so in Robolectric`() = runBlocking {
        val dir = Files.createTempDirectory("litert-no-native").toFile()
        val mgr = OnDeviceEmbeddingManager(
            modelsDir = dir,
            runtime = LiteRtEmbeddingEngine(),
        )
        // Model dosyası henüz indirilmemişken çökmeden null / BM25 yedek döner
        assertNull(mgr.embedText("crash-free check without model file"))

        // Bozuk/sahte tflite dosyası olsa bile native .so olmayan JVM/Robolectric'te çökmez
        File(dir, OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE.fileName).writeBytes(byteArrayOf(1, 2, 3, 4))
        mgr.refreshState()
        assertNull(mgr.embedText("crash-free check with corrupt flatbuffer"))

        val bench = mgr.runLiveBenchmark()
        assertEquals(LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25, bench.activeAccelerator)
        assertTrue(bench.totalLatencyMs >= 1L)

        val state = mgr.state.value
        assertEquals("BM25 Yedek", state.activeBadgeLabel)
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

    private class FakeBackendFactory(
        private val failingAccelerators: Set<LiteRtEmbeddingEngine.ActiveAccelerator>,
        private val recordedAttempts: MutableList<LiteRtEmbeddingEngine.ActiveAccelerator>,
        private val inputKind: LiteRtEmbeddingEngine.TensorInputKind = LiteRtEmbeddingEngine.TensorInputKind.INT32,
        private val inputElementCount: Int = 64,
        private val inputDims: List<Int> = listOf(1, 64),
        private val rawOutput: FloatArray = FloatArray(384) { i -> if (i % 2 == 0) 0.5f else -0.25f },
    ) : LiteRtEmbeddingEngine.BackendFactory {
        val sessionsOpened = AtomicInteger(0)
        val sessionsClosed = AtomicInteger(0)
        val inferenceRuns = AtomicInteger(0)
        val executionThreadNames = mutableListOf<String>()
        @Volatile var lastWrittenFloats: FloatArray? = null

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
                override fun inputCount(): Int = 1
                override fun inputMeta(index: Int) = LiteRtEmbeddingEngine.TensorInputMeta(
                    kind = inputKind,
                    elementCount = inputElementCount,
                    dimensions = inputDims,
                )
                override fun writeInputInts(index: Int, data: IntArray) {}
                override fun writeInputFloats(index: Int, data: FloatArray) {
                    lastWrittenFloats = data.copyOf()
                }
                override fun writeInputBytes(index: Int, data: ByteArray) {}
                override fun writeInputLongs(index: Int, data: LongArray) {}
                override fun runAndReadOutputFloats(): FloatArray {
                    inferenceRuns.incrementAndGet()
                    executionThreadNames += Thread.currentThread().name
                    return rawOutput
                }
                override fun close() {
                    sessionsClosed.incrementAndGet()
                }
            }
        }
    }
}
