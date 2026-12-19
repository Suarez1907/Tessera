package com.suarez.coder.edge.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OnDeviceDuplicateJobDetectorTest {

    private val detector = OnDeviceDuplicateJobDetector()

    private val history = listOf(
        PastRequest("Ayarlar ekranına karanlık mod anahtarı ekle", "PR #281"),
        PastRequest("Chat ekranında kod bloklarını kopyala", "PR #277"),
        PastRequest("VPS iş günlüğünü sıkıştır", "iş 4f2a"),
    )

    @Test fun identicalRequestIsDuplicateWithFullSimilarity() {
        val w = detector.findDuplicate("Ayarlar ekranına karanlık mod anahtarı ekle", history)
        assertTrue(w != null)
        assertEquals("Ayarlar ekranına karanlık mod anahtarı ekle", w!!.matchedTitle)
        assertEquals("PR #281", w.matchedRef)
        assertEquals(1f, w.similarity, 1e-4f)
        assertEquals("PR #281 bunu zaten yapmış olabilir (benzerlik %100).", w.messageTr)
    }

    @Test fun reworkedWordingAboveThresholdStillWarns() {
        // Stopwords "bir", "bu" and "the" are dropped, so only the content words are compared.
        val w = detector.findDuplicate("bu ayarlar ekranına bir karanlık mod anahtarı ekle", history)
        assertTrue(w != null)
        assertEquals("PR #281", w!!.matchedRef)
        assertTrue(w.similarity >= OnDeviceDuplicateJobDetector.DEFAULT_THRESHOLD)
    }

    @Test fun turkishDiacriticsFoldToAscii() {
        val a = detector.similarity("Düzelt ışık şöyle çalışsın", "duzelt isik soyle calissin")
        assertEquals(1f, a, 1e-4f)
    }

    @Test fun unrelatedRequestReturnsNull() {
        assertNull(detector.findDuplicate("Veritabanı şemasına yeni bir tablo migrasyonu yaz", history))
    }

    @Test fun blankRequestOrEmptyHistoryReturnsNull() {
        assertNull(detector.findDuplicate("   ", history))
        assertNull(detector.findDuplicate("karanlık mod", emptyList()))
    }

    @Test fun requestMadeOnlyOfStopwordsHasNoSimilarity() {
        assertEquals(0f, detector.similarity("bu bir the", "bu bir the"), 0f)
        assertNull(detector.findDuplicate("bu bir the", history))
    }

    @Test fun bestMatchWinsOverEarlierWeakerMatch() {
        val h = listOf(
            PastRequest("Chat ekranında kod bloklarını kopyala", "PR #277"),
            PastRequest("Ayarlar ekranına karanlık mod anahtarı ekle", "PR #281"),
        )
        val w = detector.findDuplicate("Ayarlar ekranına karanlık mod anahtarı ekle", h)
        assertEquals("PR #281", w!!.matchedRef)
    }

    @Test fun jobReferenceAppearsInMessage() {
        val w = detector.findDuplicate("VPS iş günlüğünü sıkıştır", history)
        assertEquals("iş 4f2a bunu zaten yapmış olabilir (benzerlik %100).", w!!.messageTr)
    }

    @Test fun thresholdIsRespected() {
        val strict = OnDeviceDuplicateJobDetector(threshold = 1f)
        // Not an exact match, so a threshold of 1.0 must not warn.
        assertNull(strict.findDuplicate("karanlık mod ekle", history))

        val lenient = OnDeviceDuplicateJobDetector(threshold = 0f)
        assertTrue(lenient.findDuplicate("tamamen farklı konu", history) != null)
    }

    @Test fun defaultThresholdIs078() {
        assertEquals(0.78f, OnDeviceDuplicateJobDetector.DEFAULT_THRESHOLD, 0f)
    }

    @Test fun invalidThresholdIsRejected() {
        try {
            OnDeviceDuplicateJobDetector(threshold = 1.5f)
            fail("threshold > 1 must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("threshold"))
        }
    }

    @Test fun embedderVectorsReplaceLexicalScore() {
        // Two texts with no shared words, but the embedder maps both to the same direction.
        val embedder = TextEmbedder { text -> if (text.startsWith("x")) floatArrayOf(1f, 0f) else floatArrayOf(2f, 0f) }
        val d = OnDeviceDuplicateJobDetector(embedder)
        assertEquals(1f, d.similarity("xyz", "abc"), 1e-4f)
        val w = d.findDuplicate("xyz", listOf(PastRequest("abc", "PR #9")))
        assertEquals("PR #9", w!!.matchedRef)
    }

    @Test fun orthogonalEmbeddingsScoreZero() {
        val embedder = TextEmbedder { text -> if (text.startsWith("x")) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f) }
        assertEquals(0f, OnDeviceDuplicateJobDetector(embedder).similarity("xa", "ya"), 1e-6f)
    }

    @Test fun zeroVectorEmbeddingScoresZero() {
        val embedder = TextEmbedder { floatArrayOf(0f, 0f) }
        assertEquals(0f, OnDeviceDuplicateJobDetector(embedder).similarity("a", "b"), 0f)
    }

    @Test fun missingEmbeddingFallsBackToLexicalScore() {
        val embedder = TextEmbedder { null }
        val withNull = OnDeviceDuplicateJobDetector(embedder)
        val plain = OnDeviceDuplicateJobDetector()
        val a = "karanlık mod anahtarı"
        val b = "karanlık mod anahtarı ekle"
        assertEquals(plain.similarity(a, b), withNull.similarity(a, b), 1e-6f)
    }

    @Test fun mismatchedOrEmptyEmbeddingsFallBackToLexicalScore() {
        val mismatched = TextEmbedder { text -> if (text.endsWith("ekle")) floatArrayOf(1f, 0f) else floatArrayOf(1f) }
        val empty = TextEmbedder { FloatArray(0) }
        val plain = OnDeviceDuplicateJobDetector()
        val a = "karanlık mod anahtarı"
        val b = "karanlık mod anahtarı ekle"
        assertEquals(plain.similarity(a, b), OnDeviceDuplicateJobDetector(mismatched).similarity(a, b), 1e-6f)
        assertEquals(plain.similarity(a, b), OnDeviceDuplicateJobDetector(empty).similarity(a, b), 1e-6f)
    }

    @Test fun similarityIsSymmetric() {
        val a = "chat ekranında kod bloklarını kopyala"
        val b = "kod bloklarını kopyalama butonu"
        assertEquals(detector.similarity(a, b), detector.similarity(b, a), 1e-6f)
    }

    @Test fun emptyTextHasZeroSimilarity() {
        assertEquals(0f, detector.similarity("", "karanlık mod"), 0f)
    }
}
