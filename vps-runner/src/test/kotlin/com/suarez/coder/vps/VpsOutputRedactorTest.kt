package com.suarez.coder.vps

import org.json.JSONArray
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
    fun pathsOfTheServerAreHiddenAndTheOnesPeopleTalkAboutAreNot() {
        for (path in listOf("/opt/workspaces/worktrees/job-1/src/A.kt", "/root/.gradle/init.gradle", "/tmp/x.log", "/home/me/file.kt")) {
            assertEquals("bkz. [path], satır 3", VpsOutputRedactor.text("bkz. $path, satır 3"))
        }
        for (text in listOf(
            "Görevler `~/.gorev.json` dosyasında",
            "GET /api/users/1 ve /health",
            "src/**/Foo.kt ile **/home/screen.kt",
            "WORKDIR /usr/src/app, /etc/nginx/nginx.conf, /dev/null",
            "https://example.com/home/page",
        )) {
            assertEquals(text, VpsOutputRedactor.text(text))
        }
    }

    @Test
    fun onlyTheEventItselfNamesThePathsItMayShow() {
        val said = "/opt/app/chats/, /opt/app/chats. ve /opt/app/chats2"
        assertEquals("/opt/app/chats/, /opt/app/chats. ve [path]", VpsOutputRedactor.text(said, shown = setOf("/opt/app/chats")))
        val named = JSONArray().put("/opt/app/chats")
        val event = JSONObject().put("answer", said).put(VpsOutputRedactor.PROJECT_PATHS, named)
        assertEquals("/opt/app/chats/, /opt/app/chats. ve [path]", VpsOutputRedactor.json(event, emptyList()).getString("answer"))
        val inside = JSONObject().put("args", event)
        assertEquals("[path]/, [path] ve [path]", VpsOutputRedactor.json(inside, emptyList()).getJSONObject("args").getString("answer"))
    }

    @Test
    fun json_keys_are_preserved_and_secret_values_masked() {
        val json = JSONObject().put("ktlintAutoFormatted", true).put("githubToken", "ghp_zzzzzzzz12345678")
        val out = VpsOutputRedactor.json(json, emptyList())
        assertTrue(out.has("ktlintAutoFormatted"))
        assertEquals("***REDACTED***", out.getString("githubToken"))
    }

    @Test
    fun kotlin_bearer_variable_is_not_redacted_but_real_bearer_token_is() {
        val codeLine = "private val bearer = Regex(\"(?i)\\bbearer\\s+\")"
        assertEquals(codeLine, VpsOutputRedactor.text(codeLine))
        val realHeader = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload123456"
        val masked = VpsOutputRedactor.text(realHeader)
        assertFalse(masked.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(masked.contains("***REDACTED***"))
    }
}
