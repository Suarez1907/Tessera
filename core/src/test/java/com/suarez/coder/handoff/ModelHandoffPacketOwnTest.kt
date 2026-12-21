package com.suarez.coder.handoff

import com.suarez.coder.handoff.HandoffBudget.ellipsize
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelHandoffPacketOwnTest {
    private fun big(n: Int) = ModelHandoffPacket.create(
        goal = "önce-bu-hedef " + "g".repeat(9000),
        lockedConstraints = (1..n).map { "kural $it " + "x".repeat(400) },
        touchedFiles = (n downTo 1).map { TouchedFile("src/F$it.kt", "satır1\nsatır2 " + "y".repeat(500)) },
        verifiedFacts = (1..n).map { "fakt $it " + "z".repeat(300) },
        openFailures = (1..n).map { OpenFailure("gradle", "e: hata $it \"q\" \\ " + "w".repeat(300)) },
        nextAction = "sonra-bu-eylem " + "n".repeat(9000),
    )

    @Test fun capsAndDeterminism() {
        val p = big(200)
        val json = p.toJson()
        assertTrue(json.length <= ModelHandoffPacket.MAX_CHARS)
        assertEquals(6, JSONObject(json).length())
        assertEquals(json, big(200).toJson())
        assertTrue(p.goal.startsWith("önce-bu-hedef"))
        assertTrue(p.nextAction.startsWith("sonra-bu-eylem"))
        assertTrue(p.renderSummary().length <= 6000)
        assertTrue(p.lockedConstraints.isNotEmpty())
        val small = HandoffBudget.fit(p, 500).toJson()
        assertTrue(small.length <= 500)
        val restored = ModelHandoffPacket.fromJson(json)
        assertEquals(json, restored.toJson())
    }

    @Test fun emptyAndEscapes() {
        assertEquals(
            "{\"goal\":\"\",\"lockedConstraints\":[],\"touchedFiles\":[],\"verifiedFacts\":[],\"openFailures\":[],\"nextAction\":\"\"}",
            ModelHandoffPacket(goal = "").toJson(),
        )
        val p = ModelHandoffPacket.create(goal = "Türkçe hedef: çğıöşü ✓ \"a\\b\"\n\r\u0001", touchedFiles = listOf(TouchedFile("b", "çok\nsatırlı"), TouchedFile("a", "s")))
        val j = p.toJson()
        assertFalse(j.contains('\r')); assertFalse(j.contains('\n'))
        assertEquals(p.goal, ModelHandoffPacket.fromJson(j).goal)
        assertEquals("a", p.touchedFiles.first().path)
        assertEquals("çok satırlı", p.touchedFiles[1].summary)
        val s = p.renderSummary()
        listOf(HandoffRenderer.HEADER, "GOAL:", "LOCKED:", "TOUCHED:", "VERIFIED:", "OPEN FAILURES", "NEXT:").forEach { assertTrue(it, s.contains(it)) }
    }

    @Test fun redaction() {
        val ghp = "ghp_" + "A1b2C3d4E5".repeat(4).take(36)
        val pat = "github_pat_11ABCDEFG0123456789_abcdefghijklmnop"
        val sk = "sk-ant-api03-abcdefghijklmnopqrstuv"
        val aws = "AKIAIOSFODNN7EXAMPLE"
        val google = "AIzaSyD-abcdefghijklmnopqrstuvwxyz12345"
        val text = "a $ghp b $pat c $sk d $aws e $google\nAuthorization: Bearer abc.def-123456789xyz\n" +
            "-----BEGIN RSA PRIVATE KEY-----\nMIIBOgIBAAJxyz\n-----END RSA PRIVATE KEY-----\n" +
            "token=abc123 password: hunter2 apiKey=zzz999 mysecretvalue"
        val out = HandoffRedactor.redact(text, listOf("mysecret", "mysecretvalue"))
        listOf(ghp, pat, sk, aws, google, "MIIBOgIBAAJ", "abc123", "hunter2", "zzz999", "value").forEach { assertFalse(it, out.contains(it)) }
        assertTrue(out, out.contains("Bearer ${HandoffRedactor.MASK}"))
        assertTrue(out.contains("token=${HandoffRedactor.MASK}"))
        assertTrue(out.contains("password: ${HandoffRedactor.MASK}"))
        assertTrue(out.contains("apiKey=${HandoffRedactor.MASK}"))
        assertEquals(out, HandoffRedactor.redact(out, listOf("mysecret", "mysecretvalue")))
        val prose = "KIRMIZI ÇİZGİ: main dalına push yok. Test FAILED: expected:<2> but was:<3>. Use a bearer token for auth."
        assertEquals(prose, HandoffRedactor.redact(prose))
        assertFalse(HandoffRedactor.containsSecret(prose))
        val raw = ModelHandoffPacket(goal = "x $ghp", verifiedFacts = List(100) { "f".repeat(200) })
        assertFalse(raw.toJson().contains(ghp)); assertTrue(raw.toJson().length <= 6000)
    }

    @Test fun ellipsizeSurrogates() {
        val s = "😀".repeat(10)
        for (cap in 0..12) {
            val cut = s.ellipsize(cap)
            assertTrue(cut.length <= cap || cap >= s.length)
            assertTrue(cut.isEmpty() || !cut.last().isHighSurrogate())
            assertFalse(cut.dropLast(1).lastOrNull()?.isHighSurrogate() == true && cut.last() == '…')
        }
    }
}
