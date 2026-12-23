package com.suarez.coder.ui

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.data.SessionStore
import com.suarez.coder.execution.ChatMark
import com.suarez.coder.execution.JobTranscript
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.WorkStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * A chat while a job on the VPS works on it. The job writes into [work] and the screen shows a copy of it, so what the
 * user says meanwhile has to go in there too: the next step of the job would wipe it off the screen otherwise.
 */
internal class VpsChatRun(
    val work: MutableList<ChatMessage>,
) {
    val transcript = JobTranscript(work)

    /** The user went back and says nothing yet: the job only takes the code along. */
    val goesBackOnly: Boolean = ChatMark.isWayBack(work.lastOrNull { it is ChatMessage.User || ChatMark.isMark(it) })

    /** Null until the runner has taken the job. */
    @Volatile var jobId: String? = null

    /** Said before there was a job to hear it. */
    val early = ArrayList<ChatMessage.User>()

    /** Said, but the job did not take it any more. */
    val unheard = ArrayList<String>()

    fun snapshot(): List<ChatMessage> = synchronized(work) { work.toList() }
}

/** Gives what the user says to the job that works on this chat. The job hears it before its next step. */
internal fun ChatViewModel.tellVpsJob(
    chat: VpsChatRun,
    message: ChatMessage.User,
) {
    val sid = currentSessionId
    synchronized(chat.work) { chat.work += message }
    sync(chat.snapshot())
    save(now = true)
    if (chat.jobId == null) chat.early += message else viewModelScope.launch { deliverToVpsJob(sid, chat, message) }
}

private suspend fun ChatViewModel.deliverToVpsJob(
    sid: String,
    chat: VpsChatRun,
    message: ChatMessage.User,
) {
    val heard = chat.jobId?.let { buildPersistentRunnerClient(settings.sandboxUrl).sendMessage(it, message.text, message.images) } == true
    // A job that is ending does not listen any more. Its end takes care of the message, unless that is already past.
    if (!heard && vpsChats[sid] === chat) {
        chat.unheard += message.text
    } else if (!heard) {
        sendAgain(sid, listOf(message.text))
    }
}

/** The runner has the job now, so it can hear what was said while it was being set up. */
internal fun ChatViewModel.vpsJobStarted(
    sid: String,
    chat: VpsChatRun,
    jobId: String,
) {
    chat.jobId = jobId
    val waiting = chat.early.toList()
    chat.early.clear()
    if (waiting.isNotEmpty()) viewModelScope.launch { waiting.forEach { deliverToVpsJob(sid, chat, it) } }
}

/** What an agent saw, as a file on this device, or null when it cannot be had. [picture] is the one of its step. */
internal suspend fun ChatViewModel.loadSight(picture: String): File? =
    withContext(Dispatchers.IO) {
        val file = SessionStore.sightFile(getApplication<Application>().filesDir, picture)
        if (file.isFile) return@withContext file
        val bytes = buildPersistentRunnerClient(settings.sandboxUrl).fetchPicture(picture) ?: return@withContext null
        runCatching {
            file.parentFile?.mkdirs()
            // Written beside its place first: a file that stands there is complete.
            val part = File.createTempFile("sight", null, file.parentFile)
            part.writeBytes(bytes)
            file.takeIf { part.renameTo(it) }
        }.getOrNull()
    }

/** What the user said too late for the job that just ended. After "Durdur" nothing goes on by itself. */
internal fun unheardIn(
    chat: VpsChatRun,
    end: PersistentVpsRunnerClient.JobEvent?,
): List<String> = if (end == null || end.isCancelled) emptyList() else end.unreadMessages + chat.unheard

/** Makes [texts] the next message of the chat. They move below the answer that they came too late for. */
internal suspend fun ChatViewModel.sendAgain(
    sid: String,
    texts: List<String>,
) {
    // Whoever goes back leaves behind what was said so far.
    if (texts.isEmpty() || goingBackIn == sid) return
    val shown = sid == currentSessionId
    val work = (if (shown) messages.toList() else withContext(Dispatchers.IO) { sessionStore.load(sid) }).toMutableList()
    val images = ArrayList<String>()
    for (text in texts) {
        val at = work.indexOfLast { it is ChatMessage.User && it.text == text }
        if (at >= 0) images += (work.removeAt(at) as ChatMessage.User).images
    }
    work += ChatMessage.User(texts.joinToString("\n\n"), images)
    val target = targetForSession(sid).copy()
    if (shown) {
        sync(work)
        save(now = true)
    } else {
        saveSession(sid, work, now = true, target = target)
    }
    val a = if (shown) agent else wire(Agent(settings, getApplication<Application>().filesDir))
    launchRunNow(sid, target, { t, w, ui -> runOnSelectedBackend(sid, a, t, w, ui, null) }, agentOverride = a, workOverride = work)
}

/** What the model writes right now, put together from the `live` events of a job. */
internal class LiveReply {
    private var call = -1
    private var text = ""

    /** Shows the next piece: the words in the chat, and what else the model does in the line below. */
    fun show(
        event: org.json.JSONObject,
        ui: AgentUi,
    ) {
        if (event.optInt("call") != call) text = ""
        call = event.optInt("call")
        text = text.take(event.optInt("offset")) + event.optString("text")
        ui.streamText(text.ifBlank { null })
        val tool = event.optString("tool")
        val thought = event.optString("thought").trim()
        when {
            tool == "write_file" || tool == "edit_file" -> ui.status("Kod yazıyor" + event.optInt("toolChars").let { if (it > 0) " · $it karakter" else "" })
            thought.isNotEmpty() && text.isBlank() -> ui.status("Düşünüyor: ${thought.take(MAX_THOUGHT)}")
        }
    }

    fun clear(ui: AgentUi) {
        text = ""
        ui.streamText(null)
    }

    private companion object {
        const val MAX_THOUGHT = 90
    }
}

/** The step a job is at, for the line below the chat. */
internal fun runningStepOf(messages: List<ChatMessage>): WorkStep? =
    messages.takeLastWhile { it !is ChatMessage.User }.asReversed().firstNotNullOfOrNull { m -> (m as? ChatMessage.Notice)?.step?.takeIf { it.state == WorkStep.State.RUNNING } }
