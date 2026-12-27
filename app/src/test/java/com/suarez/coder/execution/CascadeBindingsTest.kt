package com.suarez.coder.execution

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ModelRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CascadeBindingsTest {
    private fun settings(escalation: String) =
        Settings(ApplicationProvider.getApplicationContext<android.app.Application>()).apply { escalationModel = escalation }

    @Test fun escalationSettingBecomesOrderedCascadeTiersForVpsJobs() {
        val tiers = PersistentVpsRunnerClient.escalationBindings(settings("qwen/qwen-coder-plus, gemini/gemini-pro-x"))
        assertEquals(listOf("escalation", "escalation"), tiers.map { it.role })
        assertEquals(listOf("qwen-coder-plus", "gemini-pro-x"), tiers.map { it.model })
        assertTrue(PersistentVpsRunnerClient.collectModelBindings(settings("qwen/qwen-coder-plus")).any { it.role == "escalation" })
    }

    @Test fun noneOrBlankSendsNoTiers() {
        assertTrue(PersistentVpsRunnerClient.escalationBindings(settings("none")).isEmpty())
        assertTrue(PersistentVpsRunnerClient.escalationBindings(settings("")).isEmpty())
    }

    @Test fun aModelChosenForOneJobDoesItsWorkWhateverTheRolesSay() {
        val settings = settings("none").apply { awsBedrockKey = "bk" }
        settings.setRoleBinding(AgentRole.IMPLEMENTER, RoleEndpointBinding(Provider.AMD_TOKENLAB, "muse-ember-1.1", locked = true))
        val ergo = ModelRef(Provider.AWS_BEDROCK, "global.amazon.ergo-1.0")
        val sent = PersistentVpsRunnerClient.collectModelBindings(settings, singleModelOverride = ModelRef(Provider.QWEN, "qwen3-max"), worker = ergo)
        for (role in listOf(AgentRole.IMPLEMENTER, AgentRole.AGENT)) {
            val binding = sent.first { it.role == role.id }
            assertEquals(listOf("AWS_BEDROCK", ergo.model, "bk"), listOf(binding.provider, binding.model, binding.apiKey))
        }
        assertEquals("a locked role is kept without one", "muse-ember-1.1", PersistentVpsRunnerClient.collectModelBindings(settings).first { it.role == AgentRole.IMPLEMENTER.id }.model)
    }

    @Test fun theChosenEffortGoesToTheModelThatDoesTheWork() {
        val settings = settings("none").apply { thinkingLevel = "max" }
        settings.setRoleBinding(AgentRole.IMPLEMENTER, RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-5-6"))
        settings.setRoleBinding(AgentRole.ARCHITECT, RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-5-6", effortOverride = "xhigh"))
        fun effortOf(role: AgentRole) = PersistentVpsRunnerClient.collectModelBindings(settings).first { it.role == role.id }.toJson().optString("effort", "none")

        assertEquals("max", effortOf(AgentRole.IMPLEMENTER))
        assertEquals("xhigh", effortOf(AgentRole.ARCHITECT))
        settings.setRoleBinding(AgentRole.IMPLEMENTER, RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-5-6", effortOverride = "low"))
        assertEquals("a role's own effort comes first", "low", effortOf(AgentRole.IMPLEMENTER))
        settings.setRoleBinding(AgentRole.IMPLEMENTER, RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-5-6"))
        settings.thinkingLevel = "auto"
        assertEquals("the runner decides", "none", effortOf(AgentRole.IMPLEMENTER))
    }
}
