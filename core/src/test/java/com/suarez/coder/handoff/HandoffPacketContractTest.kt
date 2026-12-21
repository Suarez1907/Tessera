package com.suarez.coder.handoff

import com.suarez.coder.handoff.HandoffBudget.ellipsize
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffPacketContractTest {

    private fun big(n: Int) = ModelHandoffPacket.create(
        goal = "Fix the build",
        lockedConstraints = (1..n).map { "constraint $it " + "x".repeat(200) },
        touchedFiles = (1..n).map { TouchedFile("src/F$it.kt", "line1\nline2 " + "y".repeat(100)) },
        verifiedFacts = (1..n).map { "fact $it " + "z".repeat(300) },
        openFailures = (1..n).map { OpenFailure("gradle", "e: F$it.kt:1:1 Unresolved reference: q$it") },
        nextAction = "Run :core:test",
    )

    @Test
    fun emptyPacketJson() {
        assertEquals(
            """{"goal":"","lockedConstraints":[],"touchedFiles":[],"verifiedFacts":[],"openFailures":[],"nextAction":""}""",
            ModelHandoffPacket(goal = "").toJson(),
        )
    }

    @Test
    fun capAndDeterminism() {
        val a = big(200)
        assertTrue(a.toJson().length <= 6_000)
        assertTrue(a.renderSummary().length <= 6_000)
        assertEquals(a.toJson(), big(200).toJson())
        assertEquals("Fix the build", a.goal)
        assertEquals("Run :core:test", a.nextAction)
        val small = HandoffBudget.fit(a, 500)
        assertTrue(small.canonicalJson().length <= 500)
        assertTrue(small.goal.isNotEmpty())
        val hugeGoal = ModelHandoffPacket.create(goal = "g".repeat(20_000), nextAction = "n".repeat(20_000))
        assertTrue(hugeGoal.toJson().length <= 6_000)
        assertTrue(hugeGoal.goal.startsWith("ggg") && hugeGoal.nextAction.startsWith("nnn"))
    }

    @Test
    fun fittingUnchangedAndRoundTrip() {
        val p = ModelHandoffPacket.create(
            goal = "Ünicode ✓ 😀 \"q\" \\ \u0001",
            touchedFiles = listOf(TouchedFile("b.kt", "x"), TouchedFile("./a.kt", "multi\r\nline")),
            openFailures = listOf(OpenFailure("ci", "expected:<1> but was:<2>")),
            nextAction = "go",
        )
        assertSame(p, HandoffBudget.fit(p))
        assertEquals(listOf("a.kt", "b.kt"), p.touchedFiles.map { it.path })
        assertEquals("multi line", p.touchedFiles[0].summary)
        val json = p.toJson()
        assertTrue(json.contains("\\u0001") && json.contains("😀") && !json.contains("\r"))
        assertEquals(p, ModelHandoffPacket.fromJson(json))
        assertEquals(json, ModelHandoffPacket.fromJson(json).toJson())
        val o = JSONObject(json)
        assertEquals(p.goal, o.getString("goal"))
        assertEquals(6, o.length())
        assertTrue(p.renderSummary().startsWith(HandoffRenderer.HEADER))
    }

    @Test
    fun redaction() {
        val tok = "ghp_" + "a1".repeat(18)
        val p = ModelHandoffPacket.create(goal = "push with $tok", verifiedFacts = listOf("db pw is hunter22x"),
            sensitiveValues = listOf("hunter22x"))
        assertFalse(p.toJson().contains(tok)); assertFalse(p.toJson().contains("hunter22x"))
        val raw = ModelHandoffPacket(goal = "Authorization: Bearer abcdefghijklmnop", nextAction = "x".repeat(9000))
        assertFalse(raw.toJson().contains("abcdefghijklmnop"))
        assertTrue(raw.toJson().length <= 6_000)
        val text = "API_KEY=abc123def password: \"s3cret\" -----BEGIN RSA PRIVATE KEY-----\nMIIE\n-----END RSA PRIVATE KEY-----"
        val once = HandoffRedactor.redact(text)
        assertEquals(once, HandoffRedactor.redact(once))
        assertFalse(once.contains("abc123def") || once.contains("s3cret") || once.contains("MIIE"))
        val prose = "The password reset flow failed; token refresh works.\ne: file:///a/B.kt:3:5 Unresolved reference: token\nexpected:<1> but was:<2>"
        assertEquals(prose, HandoffRedactor.redact(prose))
        assertFalse(HandoffRedactor.containsSecret(prose))
        assertEquals("x ${HandoffRedactor.MASK} y", HandoffRedactor.redact("x abcdef y", listOf("abc", "abcdef")))
    }

    @Test
    fun ellipsizeSurrogates() {
        val s = "ab😀cd"
        val e = s.ellipsize(4)
        assertTrue(e.length <= 4)
        assertFalse(Character.isHighSurrogate(e[e.length - 2]))
    }
}
