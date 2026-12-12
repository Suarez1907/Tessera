package com.suarez.coder

import com.suarez.coder.agent.escalationRef
import com.suarez.coder.agent.routerRef
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotSupervisorEngine
import com.suarez.coder.bots.WorkerModelPolicy
import com.suarez.coder.cost.Price
import com.suarez.coder.cost.Pricing
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ModelRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FreeOnlyModeTest {

    private fun freshSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        return Settings(ctx).apply {
            freeOnlyMode = false
            geminiKey = "gem-key"
            deepseekKey = "ds-key"
            openrouterKey = "or-key"
            provider = Provider.GEMINI
            geminiModel = "gemini-2.5-pro"
            architectModel = "gemini/gemini-4-hydrogen"
            editorModel = "openrouter/qwen/qwen3-coder:free"
            escalationModel = "gemini/gemini-3.8-flash"
            escalationChain = "deepseek/deepseek-chat\nopenrouter/meta-llama/llama-4-maverick:free\ngemini/gemini-2.5-pro"
            routerModel = "gemini/gemini-2.5-flash-lite"
            modelCatalog = listOf(
                "openrouter/qwen/qwen3-coder:free",
                "openrouter/meta-llama/llama-4-maverick:free",
                "gemini/gemini-3.8-flash",
                "gemini/gemini-4-hydrogen",
            )
        }
    }

    @Test
    fun pricingDetectsFreeModelsByTagAndZeroPrice() {
        assertTrue(Pricing.isFreeModel("qwen/qwen3-coder:free", Pricing.defaultFor("qwen/qwen3-coder:free")))
        assertTrue(Pricing.isFreeModel("custom/zero-model", Price(0.0, 0.0, 0.0)))
        assertFalse(Pricing.isFreeModel("gemini-4-hydrogen", Pricing.defaultFor("gemini-4-hydrogen")))
    }

    @Test
    fun freeOnlyBlocksPaidEscalationAndRouting() {
        val settings = freshSettings()
        settings.freeOnlyMode = true
        val agent = Agent(settings)

        // Escalation chain must only contain free models; paid models are stripped.
        val chain = agent.escalationChain()
        assertTrue("Expected at least one free escalation model", chain.isNotEmpty())
        assertTrue("All escalation chain entries must be free", chain.all { agent.isFreeModel(it) })
        assertTrue(chain.none { it.key == "deepseek/deepseek-chat" || it.key == "gemini/gemini-2.5-pro" })

        // Single escalationRef must never return a paid model even if settings.escalationModel is paid.
        val esc = agent.escalationRef()
        assertNotNull(esc)
        assertTrue(agent.isFreeModel(esc!!))

        // Router must never pick a paid model.
        val router = agent.routerRef()
        assertNotNull(router)
        assertTrue(agent.isFreeModel(router!!))

        // When no free models exist in catalog/chain, escalationRef returns null instead of paid.
        settings.modelCatalog = listOf("gemini/gemini-3.8-flash", "gemini/gemini-4-hydrogen")
        settings.escalationChain = "deepseek/deepseek-chat"
        settings.escalationModel = "gemini/gemini-3.8-flash"
        assertTrue(agent.escalationChain().isEmpty())
        assertNull(agent.escalationRef())
    }

    @Test
    fun disablingFreeOnlyPreservesLockedArchitectModel() {
        val settings = freshSettings()
        val locked = "gemini/gemini-4-hydrogen"
        settings.architectModel = locked
        val agent = Agent(settings)

        settings.freeOnlyMode = true
        assertTrue(agent.isFreeModel(agent.architectRef()))
        // Underlying setting must never be overwritten.
        assertEquals(locked, settings.architectModel)

        settings.freeOnlyMode = false
        assertEquals(locked, settings.architectModel)
        assertEquals(ModelRef.parse(locked)!!.key, agent.architectRef().key)
    }

    @Test
    fun botSupervisorNeverEscalatesToPaidArchitectWhenFreeOnlyEnabled() {
        val engine = BotSupervisorEngine()
        val profile = BotProfile(
            id = "bot-1",
            name = "TestBot",
            roleInstruction = "Test rolü",
            workerModelPolicy = WorkerModelPolicy.BALANCED,
            autoAskArchitect = true,
            architectEscalationFailures = 2,
            maxBudgetUsd = 5.0,
        )
        val mission = BotMission(missionId = "m-1", botId = profile.id, userIdea = "Fix bug")
        val snap = BotSupervisorEngine.WorkerTurnSnapshot(
            hasDesignAmbiguity = true,
            ambiguityQuestion = "Mimari karar?",
            consecutiveFailures = 3,
            turnCostUsd = 0.42,
        )

        val (updatedFree, outcomeFree) = engine.decideNextStep(profile, mission, snap, freeOnlyMode = true)
        assertFalse(outcomeFree is BotSupervisorEngine.SupervisorOutcome.AskLockedArchitect)
        assertEquals(0.0, updatedFree.spentUsd, 1e-9)

        val (_, outcomeNormal) = engine.decideNextStep(profile, mission, snap, freeOnlyMode = false)
        assertTrue(outcomeNormal is BotSupervisorEngine.SupervisorOutcome.AskLockedArchitect)
    }
}
