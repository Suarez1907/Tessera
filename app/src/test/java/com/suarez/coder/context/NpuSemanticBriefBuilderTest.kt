package com.suarez.coder.context

import com.suarez.coder.memory.EmbeddingRole
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.wheel.SemanticWheelBus
import com.suarez.coder.wheel.WheelNode
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NPU-Guided Hybrid Bridge — :app tarafı birim testleri:
 * dolu/boş paket, Top-10 sınırı, 2_500 karakter kapsül limiti, JSON serileştirme ve güvenli fallback.
 */
class NpuSemanticBriefBuilderTest {

    private fun unitVec(vararg weights: Pair<Int, Float>): FloatArray {
        val raw = FloatArray(768)
        weights.forEach { (idx, v) -> if (idx in raw.indices) raw[idx] = v }
        val norm = kotlin.math.sqrt(raw.sumOf { it.toDouble() * it.toDouble() }).toFloat()
        return if (norm > 0f) FloatArray(raw.size) { raw[it] / norm } else raw
    }

    /** Deterministik sahte EmbeddingGemma 2: anahtar kelimeye göre eksen vektörü. */
    private val fakeEmbedder: suspend (String, EmbeddingRole, String?) -> FloatArray? = { text, _, title ->
        val t = (text + " " + title.orEmpty()).lowercase()
        when {
            "http" in t || "retry" in t -> unitVec(0 to 1f)
            "theme" in t || "color" in t -> unitVec(1 to 1f)
            else -> unitVec(2 to 1f)
        }
    }

    private fun retriever(
        embedder: (suspend (String, EmbeddingRole, String?) -> FloatArray?)? = fakeEmbedder,
    ) = HybridCodeRetriever(
        indexFile = null,
        embedderOverride = embedder,
        signatureOverride = { OnDeviceEmbeddingManager.IndexSignature("embeddinggemma-2-test", 768) },
    )

    private suspend fun indexedRetriever(files: Int = 12): HybridCodeRetriever {
        val r = retriever()
        val codeFiles = (0 until files).map { i ->
            HybridCodeRetriever.CodeFile(
                "app/src/net/Http$i.kt",
                "package net\nobject Http$i {\n    val timeout = $i\n    fun retryHttp() = $i\n}\n",
            )
        }
        r.indexFilesIncremental("Suarez1907/coder", codeFiles)
        return r
    }

    @Test
    fun doluPaketTop10DosyaSkorVeSatirAraliklariylaUretilir() = runBlocking {
        val r = indexedRetriever(files = 12)
        val builder = NpuSemanticBriefBuilder(retriever = r)
        val hints = builder.build("Suarez1907/coder", "Http retry timeout düzelt")
        assertNotNull("Dolu indeksle ipucu paketi üretilmeli", hints)
        assertTrue("En fazla 10 dosya bekleniyordu: ${hints!!.topFiles.size}", hints.topFiles.size <= 10)
        assertTrue("En az 1 dosya bekleniyordu", hints.topFiles.isNotEmpty())
        assertTrue(
            "Skorlar azalan sırada olmalı",
            hints.topFiles.zipWithNext().all { (a, b) -> a.score >= b.score },
        )
        val first = hints.topFiles.first()
        assertTrue("Dosya yolu Http içermeli: ${first.path}", first.path.contains("Http"))
        assertTrue("Satır aralıkları boş olmamalı", first.matchedLineRanges.isNotEmpty())
        first.matchedLineRanges.forEach { range ->
            assertTrue("start >= 1 olmalı", range.startLine >= 1)
            assertTrue("end >= start olmalı", range.endLine >= range.startLine)
        }
        assertTrue("NPU backend adı boş olmamalı", hints.npuBackend.isNotBlank())
        assertTrue("Ölçüm süresi >= 1 ms olmalı", hints.latencyMs >= 1L)
    }

    @Test
    fun bosIndeksNullRetrieverVeBosSorguGuvenliNullDoner() = runBlocking {
        // 1. İndeks boş (NPU hazır değil) → null, çökme yok.
        val empty = NpuSemanticBriefBuilder(retriever = retriever())
        assertNull(empty.build("Suarez1907/coder", "Http retry"))
        // 2. Retriever hiç yok → null.
        assertNull(NpuSemanticBriefBuilder(retriever = null).build("r", "Http retry"))
        // 3. Boş sorgu → null.
        val r = indexedRetriever(files = 2)
        assertNull(NpuSemanticBriefBuilder(retriever = r).build("Suarez1907/coder", "   "))
    }

    @Test
    fun semantikKapsulEnFazla2500KarakterVeGecmisDersIpucuIcerir() = runBlocking {
        val r = indexedRetriever(files = 3)
        val longLesson = "Ders: " + "x".repeat(10_000)
        val builder = NpuSemanticBriefBuilder(
            retriever = r,
            similarTasksHint = { longLesson },
        )
        val hints = builder.build("Suarez1907/coder", "Http retry")!!
        assertTrue(
            "Kapsül 2_500 karakteri aşmamalı: ${hints.semanticCapsule.length}",
            hints.semanticCapsule.length <= NpuSemanticBriefBuilder.MAX_CAPSULE_CHARS,
        )
        assertEquals(2_500, NpuSemanticBriefBuilder.MAX_CAPSULE_CHARS)
        assertTrue("Kapsül NPU mimari özet başlığı içermeli", hints.semanticCapsule.contains("NPU-seçimli mimari özet"))
        assertTrue("Geçmiş ders ipucu kapsüle girmeli", hints.semanticCapsule.contains("Ders:"))

        // JSON serileştirmede de limit korunur.
        assertTrue(hints.toJson().getString("semanticCapsule").length <= 2_500)
    }

    @Test
    fun wheelBusHatirlamaKapsuleEklenirVeBusHatasiCokertmez() = runBlocking {
        val r = indexedRetriever(files = 2)
        val bus = SemanticWheelBus()
        bus.publishToHub(WheelNode.ROUTER, SemanticWheelBus.HubArtifactKind.INTENT, "Http retry niyeti", "Http retry timeout kararı")
        val hints = NpuSemanticBriefBuilder(retriever = r, wheelBus = bus).build("Suarez1907/coder", "Http retry")!!
        assertTrue("Kapsül NPU kara tahta hatırlaması içermeli", hints.semanticCapsule.contains("NPU KARA TAHTA HATIRLAMA"))

        // Benzer görev ipucu sağlayıcısı hata verse bile paket güvenle üretilir.
        val throwing = NpuSemanticBriefBuilder(
            retriever = r,
            wheelBus = bus,
            similarTasksHint = { throw IllegalStateException("evo store bozuk") },
        ).build("Suarez1907/coder", "Http retry")
        assertNotNull("SimilarTasks hatası paketi düşürmemeli", throwing)
    }

    @Test
    fun jsonSerilestirmeRoundTripSozlesmesi() = runBlocking {
        val r = indexedRetriever(files = 4)
        val hints = NpuSemanticBriefBuilder(retriever = r).build("Suarez1907/coder", "Http retry")!!
        val json = hints.toJson()
        assertTrue(json.has("topFiles"))
        assertTrue(json.has("semanticCapsule"))
        assertTrue(json.has("npuBackend"))
        assertTrue(json.has("latencyMs"))
        val f0 = json.getJSONArray("topFiles").getJSONObject(0)
        assertTrue(f0.has("path"))
        assertTrue(f0.has("score"))
        assertTrue(f0.has("matchedLineRanges"))
        val range0 = f0.getJSONArray("matchedLineRanges").getJSONObject(0)
        assertTrue(range0.getInt("start") >= 1)
        assertTrue(range0.getInt("end") >= range0.getInt("start"))

        // Tel üzerinden string olarak taşınabilir ve geri okunabilir.
        val parsed = NpuSemanticBriefBuilder.NpuSemanticHints.fromJson(JSONObject(json.toString()))!!
        assertEquals(hints.topFiles.map { it.path }, parsed.topFiles.map { it.path })
        assertEquals(hints.semanticCapsule, parsed.semanticCapsule)
        assertEquals(hints.npuBackend, parsed.npuBackend)
        assertEquals(hints.latencyMs, parsed.latencyMs)
        assertEquals(hints.topFiles.first().matchedLineRanges, parsed.topFiles.first().matchedLineRanges)
        assertNull("null JSON güvenle null dönmeli", NpuSemanticBriefBuilder.NpuSemanticHints.fromJson(null))
    }

    @Test
    fun npuVektorleriYokkenBm25FallbackVeEmbedderHatasiGuvenli() = runBlocking {
        // 1. Embedding üretilemiyor (NPU yok) → BM25 fallback ile paket yine üretilir.
        val bm25Retriever = retriever(embedder = { _, _, _ -> null })
        bm25Retriever.indexFilesIncremental(
            "Suarez1907/coder",
            listOf(HybridCodeRetriever.CodeFile("app/src/Http.kt", "object Http { fun retry() = 1 }")),
        )
        val bm25Hints = NpuSemanticBriefBuilder(retriever = bm25Retriever).build("Suarez1907/coder", "Http retry")
        assertNotNull("BM25 fallback paketi üretilmeli", bm25Hints)
        assertEquals("BM25", bm25Hints!!.npuBackend)

        // 2. Embedder hata fırlatsa bile çökmez (BM25 devam eder).
        val throwingRetriever = retriever(embedder = { _, _, _ -> throw IllegalStateException("NPU sürücüsü düştü") })
        throwingRetriever.indexFilesIncremental(
            "Suarez1907/coder",
            listOf(HybridCodeRetriever.CodeFile("app/src/Http.kt", "object Http { fun retry() = 1 }")),
        )
        val safe = NpuSemanticBriefBuilder(retriever = throwingRetriever).build("Suarez1907/coder", "Http retry")
        assertNotNull("Embedder hatası güvenli fallback üretmeli", safe)
    }

    @Test
    fun gorselEslesmelerNpuSemanticHintsIcindeOneAlinir() = runBlocking {
        val r = indexedRetriever(files = 2)
        val visual = listOf(
            NpuVisualCodeMatcher.UiMatch(
                path = "app/src/ui/BotsScreen.kt",
                cosineScore = 0.71,
                matchedLineRanges = listOf(HybridCodeRetriever.LineRange(10, 40)),
            ),
            NpuVisualCodeMatcher.UiMatch(
                path = "app/src/ui/ProjectUi.kt",
                cosineScore = 0.64,
                matchedLineRanges = listOf(HybridCodeRetriever.LineRange(1, 20)),
            ),
        )
        val hints = NpuSemanticBriefBuilder(retriever = r).build("Suarez1907/coder", "Http retry", visual)
        assertNotNull(hints)
        assertEquals("app/src/ui/BotsScreen.kt", hints!!.topFiles.first().path)
        assertEquals(0.71, hints.topFiles.first().score, 0.0001)
        assertEquals(10, hints.topFiles.first().matchedLineRanges.first().startLine)
        assertEquals(40, hints.topFiles.first().matchedLineRanges.first().endLine)
        assertEquals("app/src/ui/ProjectUi.kt", hints.topFiles[1].path)
        assertTrue(hints.topFiles.any { it.path.contains("Http") })
        assertTrue(
            hints.semanticCapsule.contains("NPU Görsel Eşleşme: BotsScreen.kt (0.71), ProjectUi.kt (0.64)"),
        )
        assertTrue(hints.npuBackend.contains("vision"))
        assertTrue(hints.semanticCapsule.length <= NpuSemanticBriefBuilder.MAX_CAPSULE_CHARS)

        val shotOnly = NpuSemanticBriefBuilder(retriever = null).build("Suarez1907/coder", "   ", visual)
        assertNotNull(shotOnly)
        assertEquals(listOf("app/src/ui/BotsScreen.kt", "app/src/ui/ProjectUi.kt"), shotOnly!!.topFiles.map { it.path })
        assertEquals("EmbeddingGemma 2 vision", shotOnly.npuBackend)
        assertTrue(shotOnly.toJson().getJSONArray("topFiles").length() == 2)
    }
}
