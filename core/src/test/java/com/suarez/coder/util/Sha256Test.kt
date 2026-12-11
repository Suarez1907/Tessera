package com.suarez.coder.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

class Sha256Test {
    private fun reference(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun matchesTheOldFormatByteForByte() {
        for (s in listOf("", "a", "Türkçe ğüşıöç", "x".repeat(10_000), "\u0000￿")) {
            assertEquals(reference(s.toByteArray(Charsets.UTF_8)), Sha256.hex(s))
        }
        val raw = ByteArray(256) { it.toByte() }
        assertEquals(reference(raw), Sha256.hex(raw))
    }

    @Test
    fun knownVector() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Sha256.hex("abc"))
    }
}
