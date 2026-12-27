package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationSpec
import com.suarez.coder.vps.film.FilmSpec
import com.suarez.coder.vps.film.FilmStudio
import com.suarez.coder.vps.llm.Picture
import org.json.JSONObject
import java.io.File

/** For tests of chats: every message of the user is a job of its own, as the app sends it. */
abstract class ChatJobTestBase : CoreJobTestBase() {
    /** What the user sees of the chat. */
    protected val said = ArrayList<ConversationSpec.Turn>()
    protected var chatId = "chat-1"
    protected var wentBack: ConversationSpec.WentBack? = null
    protected var splitFrom = ""
    protected var sent = 0

    /** What the user wants of every job. */
    protected var instructions = ""

    /** What one message may cost, 0 for no limit. */
    protected var budget = 0.0

    protected var maxTurns = 0

    /** Set for a chat that makes a film. */
    protected var film: FilmSpec? = null
    protected var attached = emptyList<Picture>()

    /** Sends [message] on a branch of its own, with what the user sees above it. */
    protected fun say(
        message: String,
        vararg bindings: VpsModelBinding,
        history: List<ConversationSpec.Turn> = said.toList(),
        waitForCi: Boolean = false,
        during: (VpsJobRegistry.Job) -> Unit = {},
    ): VpsJobRegistry.Job {
        val job = send(ConversationSpec(chatId, message, history, attached, wentBack = wentBack, splitFrom = splitFrom), bindings.toList(), waitForCi, during)
        said += ConversationSpec.Turn(true, message)
        said += ConversationSpec.Turn(false, job.end().let { it.optString("answer").ifBlank { it.optString("message") } })
        return job
    }

    /** Takes the chat back to the point before [message], and tells the runner at once when [isTold]. */
    protected fun goBackTo(
        message: String,
        isTold: Boolean = true,
    ): VpsJobRegistry.Job? {
        val at = said.indexOfLast { it.fromUser && it.text == message }
        while (said.size > at) said.removeLast()
        wentBack = ConversationSpec.WentBack(at)
        return if (isTold) send(ConversationSpec(chatId, "", said.toList(), wentBack = wentBack, goesBackOnly = true)) else null
    }

    private fun send(
        conversation: ConversationSpec,
        bindings: List<VpsModelBinding> = emptyList(),
        waitForCi: Boolean = false,
        during: (VpsJobRegistry.Job) -> Unit = {},
    ): VpsJobRegistry.Job {
        sent++
        return run(
            spec(*bindings.toTypedArray(), prompt = "As one text, for runners without chats: ${conversation.message}")
                .copy(newBranch = "feat/chat-$sent", waitForCi = waitForCi, conversation = conversation, instructions = instructions, maxBudgetUsd = budget, maxWorkerTurns = maxTurns.takeIf { it > 0 })
                .let { if (film == null) it else it.copy(film = film, repo = FilmStudio.REPO, newBranch = "film/$chatId") },
            jobId = "job-$sent",
            during = during,
        )
    }

    protected fun VpsJobRegistry.Job.end() = JSONObject(events.last().data)

    protected fun on(
        branch: String,
        file: String,
    ): String? = runCatching { git(origin, "show", "$branch:src/main/kotlin/demo/$file.kt") }.getOrNull()

    protected fun remoteBranches() = git(origin, "branch", "--format=%(refname:short)").trim().lines()

    protected fun builds() = File(workspaces, "gradle.log").takeIf { it.exists() }?.readLines().orEmpty()

    /** Without the compiling that every job starts early. */
    protected fun testRuns() = builds().filter { "test" in it.lowercase() && "testClasses" !in it }

    protected fun lastSeen() = messages(requests.last())
}
