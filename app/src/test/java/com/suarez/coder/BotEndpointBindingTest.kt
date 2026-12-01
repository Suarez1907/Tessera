package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.bots.BotIdentityProfile
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotPolicyGateway
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotRunnerPool
import com.suarez.coder.bots.ResearcherBotProfile
import com.suarez.coder.bots.WorkerModelPolicy
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.SessionStore
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.RoleBindingResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BotEndpointBindingTest {

    @Test
    fun `bot identity and profile persist independent endpoint bindings per slot`() {
        val dir = Files.createTempDirectory("bot_bindings").toFile()
        val store = BotProfileStore(File(dir, "bots.json"))

        val bots = store.all()
        assertTrue(bots.size >= 5)

        val b1 = bots[0].copy(
            endpointBinding = RoleEndpointBinding(Provider.NVIDIA_NIM, "nvidia/llama-3.3-nemotron-super-49b-v1.5", locked = true),
        )
        val b2 = bots[1].copy(
            endpointBinding = RoleEndpointBinding(Provider.QWEN, "qwen3-coder-plus", locked = true),
        )
        val researcher = bots.first { it.id == ResearcherBotProfile.BOT_ID }.copy(
            endpointBinding = RoleEndpointBinding(Provider.GEMINI, "gemini-2.5-pro", locked = true),
            allowAutoMerge = true, // must be forced false
        )

        store.save(b1)
        store.save(b2)
        store.save(researcher)

        val reloaded1 = store.get(b1.id)!!
        val reloaded2 = store.get(b2.id)!!
        val reloadedResearcher = store.get(ResearcherBotProfile.BOT_ID)!!

        assertEquals(Provider.NVIDIA_NIM, reloaded1.endpointBinding?.provider)
        assertEquals(true, reloaded1.endpointBinding?.locked)
        assertEquals(Provider.QWEN, reloaded2.endpointBinding?.provider)
        assertEquals(Provider.GEMINI, reloadedResearcher.endpointBinding?.provider)
        assertTrue(reloadedResearcher.readOnly)
        assertFalse(reloadedResearcher.allowAutoMerge)

        // BotIdentityProfile mirrors endpointBinding cleanly and survives JSON round-trip
        val idProfile = reloaded1.toIdentityProfile()
        val roundTripped = BotIdentityProfile.fromJson(idProfile.toJson())
        assertEquals(reloaded1.endpointBinding, roundTripped.endpointBinding)
        dir.deleteRecursively()
    }

    @Test
    fun `bot runner pool resolves bot lock first and falls back to role default when unassigned`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = Files.createTempDirectory("bot_pool_resolve").toFile()
        val settings = Settings(ctx).apply {
            freeOnlyMode = false
            qwenKey = "qwen-key"
            nvidiaNimKey = "nvapi-key"
            openrouterKey = "or-key"
            setRoleBinding(AgentRole.IMPLEMENTER, RoleEndpointBinding(Provider.QWEN, "qwen3-coder-plus", locked = false))
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val pool = BotRunnerPool(
            scope = scope,
            queueStore = BotQueueStore(File(dir, "queue.json")),
            profileStore = BotProfileStore(File(dir, "bots.json")),
            sessionStore = SessionStore(File(dir, "sessions")),
            settings = settings,
            worker = { _, _, _ -> },
        )

        val botWithNvidiaLock = BotProfile(
            id = "bot-1",
            name = "Kodcu",
            roleInstruction = "Kod yaz",
            workerModelPolicy = WorkerModelPolicy.BALANCED,
            endpointBinding = RoleEndpointBinding(Provider.NVIDIA_NIM, "nvidia/llama-3.3-nemotron-super-49b-v1.5", locked = true),
        )
        val botUnassigned = BotProfile(
            id = "bot-2",
            name = "Testci",
            roleInstruction = "Test yaz",
            workerModelPolicy = WorkerModelPolicy.BALANCED,
            endpointBinding = null,
        )

        val resolved1 = pool.resolveBotEndpoint(botWithNvidiaLock)
        val resolved2 = pool.resolveBotEndpoint(botUnassigned)
        assertEquals(Provider.NVIDIA_NIM, resolved1?.ref?.provider)
        assertEquals(true, resolved1?.locked)
        assertEquals(Provider.QWEN, resolved2?.ref?.provider)
        assertEquals("qwen3-coder-plus", resolved2?.ref?.model)

        scope.cancel()
        dir.deleteRecursively()
    }

    @Test
    fun `free-only mode allows openrouter free and nvidia nim, blocks unlocked paid, warns on deliberate paid lock`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = Settings(ctx).apply {
            freeOnlyMode = false
            nvidiaNimKey = "nvapi-key"
            openrouterKey = "or-key"
            anthropicKey = "ant-key"
        }
        val freeCands = listOf(ModelRef(Provider.OPENROUTER, "qwen/qwen3-coder:free"))

        // 1. NVIDIA NIM is allowed on FREE_ONLY bot
        val nimFreeBot = BotProfile(
            id = "bot-evo",
            name = "Evo",
            roleInstruction = "Free",
            workerModelPolicy = WorkerModelPolicy.FREE_ONLY,
            endpointBinding = RoleEndpointBinding(Provider.NVIDIA_NIM, "nvidia/llama-3.3-nemotron-super-49b-v1.5", locked = true),
        )
        val nimResolved = RoleBindingResolver.resolveForBot(settings, nimFreeBot, freeCands)
        assertNotNull(nimResolved)
        assertEquals(Provider.NVIDIA_NIM, nimResolved?.ref?.provider)
        assertNull(nimResolved?.freeOnlyWarning)

        // 2. Unlocked paid API on FREE_ONLY bot falls back to free candidate
        val unlockedPaidBot = BotProfile(
            id = "bot-evo-2",
            name = "Evo2",
            roleInstruction = "Free",
            workerModelPolicy = WorkerModelPolicy.FREE_ONLY,
            endpointBinding = RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-4-6", locked = false),
        )
        val fallbackResolved = RoleBindingResolver.resolveForBot(settings, unlockedPaidBot, freeCands)
        assertEquals(Provider.OPENROUTER, fallbackResolved?.ref?.provider)
        assertEquals("qwen/qwen3-coder:free", fallbackResolved?.ref?.model)
        assertNotNull(fallbackResolved?.freeOnlyWarning)

        // 3. Deliberate locked paid API on FREE_ONLY bot carries clear warning
        val deliberatePaidLockBot = unlockedPaidBot.copy(
            endpointBinding = RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-4-6", locked = true),
        )
        val warnResolved = RoleBindingResolver.resolveForBot(settings, deliberatePaidLockBot, freeCands)
        assertEquals(Provider.ANTHROPIC, warnResolved?.ref?.provider)
        assertTrue(warnResolved?.freeOnlyWarning.orEmpty().contains("FREE_ONLY"))
    }

    @Test
    fun `researcher bot remains strictly read-only regardless of locked api provider`() {
        val researcherWithNvidia = ResearcherBotProfile.create().copy(
            endpointBinding = RoleEndpointBinding(Provider.NVIDIA_NIM, "nvidia/llama-3.3-nemotron-super-49b-v1.5", locked = true),
        ).sanitized()
        val mission = BotMission(missionId = "m-r", botId = researcherWithNvidia.id, userIdea = "Araştır")

        assertTrue(researcherWithNvidia.readOnly)
        assertEquals(Provider.NVIDIA_NIM, researcherWithNvidia.endpointBinding?.provider)

        for (writeTool in listOf("github_write_files", "github_apply_diff", "github_merge_pull_request", "write_file")) {
            val verdict = BotPolicyGateway.evaluate(
                researcherWithNvidia,
                mission,
                BotPolicyGateway.BotAction.InvokeTool(writeTool),
            )
            assertFalse("$writeTool must be denied for ResearcherBot", verdict.allowed)
            assertEquals(BotPolicyGateway.RULE_READ_ONLY_VIOLATION, verdict.violatedRule)
        }
        val readVerdict = BotPolicyGateway.evaluate(
            researcherWithNvidia,
            mission,
            BotPolicyGateway.BotAction.InvokeTool("web_search"),
        )
        assertTrue(readVerdict.allowed)
    }
}
