package com.suarez.coder.bots

import com.suarez.coder.agent.Agent
import com.suarez.coder.data.RoleRoutingMatrix
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.omni.OmniCapability
import com.suarez.coder.omni.OmniCapabilityRouter
import com.suarez.coder.omni.OmniRoutingContext
import com.suarez.coder.omni.OmniRoutingDecision
import com.suarez.coder.omni.OmniRoutingMetadata

/**
 * Bridges `:core`'s pure [OmniCapabilityRouter] with `:app` bot profiles, [RoleBindingResolver],
 * [Agent] read-only enforcement, and append-only [ChatMessage.RouteInfo] metadata.
 */
object OmniBotDispatcher {

    data class ResolvedOmniDispatch(
        val decision: OmniRoutingDecision,
        val cleanPrompt: String,
        val targetBot: BotProfile?,
        val routeInfo: ChatMessage.RouteInfo,
        val effectiveReadOnly: Boolean,
        val useKonsey: Boolean,
        val useVpsAllowed: Boolean,
        val resolvedEndpoint: RoleBindingResolver.ResolvedEndpoint?,
        val allowAutoMerge: Boolean = false,
    ) {
        init {
            require(!allowAutoMerge) { "allowAutoMerge must stay false" }
            require(decision.primaryCapability != OmniCapability.RESEARCH_READ_ONLY || effectiveReadOnly) {
                "RESEARCH_READ_ONLY must strictly enforce readOnly = true"
            }
        }
    }

    fun buildContext(
        settings: Settings?,
        bots: List<BotProfile>,
        repo: String = "",
        branch: String = "",
        hasAttachments: Boolean = false,
        previousCapability: OmniCapability? = null,
        openTask: Boolean = false,
    ): OmniRoutingContext {
        val sanitizedBots = bots.map { it.sanitized() }
        val nonOmniBots = sanitizedBots.filterNot { OmniBotProfile.isOmni(it) }
        val handles = LinkedHashMap<String, String>()
        nonOmniBots.forEach { bot ->
            handles[bot.handle] = bot.id
        }
        val readOnlyIds = nonOmniBots
            .filter { it.readOnly || it.id == ResearcherBotProfile.BOT_ID }
            .map { it.id }
            .toSet() + ResearcherBotProfile.BOT_ID
        val lockedBotIds = sanitizedBots
            .filter { it.endpointBinding?.locked == true && it.endpointBinding.modelId.isNotBlank() }
            .map { it.id }
            .toSet()
        val effectiveRepo = repo.ifBlank { settings?.contextRepo.orEmpty().ifBlank { settings?.defaultRepo.orEmpty() } }
        val effectiveBranch = branch.ifBlank { settings?.contextRef.orEmpty().ifBlank { settings?.defaultBranch.orEmpty() } }
        return OmniRoutingContext(
            activeRepo = effectiveRepo,
            activeBranch = effectiveBranch,
            contextFiles = settings?.contextFiles.orEmpty(),
            hasAttachments = hasAttachments,
            hasVpsConfigured = settings?.sandboxUrl.orEmpty().isNotBlank(),
            roleRoutingMatrix = settings?.roleRoutingMatrix ?: RoleRoutingMatrix(),
            knownBotHandles = handles,
            readOnlyBotIds = readOnlyIds,
            lockedBotIds = lockedBotIds,
            previousCapability = previousCapability,
            openTask = openTask,
        )
    }

    fun route(
        prompt: String,
        settings: Settings?,
        bots: List<BotProfile>,
        repo: String = "",
        branch: String = "",
        hasAttachments: Boolean = false,
        previousCapability: OmniCapability? = null,
        openTask: Boolean = false,
    ): ResolvedOmniDispatch {
        val context = buildContext(
            settings = settings,
            bots = bots,
            repo = repo,
            branch = branch,
            hasAttachments = hasAttachments,
            previousCapability = previousCapability,
            openTask = openTask,
        )
        val decision = OmniCapabilityRouter.route(prompt, context)
        val cleanPrompt = OmniCapabilityRouter.stripTriggerAndOverrideTags(prompt)
        val rawBot = resolveTargetBot(decision, bots, context.activeRepo)
        val effectiveReadOnly = decision.readOnlyEnforced ||
            decision.primaryCapability == OmniCapability.RESEARCH_READ_ONLY ||
            rawBot?.readOnly == true ||
            rawBot?.id == ResearcherBotProfile.BOT_ID
        val safeBot = rawBot?.let { bot ->
            if (effectiveReadOnly) {
                bot.copy(
                    readOnly = true,
                    enableShellTool = false,
                    preferVpsPersistent = false,
                    autoRebase = false,
                    waitForCi = false,
                    allowedTools = ResearcherBotProfile.ALLOWED_TOOLS,
                    allowAutoMerge = false,
                ).sanitized()
            } else {
                bot.copy(allowAutoMerge = false).sanitized()
            }
        }
        val resolvedEndpoint = resolveReadOnlyPreservingEndpoint(settings, decision, safeBot)
        val useKonsey = decision.primaryCapability == OmniCapability.COUNCIL_DEBATE
        val useVpsAllowed = !effectiveReadOnly &&
            !useKonsey &&
            (decision.primaryCapability == OmniCapability.CODE_BUILD_VPS ||
                decision.primaryCapability == OmniCapability.UI_VERIFY_WEB)

        return ResolvedOmniDispatch(
            decision = decision,
            cleanPrompt = cleanPrompt,
            targetBot = safeBot,
            routeInfo = OmniRoutingMetadata.toRouteInfo(decision),
            effectiveReadOnly = effectiveReadOnly,
            useKonsey = useKonsey,
            useVpsAllowed = useVpsAllowed,
            resolvedEndpoint = resolvedEndpoint,
            allowAutoMerge = false,
        )
    }

    /**
     * Enforces ResearcherBot-grade physical read-only walls on [agent] for the routed turn.
     */
    fun enforceReadOnlyOnAgent(agent: Agent, readOnlyBot: BotProfile) {
        val lockedReadOnly = readOnlyBot.copy(
            readOnly = true,
            enableShellTool = false,
            preferVpsPersistent = false,
            autoRebase = false,
            waitForCi = false,
            allowedTools = ResearcherBotProfile.ALLOWED_TOOLS,
            allowAutoMerge = false,
        ).sanitized()
        agent.forcedReadOnly = true
        agent.botProfile = lockedReadOnly
        agent.tools.activeBotProfile = lockedReadOnly
        agent.tools.github.writeGuard = { _, _ ->
            "ResearcherBot salt-okunurdur (readOnly=true); repo değişikliği yapamaz."
        }
    }

    /**
     * Clears per-turn Omni read-only enforcement when executing a non-read-only turn on a reused [Agent].
     */
    fun clearReadOnlyOverrideOnAgent(agent: Agent) {
        agent.forcedReadOnly = false
        agent.botProfile = null
        agent.tools.activeBotProfile = null
        agent.tools.github.writeGuard = null
    }

    private fun resolveTargetBot(
        decision: OmniRoutingDecision,
        bots: List<BotProfile>,
        repo: String,
    ): BotProfile? {
        val nonOmni = bots.map { it.sanitized() }.filterNot { OmniBotProfile.isOmni(it) }
        if (decision.primaryCapability == OmniCapability.RESEARCH_READ_ONLY) {
            return (nonOmni.firstOrNull { it.id == ResearcherBotProfile.BOT_ID }
                ?: nonOmni.firstOrNull { it.readOnly }
                ?: ResearcherBotProfile.create(repo))
                .copy(readOnly = true, allowAutoMerge = false)
                .sanitized()
        }
        val targetId = decision.suggestedBotId ?: return null
        if (targetId == OmniCapabilityRouter.KONSEY_TARGET_ID) return null
        return nonOmni.firstOrNull { it.id == targetId }
            ?: when (targetId) {
                OmniCapabilityRouter.KODCU_BOT_ID -> BotProfileStore.defaultTemplates()
                    .firstOrNull { it.id == OmniCapabilityRouter.KODCU_BOT_ID }
                OmniCapabilityRouter.EVO_BOT_ID -> BotProfileStore.defaultTemplates()
                    .firstOrNull { it.id == OmniCapabilityRouter.EVO_BOT_ID }
                OmniCapabilityRouter.CI_BOT_ID -> BotProfileStore.defaultTemplates()
                    .firstOrNull { it.id == OmniCapabilityRouter.CI_BOT_ID }
                OmniCapabilityRouter.TEST_QA_BOT_ID -> BotProfileStore.defaultTemplates()
                    .firstOrNull { it.id == OmniCapabilityRouter.TEST_QA_BOT_ID }
                OmniCapabilityRouter.RESEARCHER_BOT_ID -> ResearcherBotProfile.create(repo)
                else -> null
            }
    }

    /**
     * Reads [RoleBindingResolver] without ever mutating `locked = true` role or bot bindings.
     */
    private fun resolveReadOnlyPreservingEndpoint(
        settings: Settings?,
        decision: OmniRoutingDecision,
        targetBot: BotProfile?,
    ): RoleBindingResolver.ResolvedEndpoint? {
        if (settings == null) return null
        return runCatching {
            val botBinding = targetBot?.endpointBinding
            if (botBinding != null && botBinding.modelId.isNotBlank()) {
                RoleBindingResolver.resolveForBot(settings, targetBot)
            } else {
                RoleBindingResolver.resolve(settings, decision.primaryCapability.associatedRole)
            }
        }.getOrNull()
    }
}
