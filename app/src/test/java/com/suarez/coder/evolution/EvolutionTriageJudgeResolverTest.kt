package com.suarez.coder.evolution

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.RoleRoutingMatrix
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.ui.resolveEvolutionJudgeRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Evrim triage hakemi sağlayıcı bağlama testi.
 *
 * Sorun senaryosu: ana sohbet sağlayıcısı Qwen iken hakem modeli Gemini / NVIDIA NIM'e
 * aitse eski kod sabit `settings.provider` gönderdiği için çağrı patlıyordu.
 * `resolveEvolutionJudgeRef` doğru `(provider, model)` çiftini çözmeli;
 * `architectModel` ve `locked = true` kuralları asla ezilmemeli.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EvolutionTriageJudgeResolverTest {

    private fun qwenSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        return Settings(ctx).apply {
            provider = Provider.QWEN
            qwenKey = "qwen-key"
            qwenModel = "qwen3-coder-plus"
            geminiKey = "gem-key"
            nvidiaNimKey = "nvapi-key"
            roleRoutingMatrix = RoleRoutingMatrix()
            draftJudgeModel = ""
        }
    }

    @Test
    fun `blank judge model with locked gemini verifier resolves gemini while main provider is qwen`() {
        val s = qwenSettings()
        s.setRoleBinding(
            AgentRole.VERIFIER,
            RoleEndpointBinding(Provider.GEMINI, "gemini-2.5-flash", locked = true),
        )

        val ref = resolveEvolutionJudgeRef(s)

        assertEquals(Provider.GEMINI, ref.provider)
        assertEquals("gemini-2.5-flash", ref.model)
        // Kilitli VERIFIER bağlaması ve ana sağlayıcı ayarı değişmeden korunur.
        assertTrue(s.isRoleLocked(AgentRole.VERIFIER))
        assertEquals(Provider.QWEN, s.provider)
    }

    @Test
    fun `bare judge model binds to nim verifier provider instead of qwen`() {
        val s = qwenSettings()
        s.setRoleBinding(
            AgentRole.VERIFIER,
            RoleEndpointBinding(Provider.NVIDIA_NIM, "meta/llama-3.1-70b-instruct", locked = true),
        )
        s.draftJudgeModel = "meta/llama-3.1-70b-instruct"

        val ref = resolveEvolutionJudgeRef(s)

        assertEquals(Provider.NVIDIA_NIM, ref.provider)
        assertEquals("meta/llama-3.1-70b-instruct", ref.model)
    }

    @Test
    fun `explicit provider-prefixed judge model wins over main provider`() {
        val s = qwenSettings()
        s.draftJudgeModel = "gemini/gemini-2.5-flash"

        val ref = resolveEvolutionJudgeRef(s)

        assertEquals(ModelRef(Provider.GEMINI, "gemini-2.5-flash"), ref)
    }

    @Test
    fun `blank judge model falls back to planner when verifier key is missing`() {
        val s = qwenSettings()
        s.geminiKey = ""
        s.setRoleBinding(
            AgentRole.VERIFIER,
            RoleEndpointBinding(Provider.GEMINI, "gemini-2.5-flash", locked = true),
        )
        s.setRoleBinding(
            AgentRole.PLANNER,
            RoleEndpointBinding(Provider.NVIDIA_NIM, "nvidia/llama-3.3-nemotron-super-49b-v1.5", locked = false),
        )

        val ref = resolveEvolutionJudgeRef(s)

        assertEquals(Provider.NVIDIA_NIM, ref.provider)
        assertEquals("nvidia/llama-3.3-nemotron-super-49b-v1.5", ref.model)
    }

    @Test
    fun `blank judge model without any keyed role falls back to main provider and current model`() {
        val s = qwenSettings()
        s.geminiKey = ""
        s.nvidiaNimKey = ""

        val ref = resolveEvolutionJudgeRef(s)

        assertEquals(ModelRef(Provider.QWEN, s.currentModel), ref)
    }

    @Test
    fun `bare judge model without any keyed role keeps main provider`() {
        val s = qwenSettings()
        s.geminiKey = ""
        s.nvidiaNimKey = ""
        s.draftJudgeModel = "qwen3-max"

        val ref = resolveEvolutionJudgeRef(s)

        assertEquals(ModelRef(Provider.QWEN, "qwen3-max"), ref)
    }

    @Test
    fun `architect model and its lock are never touched by judge resolution`() {
        val s = qwenSettings()
        s.setRoleBinding(
            AgentRole.ARCHITECT,
            RoleEndpointBinding(Provider.GEMINI, "gemini-2.5-pro", locked = true),
        )
        val architectBefore = s.architectModel
        s.setRoleBinding(
            AgentRole.VERIFIER,
            RoleEndpointBinding(Provider.NVIDIA_NIM, "meta/llama-3.1-70b-instruct", locked = true),
        )

        val ref = resolveEvolutionJudgeRef(s)

        assertEquals(Provider.NVIDIA_NIM, ref.provider)
        assertEquals("meta/llama-3.1-70b-instruct", ref.model)
        assertEquals(architectBefore, s.architectModel)
        assertEquals("gemini/gemini-2.5-pro", s.architectModel)
        assertTrue(s.isRoleLocked(AgentRole.ARCHITECT))
    }
}
