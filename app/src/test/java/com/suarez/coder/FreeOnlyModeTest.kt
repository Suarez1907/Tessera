package com.suarez.coder

import com.suarez.coder.agent.Agent
import com.suarez.coder.cost.Pricing
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ModelRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FreeOnlyModeTest {

    private fun newSettings(): Settings = Settings(RuntimeEnvironment.getApplication()).apply {
        freeOnlyMode = false
        openrouterKey = "or-test-key"
        geminiKey = "gem-test-key"
        architectModel = "gemini/gemini-2.5-pro"
        editorModel = "gemini/gemini-2.5-flash"
        freeArchitectModel = "openrouter/qwen/qwen3-coder:free"
        freeEditorModel = "openrouter/meta-llama/llama-3.3-70b-instruct:free"
        modelCatalog = listOf(
            "gemini/gemini-2.5-pro",
            "openrouter/qwen/qwen3-coder:free",
            "openrouter/meta-llama/llama-3.3-70b-instruct:free",
        )
    }

    @Test
    fun pricingDetectsFreeAndPaidModels() {
        assertTrue(Pricing.isFreeModel("openrouter/qwen/qwen3-coder:free"))
        assertTrue(Pricing.isFreeModel("meta-llama/llama-3.3-70b-instruct:free"))
        assertFalse(Pricing.isFreeModel("gemini/gemini-2.5-pro"))
        assertFalse(Pricing.isFreeModel("deepseek/deepseek-chat"))
        assertFalse(Pricing.isFreeModel("unknown/custom-model"))
    }

    @Test
    fun freeOnlyPreservesPaidSettingsAndSelectsFreeModels() {
        val s = newSettings()
        val agent = Agent(s)

        s.freeOnlyMode = true

        // Paralı seçimler korunur
        assertEquals("gemini/gemini-2.5-pro", s.architectModel)
        assertEquals("gemini/gemini-2.5-flash", s.editorModel)

        // Çözümlenen modeller yalnızca ücretsizdir
        assertTrue(Pricing.isFreeModel(agent.architectRef().model))
        assertTrue(Pricing.isFreeModel(agent.editorRef().model))
        assertTrue(Pricing.isFreeModel(agent.singleRef().model))
        assertTrue(Pricing.isFreeModel(agent.lockedArchitectRef().model))
        assertEquals("qwen/qwen3-coder:free", agent.architectRef().model)
        assertEquals("meta-llama/llama-3.3-70b-instruct:free", agent.editorRef().model)

        // Kapatılınca eski paralı modeller geri gelir
        s.freeOnlyMode = false
        assertEquals("gemini-2.5-pro", agent.architectRef().model)
        assertEquals("gemini-2.5-flash", agent.editorRef().model)
    }

    @Test
    fun firewallBlocksPaidClientInFreeOnlyMode() {
        val s = newSettings().apply { freeOnlyMode = true }
        val agent = Agent(s)

        try {
            agent.client(ModelRef(Provider.GEMINI, "gemini-2.5-pro"))
            fail("Paralı model engellenmeliydi")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("engellendi"))
        }

        val freeClient = agent.client(ModelRef(Provider.OPENROUTER, "qwen/qwen3-coder:free"))
        assertNotNull(freeClient)
    }
}
