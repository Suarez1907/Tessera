package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsOutputRedactorTest {
    @Test
    fun live_secret_is_masked_in_text() {
        val out = VpsOutputRedactor.text("push failed for ghp_LiveToken123456", listOf("ghp_LiveToken123456"))
        assertFalse(out.contains("ghp_LiveToken123456"))
    }

    @Test
    fun short_secret_does_not_mangle_ordinary_text() {
        // Tek harflik model anahtarı metni bozmamalı; "k" harfi her yerde maskelenmemeli.
        val out = VpsOutputRedactor.text("ktlint ile otomatik düzeltildi", listOf("k"))
        assertEquals("ktlint ile otomatik düzeltildi", out)
    }

    @Test
    fun telemetry_label_with_token_counts_is_kept() {
        val out = VpsOutputRedactor.text("Token: 16.0k->520 (onbellek %86)")
        assertTrue(out.contains("Token: 16.0k->520"))
    }

    @Test
    fun key_value_credential_is_masked() {
        val out = VpsOutputRedactor.text("token=ghp_abcdef1234567890")
        assertFalse(out.contains("ghp_abcdef1234567890"))
        assertTrue(out.contains("***REDACTED***"))
    }

    @Test
    fun json_keys_are_preserved_and_secret_values_masked() {
        val json = JSONObject().put("ktlintAutoFormatted", true).put("githubToken", "ghp_zzzzzzzz12345678")
        val out = VpsOutputRedactor.json(json, emptyList())
        assertTrue(out.has("ktlintAutoFormatted"))
        assertEquals("***REDACTED***", out.getString("githubToken"))
    }
}
