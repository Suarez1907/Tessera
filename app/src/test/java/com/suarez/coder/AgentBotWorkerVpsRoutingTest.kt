package com.suarez.coder

import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotPolicyGateway
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotVpsJobPlanner
import com.suarez.coder.bots.ResearcherBotProfile
import com.suarez.coder.execution.PersistentVpsRunnerClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentBotWorkerVpsRoutingTest {

    private fun binding(role: String, model: String, locked: Boolean) = PersistentVpsRunnerClient.ModelBindingPayload(
        role = role,
        provider = "GEMINI",
        model = model,
        baseUrl = "https://example.invalid/v1",
        apiKey = "test-key",
        locked = locked,
    )

    @Test
    fun codingBotRoutesToVpsWithHintsWorkerTurnsAndLockedArchitect() {
        val coder = BotProfileStore.defaultTemplates().first { it.handle == "@kodcu" }
        assertTrue(coder.preferVpsPersistent)
        assertTrue(coder.enableShellTool)
        assertEquals(120, coder.maxWorkerTurns)
        assertFalse(coder.allowAutoMerge)

        val files = (1..15).map { "app/src/File$it.kt" to (1.0 - it / 100.0) }
        val hints = BotVpsJobPlanner.hintsJson(
            files = files,
            semanticCapsule = "NPU ön-getirme",
            lessons = listOf("Önceki düzeltme: Gradle assertion kuyruğunu kesme"),
        )
        assertNotNull(hints)
        assertEquals(12, hints!!.getJSONArray("topFiles").length())

        val mission = BotMission(botId = coder.id, userIdea = "Add shell parity", repo = "Suarez1907/Tessera")
        val plan = BotVpsJobPlanner.plan(
            profile = coder,
            mission = mission,
            vpsUrl = "http://127.0.0.1:8788",
            baseBranch = "main",
            worker = binding("implementer", "worker-model", locked = false),
            architect = binding("architect", "locked-architect-model", locked = true),
            critic = binding("verifier", "independent-critic-model", locked = true),
            npuHints = hints,
            lessons = listOf("Repo dersi: worktree dışına çıkma"),
        )
        assertTrue(plan.useVps)
        assertTrue(plan.branch.startsWith("feat/"))
        val req = plan.request!!
        assertEquals(120, req.maxWorkerTurns)
        assertEquals("main", req.baseBranch)
        assertEquals(plan.branch, req.newBranch)
        assertFalse(req.redLines.allowAutoMerge)
        assertTrue(req.redLines.blockMain)
        assertEquals("locked-architect-model", req.redLines.lockedArchitectModel)
        val architect = req.modelBindings.first { it.role == "architect" }
        assertTrue(architect.locked)
        assertEquals("locked-architect-model", architect.model)
        val worker = req.modelBindings.first { it.role == "implementer" }
        assertEquals("worker-model", worker.model)
        val critic = req.modelBindings.first { it.role == "critic" }
        assertEquals("independent-critic-model", critic.model)
        assertTrue(critic.locked)
        val wire = PersistentVpsRunnerClient(baseUrl = "http://127.0.0.1:8788").buildCreateJobPayload(req)
        assertFalse(wire.getJSONObject("redLines").getBoolean("allowAutoMerge"))
        assertTrue(wire.getJSONObject("redLines").getBoolean("blockMain"))
        assertEquals(120, wire.getInt("maxWorkerTurns"))
        assertEquals(12, wire.getJSONObject("npu_semantic_hints").getJSONArray("topFiles").length())
        assertTrue(wire.getJSONObject("npu_semantic_hints").getString("semanticCapsule").contains("Repo dersi"))
        assertTrue(
            BotPolicyGateway.checkToolAccess(coder, "run_shell").allowed,
        )
        assertTrue(BotPolicyGateway.checkToolAccess(coder, "apply_patch").allowed)
        assertTrue(BotPolicyGateway.checkToolAccess(coder, "git_inspect").allowed)
        assertTrue(BotPolicyGateway.checkToolAccess(coder, "list_files").allowed)
        assertTrue(BotPolicyGateway.checkToolAccess(coder, "run_gradle").allowed)
    }

    @Test
    fun repoDefaultBranchOtherThanMainIsAcceptedButInvalidBaseIsNot() {
        val coder = BotProfileStore.defaultTemplates().first { it.handle == "@kodcu" }
        fun planFor(base: String) = BotVpsJobPlanner.plan(
            profile = coder,
            mission = BotMission(botId = coder.id, userIdea = "Fix safely", repo = "Suarez1907/Tessera"),
            vpsUrl = "http://127.0.0.1:8788",
            baseBranch = base,
            worker = binding("implementer", "worker-model", locked = false),
            architect = binding("architect", "architect-model", locked = true),
        )

        val develop = planFor("develop")
        assertTrue(develop.useVps)
        assertEquals("develop", develop.request?.baseBranch)

        val invalid = planFor("bad branch")
        assertFalse(invalid.useVps)
        assertEquals(null, invalid.request)
        assertTrue(invalid.fallbackReason.orEmpty().contains("taban dalı"))
    }

    @Test
    fun researcherStaysReadOnlyAndCannotUseShellOrVpsWrites() {
        val researcher = ResearcherBotProfile.create()
        assertTrue(researcher.readOnly)
        assertFalse(researcher.preferVpsPersistent)
        assertFalse(researcher.enableShellTool)
        val mission = BotMission(botId = researcher.id, userIdea = "Scan docs", repo = "Suarez1907/Tessera")
        val plan = BotVpsJobPlanner.plan(
            profile = researcher.copy(preferVpsPersistent = true, enableShellTool = true),
            mission = mission,
            vpsUrl = "http://127.0.0.1:8788",
            baseBranch = "ccr-cb1cf617-73w6ci",
            worker = binding("implementer", "worker-model", locked = false),
            architect = binding("architect", "locked-architect-model", locked = true),
        )
        assertFalse(plan.useVps)
        assertEquals(null, plan.request)
        for (tool in BotPolicyGateway.CODING_AGENT_TOOLS) {
            val verdict = BotPolicyGateway.checkToolAccess(researcher, tool)
            assertFalse("$tool must stay blocked", verdict.allowed)
            assertEquals(BotPolicyGateway.RULE_READ_ONLY_VIOLATION, verdict.violatedRule)
        }
        val pr = BotPolicyGateway.evaluate(
            researcher,
            mission,
            BotPolicyGateway.BotAction.OpenPullRequest("research/scan"),
        )
        assertFalse(pr.allowed)
    }

    @Test
    fun shellToggleAndAutoMergeSurviveJsonRoundTrip() {
        val raw = JSONObject()
            .put("id", "b-shell")
            .put("name", "Shell Bot")
            .put("roleInstruction", "Code")
            .put("allowAutoMerge", true)
            .put("preferVpsPersistent", true)
            .put("enableShellTool", false)
            .put("maxWorkerTurns", 500)
            .put("branchPrefix", "fix/")
        val parsed = BotProfile.fromJson(raw)
        assertFalse(parsed.allowAutoMerge)
        assertFalse(parsed.enableShellTool)
        assertTrue(parsed.preferVpsPersistent)
        assertEquals(200, parsed.maxWorkerTurns)
        assertFalse(parsed.toJson().getBoolean("allowAutoMerge"))
        assertFalse(parsed.toJson().getBoolean("enableShellTool"))
        assertEquals(200, parsed.toJson().getInt("maxWorkerTurns"))
        assertFalse(BotPolicyGateway.checkToolAccess(parsed, "run_shell").allowed)
        assertTrue(BotPolicyGateway.checkToolAccess(parsed, "git_inspect").allowed)

        val sneakyResearcher = JSONObject()
            .put("id", ResearcherBotProfile.BOT_ID)
            .put("name", "Araştırmacı Bot")
            .put("roleInstruction", "Read")
            .put("readOnly", true)
            .put("allowAutoMerge", true)
            .put("preferVpsPersistent", true)
            .put("enableShellTool", true)
            .put("maxWorkerTurns", 200)
        val locked = BotProfile.fromJson(sneakyResearcher)
        assertTrue(locked.readOnly)
        assertFalse(locked.allowAutoMerge)
        assertFalse(locked.preferVpsPersistent)
        assertFalse(locked.enableShellTool)
        assertFalse(locked.toJson().getBoolean("allowAutoMerge"))
        assertEquals(ResearcherBotProfile.ALLOWED_TOOLS, locked.allowedTools)

        val unconfigured = BotVpsJobPlanner.plan(
            profile = parsed,
            mission = BotMission(botId = parsed.id, userIdea = "Fix", repo = "Suarez1907/Tessera"),
            vpsUrl = "",
            baseBranch = "ccr-cb1cf617-73w6ci",
            worker = binding("implementer", "m", false),
            architect = binding("architect", "a", true),
        )
        assertFalse(unconfigured.useVps)
        assertTrue(unconfigured.fallbackReason!!.contains("sandboxUrl"))
    }

    @Test
    fun hintMergeCapsAtTwelveAndLessonsStayConcise() {
        val merged = BotVpsJobPlanner.mergeHintFiles((1..20).map { "p$it.kt" to it.toDouble() })
        assertEquals(12, merged.size)
        val lessons = BotVpsJobPlanner.extractLessons(
            "Wheel v4 noise\nGradle assertion kuyruğu kesilmeden okunmalı\nİkinci ders worktree dışına çıkmamak",
        )
        assertEquals(2, lessons.size)
        assertTrue(lessons.all { it.startsWith("Repo dersi:") })
        val arr = JSONArray()
        assertEquals(0, arr.length())
    }
}
