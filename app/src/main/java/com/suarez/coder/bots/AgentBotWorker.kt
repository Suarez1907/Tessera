package com.suarez.coder.bots

import android.content.Context
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.StopException
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.withTimeout

/**
 * Default bot worker: runs the mission headlessly with [Agent] (unattended, write-guarded to the
 * bot's branch prefix, budget from the bot profile) and streams every agent update into the
 * mission's linked chat via [MissionChat.syncFrom].
 */
class AgentBotWorker(
    private val context: Context,
    private val rateLimiter: FreeModelRateLimiter,
) {
    suspend fun run(mission: BotMission, profile: BotProfile, chat: MissionChat) {
        val settings = Settings(context)
        val safe = profile.sanitized()
        val repo = mission.repo.ifBlank { safe.defaultRepo }
        val agent = Agent(settings, context.filesDir)
        agent.unattended = true
        agent.tools.repoOverride = repo
        agent.context.repoOverride = repo
        agent.tools.github.writeGuard = { _, branch ->
            if (branch != null && !branch.startsWith(safe.branchPrefix))
                "Bot yalnızca '${safe.branchPrefix}*' dallarına yazabilir." else null
        }
        val freeOnly = safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY
        var spent = 0.0
        agent.onUsage = { spent += it }
        agent.beforeCall = {
            if (freeOnly) rateLimiter.acquireBlocking("openrouter/free")
            if (spent >= safe.maxBudgetUsd) throw StopException("Bot bütçesi (\$%.2f) doldu.".format(safe.maxBudgetUsd))
        }

        val history = chat.messages.toMutableList()
        val ui = object : AgentUi {
            override fun update() {
                runCatching { chat.syncFrom(history.toList()) }
            }
            override suspend fun confirm(title: String, body: String, okText: String, cancelText: String): Boolean =
                title.startsWith("İzin ver") || title.startsWith("Commit onayı")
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

        val text = history.joinToString("\n") {
            when (it) {
                is ChatMessage.Assistant -> it.text
                is ChatMessage.ToolResult -> it.content
                else -> ""
            }
        }
        val pr = Regex("https://github\\.com/[\\w.-]+/[\\w.-]+/pull/\\d+").findAll(text).lastOrNull()?.value
        if (pr != null && history.none { it is ChatMessage.Notice && it.text.contains(pr) }) {
            chat.append(ChatMessage.Notice("PR açıldı: $pr"))
        }
    }

    companion object {
        const val AGENT_TIMEOUT_MS = 90 * 60_000L
    }
}
