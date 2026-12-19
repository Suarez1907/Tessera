package com.suarez.coder.edge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceLessonRagTest {
    private fun lesson(
        id: String,
        text: String,
        category: String = "",
    ) = LessonEntry(id = id, text = text, category = category)

    @Test
    fun `indexes lessons and reports size`() {
        val rag = OnDeviceLessonRag()
        val added =
            rag.index(
                listOf(
                    lesson("a", "orphan tool message caused HTTP 400"),
                    lesson("b", "model not found HTTP 404 check the model id"),
                ),
            )
        assertEquals(2, added)
        assertEquals(2, rag.size)
    }

    @Test
    fun `retrieves most relevant lesson first`() {
        val rag = OnDeviceLessonRag()
        rag.index(
            listOf(
                lesson("http400", "orphan tool message caused HTTP 400 before the request"),
                lesson("watchdog", "the job stalled and the watchdog stopped it"),
                lesson("model404", "the provider returned model not found for the configured model id"),
            ),
        )
        val hits = rag.retrieve("HTTP 400 orphan tool message")
        assertTrue(hits.isNotEmpty())
        assertEquals("http400", hits.first().lesson.id)
        assertTrue(hits.first().score in 0.0..1.0)
    }

    @Test
    fun `returns at most top K hits`() {
        val rag = OnDeviceLessonRag(topK = 3)
        rag.index(
            (1..10).map { lesson("l$it", "lesson number $it about gradle test failures and retries") },
        )
        val hits = rag.retrieve("gradle test failures")
        assertTrue(hits.size <= 3)
    }

    @Test
    fun `blank query returns empty list`() {
        val rag = OnDeviceLessonRag()
        rag.index(listOf(lesson("a", "some lesson text")))
        assertTrue(rag.retrieve("   ").isEmpty())
        assertTrue(rag.retrieve(null).isEmpty())
    }

    @Test
    fun `empty index returns empty list`() {
        val rag = OnDeviceLessonRag()
        assertTrue(rag.retrieve("anything").isEmpty())
    }

    @Test
    fun `corrupt entries are skipped fail-open`() {
        val rag = OnDeviceLessonRag()
        val added =
            rag.index(
                listOf(
                    lesson("", "no id lesson"),
                    lesson("no-text", "   "),
                    lesson("good", "a perfectly fine lesson about caches"),
                ),
            )
        assertEquals(1, added)
        assertEquals(1, rag.size)
    }

    @Test
    fun `re-indexing same id replaces the entry`() {
        val rag = OnDeviceLessonRag()
        rag.index(listOf(lesson("a", "first version of the lesson")))
        rag.index(listOf(lesson("a", "second version about watchdog stalls")))
        assertEquals(1, rag.size)
        val hits = rag.retrieve("watchdog stall")
        assertEquals("second version about watchdog stalls", hits.first().lesson.text)
    }

    @Test
    fun `custom embedder is used when injected`() {
        var calls = 0
        val embedder =
            LessonEmbedder { text ->
                calls++
                // Deterministic 4-dim embedder keyed on the first character.
                val c = text.firstOrNull()?.code?.plus(1) ?: 0
                doubleArrayOf(c % 3.0, c % 5.0, c % 7.0, 1.0)
            }
        val rag = OnDeviceLessonRag(embedder = embedder)
        rag.index(listOf(lesson("x", "alpha lesson"), lesson("y", "beta lesson")))
        assertEquals(2, calls) // 2 index calls; the query is answered via term overlap
        val hits = rag.retrieve("alpha")
        assertEquals("x", hits.first().lesson.id)
    }

    @Test
    fun `clear removes all lessons`() {
        val rag = OnDeviceLessonRag()
        rag.index(listOf(lesson("a", "text")))
        rag.clear()
        assertEquals(0, rag.size)
        assertTrue(rag.retrieve("text").isEmpty())
    }

    @Test
    fun `scores are sorted descending and within unit interval`() {
        val rag = OnDeviceLessonRag()
        rag.index(
            listOf(
                lesson("a", "gradle build failure test"),
                lesson("b", "gradle test failure gradle"),
                lesson("c", "unrelated cooking recipe pasta"),
            ),
        )
        val hits = rag.retrieve("gradle test failure")
        assertTrue(hits.all { it.score in 0.0..1.0 })
        val scores = hits.map { it.score }
        assertEquals(scores.sortedDescending(), scores)
    }
}
