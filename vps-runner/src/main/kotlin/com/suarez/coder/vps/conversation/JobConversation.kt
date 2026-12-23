package com.suarez.coder.vps.conversation

import com.suarez.coder.vps.core.HistoryCompactor
import com.suarez.coder.vps.core.TreeState
import com.suarez.coder.vps.llm.PictureParts
import org.json.JSONObject

/** What became of a pull request. */
enum class PullRequestState { OPEN, MERGED, CLOSED }

/**
 * Carries a chat from one job to the next. [begin] picks the branch, [open] brings the worktree back to where the chat
 * stood and tells the model what changed in the meantime, and [save] keeps what this job added. Without a stored
 * conversation the job starts from the history the client sent, so nothing here can keep a message from being answered.
 */
internal class JobConversation(
    private val chat: ConversationSpec,
    private val repo: String,
    private val store: ConversationStore,
    private val tree: TreeState,
    private val git: (List<String>) -> TreeState.Result,
    /** Puts stand-ins in the place of secrets. */
    private val masked: (List<JSONObject>) -> List<JSONObject>,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The commit of the base branch that the work in the worktree starts from, when git knows it. */
    private val fork: () -> String? = { null },
) {
    /** What the job starts with: the [earlier] messages of the chat, empty for a new one, and [context] to stand behind the user's message. */
    class Opening(
        val earlier: List<JSONObject>,
        val contextTokens: Long,
        val context: String,
    )

    private var locked = false
    private var stored: StoredConversation? = null
    private var pullRequest: PullRequestState? = null
    private var startHead = ""

    /** The pull request the chat already has, while it is open: the work of this job goes into it. */
    val openPullRequest: String? get() = stored?.prUrl?.takeIf { pullRequest == PullRequestState.OPEN }
    val continuesPullRequest: Boolean get() = pullRequest == PullRequestState.OPEN

    /**
     * Loads the chat. Returns the branch of its pull request while that is open, because a follow-up belongs there, or
     * null when the job's own branch is the right one.
     */
    suspend fun begin(stateOf: suspend (url: String) -> PullRequestState?): String? {
        locked = store.lock(chat.id)
        val found = store.load(chat.id)?.takeIf { it.repo.equals(repo, ignoreCase = true) } ?: return null
        stored = found
        if (found.prUrl.isBlank() || found.branch.isBlank()) return null
        // GitHub not answering says nothing. Nearly always the user goes on with a pull request that is still open.
        pullRequest = stateOf(found.prUrl) ?: PullRequestState.OPEN
        return found.branch.takeIf { pullRequest == PullRequestState.OPEN }
    }

    /**
     * [worker] names the endpoint and model of this job, and [cacheLifetimeMs] says how long that provider remembers a
     * conversation. A [resumed] job was cut off while it worked on this message, and the worktree already has its work.
     */
    fun open(
        worker: String,
        cacheLifetimeMs: Long,
        resumed: Boolean = false,
    ): Opening {
        val last = stored
        val elsewhere = last?.let(::saidElsewhere)
        if (last == null || elsewhere == null) {
            // The open pull request stays the one of the chat, whatever the user takes back of the talk.
            val kept = last?.takeIf { continuesPullRequest }
            stored = kept?.copy(said = emptyList())
            startHead = headNow()
            return Opening(emptyList(), 0L, listOf(if (resumed) RESUMED else kept?.let(::wentBack).orEmpty(), transcript()).filter { it.isNotEmpty() }.joinToString("\n\n"))
        }
        val changedModel = if (last.worker == worker) "" else "[harness] The model behind you is now ${worker.substringAfterLast('|')}."
        val notes = listOf(if (resumed) RESUMED else whereWeAre(last), changedModel, transcript("Also said in this chat since your last reply:", elsewhere)).filter { it.isNotEmpty() }
        startHead = headNow()
        val paused = clock() - last.savedAtMs > cacheLifetimeMs && last.contextTokens > MIN_SHORTENED_TOKENS
        val messages =
            when {
                paused -> HistoryCompactor.shortened(last.messages, KEEP_AFTER_PAUSE)
                last.worker != worker -> HistoryCompactor.withoutReasoning(last.messages)
                else -> last.messages
            }
        val tokens = if (messages === last.messages) last.contextTokens else last.contextTokens * sizeOf(messages) / sizeOf(last.messages).coerceAtLeast(1L)
        return Opening(messages, tokens, notes.joinToString("\n\n"))
    }

    /** What was said before this message, for a model that has not seen the conversation itself. */
    fun transcript(): String = transcript("What was said in this chat before, oldest first:", chat.history)

    /**
     * Keeps the conversation for the next job of the chat. [pushed] is the commit that went to [branch], blank when
     * nothing was delivered, and [prUrl] its pull request.
     */
    fun save(
        messages: List<JSONObject>,
        /** What the user wrote while the job ran. */
        heard: List<String>,
        contextTokens: Long,
        worker: String,
        branch: String,
        pushed: String,
        prUrl: String,
    ) {
        val now = headNow().ifEmpty { return }
        // Commits that never left the worktree, such as merged swarm branches, count as unfinished too.
        val head = if (pushed.isNotBlank() && now == pushed || startHead.isBlank()) now else startHead
        val unfinished = if (now == head && tree.changedFiles().isEmpty()) "" else tree.snapshot().orEmpty()
        val before = stored
        store.save(
            chat.id,
            StoredConversation(
                repo = repo,
                branch = if (prUrl.isNotBlank()) branch else before?.branch.orEmpty(),
                prUrl = prUrl.ifBlank { before?.prUrl.orEmpty() },
                worker = worker,
                messages = masked(withAnswers(withNewestPictures(messages))),
                contextTokens = contextTokens,
                head = head,
                unfinished = unfinished,
                said = (before?.said.orEmpty() + (listOf(chat.message) + heard).map(StoredConversation::fingerprint)).takeLast(MAX_SAID),
                savedAtMs = clock(),
            ),
        )
    }

    /** The change of this chat is taken back for good and the worktree stands without it, so nothing of it waits for the next job. */
    fun startOver() {
        startHead = headNow()
    }

    /** Lets the next job of the chat begin. */
    fun end() {
        if (locked) store.unlock(chat.id)
        locked = false
    }

    /**
     * What the client's history has beyond the stored conversation. Null when the two do not belong together: the user
     * went back and changed an earlier message, so what the stored one did after it does not count any more.
     */
    private fun saidElsewhere(last: StoredConversation): List<ConversationSpec.Turn>? {
        if (chat.history.isEmpty()) return emptyList()
        val at = chat.history.indexOfLast { it.fromUser && StoredConversation.fingerprint(it.text) in last.said }
        if (at < 0 || StoredConversation.fingerprint(chat.history[at].text) != last.said.last()) return null
        // The replies right behind it are the ones of the stored conversation itself.
        return chat.history.drop(at + 1).dropWhile { !it.fromUser }
    }

    /** The model starts afresh, but in a worktree with everything that was done before the user went back. */
    private fun wentBack(last: StoredConversation): String =
        "[harness] The user went back to an earlier point of this chat, so what you did after it may not be wanted any more. It is still in the worktree, which is on ${last.branch}, " +
            "pull request ${last.prUrl}${fork()?.let { ": git log -p ${it.take(SHORT_SHA)}..HEAD shows it commit by commit" }.orEmpty()}. " +
            "If this message asks for a change, take back what the chat no longer asks for and add the new change to the pull request."

    /** Brings back a change that was not delivered, and says which files the model finds and what happened to its pull request. */
    private fun whereWeAre(last: StoredConversation): String {
        val notes = ArrayList<String>()
        val moved = changedSince(last)
        if (last.unfinished.isNotBlank()) {
            val back = bringBack(last)
            notes +=
                if (back) {
                    "Your last change was not delivered. It is in the worktree again, uncommitted: ${listed(tree.changedFiles())}."
                } else {
                    "Your last change was not delivered and is not in the worktree. git diff ${last.head.take(SHORT_SHA)} ${last.unfinished.take(SHORT_SHA)} shows it."
                }
        } else if (last.prUrl.isNotBlank()) {
            notes +=
                when (pullRequest) {
                    PullRequestState.MERGED -> "Your earlier pull request ${last.prUrl} is merged. The worktree is on the newest base branch, and a new change gets a pull request of its own."
                    PullRequestState.CLOSED -> "Your earlier pull request ${last.prUrl} was closed without being merged. The worktree is on the newest base branch, without that change."
                    else -> "The worktree is on ${last.branch} with your earlier change, pull request ${last.prUrl}. A new change is added to it.${fork()?.let { " git diff ${it.take(SHORT_SHA)} shows all that it brings." }.orEmpty()}"
                }
        }
        // Of a base branch that moved on, only the files the model knows from this chat matter.
        val known = last.messages.joinToString("\n") { it.toString().replace("\\/", "/") }
        when {
            moved == null -> notes += "Files may have changed since you read them, so read what you need again."
            else -> moved.filter { it in known }.let { if (it.isNotEmpty()) notes += "These files changed since you last saw them: ${listed(it)}." }
        }
        return if (notes.isEmpty()) "" else "[harness] " + notes.joinToString(" ")
    }

    private fun changedSince(last: StoredConversation): List<String>? =
        run("git", "diff", "--name-only", "-z", "--no-renames", last.head, TreeState.HEAD)?.split('\u0000')?.filter { it.isNotEmpty() }

    /** Puts the undelivered change on the newest commit, or on the one it was made on when it does not fit there. */
    private fun bringBack(last: StoredConversation): Boolean {
        if (headNow() == last.head) return tree.restore(last.unfinished) != null
        val change = run("git", "-c", "user.name=Tessera", "-c", "user.email=vps@tessera.local", "commit-tree", last.unfinished, "-p", last.head, "-m", "unfinished")?.trim() ?: return false
        if (run("git", "cherry-pick", "--no-commit", change) != null) return run("git", "reset", "-q") != null
        run("git", "reset", "-q", "--hard")
        // On the branch of an open pull request the newest commits stay, whoever made them.
        if (pullRequest == PullRequestState.OPEN) return false
        return run("git", "checkout", "-q", "--detach", last.head) != null && tree.restore(last.unfinished) != null
    }

    private fun headNow(): String = run("git", "rev-parse", "--verify", TreeState.HEAD)?.trim().orEmpty()

    private fun run(vararg args: String): String? = git(args.toList()).takeIf { it.exitCode == 0 }?.output

    private fun listed(paths: List<String>): String = paths.take(MAX_LISTED).joinToString(", ") + if (paths.size > MAX_LISTED) " and ${paths.size - MAX_LISTED} more" else ""

    private fun transcript(
        title: String,
        turns: List<ConversationSpec.Turn>,
    ): String {
        val lines = ArrayDeque<String>()
        var chars = 0
        for (turn in turns.asReversed()) {
            val text = turn.text.take(MAX_TRANSCRIPT_TURN) + if (turn.text.length > MAX_TRANSCRIPT_TURN) " …" else ""
            chars += text.length
            if (chars > MAX_TRANSCRIPT) break
            lines.addFirst((if (turn.fromUser) "User: " else "You: ") + text)
        }
        return if (lines.isEmpty()) "" else "[harness] $title\n${lines.joinToString("\n")}"
    }

    companion object {
        /** A shorter conversation is read again in full as it is: cutting it would save next to nothing. */
        private const val MIN_SHORTENED_TOKENS = 24_000L
        private const val KEEP_AFTER_PAUSE = 12
        private const val SHORT_SHA = 12
        private const val MAX_LISTED = 20
        private const val MAX_SAID = 400
        private const val MAX_TRANSCRIPT_TURN = 2_000
        private const val MAX_TRANSCRIPT = 16_000
        private const val MAX_PICTURE_CHARS = 6_000_000L
        private const val STOPPED = "The job was stopped before this call was done."
        private const val RESUMED = "[harness] You were cut off while you worked on this message. What you had done is in the worktree."

        private fun sizeOf(messages: List<JSONObject>): Long = messages.sumOf(PictureParts::lengthOf)

        /** The store takes no chat of unlimited size, so words take the place of the older pictures when there are many. */
        private fun withNewestPictures(messages: List<JSONObject>): List<JSONObject> {
            var room = MAX_PICTURE_CHARS
            return messages
                .asReversed()
                .map { message ->
                    room -= PictureParts.charsIn(message)
                    if (room >= 0) message else PictureParts.inWords(message)
                }.asReversed()
        }

        /** [messages] with an answer for every tool call: a job that was stopped leaves some without, and providers refuse that. */
        private fun withAnswers(messages: List<JSONObject>): List<JSONObject> {
            val answered = messages.mapNotNullTo(HashSet()) { it.optString("tool_call_id").ifEmpty { null } }
            return messages.flatMap { message ->
                val calls = message.optJSONArray("tool_calls") ?: return@flatMap listOf(message)
                val open = (0 until calls.length()).map { calls.getJSONObject(it) }.filter { it.optString("id") !in answered }
                listOf(message) +
                    open.map {
                        JSONObject().put("role", "tool").put("tool_call_id", it.optString("id")).put("name", it.optJSONObject("function")?.optString("name").orEmpty()).put("content", STOPPED)
                    }
            }
        }
    }
}
