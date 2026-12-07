package com.suarez.coder.handoff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Determinizm: aynı girdi → bayt bayt aynı JSON/özet; zaman damgası/rastgele id yok. */
class HandoffDeterminismTest {
    private fun packet(seed: Int) =
        ModelHandoffPacket.create(
            goal = "hedef-$seed",
            lockedConstraints = listOf("allowAutoMerge=false", "main'e push yok"),
            touchedFiles = listOf(TouchedFile("b.kt", "iki"), TouchedFile("a.kt", "bir")),
            verifiedFacts = listOf("Gradle geçti"),
            openFailures = listOf(OpenFailure("gradle", "e: a.kt:1: hata")),
            nextAction = "devam-$seed",
        )

    @Test
    fun sameInputProducesByteIdenticalJsonAcrossCalls() {
        val a = packet(1).toJson()
        val b = packet(1).toJson()
        assertEquals(a, b)
        assertEquals(a.toByteArray(Charsets.UTF_8).toList(), b.toByteArray(Charsets.UTF_8).toList())
    }

    @Test
    fun inputOrderDoesNotAffectTouchedFileOrdering() {
        val p1 =
            ModelHandoffPacket.create(
                goal = "g",
                touchedFiles = listOf(TouchedFile("z.kt", "z"), TouchedFile("a.kt", "a")),
            )
        val p2 =
            ModelHandoffPacket.create(
                goal = "g",
                touchedFiles = listOf(TouchedFile("a.kt", "a"), TouchedFile("z.kt", "z")),
            )
        assertEquals(p1.toJson(), p2.toJson())
    }

    @Test
    fun jsonUsesLfAndHasNoTimestampOrRandomId() {
        val json = packet(7).toJson()
        assertTrue("Ham CR olmamalı", !json.contains('\r'))
        val lower = json.lowercase()
        assertTrue("Zaman damgası alanı olmamalı", !lower.contains("timestamp") && !lower.contains("createdat"))
        assertTrue("Rastgele id alanı olmamalı", !lower.contains("uuid") && !lower.contains("random"))
    }

    @Test
    fun renderSummaryIsDeterministic() {
        assertEquals(packet(3).renderSummary(), packet(3).renderSummary())
    }

    @Test
    fun unicodeIsPreservedAsUtf8() {
        val p = ModelHandoffPacket.create(goal = "Türkçe hedef: çğıöşü ✓", nextAction = "devam")
        val restored = ModelHandoffPacket.fromJson(p.toJson())
        assertEquals("Türkçe hedef: çğıöşü ✓", restored.goal)
    }
}
