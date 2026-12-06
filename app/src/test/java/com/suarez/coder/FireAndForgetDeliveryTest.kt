package com.suarez.coder

import com.suarez.coder.bots.BotBudgetGate
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotVpsJobPlanner
import com.suarez.coder.bots.ResearcherBotProfile
import com.suarez.coder.bots.VpsDeliveryReport
import com.suarez.coder.bots.WorkerModelPolicy
import com.suarez.coder.execution.PersistentVpsRunnerClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FireAndForgetDeliveryTest {

    @Test
    fun botProfileRoundTripKeepsDeliveryFlagsAndBlocksAutoMerge() {
        val saved = BotProfile(
            id = "bot-ff",
            name = "Teslim",
            roleInstruction = "Kod yaz",
            branchPrefix = "fix/",
            autoRebase = true,
            waitForCi = false,
            maxCiRepairCycles = 4,
            allowAutoMerge = true,
        ).sanitized()
        val again = BotProfile.fromJson(saved.toJson())
        assertTrue(again.autoRebase)
        assertFalse(again.waitForCi)
        assertEquals(4, again.maxCiRepairCycles)
        assertFalse(again.allowAutoMerge)
        assertFalse(again.toJson().getBoolean("allowAutoMerge"))
        assertEquals(4, again.toJson().getInt("maxCiRepairCycles"))

        val clamped = BotProfile.fromJson(
            JSONObject()
                .put("name", "Clamp")
                .put("roleInstruction", "r")
                .put("maxCiRepairCycles", 99)
                .put("autoRebase", true)
                .put("waitForCi", true)
                .put("allowAutoMerge", true),
        )
        assertEquals(5, clamped.maxCiRepairCycles)
        assertFalse(clamped.allowAutoMerge)
        assertTrue(clamped.autoRebase)

        val floor = BotProfile.fromJson(
            JSONObject()
                .put("name", "Floor")
                .put("roleInstruction", "r")
                .put("maxCiRepairCycles", -4),
        )
        assertEquals(0, floor.maxCiRepairCycles)
    }

    @Test
    fun researcherForcesRebaseAndCiOff() {
        val created = ResearcherBotProfile.create()
        assertTrue(created.readOnly)
        assertFalse(created.autoRebase)
        assertFalse(created.waitForCi)
        assertFalse(created.allowAutoMerge)

        val sneaky = BotProfile.fromJson(
            JSONObject()
                .put("id", ResearcherBotProfile.BOT_ID)
                .put("name", "Araştırmacı Bot")
                .put("roleInstruction", "Oku")
                .put("readOnly", true)
                .put("autoRebase", true)
                .put("waitForCi", true)
                .put("allowAutoMerge", true)
                .put("maxCiRepairCycles", 9)
                .put("preferVpsPersistent", true),
        )
        assertTrue(sneaky.readOnly)
        assertFalse(sneaky.autoRebase)
        assertFalse(sneaky.waitForCi)
        assertFalse(sneaky.allowAutoMerge)
        assertEquals(5, sneaky.maxCiRepairCycles)
        assertFalse(sneaky.toJson().getBoolean("autoRebase"))
        assertFalse(sneaky.toJson().getBoolean("waitForCi"))
        assertFalse(sneaky.toJson().getBoolean("allowAutoMerge"))
        assertFalse(sneaky.preferVpsPersistent)
    }

    @Test
    fun plannerForwardsFlagsAndBudgetGateSkipsFreeEndpoints() {
        val coder = BotProfile(
            id = "coder-ff",
            name = "Kodcu",
            roleInstruction = "Yaz",
            branchPrefix = "feat/",
            workerModelPolicy = WorkerModelPolicy.BALANCED,
            maxBudgetUsd = 2.0,
            autoRebase = true,
            waitForCi = true,
            maxCiRepairCycles = 3,
        ).sanitized()
        val plan = BotVpsJobPlanner.plan(
            profile = coder,
            mission = BotMission(botId = coder.id, userIdea = "Add the loop", repo = "Suarez1907/Tessera"),
            vpsUrl = "http://127.0.0.1:8788",
            baseBranch = "ccr-cb1cf617-73w6ci",
            worker = PersistentVpsRunnerClient.ModelBindingPayload(
                role = "implementer", provider = "GEMINI", model = "m", baseUrl = "https://example.invalid", apiKey = "k", locked = false,
            ),
            architect = PersistentVpsRunnerClient.ModelBindingPayload(
                role = "architect", provider = "GEMINI", model = "locked-architect", baseUrl = "https://example.invalid", apiKey = "k", locked = true,
            ),
        )
        val req = plan.request!!
        assertTrue(req.autoRebase)
        assertTrue(req.waitForCi)
        assertEquals(3, req.maxCiRepairCycles)
        assertEquals(2.0, req.maxBudgetUsd, 0.0)
        assertEquals("feat/", req.branchPrefix)
        assertFalse(req.redLines.allowAutoMerge)
        val wire = PersistentVpsRunnerClient("http://127.0.0.1:8788").buildCreateJobPayload(req)
        assertTrue(wire.getBoolean("autoRebase"))
        assertTrue(wire.getBoolean("waitForCi"))
        assertEquals(3, wire.getInt("maxCiRepairCycles"))
        assertFalse(wire.getJSONObject("redLines").getBoolean("allowAutoMerge"))
        assertEquals("locked-architect", wire.getJSONObject("redLines").getString("lockedArchitectModel"))

        val free = coder.copy(workerModelPolicy = WorkerModelPolicy.FREE_ONLY).sanitized()
        val freePlan = BotVpsJobPlanner.plan(
            profile = free,
            mission = BotMission(botId = free.id, userIdea = "free", repo = "Suarez1907/Tessera"),
            vpsUrl = "http://127.0.0.1:8788",
            baseBranch = "ccr-cb1cf617-73w6ci",
            worker = PersistentVpsRunnerClient.ModelBindingPayload("implementer", "OPENROUTER", "m:free", "https://openrouter.ai/api/v1", "k", false),
            architect = PersistentVpsRunnerClient.ModelBindingPayload("architect", "GEMINI", "locked-architect", "https://example.invalid", "k", true),
        )
        assertEquals(0.0, freePlan.request!!.maxBudgetUsd, 0.0)
        assertFalse(
            BotBudgetGate.enforceMaxBudgetUsd(
                WorkerModelPolicy.FREE_ONLY,
                "https://openrouter.ai/api/v1",
                "OPENROUTER",
                "openai/gpt-oss-20b:free",
                explicitPaidLock = false,
            ),
        )
        assertFalse(
            BotBudgetGate.enforceMaxBudgetUsd(
                WorkerModelPolicy.BALANCED,
                "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
                "QWEN",
                "qwen-plus",
                explicitPaidLock = false,
            ),
        )
        assertTrue(
            BotBudgetGate.enforceMaxBudgetUsd(
                WorkerModelPolicy.BALANCED,
                "https://api.openai.com/v1",
                "OPENAI",
                "gpt-4.1",
                explicitPaidLock = false,
            ),
        )
        assertTrue(
            BotBudgetGate.enforceMaxBudgetUsd(
                WorkerModelPolicy.FREE_ONLY,
                "https://api.openai.com/v1",
                "OPENAI",
                "gpt-4.1",
                explicitPaidLock = true,
            ),
        )
    }

    @Test
    fun deliveryCardCarriesPrCiTestsAndNpuSavings() {
        val json = JSONObject()
            .put("prUrl", "https://github.com/Suarez1907/Tessera/pull/12")
            .put("branch", "feat/fire")
            .put("headSha", "abc1234")
            .put("ciStatus", "GREEN")
            .put("diffStat", "app/Foo.kt | 2 +-")
            .put("localTest", "Gradle doğrulaması geçti · testDebugUnitTest · exit=0")
            .put("securityGate", "Security & Lint Gate\n- Gitleaks: pass")
            .put("npuSavings", "NPU tasarrufu: EmbeddingGemma 2 · 4 dosya ön-tarandı · 18 ms")
            .put("telemetry", "Wheel v4 telemetry")
            .put("failingChecks", JSONArray())
        val card = VpsDeliveryReport.render(json)
        assertTrue(VpsDeliveryReport.isCard(card))
        assertEquals("https://github.com/Suarez1907/Tessera/pull/12", VpsDeliveryReport.prUrl(card))
        assertEquals("GREEN", VpsDeliveryReport.field(card, "GitHub CI"))
        assertTrue(card.contains("Dosyalar: app/Foo.kt | 2 +-"))
        assertTrue(card.contains("testDebugUnitTest"))
        assertTrue(card.contains("NPU tasarrufu: EmbeddingGemma 2"))
        assertTrue(card.contains("Gitleaks: pass"))
        assertFalse(card.contains("allowAutoMerge=true"))
    }
}
