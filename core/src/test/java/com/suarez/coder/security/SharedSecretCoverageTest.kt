package com.suarez.coder.security

import com.suarez.coder.harness.SecurityScanner
import com.suarez.coder.prompt.InMemorySecretMasker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every scanner and masker sees the shared credential shapes, not just its own short list. */
class SharedSecretCoverageTest {
    private val aws = "AKIA" + "QWERTYUIOPASDFGH"
    private val stripe = "sk_live_" + "a1B2c3D4e5F6g7H8i9J0"
    private val jwt = "eyJ" + "hbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"

    @Test
    fun maskerHidesSharedShapesAndRestoresThem() {
        val m = InMemorySecretMasker()
        val text = "aws=$aws stripe $stripe jwt $jwt"
        val masked = m.mask(text)
        assertFalse(masked.contains(aws))
        assertFalse(masked.contains(stripe))
        assertFalse(masked.contains(jwt))
        assertFalse(m.containsRawSecret(masked))
        assertEquals(text, m.restoreForLocalExecution(masked, authorized = true))
        assertEquals(masked, m.mask(masked))
    }

    @Test
    fun gateFlagsAnAddedStripeKey() {
        val hits = SecurityScanner.scanText("src/Pay.kt", "", "val k = \"$stripe\"")
        assertTrue(hits.any { it.kind == "secret" })
    }

    @Test
    fun gateIgnoresPlaceholders() {
        val hits = SecurityScanner.scanText("src/Pay.kt", "", "val k = \"sk_live_example_placeholder_value\"")
        assertTrue(hits.none { it.kind == "secret" && it.detail == "gizli anahtar kalıbı" })
    }
}
