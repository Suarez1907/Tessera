package com.suarez.coder.ui

import org.json.JSONObject
import java.net.URI

enum class ConversationalRoute {
    CHAT, WEB_RESEARCH, REPO_READ, CODING_JOB
}

enum class ChatToolStatus {
    RUNNING, SUCCEEDED, FAILED
}

data class ChatSource(val title: String, val url: String)

data class ChatToolChip(
    val toolName: String,
    val summary: String,
    val status: ChatToolStatus,
    val callId: String = "",
    val sources: List<ChatSource> = emptyList(),
)

data class PendingJobConfirmation(
    val turnId: String,
    val summary: String,
    val repo: String?,
    val branch: String?,
    val estimatedBudgetUsd: Double? = null,
)

data class ConversationalTurnItem(
    val turnId: String,
    val clientMessageId: String,
    val route: ConversationalRoute? = null,
    val routeReason: String? = null,
    val text: String = "",
    val tools: List<ChatToolChip> = emptyList(),
    val sources: List<ChatSource> = emptyList(),
    val jobId: String? = null,
    val jobBranch: String? = null,
    val jobStatus: String? = null,
    val jobMessage: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val messageCostUsd: Double? = null,
    val turnCostUsd: Double? = null,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val isTyping: Boolean = true,
)

data class ConversationalChatUiState(
    val repo: String? = null,
    val turns: List<ConversationalTurnItem> = emptyList(),
    val pendingConfirmation: PendingJobConfirmation? = null,
)

internal fun isSafeChatSourceUrl(url: String): Boolean = try {
    val uri = URI(url)
    (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) &&
        !uri.host.isNullOrBlank() && uri.userInfo == null
} catch (_: IllegalArgumentException) {
    false
} catch (_: java.net.URISyntaxException) {
    false
}

private fun JSONObject.stringOrNull(key: String): String? = opt(key) as? String

private fun JSONObject.numberOrNull(key: String): Number? = opt(key) as? Number

private fun JSONObject.sources(): List<ChatSource> {
    val array = optJSONArray("sources") ?: return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        val source = array.optJSONObject(index) ?: return@mapNotNull null
        val title = source.stringOrNull("title") ?: return@mapNotNull null
        val url = source.stringOrNull("url") ?: return@mapNotNull null
        ChatSource(title, url)
    }
}

/** Applies one contract SSE data object. Unknown, malformed, or unrelated events are ignored. */
fun reduceChatEvent(state: ConversationalChatUiState, eventType: String, payloadJson: String): ConversationalChatUiState {
    val payload = try {
        JSONObject(payloadJson)
    } catch (_: org.json.JSONException) {
        return state
    }
    val turnId = payload.stringOrNull("turnId")?.takeIf { it.isNotBlank() } ?: return state
    val clientMessageId = payload.stringOrNull("clientMessageId")?.takeIf { it.isNotBlank() } ?: return state
    val index = state.turns.indexOfFirst { it.turnId == turnId }

    if (eventType == "turn_started") {
        if (index >= 0 || state.turns.any { it.isTyping }) return state
        return state.copy(
            turns = state.turns + ConversationalTurnItem(
                turnId = turnId,
                clientMessageId = clientMessageId,
                startedAtMs = payload.numberOrNull("atMs")?.toLong(),
            ),
            pendingConfirmation = null,
        )
    }
    if (index < 0) return state
    val turn = state.turns[index]
    if (turn.clientMessageId != clientMessageId || !turn.isTyping) return state
    if (turn.errorCode != null && eventType != "turn_done") return state
    var pending = state.pendingConfirmation
    val updated = when (eventType) {
        "route_decided" -> {
            val route = when (payload.stringOrNull("route")) {
                "chat" -> ConversationalRoute.CHAT
                "web_research" -> ConversationalRoute.WEB_RESEARCH
                "repo_read" -> ConversationalRoute.REPO_READ
                "coding_job" -> ConversationalRoute.CODING_JOB
                else -> return state
            }
            turn.copy(route = route, routeReason = payload.stringOrNull("reason"))
        }
        "tool_call" -> {
            val callId = payload.stringOrNull("callId")?.takeIf { it.isNotBlank() } ?: return state
            val tool = payload.stringOrNull("tool") ?: return state
            val summary = payload.stringOrNull("summary") ?: return state
            if (turn.tools.any { it.callId == callId }) return state
            turn.copy(tools = turn.tools + ChatToolChip(tool, summary, ChatToolStatus.RUNNING, callId))
        }
        "tool_result" -> {
            val callId = payload.stringOrNull("callId") ?: return state
            val ok = payload.opt("ok") as? Boolean ?: return state
            val summary = payload.stringOrNull("summary") ?: return state
            if (turn.tools.none { it.callId == callId }) return state
            turn.copy(tools = turn.tools.map {
                if (it.callId == callId) it.copy(
                    summary = summary,
                    status = if (ok) ChatToolStatus.SUCCEEDED else ChatToolStatus.FAILED,
                    sources = payload.sources(),
                ) else it
            })
        }
        "delta" -> turn.copy(text = turn.text + (payload.stringOrNull("text") ?: return state))
        "confirmation_required" -> {
            if (turn.route != ConversationalRoute.CODING_JOB || payload.stringOrNull("action") != "start_coding_job") return state
            val prompt = payload.stringOrNull("prompt") ?: return state
            pending = PendingJobConfirmation(
                turnId, prompt, state.repo, payload.stringOrNull("branch"), payload.numberOrNull("estimatedBudgetUsd")?.toDouble(),
            )
            turn
        }
        "job_started" -> {
            val jobId = payload.stringOrNull("jobId") ?: return state
            if (pending?.turnId == turnId) pending = null
            turn.copy(jobId = jobId, jobBranch = payload.stringOrNull("branch"))
        }
        "job_progress" -> {
            val jobId = payload.stringOrNull("jobId") ?: return state
            if (turn.jobId != jobId) return state
            turn.copy(jobStatus = payload.stringOrNull("status") ?: return state, jobMessage = payload.stringOrNull("message") ?: return state)
        }
        "message_done" -> {
            val text = payload.stringOrNull("text") ?: return state
            if (pending?.turnId == turnId) pending = null
            turn.copy(text = text, sources = payload.sources(), messageCostUsd = payload.numberOrNull("costUsd")?.toDouble())
        }
        "turn_error" -> {
            val code = payload.stringOrNull("code") ?: return state
            val message = payload.stringOrNull("message") ?: return state
            if (pending?.turnId == turnId) pending = null
            turn.copy(errorCode = code, errorMessage = message)
        }
        "turn_done" -> {
            if (pending?.turnId == turnId) pending = null
            turn.copy(isTyping = false, turnCostUsd = payload.numberOrNull("costUsd")?.toDouble(), finishedAtMs = payload.numberOrNull("atMs")?.toLong())
        }
        else -> return state
    }
    return state.copy(turns = state.turns.toMutableList().also { it[index] = updated }.toList(), pendingConfirmation = pending)
}
