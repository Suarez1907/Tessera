package com.suarez.coder.ui

import com.suarez.coder.diff.DiffFile
import com.suarez.coder.diff.DiffLines
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_PATCH_CHARS = 600_000

/** The repository of the pull request as its own link says it. The chat may point to another one by now. */
internal val Delivery.repo: String get() = Regex("""^https?://[^/]+/([^/]+/[^/]+)/pull/\d+""").find(prUrl)?.groupValues?.get(1).orEmpty()

/** Asks GitHub how the pull request stands and puts the answer into the chat. */
internal suspend fun ChatViewModel.refreshDelivery(delivery: Delivery) {
    val number = delivery.prNumber ?: return
    if (delivery.repo.isEmpty() || settings.githubToken.isBlank()) return
    val now = withContext(Dispatchers.IO) { runCatching { agent.tools.github.pullRequestState(delivery.repo, number) }.getOrNull() } ?: return
    updateDelivery(delivery.prUrl) { d, newest ->
        when {
            now.merged -> d.copy(merged = true)
            newest && now.ci.isNotEmpty() -> d.copy(ci = now.ci, failingChecks = now.failing)
            else -> d
        }
    }
}

/** The whole change as GitHub has it. Without access, what the steps of the job said about it. */
internal suspend fun ChatViewModel.diffOf(delivery: Delivery): List<DiffFile> {
    val number = delivery.prNumber
    val patch =
        if (number == null || settings.githubToken.isBlank()) {
            ""
        } else {
            withContext(Dispatchers.IO) { runCatching { agent.tools.github.pullRequestPatch(delivery.repo, number, MAX_PATCH_CHARS) }.getOrDefault("") }
        }
    val files = withContext(Dispatchers.Default) { DiffLines.fromUnified(listOf(patch)) }
    if (files.isNotEmpty()) return files
    val end = messages.indexOfLast { (it as? ChatMessage.Assistant)?.delivery == delivery }
    val steps = messages.take(end.coerceAtLeast(0)).takeLastWhile { it !is ChatMessage.User }
    return DiffLines.fromUnified(steps.mapNotNull { m -> (m as? ChatMessage.Notice)?.takeIf { it.step != null }?.detail?.takeIf { it.contains("@@") } })
}

/** Merges on the runner, by the user's own tap. */
internal suspend fun ChatViewModel.mergeDelivery(delivery: Delivery) {
    val number = delivery.prNumber ?: return
    val token = settings.githubToken
    val result =
        withContext(Dispatchers.IO) {
            runCatching {
                buildPersistentRunnerClient(settings.sandboxUrl).mergePullRequest(repo = delivery.repo, prNumber = number, commitTitle = "", githubToken = token)
            }.getOrElse { e ->
                val why = PersistentVpsRunnerClient.redactSecret(e.message.orEmpty(), token)
                PersistentVpsRunnerClient.MergePullRequestResult(ok = false, merged = false, prNumber = number, code = 0, message = why)
            }
        }
    if (result.merged) {
        lastKnownPrNumber = number
        updateDelivery(delivery.prUrl) { d, _ -> d.copy(merged = true) }
    } else {
        say(ChatMessage.Notice("PR #$number birleştirilemedi: ${result.message}", isError = true))
    }
}

/** Changes every delivery of a pull request, also in the copy that a running job writes to. The last one is the newest. */
private fun ChatViewModel.updateDelivery(
    prUrl: String,
    change: (Delivery, newest: Boolean) -> Delivery,
) {
    fun MutableList<ChatMessage>.change() {
        val at = indices.filter { (this[it] as? ChatMessage.Assistant)?.delivery?.prUrl == prUrl }
        for (i in at) (this[i] as ChatMessage.Assistant).let { m -> this[i] = m.copy(delivery = change(m.delivery!!, i == at.last())) }
    }
    vpsChats[currentSessionId]?.let { chat -> synchronized(chat.work) { chat.work.change() } }
    messages.change()
    save(now = true)
}

private fun ChatViewModel.say(notice: ChatMessage.Notice) {
    vpsChats[currentSessionId]?.let { chat -> synchronized(chat.work) { chat.work += notice } }
    messages += notice
    save(now = true)
}
