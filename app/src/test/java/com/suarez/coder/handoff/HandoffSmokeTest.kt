package com.suarez.coder.handoff

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * :app tarafı duman testi: ModelHandoffPacket (:core) Android uygulama sınıf yolunda
 * gerçek org.json ile sorunsuz serileştirilir, 6.000 karakter cap'i ve sır maskeleme korunur.
 * :app, :vps-runner ile aynı çekirdek paketi tüketir (applicationId / keystore / allowAutoMerge değişmez).
 */
class HandoffSmokeTest {
    @Test
    fun packet_roundTrips_onAppClasspath() {
        val p =
            ModelHandoffPacket.create(
                goal = "ChatScreen handoff bağla",
                lockedConstraints = listOf("allowAutoMerge=false", "applicationId com.suarez.coder değişmez"),
                touchedFiles = listOf(TouchedFile("app/src/main/java/com/suarez/coder/ui/ChatScreen.kt", "devir bloğu enjekte edildi")),
                verifiedFacts = listOf("testDebugUnitTest geçti"),
                openFailures = listOf(OpenFailure("gradle", "e: ChatScreen.kt:42: unresolved reference: handoff")),
                nextAction = "handoff çağrısını düzelt",
            )
        val json = p.toJson()
        assertEquals(6, JSONObject(json).length())
        assertEquals(p, ModelHandoffPacket.fromJson(json))
        assertTrue(json.length <= ModelHandoffPacket.MAX_CHARS)
    }

    @Test
    fun packet_redactsSecrets_andCapsOversizedInput() {
        val fakeSk = "sk-" + "fake-app-smoke-1234567890"
        val p =
            ModelHandoffPacket.create(
                goal = "apiKey=$fakeSk ile bağlan " + "g".repeat(20_000),
                nextAction = "devam " + "n".repeat(20_000),
                sensitiveValues = listOf(fakeSk),
            )
        val json = p.toJson()
        assertFalse(json.contains(fakeSk))
        assertTrue(json.contains(HandoffRedactor.MASK))
        assertTrue("Cap aşımı: ${json.length}", json.length <= ModelHandoffPacket.MAX_CHARS)
        assertTrue(p.renderSummary().length <= ModelHandoffPacket.MAX_CHARS)
    }

    @Test
    fun renderedSummary_isDeterministic_andHasHeader() {
        val p = ModelHandoffPacket.create(goal = "hedef", nextAction = "devam")
        assertEquals(p.renderSummary(), p.renderSummary())
        assertTrue(p.renderSummary().startsWith(HandoffRenderer.HEADER))
    }
}
