package com.suarez.coder.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Model routing (ana model + alt model izni), capability dispatch ve execution plan testleri. */
class ModelRoutingAndDispatchTest {
    private val bot = UnifiedBot.create(primaryModel = "openrouter/ana-model")

    // --- ModelRouter ---

    @Test
    fun `primary model is always used when sub models are not allowed`() {
        val decision =
            RoutingDecision(
                capability = BotCapability.Coding,
                mode = ExecutionMode.CriticReview,
                subModelRole = ModelRouter.ROLE_CRITIC,
            )
        val sel = ModelRouter.select(bot, decision)
        assertEquals("openrouter/ana-model", sel.executionModel)
        assertFalse(sel.usedSubModel)
        assertNull(sel.subModelRole)
    }

    @Test
    fun `sub model is used only with explicit permission and a resolver hit`() {
        val allowed = bot.copy(overrides = RoutingOverrides(allowSubModels = true))
        val decision =
            RoutingDecision(
                capability = BotCapability.Coding,
                mode = ExecutionMode.CriticReview,
                subModelRole = ModelRouter.ROLE_CRITIC,
            )
        val sel = ModelRouter.select(allowed, decision) { role -> if (role == ModelRouter.ROLE_CRITIC) "openrouter/critic-model" else null }
        assertEquals("openrouter/critic-model", sel.executionModel)
        assertTrue(sel.usedSubModel)
        assertEquals(ModelRouter.ROLE_CRITIC, sel.subModelRole)
    }

    @Test
    fun `unresolved sub model role falls back to primary model`() {
        val allowed = bot.copy(overrides = RoutingOverrides(allowSubModels = true))
        val decision =
            RoutingDecision(
                capability = BotCapability.Research,
                mode = ExecutionMode.ReadOnly,
                subModelRole = ModelRouter.ROLE_RESEARCH_FAST,
            )
        val sel = ModelRouter.select(allowed, decision) { null }
        assertEquals("openrouter/ana-model", sel.executionModel)
        assertFalse(sel.usedSubModel)
    }

    @Test
    fun `blank primary model is rejected`() {
        var thrown = false
        try {
            UnifiedBot(id = "x", name = "x", primaryModel = " ")
        } catch (_: IllegalArgumentException) {
            thrown = true
        }
        assertTrue("Ana model zorunlu olmalı", thrown)
    }

    @Test
    fun `capability x mode role table is stable`() {
        assertEquals(ModelRouter.ROLE_CRITIC, ModelRouter.roleFor(BotCapability.Coding, ExecutionMode.CriticReview))
        assertEquals(ModelRouter.ROLE_SWARM_WORKER, ModelRouter.roleFor(BotCapability.Coding, ExecutionMode.ParallelSwarm(3)))
        assertEquals(ModelRouter.ROLE_SECURITY_AUDITOR, ModelRouter.roleFor(BotCapability.SecurityAudit, ExecutionMode.ReadOnly))
        assertEquals(ModelRouter.ROLE_RESEARCH_FAST, ModelRouter.roleFor(BotCapability.Research, ExecutionMode.ReadOnly))
        assertEquals(ModelRouter.ROLE_GARDENER_CHEAP, ModelRouter.roleFor(BotCapability.Gardener, ExecutionMode.GardenerRun))
        assertEquals(ModelRouter.ROLE_PLANNER, ModelRouter.roleFor(BotCapability.Autopilot, ExecutionMode.AutopilotRun))
        assertEquals(ModelRouter.ROLE_DEEP_THINKER, ModelRouter.roleFor(BotCapability.Coding, ExecutionMode.Gear(4)))
        assertNull(ModelRouter.roleFor(BotCapability.Coding, ExecutionMode.Gear(2)))
        assertNull(ModelRouter.roleFor(BotCapability.Coding, ExecutionMode.SinglePass))
        ModelRouter.roleFor(BotCapability.Coding, ExecutionMode.CriticReview).let { assertTrue(it in ModelRouter.ALL_ROLES) }
    }

    // --- CapabilityDispatcher ---

    @Test
    fun `research dispatch is read-only and has no write tools`() {
        val grant = CapabilityDispatcher.dispatch(BotCapability.Research, readOnly = true)
        assertTrue(grant.readOnly)
        assertFalse(grant.requiresUserConfirm)
        assertFalse(CapabilityDispatcher.TOOL_PATCH_FILE in grant.tools)
        assertFalse(CapabilityDispatcher.TOOL_RUN_SHELL in grant.tools)
        assertFalse(CapabilityDispatcher.TOOL_GITHUB_PR in grant.tools)
        assertTrue(CapabilityDispatcher.TOOL_READ_FILE in grant.tools)
        assertTrue(ToolPermission.NETWORK in grant.permissions)
        assertFalse(ToolPermission.WRITE in grant.permissions)
        assertFalse(grant.allowAutoMerge)
    }

    @Test
    fun `coding dispatch includes write and execute tools`() {
        val grant = CapabilityDispatcher.dispatch(BotCapability.Coding, readOnly = false)
        assertTrue(CapabilityDispatcher.TOOL_PATCH_FILE in grant.tools)
        assertTrue(CapabilityDispatcher.TOOL_RUN_GRADLE in grant.tools)
        assertTrue(ToolPermission.WRITE in grant.permissions)
        assertTrue(ToolPermission.EXECUTE in grant.permissions)
    }

    @Test
    fun `coding dispatch under readOnly strips all write tools`() {
        val grant = CapabilityDispatcher.dispatch(BotCapability.Coding, readOnly = true)
        assertTrue(grant.readOnly)
        assertFalse(CapabilityDispatcher.TOOL_PATCH_FILE in grant.tools)
        assertFalse(CapabilityDispatcher.TOOL_WRITE_FILE in grant.tools)
        assertFalse(CapabilityDispatcher.TOOL_RUN_SHELL in grant.tools)
        assertFalse(ToolPermission.WRITE in grant.permissions)
    }

    @Test
    fun `pr release dispatch always requires user confirm and never auto-merges`() {
        val grant = CapabilityDispatcher.dispatch(BotCapability.PrMergeRelease, readOnly = false)
        assertTrue(grant.requiresUserConfirm)
        assertFalse(grant.allowAutoMerge)
        assertTrue(ToolPermission.MERGE_REQUEST in grant.permissions)
        // Merge YÜRÜTME izni diye bir şey yok; yalnızca talep hazırlanır.
        assertTrue(grant.tools.none { it.contains("merge") })
    }

    @Test
    fun `pr release under readOnly cannot open prs`() {
        val grant = CapabilityDispatcher.dispatch(BotCapability.PrMergeRelease, readOnly = true)
        assertFalse(CapabilityDispatcher.TOOL_GITHUB_PR in grant.tools)
        assertFalse(CapabilityDispatcher.TOOL_GITHUB_RELEASE in grant.tools)
        assertFalse(ToolPermission.PR_CREATE in grant.permissions)
    }

    @Test
    fun `security audit dispatch is scan-only`() {
        val grant = CapabilityDispatcher.dispatch(BotCapability.SecurityAudit, readOnly = true)
        assertTrue(CapabilityDispatcher.TOOL_SECURITY_SCAN in grant.tools)
        assertFalse(CapabilityDispatcher.TOOL_PATCH_FILE in grant.tools)
    }

    @Test
    fun `dispatch from decision mirrors capability and readOnly`() {
        val decision =
            RoutingDecision(
                capability = BotCapability.Gardener,
                mode = ExecutionMode.GardenerRun,
                readOnly = true,
            )
        val grant = CapabilityDispatcher.dispatch(decision)
        assertEquals(BotCapability.Gardener, grant.capability)
        assertTrue(grant.readOnly)
        assertTrue(CapabilityDispatcher.TOOL_GARDENER_SCAN in grant.tools)
    }

    // --- ExecutionPlanner ---

    @Test
    fun `read-only plan contains no write tools`() {
        val plan =
            ExecutionPlanner.planFor(
                RoutingDecision(BotCapability.Research, ExecutionMode.ReadOnly, readOnly = true),
            )
        assertTrue(plan.readOnly)
        assertFalse(plan.allowAutoMerge)
        plan.steps.forEach { step ->
            val tool = step.tool ?: return@forEach
            assertTrue(
                "Read-only planda yazma aracı olamaz: $tool",
                tool in CapabilityDispatcher.filterReadOnly(setOf(tool)),
            )
        }
    }

    @Test
    fun `pr release plan has hard stops and no merge step`() {
        val plan =
            ExecutionPlanner.planFor(
                RoutingDecision(
                    capability = BotCapability.PrMergeRelease,
                    mode = ExecutionMode.SinglePass,
                    criticRequired = true,
                    securityGate = true,
                ),
            )
        assertTrue(plan.securityGate)
        assertTrue(plan.criticGate)
        assertTrue(plan.steps.any { it.hardStop })
        assertTrue(plan.steps.none { it.tool?.contains("merge") == true })
        assertFalse(plan.allowAutoMerge)
    }

    @Test
    fun `parallel swarm plan joins all workers before verification`() {
        val plan =
            ExecutionPlanner.planFor(
                RoutingDecision(BotCapability.Coding, ExecutionMode.ParallelSwarm(3)),
            )
        val workers = plan.steps.filter { it.id.startsWith("w") }
        assertEquals(3, workers.size)
        val join = plan.steps.first { it.id == "join" }
        assertEquals(workers.map { it.id }.toSet(), join.dependsOn.toSet())
        val verify = plan.steps.first { it.id == "verify" }
        assertEquals(listOf("join"), verify.dependsOn)
    }

    @Test
    fun `critic review plan gates implementation with critic step`() {
        val plan =
            ExecutionPlanner.planFor(
                RoutingDecision(BotCapability.Coding, ExecutionMode.CriticReview, criticRequired = true),
            )
        assertTrue(plan.criticGate)
        val critic = plan.steps.first { it.title.contains("Critic") }
        assertEquals(listOf("s1"), critic.dependsOn)
    }

    @Test
    fun `autopilot plan hard-stops before push`() {
        val plan =
            ExecutionPlanner.planFor(
                RoutingDecision(BotCapability.Autopilot, ExecutionMode.AutopilotRun),
            )
        val push = plan.steps.last()
        assertTrue(push.hardStop)
        assertEquals(CapabilityDispatcher.TOOL_GITHUB_PR, push.tool)
    }

    @Test
    fun `gear plan collects context implements and verifies`() {
        val plan =
            ExecutionPlanner.planFor(
                RoutingDecision(BotCapability.Coding, ExecutionMode.Gear(4), gear = 4),
            )
        assertEquals(3, plan.steps.size)
        assertEquals(CapabilityDispatcher.TOOL_RUN_GRADLE, plan.steps.last().tool)
    }

    @Test
    fun `plans are deterministic`() {
        val d = RoutingDecision(BotCapability.Coding, ExecutionMode.Gear(3))
        assertEquals(ExecutionPlanner.planFor(d), ExecutionPlanner.planFor(d))
    }
}
