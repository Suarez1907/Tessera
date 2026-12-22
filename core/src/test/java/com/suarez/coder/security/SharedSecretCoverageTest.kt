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

    /** Hidden code cannot be edited, and code that only names a credential holds nothing to hide. */
    @Test
    fun codeThatNamesACredentialStaysReadable() {
        for (line in listOf(
            "return f\"https://x-access-token:{gh_tok}@github.com/{repo}.git\"",
            "val url = \"https://x-access-token:\${token.trim()}@github.com/\$repo.git\"",
            "git clone https://user:\$GITHUB_TOKEN@github.com/a/b.git",
            "https://user:<password>@example.com",
            "url = \"https://user:%s@example.com\" % password",
            "API_KEY = os.environ.get(\"API_KEY\", \"\")",
            "API_KEY = os.environ[\"API_KEY\"]",
            "val API_KEY = BuildConfig.API_KEY",
            "const API_KEY = process.env.API_KEY;",
            "PASSWORD = getenv(\"PASSWORD\")",
            "val bearer = CredentialPoolManager.pickKey(name)",
            "The server uses Bearer authentication.",
        )) {
            assertEquals(line, InMemorySecretMasker().mask(line))
            assertFalse(line, SecretDetector.containsSecret(line))
            assertFalse(line, InMemorySecretMasker().containsRawSecret(line))
        }
    }

    @Test
    fun realValuesInTheSamePlacesAreStillHidden() {
        val hex = "a1b2c3d4" + "e5f6a7b8"
        val words = "correct-horse" + "-battery"
        for ((line, secret) in listOf(
            "https://x-access-token:$hex@github.com/a/b.git" to hex,
            "https://user:$words@example.com" to words,
            "API_KEY=$hex" to hex,
            "PASSWORD=$words" to words,
            "Authorization: Bearer $hex$hex" to hex,
            "Bearer $hex" to hex,
        )) {
            assertFalse(line, InMemorySecretMasker().mask(line).contains(secret))
        }
    }
}
