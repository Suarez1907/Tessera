package com.suarez.coder.ui

import androidx.lifecycle.viewModelScope
import com.suarez.coder.docs.DocumentReader
import com.suarez.coder.execution.ChatConversation
import com.suarez.coder.execution.ChatMark
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.media.ImagePrep
import com.suarez.coder.ui.chat.WayBack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Collections

/*
 * Going back to an earlier message, and splitting a new chat off there. The talk ends right before that message then, and
 * its words return to the composer. The runner takes the code and the pull requests to the same point.
 */

internal const val TAKING_CODE_BACK = "Kod geri alınıyor…"

private const val STOP_PATIENCE_MS = 20_000L

/** GitHub begins with the checks of a new commit a moment after it was pushed. */
private const val CHECKS_BEGIN_MS = 15_000L

/** Goes back to right before the user's message number [turn]. What works on the chat is stopped first. */
internal fun ChatViewModel.goBackTo(
    turn: Int,
    withCode: Boolean = true,
) {
    if (goingBackIn != null) return
    val sid = currentSessionId
    goingBackIn = sid
    if (pendingChatPrompts.isNotEmpty()) pauseChatQueue("Sohbet geri sarıldı; kuyruk duraklatıldı.")
    viewModelScope.launch {
        try {
            val ended = endWork(sid)
            if (sid != currentSessionId) return@launch
            if (ended) cutAt(turn, withCode) else say(ChatMessage.Notice("Çalışan iş durmadı, bu yüzden sohbet olduğu gibi kaldı. Birazdan yeniden dene.", isError = true))
        } finally {
            goingBackIn = null
        }
    }
}

/** Opens a new chat that goes on from right before the user's message number [turn]. This one stays as it is, and so does the job that works on it. */
internal fun ChatViewModel.splitAt(turn: Int) {
    val chat = messages.toList()
    val at = WayBack.placeOf(chat, turn) ?: return
    val source = currentSessionId
    val target = targetForSession(source).copy()
    val id = sessionStore.newId()
    sessionTargets[id] = target
    viewModelScope.launch {
        sessions =
            withContext(Dispatchers.IO) {
                sessionStore.save(id, ChatMark.splitOff(chat, at, source), target.repo, 0.0, target.branch, target.projectId)
                sessionStore.list()
            }
        openSession(id)
        returnToComposer(chat[at] as ChatMessage.User)
    }
}

/** False when something still works on the chat after all this time. */
private suspend fun ChatViewModel.endWork(sid: String): Boolean {
    pendingRunsForCurrentSession.forEach { cancelPendingRun(it.queueId) }
    val work = listOfNotNull(runs[sid]?.job, vpsJobStreams[sid]).filter { it.isActive }
    if (work.isEmpty()) return true
    // A job that takes code back is over in a moment, and must not end halfway.
    if (vpsChats[sid]?.goesBackOnly != true) {
        stop()
        status = "İş durduruluyor…"
    }
    return withTimeoutOrNull(STOP_PATIENCE_MS) { work.joinAll() } != null
}

private fun ChatViewModel.cutAt(
    turn: Int,
    withCode: Boolean,
) {
    val chat = messages.toList()
    val at = WayBack.placeOf(chat, turn) ?: return
    val takesCodeBack = withCode && WayBack.of(chat, turn).changesCode
    // Nobody can take back what the agent on this phone wrote to GitHub by itself.
    val phoneWroteCode = chat.drop(at).any { m -> (m as? ChatMessage.Assistant)?.toolCalls.orEmpty().any { diffFilesFor(it.name, it.args) != null } }
    sync(ChatMark.cut(chat, at, keepsCode = !takesCodeBack && (!withCode || phoneWroteCode)))
    // All of this was about the messages that are gone now.
    dismissPlan()
    pendingSpec = null
    runError = null
    canRate = false
    lastTraceId = null
    val pull = lastDelivery()
    val number = pull?.prNumber
    if (number == null) prBySession.remove(currentSessionId) else prBySession[currentSessionId] = pull.repo to number
    lastKnownPrNumber = number ?: 0
    lastKnownPrUrl = pull?.prUrl.orEmpty()
    save(now = true)
    returnToComposer(chat[at] as ChatMessage.User)
    if (takesCodeBack) takeCodeBack()
}

/** A message that left the chat goes back to where it was written, so that it can be said in another way. */
private fun ChatViewModel.returnToComposer(message: ChatMessage.User) {
    val (words, documents) = DocumentReader.parts(message.text)
    val room = (DocumentReader.MAX_DOCS - docs.size).coerceAtLeast(0)
    docs += documents.take(room).mapIndexed { i, (name, text) -> ChatViewModel.DocAttachment(System.nanoTime() + i, name, text) }
    attachments += message.images.filter { it !in attachments && File(it).isFile }.take((ImagePrep.MAX_IMAGES - attachments.size).coerceAtLeast(0))
    if (words != ONLY_DOCUMENTS && words != ONLY_PICTURES) returnedDraft = words
}

/** The runner takes the code back to where the talk ends now. No model works for that. When it fails, the next message brings it about. */
private fun ChatViewModel.takeCodeBack() {
    val sid = currentSessionId
    val chat = VpsChatRun(Collections.synchronizedList(ArrayList(messages)))
    val said = ChatConversation.goneBack(sid, chat.snapshot())
    if (said == null || settings.sandboxUrl.isBlank()) {
        chat.transcript.tellOfCode("Kod olduğu gibi kaldı: bu sohbet sunucuda çalışmıyor", failed = true)
        sync(chat.snapshot())
        save(now = true)
        return
    }
    val a = agent
    val target = targetForSession(sid).copy()
    val repo = target.repo.ifBlank { repoNow() }
    // From here on a message goes to this job, which hands it back unread at its end.
    vpsChats[sid] = chat
    running = true
    status = TAKING_CODE_BACK
    runStartedAtMs = clockMs()
    lastMeaningfulProgressMs = runStartedAtMs
    followVpsJob(sid, settings.sandboxUrl.trim(), known = chat) { client ->
        val base = resolveVpsBaseBranch(a, repo, target.branch)
        val job = ChatConversation.goBack(client, buildVpsCreateJobRequest(a, repo, base, prompt = "Kodu geri al.", conversation = said)).jobId
        sessionStore.updateVpsJob(sid, job, null, repo)
        job
    }
}

/**
 * The job that takes the code back is over, or it never began: then [end] is null. [isOutdated] when the runner does not know
 * how to do it. What the user said meanwhile is the next message.
 */
internal suspend fun ChatViewModel.wayBackEnded(
    sid: String,
    chat: VpsChatRun,
    end: PersistentVpsRunnerClient.JobEvent?,
    isOutdated: Boolean = false,
) {
    if (isOutdated) {
        chat.transcript.tellOfCode("Kod olduğu gibi kaldı: sunucudaki işçi eski ve geri almayı bilmiyor, güncellenmesi gerek", failed = true)
    } else if (end == null || end.isFailed || end.isCancelled || end.isStalled) {
        chat.transcript.tellOfCode("Kod şimdi geri alınamadı, sıradaki mesajınla birlikte geri alınacak", failed = true)
    }
    val ending = currentCoroutineContext().job
    viewModelScope.launch {
        ending.join()
        launch { lookAtPullRequest(sid) }
        val unread = if (end?.isCancelled == true) emptyList() else end?.unreadMessages.orEmpty() + chat.unheard + chat.early.map { it.text }
        if (unread.isNotEmpty()) sendAgain(sid, unread) else if (sid == currentSessionId && !chatQueuePaused) resumeChatQueue()
    }
}

/** The pull request has a new commit now, or is open again. */
private suspend fun ChatViewModel.lookAtPullRequest(sid: String) {
    if (sid == currentSessionId) lastDelivery()?.let { refreshDelivery(it) }
    delay(CHECKS_BEGIN_MS)
    if (sid == currentSessionId) lastDelivery()?.takeIf { it.isOpen }?.let { refreshDelivery(it) }
}
