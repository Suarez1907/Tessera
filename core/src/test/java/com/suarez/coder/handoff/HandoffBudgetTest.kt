package com.suarez.coder.handoff

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 6.000 karakter bütçesi ve deterministik kısaltma. */
class HandoffBudgetTest {
    private fun oversized(): ModelHandoffPacket =
        ModelHandoffPacket(
            goal = "G".repeat(20_000),
            lockedConstraints = (1..200).map { "kısıt-$it " + "c".repeat(300) },
            touchedFiles = (1..200).map { TouchedFile("dosya/$it.kt", "özet " + "s".repeat(300)) },
            verifiedFacts = (1..200).map { "gerçek-$it " + "f".repeat(300) },
            openFailures = (1..200).map { OpenFailure("gradle", "e: dosya/$it.kt:1: hata " + "x".repeat(300)) },
            nextAction = "N".repeat(20_000),
        )

    @Test
    fun canonicalJson_neverExceeds6000Chars() {
        val json = oversized().toJson()
        assertTrue("JSON 6000'i aşmamalı: ${json.length}", json.length <= ModelHandoffPacket.MAX_CHARS)
        assertEquals(6000, ModelHandoffPacket.MAX_CHARS)
        // Hâlâ geçerli JSON ve 6 alan.
        assertEquals(6, JSONObject(json).length())
    }

    @Test
    fun renderSummary_neverExceeds6000Chars() {
        val summary = oversized().renderSummary()
        assertTrue("Özet 6000'i aşmamalı: ${summary.length}", summary.length <= ModelHandoffPacket.MAX_CHARS)
    }

    @Test
    fun truncationIsDeterministic() {
        val a = oversized().toJson()
        val b = oversized().toJson()
        assertEquals(a, b)
    }

    @Test
    fun fittingPacketIsReturnedUnchanged() {
        val small = ModelHandoffPacket.create(goal = "küçük hedef", nextAction = "devam")
        assertEquals(small, HandoffBudget.fit(small))
    }

    @Test
    fun smallerBudgetStillHonored() {
        val json = HandoffBudget.fit(oversized(), maxChars = 500).canonicalJson()
        assertTrue("500 bütçesi aşmamalı: ${json.length}", json.length <= 500)
        assertEquals(6, JSONObject(json).length())
    }

    @Test
    fun goalAndNextActionSurviveTruncation() {
        val p =
            ModelHandoffPacket.create(
                goal = "önce-bu-hedef " + "g".repeat(20_000),
                nextAction = "sonra-bu-eylem " + "n".repeat(20_000),
            )
        assertTrue(p.goal.startsWith("önce-bu-hedef"))
        assertTrue(p.nextAction.startsWith("sonra-bu-eylem"))
        assertTrue(p.toJson().length <= ModelHandoffPacket.MAX_CHARS)
    }

    @Test
    fun ellipsizeDoesNotSplitSurrogatePairs() {
        val emoji = "a😀b" // a + high/low surrogate + b
        val cut = HandoffBudget.run { emoji.ellipsize(2) }
        // 2 karakter: 'a' + yüksek surrogate bölünmemeli → yalnızca 'a' (veya 'a' + …).
        assertTrue("Surrogate çifti bölünmemeli: $cut", cut.isEmpty() || !cut.last().isHighSurrogate())
    }
}
