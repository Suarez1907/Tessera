package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.Settings
import com.suarez.coder.evolution.EvolutionEngine
import com.suarez.coder.evolution.SelfManager
import com.suarez.coder.llm.AnthropicClient
import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.mesh.ConfidenceGatedRouter
import com.suarez.coder.mesh.CrossModelDiffVerifier
import com.suarez.coder.repair.SelfHealingLadder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoleBindingResolverTest {

    private fun configuredSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        return Settings(ctx).apply {
            geminiKey = "gem-key"
            deepseekKey = "ds-key"
            openrouterKey = "or-key"
            anthropicKey = "ant-key"
            qwenKey = "qwen-key"
            nvidiaNimKey = "nvapi-key"
            roleRoutingMatrix = com.suarez.coder.data.RoleRoutingMatrix()
        }
    }

    @Test
    fun `simultaneous multi-provider resolution builds isolated clients per role`() {
        val s = configuredSettings()
        s.setRoleBinding(AgentRole.ARCHITECT, RoleEndpointBinding(Provider.GEMINI, "gemini-2.5-pro", effortOverride = "high", locked = true))
        s.setRoleBinding(AgentRole.IMPLEMENTER, RoleEndpointBinding(Provider.QWEN, "qwen3-coder-plus", effortOverride = "low", locked = true))
        s.setRoleBinding(AgentRole.AGENT, RoleEndpointBinding(Provider.NVIDIA_NIM, "nvidia/llama-3.3-nemotron-super-49b-v1.5", locked = true))
        s.setRoleBinding(AgentRole.PLANNER, RoleEndpointBinding(Provider.DEEPSEEK, "deepseek-reasoner", locked = false))
        s.setRoleBinding(AgentRole.VERIFIER, RoleEndpointBinding(Provider.ANTHROPIC, "claude-sonnet-4-6", locked = true))
        s.setRoleBinding(AgentRole.EVOLUTION, RoleEndpointBinding(Provider.OPENROUTER, "nvidia/nemotron-3-ultra:free", locked = true))

        val arch = RoleBindingResolver.resolve(s, AgentRole.ARCHITECT)
        val impl = RoleBindingResolver.resolve(s, AgentRole.IMPLEMENTER)
        val agentRole = RoleBindingResolver.resolve(s, AgentRole.AGENT)
        val planner = RoleBindingResolver.resolve(s, AgentRole.PLANNER)
        val verifier = RoleBindingResolver.resolve(s, AgentRole.VERIFIER)
        val evo = RoleBindingResolver.resolve(s, AgentRole.EVOLUTION)

        assertEquals(Provider.GEMINI, arch.ref.provider)
        assertEquals("gem-key", arch.apiKey)
        assertEquals("high", arch.effortOverride)

        assertEquals(Provider.QWEN, impl.ref.provider)
        assertEquals("qwen-key", impl.apiKey)
        assertEquals(s.qwenBaseUrl, impl.baseUrl)

        assertEquals(Provider.NVIDIA_NIM, agentRole.ref.provider)
        assertEquals("nvapi-key", agentRole.apiKey)
        assertEquals(s.nvidiaNimBaseUrl, agentRole.baseUrl)

        assertEquals(Provider.DEEPSEEK, planner.ref.provider)
        assertEquals(Provider.ANTHROPIC, verifier.ref.provider)
        assertEquals(Provider.OPENROUTER, evo.ref.provider)

        assertTrue(RoleBindingResolver.buildClient(s, arch.ref) is GeminiClient)
        assertTrue(RoleBindingResolver.buildClient(s, impl.ref) is OpenAiCompatClient)
        assertTrue(RoleBindingResolver.buildClient(s, agentRole.ref) is OpenAiCompatClient)
        assertTrue(RoleBindingResolver.buildClient(s, verifier.ref) is AnthropicClient)

        val liveAgent = Agent(s)
        assertEquals("gemini/gemini-2.5-pro", liveAgent.architectRef().key)
        assertEquals("qwen/qwen3-coder-plus", liveAgent.editorRef().key)
        assertEquals("nvidia_nim/nvidia/llama-3.3-nemotron-super-49b-v1.5", liveAgent.singleRef().key)
        assertEquals("deepseek/deepseek-reasoner", liveAgent.plannerRef().key)
        assertEquals("anthropic/claude-sonnet-4-6", liveAgent.verifierRef().key)
    }

    @Test
    fun `locked roles cannot be overridden by routers, self-manager, ladder, or diff verifier`() = runBlocking {
        val s = configuredSettings()
        s.architectMode = true
        s.learnedRouting = true
        s.ctgExperiments = true
        s.modelPool = listOf("deepseek/deepseek-chat", "openrouter/qwen/qwen3-coder:free", "gemini/gemini-2.5-flash")
        s.escalationChain = "deepseek/deepseek-chat\nanthropic/claude-sonnet-4-6"
        s.setRoleBinding(AgentRole.ARCHITECT, RoleEndpointBinding(Provider.GEMINI, "gemini-2.5-pro", locked = true))
        s.setRoleBinding(AgentRole.IMPLEMENTER, RoleEndpointBinding(Provider.QWEN, "qwen3-coder-plus", locked = true))
        s.setRoleBinding(AgentRole.AGENT, RoleEndpointBinding(Provider.NVIDIA_NIM, "nvidia/llama-3.3-nemotron-super-49b-v1.5", locked = true))
        s.setRoleBinding(AgentRole.VERIFIER, RoleEndpointBinding(Provider.ANTHROPIC, "claude-haiku-4-5", locked = true))

        // 1. RoleBindingResolver refuses candidateOverride when locked = true
        val archResolved = RoleBindingResolver.resolve(s, AgentRole.ARCHITECT, candidateOverride = ModelRef(Provider.DEEPSEEK, "deepseek-chat"))
        assertEquals("gemini/gemini-2.5-pro", archResolved.ref.key)
        val implResolved = RoleBindingResolver.resolve(s, AgentRole.IMPLEMENTER, candidateOverride = ModelRef(Provider.DEEPSEEK, "deepseek-chat"))
        assertEquals("qwen/qwen3-coder-plus", implResolved.ref.key)

        // 2. ConfidenceGatedRouter refuses to override locked roles or force-switch locked AGENT
        assertFalse(ConfidenceGatedRouter.maySwitchToArchitect(s.roleRoutingMatrix, AgentRole.AGENT))
        val enforced = ConfidenceGatedRouter.enforceRoleLocks(
            s.roleRoutingMatrix,
            mapOf(
                AgentRole.ARCHITECT to ModelRef(Provider.DEEPSEEK, "deepseek-chat"),
                AgentRole.IMPLEMENTER to ModelRef(Provider.OPENROUTER, "x/y:free"),
            ),
        )
        assertEquals("gemini/gemini-2.5-pro", enforced[AgentRole.ARCHITECT]?.key)
        assertEquals("qwen/qwen3-coder-plus", enforced[AgentRole.IMPLEMENTER]?.key)

        // 3. SelfManager cannot overwrite locked ARCHITECT or locked IMPLEMENTER
        val evoDir = Files.createTempDirectory("self_mgr_lock").toFile()
        val mgr = SelfManager(s, EvolutionEngine.storeFor(ApplicationProvider.getApplicationContext()).also { /* ensure dir */ })
        val pick = mgr.pick("SIMPLE_EDIT", paths = listOf("A.kt"), intent = "fix bug")
        if (pick != null) {
            pick.models["architect"]?.let { assertEquals("gemini/gemini-2.5-pro", it.key) }
            pick.models["editor"]?.let { assertEquals("qwen/qwen3-coder-plus", it.key) }
        }
        evoDir.deleteRecursively()

        // 4. CrossModelDiffVerifier respects locked VERIFIER
        val reviewer = CrossModelDiffVerifier.pickReviewerRef(
            writer = ModelRef(Provider.QWEN, "qwen3-coder-plus"),
            candidates = listOf(ModelRef(Provider.DEEPSEEK, "deepseek-chat"), ModelRef(Provider.OPENROUTER, "x/y:free")),
            lockedVerifier = s.roleBindingFor(AgentRole.VERIFIER),
        )
        assertEquals("anthropic/claude-haiku-4-5", reviewer?.key)

        // 5. SelfHealingLadder respects locked IMPLEMENTER (skips Tier-1 override) & locked ARCHITECT
        var tier1Called = false
        var tier3Seen = ""
        val ladder = SelfHealingLadder(
            tier1FreeRepair = { _, _ -> tier1Called = true; mapOf("A.kt" to "fun fixed() = 1") },
            tier3LockedArchitect = { lockedId, _, _ -> tier3Seen = lockedId; mapOf("A.kt" to "fun fixed() = 2") to 0.01 },
        )
        val healRes = ladder.heal(
            errorLog = "custom uncached error",
            files = mapOf("A.kt" to "fun broken() = 0"),
            lockedArchitectModelId = "deepseek/wrong",
            verifyFix = { true },
            lockedRoleBindings = s.roleRoutingMatrix.bindings,
        )
        assertFalse(tier1Called)
        assertEquals("gemini/gemini-2.5-pro", tier3Seen)
        assertEquals("gemini/gemini-2.5-pro", healRes.lockedArchitectModelId)

        // 6. Agent escalationChain is empty when IMPLEMENTER is locked
        val agent = Agent(s)
        assertTrue(agent.escalationChain().isEmpty())
    }
}
