package com.suarez.coder.context

import com.suarez.coder.memory.EmbeddingRole
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Ekran görüntüsü → kod sıralaması: UI dosya yükseltmesi, metin+görüntü karışımı
 * ve vision tower hazır değilken sessiz boş liste.
 */
class NpuVisualCodeMatcherTest {

    private fun axis(index: Int, dim: Int = 768): FloatArray {
        val v = FloatArray(dim)
        v[index] = 1f
        return v
    }

    private fun unit(vararg weights: Pair<Int, Float>, dim: Int = 768): FloatArray {
        val raw = FloatArray(dim)
        weights.forEach { (i, w) -> if (i in raw.indices) raw[i] = w }
        val norm = sqrt(raw.sumOf { it.toDouble() * it.toDouble() }).toFloat()
        return if (norm > 0f) FloatArray(raw.size) { raw[it] / norm } else raw
    }

    private fun source(symbol: String) = """
        package app

        @Composable
        fun $symbol() {
            Text("$symbol")
        }
    """.trimIndent()

    private suspend fun indexed(
        vectors: Map<String, FloatArray>,
    ): HybridCodeRetriever {
        val retriever = HybridCodeRetriever(
            indexFile = null,
            embedderOverride = { _, _: EmbeddingRole, title: String? ->
                val path = title.orEmpty()
                vectors.entries.firstOrNull { path.endsWith(it.key) }?.value ?: axis(12)
            },
            signatureOverride = { OnDeviceEmbeddingManager.IndexSignature("embeddinggemma-2-vision-test", 768) },
        )
        retriever.indexFilesIncremental(
            repoKey = "Suarez1907/Tessera",
            files = vectors.keys.map { name ->
                HybridCodeRetriever.CodeFile("app/src/main/java/com/suarez/coder/ui/$name", source(name.substringBefore('.')))
            },
        )
        return retriever
    }

    private fun matcher(
        retriever: HybridCodeRetriever,
        image: FloatArray,
        text: FloatArray? = null,
        ready: () -> Boolean = { true },
        timeoutMs: Long = NpuVisualCodeMatcher.EMBED_TIMEOUT_MS,
        onEmbed: suspend (ByteArray) -> Unit = {},
    ) = NpuVisualCodeMatcher(
        retriever = retriever,
        visionReady = ready,
        embedTimeoutMs = timeoutMs,
        imageEmbedder = { bytes ->
            onEmbed(bytes)
            image
        },
        textEmbedder = if (text == null) null else { _ -> text },
    )

    @Test
    fun ranksByCosineAndKeepsTop3WithLineRanges() = runBlocking {
        val image = axis(0)
        val retriever = indexed(
            mapOf(
                "BotsScreen.kt" to unit(0 to 0.85f, 2 to 0.5267827f),
                "ProjectUi.kt" to unit(0 to 0.70f, 3 to 0.7141428f),
                "SettingsTabs.kt" to unit(0 to 0.55f, 4 to 0.8351647f),
                "RepoSheet.kt" to unit(0 to 0.40f, 5 to 0.9165151f),
                "Http.kt" to unit(0 to 0.20f, 6 to 0.9797959f),
            ),
        )
        val result = matcher(retriever, image).match(
            repoKey = "Suarez1907/Tessera",
            images = listOf(byteArrayOf(1, 2, 3, 4)),
            userText = "",
        )
        assertEquals(3, result.matches.size)
        assertEquals(
            listOf("BotsScreen.kt", "ProjectUi.kt", "SettingsTabs.kt"),
            result.matches.map { it.path.substringAfterLast('/') },
        )
        assertTrue(result.matches.zipWithNext().all { (a, b) -> a.cosineScore >= b.cosineScore })
        result.matches.forEach { match ->
            assertTrue(match.matchedLineRanges.isNotEmpty())
            match.matchedLineRanges.forEach { range ->
                assertTrue(range.startLine >= 1)
                assertTrue(range.endLine >= range.startLine)
            }
        }
        assertTrue(result.noticeLine().startsWith("NPU Görsel Eşleşme: BotsScreen.kt ("))
    }

    @Test
    fun uiFileBoostOutranksACloserNonUiFileWithoutChangingTheReportedCosine() = runBlocking {
        val image = axis(0)
        val retriever = indexed(
            mapOf(
                "Http.kt" to unit(0 to 0.90f, 1 to 0.4358899f),
                "BotsScreen.kt" to unit(0 to 0.85f, 2 to 0.5267827f),
                "Ledger.kt" to unit(0 to 0.50f, 3 to 0.8660254f),
            ),
        )
        val result = matcher(retriever, image).match(
            repoKey = "Suarez1907/Tessera",
            images = listOf(byteArrayOf(9, 9)),
            userText = NpuVisualCodeMatcher.SCREENSHOT_PLACEHOLDER,
        )
        assertEquals("BotsScreen.kt", result.matches.first().path.substringAfterLast('/'))
        val screen = result.matches.first { it.path.endsWith("BotsScreen.kt") }
        val http = result.matches.first { it.path.endsWith("Http.kt") }
        assertTrue(
            "Ham kosinüs Http'de daha yüksek olmalı ki yükseltme sıralamayı değiştirsin",
            screen.cosineScore < http.cosineScore,
        )
        assertTrue(screen.cosineScore + NpuVisualCodeMatcher.UI_FILE_SCORE_BOOST > http.cosineScore)
        val shown = String.format(Locale.US, "%.2f", screen.cosineScore)
        assertTrue(result.noticeLine().contains("BotsScreen.kt ($shown)"))
        assertFalse(result.noticeLine().contains("0.93"))
        assertTrue(NpuVisualCodeMatcher.isBoostedUiPath("app/ui/ConfirmDialog.kt"))
        assertTrue(NpuVisualCodeMatcher.isBoostedUiPath("app/ui/ProjectUi.kt"))
        assertFalse(NpuVisualCodeMatcher.isBoostedUiPath("app/net/Http.kt"))
        assertFalse(NpuVisualCodeMatcher.isBoostedUiPath("app/ui/BotsScreenTest.kt"))
    }

    @Test
    fun blendedTextAndImageQueryReordersTowardTheTextAlignedUiFile() = runBlocking {
        val image = axis(0)
        val text = axis(1)
        val bots = NpuVisualCodeMatcher.blend(image, text)
        val retriever = indexed(
            mapOf(
                "Http.kt" to image.copyOf(),
                "BotsScreen.kt" to bots,
                "ProjectUi.kt" to axis(2),
            ),
        )
        val imageOnly = matcher(retriever, image).match(
            repoKey = "Suarez1907/Tessera",
            images = listOf(byteArrayOf(1)),
            userText = "",
        )
        assertEquals("Http.kt", imageOnly.matches.first().path.substringAfterLast('/'))

        val blended = matcher(retriever, image, text = text).match(
            repoKey = "Suarez1907/Tessera",
            images = listOf(byteArrayOf(1)),
            userText = "Bots ekranındaki kart padding'i bozuk",
        )
        assertEquals("BotsScreen.kt", blended.matches.first().path.substringAfterLast('/'))
        val blendedScreen = blended.matches.first().cosineScore
        val imageOnlyScreen = imageOnly.matches.first { it.path.endsWith("BotsScreen.kt") }.cosineScore
        assertTrue(blendedScreen > imageOnlyScreen)
        assertTrue(blended.noticeLine().startsWith("NPU Görsel Eşleşme: BotsScreen.kt ("))

        val placeholder = matcher(retriever, image, text = text).match(
            repoKey = "Suarez1907/Tessera",
            images = listOf(byteArrayOf(1)),
            userText = NpuVisualCodeMatcher.SCREENSHOT_PLACEHOLDER,
        )
        assertEquals(
            "Yer tutucu metin görüntü vektörünü seyreltmemeli",
            "Http.kt",
            placeholder.matches.first().path.substringAfterLast('/'),
        )
    }

    @Test
    fun visionEncoderUnavailableOrFailingReturnsEmptyWithoutThrowing() = runBlocking {
        val retriever = indexed(mapOf("BotsScreen.kt" to axis(0)))
        val called = AtomicBoolean(false)
        val notReady = NpuVisualCodeMatcher(
            retriever = retriever,
            visionReady = { false },
            imageEmbedder = {
                called.set(true)
                throw IllegalStateException("vision tower should not run")
            },
        )
        val empty = notReady.match("Suarez1907/Tessera", listOf(byteArrayOf(1, 2)), "ekran bozuk")
        assertTrue(empty.matches.isEmpty())
        assertFalse(empty.visionReady)
        assertFalse(called.get())
        assertEquals("", empty.noticeLine())

        val exploding = matcher(retriever, axis(0), ready = { true }, onEmbed = {
            throw IllegalStateException("onnx session düştü")
        })
        val failed = exploding.match("Suarez1907/Tessera", listOf(byteArrayOf(3)), "ekran")
        assertTrue(failed.matches.isEmpty())
        assertTrue(failed.visionReady)
        assertEquals("", failed.noticeLine())

        val noImage = matcher(retriever, axis(0)).match("Suarez1907/Tessera", emptyList(), "ekran")
        assertTrue(noImage.matches.isEmpty())

        val timedOut = matcher(
            retriever,
            axis(0),
            timeoutMs = 40L,
            onEmbed = { delay(2_000) },
        ).match("Suarez1907/Tessera", listOf(byteArrayOf(4)), "ekran")
        assertTrue(timedOut.matches.isEmpty())
    }

    @Test
    fun imageEmbeddingRunsOnDispatchersDefault() = runBlocking {
        val retriever = indexed(mapOf("Dialog.kt" to axis(0)))
        var seen: CoroutineDispatcher? = null
        var threadName = ""
        val result = NpuVisualCodeMatcher(
            retriever = retriever,
            visionReady = { true },
            dispatcher = Dispatchers.Default,
            imageEmbedder = {
                val ctx = currentCoroutineContext()
                seen = ctx[CoroutineDispatcher]
                threadName = Thread.currentThread().name
                axis(0)
            },
        ).match("Suarez1907/Tessera", listOf(byteArrayOf(7)), "dialog kaymış")
        assertEquals("thread=$threadName dispatcher=$seen", Dispatchers.Default, seen)
        assertTrue(threadName.contains("DefaultDispatcher"))
        assertEquals("Dialog.kt", result.matches.first().path.substringAfterLast('/'))
        assertTrue(result.matches.first().cosineScore > 0.99)
    }
}
