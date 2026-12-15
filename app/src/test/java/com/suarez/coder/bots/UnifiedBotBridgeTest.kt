package com.suarez.coder.bots

import com.suarez.coder.bot.BotCapability
import com.suarez.coder.bot.CapabilityDispatcher
import com.suarez.coder.bot.ExecutionMode
import com.suarez.coder.bot.RoutingSource
import com.suarez.coder.bot.UnifiedBot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UnifiedBotBridge: Android bot creation/selection/chat wiring contract.
 * Existing BotProfile persistence is never mutated; allowAutoMerge=false is preserved everywhere.
 */
class UnifiedBotBridgeTest {
    @Test
    fun `createUnifiedProfile only requires the primary model`() {
        val profile = UnifiedBotBridge.createUnifiedProfile(primaryModel = "openrouter/ana-model")
        assertEquals(UnifiedBotBridge.UNIFIED_PROFILE_ID, profile.id)
        assertEquals("openrouter/ana-model", profile.supervisorModelId)
        assertFalse(profile.allowAutoMerge)
        assertFalse(profile.readOnly)
        assertTrue(UnifiedBotBridge.isUnified(profile))
    }

    @Test
    fun `createUnifiedProfile rejects blank primary model`() {
        var thrown = false
        try {
            UnifiedBotBridge.createUnifiedProfile(primaryModel = " ")
        } catch (_: IllegalArgumentException) {
            thrown = true
        }
        assertTrue(thrown)
    }

    @Test
    fun `createUnifiedProfile sanitized keeps autoMerge false even if requested`() {
        val profile = UnifiedBotBridge.createUnifiedProfile(primaryModel = "m").copy(allowAutoMerge = true).sanitized()
        assertFalse(profile.allowAutoMerge)
    }

    @Test
    fun `omni bot is recognized as unified and maps without forced capability`() {
        val omni = OmniBotProfile.create()
        assertTrue(UnifiedBotBridge.isUnified(omni))
        val unified = UnifiedBotBridge.toUnified(omni)
        assertEquals(UnifiedBot.SCHEMA_VERSION, unified.schemaVersion)
        assertNull(unified.overrides.forcedCapability)
        assertEquals(omni.id, unified.id)
    }

    @Test
    fun `legacy specialist templates migrate with their capability preserved`() {
        val templates = BotProfileStore.defaultTemplates()
        val builder = templates.first { it.id == "template-feature-builder" }
        val unifiedBuilder = UnifiedBotBridge.toUnified(builder)
        assertEquals(BotCapability.Coding, unifiedBuilder.overrides.forcedCapability)
        assertEquals("feature-builder", unifiedBuilder.legacyType)
        assertFalse(UnifiedBotBridge.isUnified(builder))

        val researcher = templates.first { it.id == ResearcherBotProfile.BOT_ID }
        val unifiedResearcher = UnifiedBotBridge.toUnified(researcher)
        assertEquals(BotCapability.Research, unifiedResearcher.overrides.forcedCapability)
        assertTrue(unifiedResearcher.defaultReadOnly)
    }

    @Test
    fun `migration does not mutate the stored profile`() {
        val profile = BotProfileStore.defaultTemplates().first { it.id == "template-ci-bug-fixer" }
        val before = profile.toJson().toString()
        UnifiedBotBridge.toUnified(profile)
        assertEquals(before, profile.toJson().toString())
    }

    @Test
    fun `chat wiring routes natural language to the right capability`() =
        runBlocking {
            val unified = UnifiedBotBridge.createUnifiedProfile(primaryModel = "openrouter/ana-model")

            val coding = UnifiedBotBridge.route(unified, "bu crash hatasını düzelt ve unit test yaz")
            assertEquals(BotCapability.Coding, coding.capability)
            assertFalse(coding.allowAutoMerge)

            val research = UnifiedBotBridge.route(unified, "şu kütüphaneyi araştır ve dokümantasyonu özetle")
            assertEquals(BotCapability.Research, research.capability)
            assertTrue(research.readOnly)

            val security = UnifiedBotBridge.route(unified, "güvenlik denetimi yap, zafiyetleri listele")
            assertEquals(BotCapability.SecurityAudit, security.capability)
            assertTrue(security.securityGate)

            val release = UnifiedBotBridge.route(unified, "PR aç ve release hazırla")
            assertEquals(BotCapability.PrMergeRelease, release.capability)
            assertTrue(release.criticRequired)
        }

    @Test
    fun `legacy bot chat wiring keeps its specialist behavior`() =
        runBlocking {
            val researcher = BotProfileStore.defaultTemplates().first { it.id == ResearcherBotProfile.BOT_ID }
            val decision = UnifiedBotBridge.route(researcher, "bu hatayı düzelt")
            // Legacy researcher salt-okunur kalır: zorlanmış Research yeteneği override eder.
            assertEquals(BotCapability.Research, decision.capability)
            assertEquals(RoutingSource.USER_OVERRIDE, decision.source)
            assertTrue(decision.readOnly)
        }

    @Test
    fun `model selection stays on the primary model without explicit sub-model permission`() =
        runBlocking {
            val unified = UnifiedBotBridge.createUnifiedProfile(primaryModel = "openrouter/ana-model")
            val decision = UnifiedBotBridge.route(unified, "dokümantasyon araştır")
            val selection = UnifiedBotBridge.selectModel(unified, decision)
            assertEquals("openrouter/ana-model", selection.executionModel)
            assertFalse(selection.usedSubModel)
        }

    @Test
    fun `plan and grant wiring produce safe artifacts`() =
        runBlocking {
            val unified = UnifiedBotBridge.createUnifiedProfile(primaryModel = "openrouter/ana-model")
            val decision = UnifiedBotBridge.route(unified, "PR aç ve release yayınla")
            val plan = UnifiedBotBridge.plan(decision)
            assertFalse(plan.allowAutoMerge)
            assertTrue(plan.steps.any { it.hardStop })

            val grant = UnifiedBotBridge.grant(decision)
            assertTrue(grant.requiresUserConfirm)
            assertFalse(grant.allowAutoMerge)

            val researchDecision = UnifiedBotBridge.route(unified, "read-only araştır, kod değiştirme")
            val researchGrant = UnifiedBotBridge.grant(researchDecision)
            assertTrue(researchGrant.readOnly)
            assertFalse(CapabilityDispatcher.TOOL_PATCH_FILE in researchGrant.tools)
            val researchPlan = UnifiedBotBridge.plan(researchDecision)
            assertTrue(researchPlan.readOnly)
            assertTrue(researchPlan.steps.none { it.tool == CapabilityDispatcher.TOOL_PATCH_FILE })
        }

    @Test
    fun `unified capabilities cover every specialist domain`() {
        val caps = UnifiedBotBridge.unifiedCapabilities()
        assertEquals(BotCapability.entries.toList(), caps)
        assertTrue(
            caps.containsAll(
                listOf(
                    BotCapability.Coding,
                    BotCapability.Research,
                    BotCapability.Gardener,
                    BotCapability.Autopilot,
                    BotCapability.SecurityAudit,
                    BotCapability.PrMergeRelease,
                ),
            ),
        )
    }

    @Test
    fun `unified profile routes gear and swarm modes automatically`() =
        runBlocking {
            val unified = UnifiedBotBridge.createUnifiedProfile(primaryModel = "openrouter/ana-model")
            val swarm = UnifiedBotBridge.route(unified, "üç modülü paralel kodla ve implement et")
            assertTrue(swarm.mode is ExecutionMode.ParallelSwarm)

            val deep = UnifiedBotBridge.route(unified, "kapsamlı uçtan uca bir özellik implement et")
            assertTrue(deep.mode is ExecutionMode.Gear)
            assertEquals(4, deep.gear)
        }
}
