package com.suarez.coder.bots

import android.content.Context
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.StopException
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.memory.MemoryRuntime
import kotlinx.coroutines.withTimeout

/**
 * Default bot worker: runs the mission headlessly with [Agent] (unattended, write-guarded to the
 * bot's branch prefix or strictly read-only for ResearcherBot, budget & daily wallet guarded)
 * and streams every agent update into the mission's linked chat via [MissionChat.syncFrom].
 */
class AgentBotWorker(
    private val context: Context,
    private val rateLimiter: FreeModelRateLimiter,
    private val walletGuard: BotWalletGuard? = null,
    private val researchSkillLoader: ResearchSkillLoader? = null,
    private val researchReportStore: ResearchReportStore? = null,
) {
    suspend fun run(mission: BotMission, profile: BotProfile, chat: MissionChat) {
        val settings = Settings(context)
        val safe = profile.sanitized()
        val repo = mission.repo.ifBlank { safe.defaultRepo }
        val agent = Agent(settings, context.filesDir)
        agent.unattended = true
        agent.forcedReadOnly = safe.readOnly
        agent.botProfile = safe
        agent.memoryStore = MemoryRuntime.store(context)
        agent.tools.repoOverride = repo
        agent.tools.activeBotProfile = safe
        agent.tools.researchSkillLoader = researchSkillLoader
        agent.tools.researchReportStore = researchReportStore
        val evoBridge = com.suarez.coder.evolution.ResearchToEvolutionBridge(
            queueFile = com.suarez.coder.evolution.ResearchToEvolutionBridge.defaultFile(java.io.File(context.filesDir, "evolution")),
            semanticHub = MemoryRuntime.semanticMemoryHub(context),
        )
        agent.tools.researchEvolutionBridge = evoBridge
        agent.context.repoOverride = repo
        agent.tools.github.writeGuard = { _, branch ->
            if (safe.readOnly || safe.id == ResearcherBotProfile.BOT_ID) {
                "ResearcherBot salt-okunurdur (readOnly=true); repo değişikliği yapamaz."
            } else if (branch != null && !branch.startsWith(safe.branchPrefix)) {
                "Bot yalnızca '${safe.branchPrefix}*' dallarına yazabilir."
            } else null
        }

        val freeOnly = safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY
        val freeCands = agent.freeCandidates()
        val resolvedBot = com.suarez.coder.llm.RoleBindingResolver.resolveForBot(settings, safe, freeCands)
        val activeModelId: String
        val activeProvider: Provider
        if (safe.endpointBinding != null && safe.endpointBinding.modelId.isNotBlank()) {
            if (resolvedBot == null) {
                chat.append(
                    ChatMessage.Notice(
                        "FREE_ONLY bot politikası için kullanılabilir :free veya NVIDIA NIM ücretsiz model anahtarı bulunamadı.",
                        isError = true,
                    ),
                )
                return
            }
            resolvedBot.freeOnlyWarning?.let { chat.append(ChatMessage.Notice(it)) }
            agent.modelOverride = resolvedBot.ref
            agent.roleOverrides = mapOf("agent" to resolvedBot.ref, "editor" to resolvedBot.ref)
            activeModelId = resolvedBot.ref.model
            activeProvider = resolvedBot.ref.provider
        } else if (freeOnly) {
            val freeRef = freeCands.firstOrNull()
                ?: agent.editorRef().takeIf { agent.isFreeModel(it) }
                ?: safe.supervisorModelId.takeIf { it.contains(":free", true) && settings.openrouterKey.isNotBlank() }
                    ?.let { ModelRef(Provider.OPENROUTER, it) }
            if (freeRef == null) {
                chat.append(
                    ChatMessage.Notice(
                        "FREE_ONLY bot politikası için kullanılabilir :free veya \$0 model anahtarı bulunamadı.",
                        isError = true,
                    ),
                )
                return
            }
            agent.modelOverride = freeRef
            agent.roleOverrides = mapOf("agent" to freeRef, "editor" to freeRef)
            activeModelId = freeRef.model
            activeProvider = freeRef.provider
        } else {
            val roleDefault = com.suarez.coder.llm.RoleBindingResolver.resolve(
                settings,
                com.suarez.coder.data.AgentRole.IMPLEMENTER,
            )
            if (!roleDefault.locked && safe.workerModelPolicy == WorkerModelPolicy.BALANCED) {
                val cheapRef = freeCands.firstOrNull() ?: roleDefault.ref
                agent.roleOverrides = mapOf("agent" to cheapRef, "editor" to cheapRef)
                activeModelId = cheapRef.model
                activeProvider = cheapRef.provider
            } else {
                agent.roleOverrides = mapOf("agent" to roleDefault.ref, "editor" to roleDefault.ref)
                activeModelId = roleDefault.ref.model
                activeProvider = roleDefault.ref.provider
            }
        }

        var spent = 0.0
        agent.onUsage = { spent += it }
        agent.beforeCall = {
            if ((freeOnly && activeProvider != Provider.NVIDIA_NIM) || rateLimiter.isFreeModel(activeModelId)) {
                rateLimiter.acquireBlocking(if (freeOnly && !rateLimiter.isFreeModel(activeModelId)) "openrouter/free" else activeModelId)
            }
            val usesExplicitPaidLock = freeOnly && safe.endpointBinding?.locked == true &&
                !com.suarez.coder.llm.RoleBindingResolver.isFreeEndpoint(settings, activeProvider, activeModelId)
            if (!freeOnly && !usesExplicitPaidLock && spent >= safe.maxBudgetUsd) {
                throw StopException("Bot bütçesi (\$%.2f) doldu.".format(safe.maxBudgetUsd))
            }
            walletGuard?.check(safe)?.let { wVerdict ->
                if (!wVerdict.allowed) {
                    throw StopException("${BotWalletGuard.WALLET_CARD_PREFIX} ${wVerdict.reason}")
                }
            }
        }

        val startCount = chat.messages.size
        val history = chat.messages.toMutableList()
        val ui = object : AgentUi {
            override fun update() {
                runCatching { chat.syncFrom(history.toList()) }
            }
            override suspend fun confirm(title: String, body: String, okText: String, cancelText: String): Boolean =
                !safe.readOnly && (title.startsWith("İzin ver") || title.startsWith("Commit onayı"))
        }

        val outcome = try {
            withTimeout(AGENT_TIMEOUT_MS) { agent.run(history, ui) }
            null
        } catch (e: StopException) {
            e.message ?: "Durduruldu"
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            "Zaman aşımı"
        }
        outcome?.let { history += ChatMessage.Notice(it, isError = true) }
        chat.syncFrom(history.toList())

        val delta = history.drop(startCount)
        val turnTokens = delta.filterIsInstance<ChatMessage.UsageRecord>()
            .sumOf { (it.usage.input + it.usage.output + it.usage.thoughts).toLong() }
        walletGuard?.recordSpend(safe, turnTokens, spent)

        val text = history.joinToString("\n") {
            when (it) {
                is ChatMessage.Assistant -> it.text
                is ChatMessage.ToolResult -> it.content
                else -> ""
            }
        }
        if (safe.readOnly && researchReportStore != null) {
            val answer = delta.filterIsInstance<ChatMessage.Assistant>().lastOrNull()?.text.orEmpty()
            val alreadySaved = delta.filterIsInstance<ChatMessage.ToolResult>().any { it.name == "research_save_report" && !it.isError }
            if (answer.isNotBlank() && !alreadySaved) {
                val urls = Regex("https?://[^\\s)\\]>\"']+").findAll(text).map { it.value }.distinct().take(10).toList()
                val rep = ResearchReport(
                    title = mission.userIdea.take(80),
                    query = mission.userIdea,
                    summary = answer.lineSequence().firstOrNull { it.isNotBlank() }?.take(220) ?: answer.take(220),
                    findingsMarkdown = answer.take(6_000),
                    sourceUrls = urls,
                    confidence = if (urls.size >= 2) "YÜKSEK" else if (urls.size == 1) "ORTA" else "DÜŞÜK",
                )
                researchReportStore.save(rep)
                runCatching { evoBridge.enqueueFromReport(rep) }
            }
        }
        val pr = Regex("https://github\\.com/[\\w.-]+/[\\w.-]+/pull/\\d+").findAll(text).lastOrNull()?.value
        if (!safe.readOnly && pr != null && history.none { it is ChatMessage.Notice && it.text.contains(pr) }) {
            chat.append(ChatMessage.Notice("PR açıldı: $pr"))
        }
    }

    companion object {
        const val AGENT_TIMEOUT_MS = 90 * 60_000L
    }
}
