package com.suarez.coder.edge.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceSecretMaskerTest {

    // Fake secrets are assembled at runtime so no literal token sits in the source for secret scanners to flag.
    private fun ghp() = "gh" + "p_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8"
    private fun githubPat() = "github" + "_pat_" + "11ABCDEFG0_abcdefghijklmnopqrstuvwxyz"
    private fun googleKey() = "AI" + "za" + "SyD-9f8e7d6c5b4a3210zyxwvutsrqponmlk"
    private fun geminiAq() = "AQ" + ".Ab8RN6Kx1_vQ0pZ9mLwYtRsUe3aXcVbN"
    private fun anthropicKey() = "sk-" + "ant-api03-AbCdEf0123456789xyzXYZ"
    private fun openAiKey() = "sk-" + "proj-0123456789abcdefABCDEF"
    private fun awsKey() = "AK" + "IA" + "IOSFODNN7EXAMPLE"
    private fun slackToken() = "xox" + "b-" + "1234567890-abcdefghijk"
    private fun pemBlock(body: String) =
        "-----BEGIN " + "RSA PRIVATE KEY-----\n" + body + "\n-----END " + "RSA PRIVATE KEY-----"

    private val R = OnDeviceSecretMasker.REDACTED

    @Test fun masksGitHubClassicToken() {
        val r = OnDeviceSecretMasker.mask("token: ${ghp()} kullan")
        assertFalse(r.maskedText.contains(ghp()))
        assertTrue(r.maskedText.contains(R))
        assertEquals(1, r.redactedCount)
        assertEquals(setOf(SecretCategory.GITHUB_TOKEN), r.detectedCategories)
    }

    @Test fun masksFineGrainedGitHubPat() {
        val r = OnDeviceSecretMasker.mask("pat=${githubPat()}")
        assertEquals("pat=$R", r.maskedText)
        assertFalse(r.maskedText.contains("github_pat_"))
        assertEquals(setOf(SecretCategory.GITHUB_TOKEN), r.detectedCategories)
    }

    @Test fun masksGoogleAndGeminiKeys() {
        val r = OnDeviceSecretMasker.mask("${googleKey()} ve ${geminiAq()}")
        assertEquals(2, r.redactedCount)
        assertEquals(setOf(SecretCategory.GOOGLE_KEY), r.detectedCategories)
        assertFalse(r.maskedText.contains("AIza"))
        assertFalse(r.maskedText.contains("AQ."))
    }

    @Test fun masksOpenAiAndAnthropicKeys() {
        val r = OnDeviceSecretMasker.mask("${anthropicKey()} / ${openAiKey()}")
        assertEquals(2, r.redactedCount)
        assertEquals(setOf(SecretCategory.LLM_API_KEY), r.detectedCategories)
        assertEquals("$R / $R", r.maskedText)
    }

    @Test fun masksAwsAccessKey() {
        val r = OnDeviceSecretMasker.mask("aws=${awsKey()}")
        assertEquals("aws=$R", r.maskedText)
        assertEquals(setOf(SecretCategory.AWS_KEY), r.detectedCategories)
    }

    @Test fun masksSlackToken() {
        val r = OnDeviceSecretMasker.mask(slackToken())
        assertEquals(R, r.maskedText)
        assertEquals(setOf(SecretCategory.SLACK_TOKEN), r.detectedCategories)
    }

    @Test fun masksMultiLinePemBlockWhole() {
        val pem = pemBlock("MIIEpAIBAAKCAQEAabc\nxyz123\n")
        val r = OnDeviceSecretMasker.mask("önce\n$pem\nsonra")
        assertEquals("önce\n$R\nsonra", r.maskedText)
        assertEquals(1, r.redactedCount)
        assertEquals(setOf(SecretCategory.PRIVATE_KEY), r.detectedCategories)
    }

    @Test fun unterminatedPemBlockIsRedactedToEnd() {
        val r = OnDeviceSecretMasker.mask("-----BEGIN " + "PRIVATE KEY-----\nMIIabc\nkalan satır")
        assertEquals(R, r.maskedText)
        assertEquals(setOf(SecretCategory.PRIVATE_KEY), r.detectedCategories)
    }

    @Test fun bearerTokenKeepsPrefix() {
        val r = OnDeviceSecretMasker.mask("Authorization: Bearer abcdef1234567890XYZ==")
        assertEquals("Authorization: Bearer $R", r.maskedText)
        assertEquals(setOf(SecretCategory.BEARER_TOKEN), r.detectedCategories)
    }

    @Test fun passwordAssignmentKeepsKeyName() {
        val r = OnDeviceSecretMasker.mask("password=hunter22secret")
        assertEquals("password=$R", r.maskedText)
        assertEquals(setOf(SecretCategory.CREDENTIAL_ASSIGNMENT), r.detectedCategories)
    }

    @Test fun quotedApiKeyAssignmentKeepsQuote() {
        val r = OnDeviceSecretMasker.mask("api_key: \"zzqq9988776655\"")
        assertEquals("api_key: \"$R\"", r.maskedText)
        assertEquals(1, r.redactedCount)
    }

    @Test fun tokenAndPwdWordsAloneAreNotTreatedAsCredentials() {
        val text = "token = nextToken() ve pwd: /projects/sandbox"
        val r = OnDeviceSecretMasker.mask(text)
        assertEquals(text, r.maskedText)
        assertEquals(0, r.redactedCount)
    }

    @Test fun credentialRuleDoesNotDoubleCountAlreadyMaskedValue() {
        val r = OnDeviceSecretMasker.mask("password=${ghp()}")
        assertEquals("password=$R", r.maskedText)
        assertEquals(1, r.redactedCount)
        assertEquals(setOf(SecretCategory.GITHUB_TOKEN), r.detectedCategories)
    }

    @Test fun countsEverySecretInOneText() {
        val text = "${ghp()}\n${awsKey()}\nBearer abcdefghijklmnop1234"
        val r = OnDeviceSecretMasker.mask(text)
        assertEquals(3, r.redactedCount)
        assertEquals(
            setOf(SecretCategory.GITHUB_TOKEN, SecretCategory.AWS_KEY, SecretCategory.BEARER_TOKEN),
            r.detectedCategories,
        )
    }

    @Test fun maskingIsIdempotent() {
        val once = OnDeviceSecretMasker.mask("${ghp()} ve ${awsKey()}")
        val twice = OnDeviceSecretMasker.mask(once.maskedText)
        assertEquals(once.maskedText, twice.maskedText)
        assertEquals(0, twice.redactedCount)
        assertTrue(twice.detectedCategories.isEmpty())
    }

    @Test fun cleanTurkishTextPassesUnchanged() {
        val text = "Kullanıcı ayarları ekranına karanlık mod düğmesi ekle. task-runner ve sk-learn kullanma."
        val r = OnDeviceSecretMasker.mask(text)
        assertEquals(text, r.maskedText)
        assertEquals(0, r.redactedCount)
        assertTrue(r.detectedCategories.isEmpty())
    }

    @Test fun proseAboutBearerDoesNotMatch() {
        val text = "Bearer authentication is documented"
        assertEquals(text, OnDeviceSecretMasker.mask(text).maskedText)
    }

    @Test fun emptyInputIsSafe() {
        val r = OnDeviceSecretMasker.mask("")
        assertEquals("", r.maskedText)
        assertEquals(0, r.redactedCount)
        assertTrue(r.detectedCategories.isEmpty())
    }

    @Test fun badgeTextShowsCountOnlyWhenMasked() {
        val masked = OnDeviceSecretMasker.mask("${ghp()} ${awsKey()}")
        assertEquals("2 gizli anahtar maskelendi", masked.badgeTr())
        assertNull(OnDeviceSecretMasker.mask("temiz metin").badgeTr())
    }

    @Test fun categoriesHaveTurkishLabels() {
        assertEquals("GitHub erişim anahtarı", SecretCategory.GITHUB_TOKEN.labelTr)
        assertEquals("Özel anahtar (PEM)", SecretCategory.PRIVATE_KEY.labelTr)
    }
}
