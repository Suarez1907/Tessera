package com.suarez.coder.ui

import com.suarez.coder.diff.DiffFile
import com.suarez.coder.diff.DiffLines
import com.suarez.coder.execution.ChatMark
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import com.suarez.coder.tools.GitHub
import com.suarez.coder.ui.chat.SOLVE_CONFLICT
import com.suarez.coder.ui.chat.mergeQuestion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_PATCH_CHARS = 600_000

/** The repository of the pull request as its own link says it. The chat may point to another one by now. */
internal val Delivery.repo: String get() = Regex("""^https?://[^/]+/([^/]+/[^/]+)/pull/\d+""").find(prUrl)?.groupValues?.get(1).orEmpty()

/** Asks GitHub how the pull request stands, and puts the answer into the chat. Without one, everything stays as it is. */
internal suspend fun ChatViewModel.refreshDelivery(delivery: Delivery): Delivery {
    val number = delivery.prNumber
    if (number == null || delivery.repo.isEmpty() || settings.githubToken.isBlank()) return delivery
    val now = withContext(Dispatchers.IO) { runCatching { agent.tools.github.pullRequestState(delivery.repo, number) }.getOrNull() } ?: return delivery
    withContext(Dispatchers.Main.immediate) { updateDelivery(delivery.prUrl) { d, newest -> d.with(now, newest) } }
    return delivery.with(now, newest = true)
}

/** The checks belong to the newest commit, so only the newest delivery gets them. */
private fun Delivery.with(
    now: GitHub.PullRequestState,
    newest: Boolean,
): Delivery =
    when {
        now.merged -> copy(merged = true)
        !newest -> copy(closed = now.closed)
        now.ci.isEmpty() -> copy(closed = now.closed, conflict = now.conflict)
        else -> copy(closed = now.closed, conflict = now.conflict, ci = now.ci, failingChecks = now.failing)
    }

/** What this chat delivered last, or last to pull request [number]. What stands above a split was delivered in another chat. */
internal fun ChatViewModel.lastDelivery(number: Int = 0): Delivery? =
    messages.asReversed().asSequence().takeWhile { number > 0 || ChatMark.sourceOf(it) == null }.firstNotNullOfOrNull { m ->
        (m as? ChatMessage.Assistant)?.delivery?.takeIf { it.prUrl.isNotEmpty() && (number == 0 || it.prNumber == number) }
    }

/** The user wrote that the pull request shall be merged. That asks and does the same as the button on its card. */
internal suspend fun ChatViewModel.mergeInWords(delivery: Delivery) {
    val chat = currentSessionId
    val now = refreshDelivery(delivery)
    val name = "PR #${now.prNumber}"
    val said =
        when {
            now.merged -> "$name zaten birleştirilmiş."
            now.closed -> "$name kapatılmış, birleştirilemez."
            now.conflict -> "$name hedef dalla çakışıyor. Kartındaki “$SOLVE_CONFLICT” düğmesiyle çakışmayı çözdürebilirsin."
            else -> {
                val (question, yes) = mergeQuestion(now)
                val agreed = ui.confirm("$name birleştirilsin mi?", question, yes, "Vazgeç")
                if (chat != currentSessionId) return
                if (!agreed) "Birleştirme iptal edildi." else if (mergeDelivery(now)) "$name birleştirildi." else return
            }
        }
    if (chat == currentSessionId) say(ChatMessage.Assistant(said))
}

/** A tap that stands for a typed message. What waits in the composer stays there. */
internal fun ChatViewModel.sendForTap(text: String) {
    val pictures = attachments.toList()
    val documents = docs.toList()
    attachments.clear()
    docs.clear()
    send(text)
    attachments += pictures
    docs += documents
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

/** Merges on the runner, by the user's own tap or words. False when that did not work, which the chat then says. */
internal suspend fun ChatViewModel.mergeDelivery(delivery: Delivery): Boolean {
    val number = delivery.prNumber ?: return false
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
    withContext(Dispatchers.Main.immediate) {
        if (result.merged) {
            lastKnownPrNumber = number
            updateDelivery(delivery.prUrl) { d, _ -> d.copy(merged = true) }
        } else {
            say(ChatMessage.Notice("PR #$number birleştirilemedi: ${result.message}", isError = true))
        }
    }
    if (!result.merged) refreshDelivery(delivery)
    return result.merged
}

/** Changes every delivery of a pull request, also in the copy that a running job writes to. The last one is the newest. */
private fun ChatViewModel.updateDelivery(
    prUrl: String,
    change: (Delivery, newest: Boolean) -> Delivery,
) {
    fun MutableList<ChatMessage>.change(): Boolean {
        val at = indices.filter { (this[it] as? ChatMessage.Assistant)?.delivery?.prUrl == prUrl }
        var changed = false
        for (i in at) {
            val message = this[i] as ChatMessage.Assistant
            val after = change(message.delivery!!, i == at.last())
            if (after == message.delivery) continue
            this[i] = message.copy(delivery = after)
            changed = true
        }
        return changed
    }
    vpsChats[currentSessionId]?.let { chat -> synchronized(chat.work) { chat.work.change() } }
    if (messages.change()) save(now = true)
}

/** Adds a line to the shown chat, also in the copy that a running job writes to. */
internal fun ChatViewModel.say(message: ChatMessage) {
    vpsChats[currentSessionId]?.let { chat -> synchronized(chat.work) { chat.work += message } }
    messages += message
    save(now = true)
}
