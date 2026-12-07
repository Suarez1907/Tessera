package com.suarez.coder.handoff

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ModelHandoffPacket serileştirme, alan sırası, normalize ve round-trip sözleşmesi. */
class ModelHandoffPacketTest {
    private val fakeGhp = "ghp_" + "A".repeat(36)

    private fun sample() =
        ModelHandoffPacket.create(
            goal = "Hello.kt dosyasına fun hello ekle",
            lockedConstraints = listOf("allowAutoMerge=false", "applicationId com.suarez.coder değişmez"),
            touchedFiles =
                listOf(
                    TouchedFile("src/Z.kt", "fun world eklendi"),
                    TouchedFile("src/A.kt", "fun hello eklendi"),
                ),
            verifiedFacts = listOf("Gradle geçti · testDebugUnitTest · exit=0"),
            openFailures = listOf(OpenFailure("gradle", "e: Hello.kt:5: unresolved reference: world")),
            nextAction = "world() fonksiyonunu tanımla ve run_gradle ile doğrula",
        )

    @Test
    fun canonicalJson_hasExactlySixFieldsInFixedOrder() {
        val json = sample().toJson()
        val obj = JSONObject(json)
        assertEquals(6, obj.length())
        assertTrue(obj.has("goal"))
        assertTrue(obj.has("lockedConstraints"))
        assertTrue(obj.has("touchedFiles"))
        assertTrue(obj.has("verifiedFacts"))
        assertTrue(obj.has("openFailures"))
        assertTrue(obj.has("nextAction"))
        // Sabit alan sırası (ham JSON üzerinde).
        val order = listOf("goal", "lockedConstraints", "touchedFiles", "verifiedFacts", "openFailures", "nextAction")
        val positions = order.map { json.indexOf("\"$it\"") }
        assertTrue("Alan sırası sabit olmalı: $positions", positions == positions.sorted())
        assertTrue(positions.all { it >= 0 })
    }

    @Test
    fun touchedFiles_areSortedByPath_andSummariesAreSingleLine() {
        val p =
            ModelHandoffPacket.create(
                goal = "g",
                touchedFiles =
                    listOf(
                        TouchedFile("z.kt", "çok\nsatırlı\nözet"),
                        TouchedFile("a.kt", "tek satır"),
                    ),
            )
        assertEquals(listOf("a.kt", "z.kt"), p.touchedFiles.map { it.path })
        assertTrue(p.touchedFiles.all { !it.summary.contains('\n') })
        assertEquals("çok satırlı özet", p.touchedFiles.first { it.path == "z.kt" }.summary)
    }

    @Test
    fun roundTrip_fromJson_toJson_isLosslessWithinBudget() {
        val p = sample()
        val restored = ModelHandoffPacket.fromJson(p.toJson())
        assertEquals(p, restored)
        assertEquals(p.toJson(), restored.toJson())
    }

    @Test
    fun toJson_isValidJson_andEscapesSpecialCharacters() {
        val p =
            ModelHandoffPacket.create(
                goal = "tırnak \" ve ters \\ bitti",
                nextAction = "satır1\nsatır2",
            )
        val json = p.toJson()
        val obj = JSONObject(json)
        assertEquals("tırnak \" ve ters \\ bitti", obj.getString("goal"))
        assertEquals("satır1 satır2", obj.getString("nextAction"))
        assertTrue("Tırnak kaçışlı olmalı", json.contains("\\\""))
        assertTrue("Ters bölü kaçışlı olmalı", json.contains("\\\\"))
        assertTrue("Ham yeni satır JSON'a sızmamalı", !json.contains('\n'))
    }

    @Test
    fun toJson_escapesControlCharacters() {
        val raw = ModelHandoffPacket(goal = "a\u0001b")
        val json = raw.toJson()
        assertTrue(json.contains("\\u0001"))
        assertEquals("a\u0001b", JSONObject(json).getString("goal"))
    }

    @Test
    fun create_redactsSecretsBeforeSerialization() {
        val p =
            ModelHandoffPacket.create(
                goal = "token=abc123supersecret ile bağlan",
                nextAction = "$fakeGhp kullan",
                sensitiveValues = listOf("abc123supersecret"),
            )
        val json = p.toJson()
        assertFalse(json.contains("abc123supersecret"))
        assertFalse(json.contains(fakeGhp))
        assertTrue(json.contains(HandoffRedactor.MASK))
    }

    @Test
    fun rawPacket_toJson_stillRedactsAndCapsDefensively() {
        val raw =
            ModelHandoffPacket(
                goal = fakeGhp,
                nextAction = "x".repeat(20_000),
            )
        val json = raw.toJson()
        assertFalse(json.contains(fakeGhp))
        assertTrue("Kanonik JSON 6000 karakteri aşmamalı: ${json.length}", json.length <= ModelHandoffPacket.MAX_CHARS)
    }

    @Test
    fun renderSummary_containsHeaderAndAllSections() {
        val summary = sample().renderSummary()
        assertTrue(summary.startsWith(HandoffRenderer.HEADER))
        assertTrue(summary.contains("GOAL:"))
        assertTrue(summary.contains("LOCKED:"))
        assertTrue(summary.contains("TOUCHED:"))
        assertTrue(summary.contains("VERIFIED:"))
        assertTrue(summary.contains("OPEN FAILURES"))
        assertTrue(summary.contains("NEXT:"))
        assertTrue(summary.length <= ModelHandoffPacket.MAX_CHARS)
    }

    @Test
    fun emptyPacket_serializesToCompactCanonicalJson() {
        val p = ModelHandoffPacket.create(goal = "")
        val obj = JSONObject(p.toJson())
        assertEquals(6, obj.length())
        assertEquals(0, obj.getJSONArray("touchedFiles").length())
        assertEquals(0, obj.getJSONArray("openFailures").length())
    }
}
