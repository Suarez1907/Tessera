package com.suarez.coder.evolution

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.RoleBindingResolver
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EvolutionModelAnyProviderTest {
    private fun settings() = Settings(ApplicationProvider.getApplicationContext<android.app.Application>())

    @Test fun anyProviderCanBeTheEvolutionModel() {
        val s = settings().apply { evoModelRef = "qwen/qwen3-coder-plus" }
        val ref = EvolutionModel.refOf(s)
        assertEquals(Provider.QWEN, ref.provider)
        assertEquals("qwen3-coder-plus", ref.model)
        assertEquals(ref, RoleBindingResolver.legacyDefaultRef(s, AgentRole.EVOLUTION))
    }

    @Test fun blankKeepsTheOlderOpenRouterGeminiChoice() {
        val s = settings().apply { evoModelRef = ""; evoProvider = "GEMINI"; evoGeminiModel = "gemini-2.5-flash" }
        assertEquals(Provider.GEMINI, EvolutionModel.refOf(s).provider)
    }
}
