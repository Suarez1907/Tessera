package com.suarez.coder.repair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FuzzyBlockMatcherTest {
    private val file =
        listOf(
            "fun a() {",
            "    val total = items.sum()",
            "    return total",
            "}",
            "fun b() {",
            "    val count = items.size",
            "    return count",
            "}",
        )

    @Test
    fun uniqueMatchTolerantOfOneDriftedToken() {
        val r = FuzzyBlockMatcher.find(file, listOf("    val total = items.summ()", "    return total"))
        assertTrue(r.toString(), r is FuzzyBlockMatcher.Result.Unique)
        assertEquals(1, (r as FuzzyBlockMatcher.Result.Unique).start)
    }

    @Test
    fun whitespaceOnlyDriftMatchesWithFullScore() {
        val r = FuzzyBlockMatcher.find(file, listOf("\tval total = items.sum()", "\treturn   total"))
        val u = r as FuzzyBlockMatcher.Result.Unique
        assertEquals(1, u.start)
        assertEquals(1.0, u.score, 1e-9)
    }

    @Test
    fun driftBelowAStricterThresholdIsNotFound() {
        // The same drift scores 0.979. A stricter threshold must reject it.
        val r = FuzzyBlockMatcher.find(file, listOf("    val total = items.summ()", "    return total"), threshold = 0.99)
        assertEquals(FuzzyBlockMatcher.Result.NotFound, r)
    }

    @Test
    fun unrelatedTextIsNotFound() {
        val r = FuzzyBlockMatcher.find(file, listOf("class Completely { val different = mapOf(1 to 2) }"))
        assertEquals(FuzzyBlockMatcher.Result.NotFound, r)
    }

    @Test
    fun exactDuplicatesAreAmbiguousNotPicked() {
        val dup =
            listOf(
                "fun one() {",
                "    val result = compute(alpha, beta)",
                "}",
                "fun two() {",
                "    val result = compute(alpha, beta)",
                "}",
            )
        val r = FuzzyBlockMatcher.find(dup, listOf("    val result = compute(alpha, beta)"))
        assertEquals(FuzzyBlockMatcher.Result.Ambiguous(listOf(1, 4)), r)
    }

    @Test
    fun nearMissCopyStillCountsAsRivalAndRejectsTheEdit() {
        // One copy matches exactly, the other differs by one character (score ~0.97). Both clear the threshold,
        // so the search must not pick the exact copy.
        val two =
            listOf(
                "fun one() {",
                "    val result = compute(alpha, beta)",
                "}",
                "fun two() {",
                "    val result = compute(alpha, betA)",
                "}",
            )
        val r = FuzzyBlockMatcher.find(two, listOf("    val result = compute(alpha, beta)"))
        assertEquals(FuzzyBlockMatcher.Result.Ambiguous(listOf(1, 4)), r)
    }

    @Test
    fun oneBadLineInLongBlockFailsPerLineGate() {
        // 19 of 20 lines match exactly, so the mean is 0.975. The 20th line is unrelated (similarity ~0.05),
        // so the per-line gate must reject the window even though the mean passes.
        val base = (1..20).map { "    val value$it = compute$it(input$it, flag$it)" }
        val drifted = base.toMutableList().also { it[9] = "zzzz" }
        assertEquals(FuzzyBlockMatcher.Result.NotFound, FuzzyBlockMatcher.find(drifted, base))
        assertTrue(FuzzyBlockMatcher.find(base, base) is FuzzyBlockMatcher.Result.Unique)
    }

    @Test
    fun shortSearchIsSkippedBecauseItMatchesEverywhere() {
        val r = FuzzyBlockMatcher.find(file, listOf("}"))
        assertTrue(r is FuzzyBlockMatcher.Result.Skipped)
        assertTrue(FuzzyBlockMatcher.find(file, listOf("x = 1")) is FuzzyBlockMatcher.Result.Skipped)
    }

    @Test
    fun blankSearchIsSkipped() {
        assertTrue(FuzzyBlockMatcher.find(file, listOf("", "   ")) is FuzzyBlockMatcher.Result.Skipped)
    }

    @Test
    fun searchLongerThanFileIsNotFound() {
        assertEquals(
            FuzzyBlockMatcher.Result.NotFound,
            FuzzyBlockMatcher.find(listOf("only one line here"), listOf("first long search line", "second long line", "third long line")),
        )
    }

    @Test
    fun hugeFileIsSkippedInsteadOfScanned() {
        val big = List(FuzzyBlockMatcher.MAX_FILE_LINES + 1) { "val line$it = value$it" }
        assertTrue(FuzzyBlockMatcher.find(big, listOf("val line1 = value1 + 2")) is FuzzyBlockMatcher.Result.Skipped)
    }

    @Test
    fun lineSimilarityBounds() {
        assertEquals(1.0, FuzzyBlockMatcher.lineSimilarity("abc", "abc"), 1e-9)
        assertEquals(0.0, FuzzyBlockMatcher.lineSimilarity("", "abc"), 1e-9)
        assertEquals(0.5, FuzzyBlockMatcher.lineSimilarity("abcd", "abzz"), 1e-9)
    }
}
