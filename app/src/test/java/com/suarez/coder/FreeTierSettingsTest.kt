package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.PersistentVpsRunnerClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FreeTierSettingsTest {
    private fun fresh(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        return Settings(ctx).apply {
            freeTierModeEnabled = false
            freeTierIncludeQwenFlatRate = false
            freeTierGeminiKeyIsFree = false
            freeTierCustomEndpointsJson = "[]"
            nvidiaNimKey = ""
            amdTokenLabKey = ""
            geminiKey = ""
            openrouterKey = ""
            qwenKey = ""
        }
    }

    @Test
    fun defaultsOffAndPoolEmptyWhenDisabled() {
        val s = fresh()
        assertFalse(s.freeTierModeEnabled)
        assertTrue(s.buildFreeTierPool().isEmpty())
        assertTrue(PersistentVpsRunnerClient.freeTierPoolPayloads(s).isEmpty())
    }

    @Test
    fun poolIncludesOnlyConfiguredFreeEndpoints() {
        val s = fresh()
        s.freeTierModeEnabled = true
        s.nvidiaNimKey = "nim-fake"
        s.amdTokenLabKey = "amd-fake"
        s.geminiKey = "gem-fake"
        s.qwenKey = "qwen-fake"
        // P2-5: Gemini and Qwen keys stay out until the user marks them as free.
        assertEquals(listOf("NVIDIA_NIM", "AMD_TOKENLAB"), s.buildFreeTierPool().map { it.provider })
        s.freeTierGeminiKeyIsFree = true
        s.freeTierIncludeQwenFlatRate = true
        val pool = s.buildFreeTierPool()
        assertEquals(listOf("NVIDIA_NIM", "AMD_TOKENLAB", "GEMINI", "QWEN"), pool.map { it.provider })
    }

    @Test
    fun customEndpointsParsedAsCustomFree() {
        val s = fresh()
        s.freeTierModeEnabled = true
        s.freeTierCustomEndpointsJson =
            """[{"id":"meta-muse","label":"Meta Muse","provider":"CUSTOM_FREE","model":"muse-ember-1.1","baseUrl":"https://api.meta.ai/v1","apiKey":"fake","rpmLimit":15,"tpmLimit":60000,"priority":10,"enabled":true}]"""
        val pool = s.buildFreeTierPool()
        assertEquals(1, pool.size)
        assertEquals("CUSTOM_FREE", pool[0].provider)
        assertEquals("muse-ember-1.1", pool[0].model)
    }

    @Test
    fun payloadOmitsFreeTierWhenDisabled() {
        val payload =
            PersistentVpsRunnerClient("https://vps.example", "tok").buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(repo = "o/r", baseBranch = "main", prompt = "x"),
            )
        assertFalse(payload.has("freeTierMode"))
        assertFalse(payload.has("freeTierPool"))
    }

    @Test
    fun payloadIncludesFreeTierWhenEnabled() {
        val payload =
            PersistentVpsRunnerClient("https://vps.example", "tok").buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    freeTierMode = true,
                    freeTierPool =
                        listOf(
                            PersistentVpsRunnerClient.FreePoolEndpointPayload(
                                id = "nim",
                                provider = "NVIDIA_NIM",
                                model = "m",
                                baseUrl = "https://x",
                                apiKey = "fake",
                            ),
                        ),
                ),
            )
        assertTrue(payload.optBoolean("freeTierMode"))
        assertEquals(1, payload.optJSONArray("freeTierPool").length())
    }
}
