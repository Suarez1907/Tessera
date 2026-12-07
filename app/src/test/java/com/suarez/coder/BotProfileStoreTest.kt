package com.suarez.coder

import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.SkillCategory
import com.suarez.coder.bots.WorkerModelPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BotProfileStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun seedsDefaultTemplatesIncludingResearcherBotAndOmniBotOnFirstOpen() {
        val file = File(tempFolder.root, "bot_profiles.json")
        val store = BotProfileStore(file)

        val bots = store.all()
        assertEquals(6, bots.size)

        val feature = bots.first { it.name == "Feature Builder Bot" }
        assertEquals("@kodcu", feature.handle)
        assertEquals(WorkerModelPolicy.BALANCED, feature.workerModelPolicy)
        assertEquals(2.0, feature.maxBudgetUsd, 0.001)
        assertEquals(60, feature.maxSupervisorTurns)
        assertEquals(120, feature.maxWorkerTurns)
        assertTrue(feature.preferVpsPersistent)
        assertTrue(feature.enableShellTool)
        assertEquals(2, feature.architectEscalationFailures)
        assertEquals(6, feature.maxCiRetries)
        assertFalse(feature.allowAutoMerge)

        val evo = bots.first { it.name == "Self-Evo Free Bot" }
        assertEquals("@evrim", evo.handle)
        assertEquals(WorkerModelPolicy.FREE_ONLY, evo.workerModelPolicy)
        assertEquals(0.0, evo.maxBudgetUsd, 0.001)
        assertEquals(60, evo.maxSupervisorTurns)
        assertEquals(120, evo.maxWorkerTurns)
        assertTrue(evo.preferVpsPersistent)
        assertTrue(evo.enableShellTool)
        assertEquals(6, evo.maxCiRetries)
        assertEquals("evo/", evo.branchPrefix)

        val ci = bots.first { it.name == "CI & Bug Fixer Bot" }
        assertEquals("@ci", ci.handle)
        assertEquals(WorkerModelPolicy.BALANCED, ci.workerModelPolicy)
        assertEquals(1.0, ci.maxBudgetUsd, 0.001)
        assertEquals(10, ci.maxSupervisorTurns)
        assertTrue(SkillCategory.CI_DEVOPS in ci.preferredSkillCategories)
        assertTrue(SkillCategory.KOTLIN_GRADLE in ci.preferredSkillCategories)

        val testQa = bots.first { it.handle == "@testci" }
        assertFalse(testQa.readOnly)
        assertFalse(testQa.allowAutoMerge)

        val researcher = bots.first { it.id == com.suarez.coder.bots.ResearcherBotProfile.BOT_ID }
        assertEquals("@arastirmaci", researcher.handle)
        assertTrue(researcher.readOnly)
        assertFalse(researcher.preferVpsPersistent)
        assertFalse(researcher.enableShellTool)
        assertFalse(researcher.allowAutoMerge)

        val omni = bots.first { it.id == com.suarez.coder.bots.OmniBotProfile.BOT_ID }
        assertEquals("@tessera", omni.handle)
        assertFalse(omni.readOnly)
        assertFalse(omni.allowAutoMerge)
    }

    @Test
    fun upgradesLegacyFiveBotStoreToIncludeOmniBotWithoutOverwritingLockedBindings() {
        val file = File(tempFolder.root, "bot_profiles.json")
        val legacyFive = BotProfileStore.defaultTemplates()
            .filterNot { it.id == com.suarez.coder.bots.OmniBotProfile.BOT_ID }
            .map { bot ->
                if (bot.handle == "@kodcu") {
                    bot.copy(
                        endpointBinding = com.suarez.coder.data.RoleEndpointBinding(
                            provider = com.suarez.coder.data.Provider.ANTHROPIC,
                            modelId = "claude-sonnet-4-6",
                            locked = true,
                        ),
                    )
                } else bot
            }
        val arr = org.json.JSONArray()
        legacyFive.forEach { arr.put(it.sanitized().toJson()) }
        file.writeText(arr.toString(2))

        val upgraded = BotProfileStore(file).all()
        assertEquals(6, upgraded.size)
        val kodcu = upgraded.first { it.handle == "@kodcu" }
        assertEquals(com.suarez.coder.data.Provider.ANTHROPIC, kodcu.endpointBinding?.provider)
        assertEquals("claude-sonnet-4-6", kodcu.endpointBinding?.modelId)
        assertTrue(kodcu.endpointBinding?.locked == true)
        val omni = upgraded.firstOrNull { it.id == com.suarez.coder.bots.OmniBotProfile.BOT_ID }
        assertNotNull(omni)
        assertEquals("@tessera", omni!!.handle)
        assertFalse(omni.allowAutoMerge)
    }

    @Test
    fun updatesProfileAndPersistsAcrossInstances() {
        val file = File(tempFolder.root, "bot_profiles.json")
        val store = BotProfileStore(file)
        val bot = store.all().first()

        val updated = bot.copy(
            name = "Custom Feature Bot",
            maxBudgetUsd = 4.5,
            maxSupervisorTurns = 22,
            allowAutoMerge = true, // must be forced false
        )
        store.save(updated)

        val reloaded = BotProfileStore(file).get(bot.id)
        assertNotNull(reloaded)
        assertEquals("Custom Feature Bot", reloaded!!.name)
        assertEquals(4.5, reloaded.maxBudgetUsd, 0.001)
        assertEquals(22, reloaded.maxSupervisorTurns)
        assertFalse(reloaded.allowAutoMerge)
    }

    @Test
    fun managesPersistentMemoryFactsAddRemoveAndClear() {
        val file = File(tempFolder.root, "bot_profiles.json")
        val store = BotProfileStore(file)
        val botId = store.all().first().id

        val afterAdd1 = store.addMemoryFact(botId, "Always run unit tests before PR")!!
        val afterAdd2 = store.addMemoryFact(botId, "Keep monochrome theme")!!
        assertEquals(2, afterAdd2.persistentMemory.size)

        val factIdToRemove = afterAdd1.persistentMemory.first().id
        val afterRemove = store.removeMemoryFact(botId, factIdToRemove)!!
        assertEquals(1, afterRemove.persistentMemory.size)
        assertEquals("Keep monochrome theme", afterRemove.persistentMemory.first().text)

        val afterClear = store.clearMemory(botId)!!
        assertTrue(afterClear.persistentMemory.isEmpty())
    }
}
