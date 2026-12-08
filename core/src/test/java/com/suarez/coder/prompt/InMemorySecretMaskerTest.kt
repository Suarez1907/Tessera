package com.suarez.coder.prompt

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InMemorySecretMaskerTest {
    @Test
    fun replacesDetectedAndKnownSecretsDeterministicallyAndSupportsAuthorizedRestore() {
        val rawGh = "ghp_" + "SecretAlphaBetaGamma12345"
        val rawAnt = "sk-ant-" + "api03-SecretClaudeKey999999"
        val rawBearer = "tokBearer" + "ValueSecret777888"
        val masker = InMemorySecretMasker(knownSecrets = listOf(rawGh))

        val input = "GITHUB_TOKEN=$rawGh\nAuthorization: Bearer $rawBearer\nkey=$rawAnt\nagain=$rawGh"
        val masked = masker.mask(input)

        assertFalse(masked.contains(rawGh))
        assertFalse(masked.contains(rawBearer))
        assertFalse(masked.contains(rawAnt))
        assertTrue(masked.contains("__TESSERA_SECRET_1__"))
        assertTrue(masked.contains("Authorization: Bearer __TESSERA_SECRET_"))

        // Same raw secret receives the exact same placeholder across turns and calls.
        val maskedSecondCall = masker.mask("reuse=$rawGh")
        val p1 = Regex("""__TESSERA_SECRET_\d+__""").find(maskedSecondCall)?.value
        assertEquals("GITHUB_TOKEN=$p1", masked.lineSequence().first())

        // Idempotent when called repeatedly on already masked output.
        assertEquals(masked, masker.mask(masked))

        // Unauthorized callers cannot restore; authorized local execution restores exact secret.
        assertEquals(masked, masker.restoreForLocalExecution(masked, authorized = false))
        assertEquals(input, masker.restoreForLocalExecution(masked, authorized = true))

        // toString() must never leak secret values
        val desc = masker.toString()
        assertFalse(desc.contains(rawGh))
        assertFalse(desc.contains(rawAnt))
    }

    @Test
    fun maskAppendOnlyMessagesNeverMutatesImmutableKvCachePrefix() {
        val leakedInPrefix = "sk-proj-" + "PrefixStableSecret987654"
        val leakedInTool = "nvapi-" + "RuntimeLeakedToken1234567890"
        val masker = InMemorySecretMasker()

        val sys = JSONObject().put("role", "system").put("content", "Static prefix $leakedInPrefix")
        val initialUser = JSONObject().put("role", "user").put("content", "Fix bug in Foo.kt")
        val toolResult = JSONObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "env=$leakedInTool")
        val originalMessages = listOf(sys, initialUser, toolResult)

        val outgoing = masker.maskAppendOnlyMessages(originalMessages, immutablePrefixCount = 2)

        // Prefix indices 0..1 stay byte-identical (KV-cache invariance).
        assertEquals(sys.toString(), outgoing[0].toString())
        assertEquals(initialUser.toString(), outgoing[1].toString())

        // Tail index 2 is masked deterministically without mutating the source object.
        assertFalse(outgoing[2].getString("content").contains(leakedInTool))
        assertTrue(outgoing[2].getString("content").contains("__TESSERA_SECRET_1__"))
        assertTrue(toolResult.getString("content").contains(leakedInTool))

        masker.wipe()
        assertEquals(0, masker.maskedSecretCount())
        assertEquals(outgoing[2].getString("content"), masker.restoreForLocalExecution(outgoing[2].getString("content"), authorized = true))
    }
}
