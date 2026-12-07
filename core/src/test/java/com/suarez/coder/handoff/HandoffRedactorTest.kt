package com.suarez.coder.handoff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sır maskeleme: kalıplar, atamalar, birebir değerler, idempotentlik. Yalnızca sahte dizeler. */
class HandoffRedactorTest {

    @Test
    fun masksKnownTokenPatterns() {
        val fakeGhp = "ghp_" + "A1b2C3d4".repeat(5)
        val fakePat = "github_pat_" + "Z9y8X7w6".repeat(4)
        val fakeSk = "sk-" + "abcd1234efgh5678"
        val fakeAws = "AKIA" + "IOSFODNN7EXAMPLE"
        val fakeGoogle = "AIza" + "SyD1234567890abcdefghijklmnop"
        val text = listOf(fakeGhp, fakePat, fakeSk, fakeAws, fakeGoogle).joinToString(" ")
        val redacted = HandoffRedactor.redact(text)
        assertFalse(redacted.contains(fakeGhp))
        assertFalse(redacted.contains(fakePat))
        assertFalse(redacted.contains(fakeSk))
        assertFalse(redacted.contains(fakeAws))
        assertFalse(redacted.contains(fakeGoogle))
        assertTrue(redacted.contains(HandoffRedactor.MASK))
    }

    @Test
    fun masksBearerAndPrivateKey() {
        val bearerToken = "x".repeat(32)
        val bearer = "Bearer $bearerToken"
        val key = "-----BEGIN RSA PRIVATE KEY-----\nMIIBOgIBAAJ\n-----END RSA PRIVATE KEY-----"
        val out = HandoffRedactor.redact("Authorization: $bearer\n$key")
        assertFalse(out.contains(bearerToken))
        assertFalse(out.contains("MIIBOgIBAAJ"))
        assertTrue(out.contains("Bearer ${HandoffRedactor.MASK}"))
    }

    @Test
    fun masksKeyValueAssignments() {
        val out = HandoffRedactor.redact("token=abc123 password: hunter2 apiKey=\"xyz987\" secret=shhh")
        assertTrue(out.contains("token=${HandoffRedactor.MASK}"))
        assertTrue(out.contains("password: ${HandoffRedactor.MASK}"))
        assertTrue(out.contains("apiKey=${HandoffRedactor.MASK}"))
        assertTrue(out.contains("secret=${HandoffRedactor.MASK}"))
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("hunter2"))
        assertFalse(out.contains("xyz987"))
        assertFalse(out.contains("shhh"))
    }

    @Test
    fun masksExactSensitiveValuesEvenWithoutPattern() {
        val custom = "my-custom-internal-credential-42"
        val out = HandoffRedactor.redact("hedef $custom ile bağlan", sensitiveValues = listOf(custom))
        assertFalse(out.contains(custom))
        assertTrue(out.contains(HandoffRedactor.MASK))
    }

    @Test
    fun doesNotMaskOrdinaryProseOrRedLines() {
        val text = "allowAutoMerge=false; applicationId com.suarez.coder değişmez; main dalına push yok"
        assertEquals(text, HandoffRedactor.redact(text))
    }

    @Test
    fun redactionIsIdempotent() {
        val text = "token=abc123 " + ("ghp_" + "a".repeat(36)) + " Bearer " + "x".repeat(32) + " apiKey=qqq111"
        val once = HandoffRedactor.redact(text)
        val twice = HandoffRedactor.redact(once)
        assertEquals(once, twice)
        assertFalse(HandoffRedactor.containsSecret(once))
    }

    @Test
    fun longerExactValuesAreMaskedFirst() {
        val short = "secretvalue"
        val long = "secretvalue-extended-suffix"
        val out = HandoffRedactor.redact("x $long y", sensitiveValues = listOf(short, long))
        assertFalse(out.contains(long))
        assertFalse(out.contains(short))
    }
}
