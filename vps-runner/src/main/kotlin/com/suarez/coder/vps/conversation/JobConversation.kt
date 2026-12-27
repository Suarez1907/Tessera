package com.suarez.coder.vps.conversation

import com.suarez.coder.vps.core.HistoryCompactor
import com.suarez.coder.vps.core.TreeState
import com.suarez.coder.vps.llm.PictureParts
import com.suarez.coder.vps.resume.JobResumeService
import org.json.JSONObject

/** What became of a pull request. */
enum class PullRequestState { OPEN, MERGED, CLOSED }

/** What a chat does with its pull requests before the model starts to work. */
internal interface ChatPullRequests {
    /** Null when GitHub does not say. */
    suspend fun stateOf(url: String): PullRequestState?

    /** Closes it without merging. False when GitHub did not do that. */
    suspend fun close(url: String): Boolean

    suspend fun reopen(url: String): Boolean

    /** Sends HEAD to [branch]. It puts the files of the pull request back to those of its earlier commit [then]. False when it did not get there. */
    suspend fun sendBack(
        branch: String,
        then: String,
    ): Boolean
}

/**
 * Carries a chat from one job to the next. [begin] picks the branch, [open] brings the worktree back to where the chat
 * stood and tells the model what changed in the meantime, and [save] keeps what this job added. Without a stored
 * conversation the job starts from the history the client sent, so nothing here can keep a message from being answered.
 *
 * The user can also go back to an earlier point of the chat, or split a new one off there. The model then goes on with the
 * conversation as it was at that point, and with the code as it was too.
 */
internal class JobConversation(
    private val chat: ConversationSpec,
    private val repo: String,
    private val store: ConversationStore,
    private val tree: TreeState,
    private val git: (List<String>) -> TreeState.Result,
    private val pullRequests: ChatPullRequests,
    /** Puts stand-ins in the place of secrets. */
    private val masked: (List<JSONObject>) -> List<JSONObject>,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The job was cut off while it worked on this message, and the worktree already has what it had done. */
    private val resumed: Boolean = false,
    /** The commit of the base branch that the work in the worktree starts from, when git knows it. */
    private val fork: () -> String? = { null },
    /** The chat makes a film, so its files never go into a pull request. */
    private val isFilm: Boolean = false,
) {
    /** What the job starts with: the [earlier] messages of the chat, empty for a new one, and [context] to stand behind the user's message. */
    class Opening(
        val earlier: List<JSONObject>,
        val contextTokens: Long,
        val context: String,
        val news: CodeNews?,
    )

    /** What became of the code when the user went back or split the chat. For the user, who reads Turkish. */
    class CodeNews(
        val text: String,
        val details: List<String> = emptyList(),
        /** Some of it is not as the user wanted it. */
        val failed: Boolean = false,
    )

    /** What the job has delivered so far. */
    class Delivered(
        val branch: String,
        val prUrl: String,
        val commit: String,
    )

    /** How the user came from the stored chat to this message. */
    private enum class Course {
        ONWARD,

        /** The chat went back, and the code goes with it. */
        BACK,
        BACK_WITHOUT_CODE,

        /** Later messages are gone and the client does not say why, so the model has to judge what of the code is still wanted. */
        UNCLEAR,

        /** This chat was split off from the stored one and has no message of its own yet. */
        SPLIT,
    }

    /** What became of a pull request that was made after the point to which the user went back. */
    private enum class Fate { CLOSED_NOW, CLOSED_BEFORE, MERGED, STILL_OPEN }

    /** How the worktree was brought to where the chat stands. */
    private class Settled(
        /** What became of the chat and its code, for the model. */
        val notes: List<String> = emptyList(),
        val news: CodeNews? = null,
        /** What the model finds in the worktree. */
        val where: List<String> = emptyList(),
    )

    private val code = EarlierCode(git)
    private var locked = false

    /** The stored chat with everything in it. */
    private var whole: StoredConversation? = null

    /** The part of it that this job goes on with. */
    private var stored: StoredConversation? = null
    private var course = Course.ONWARD

    /** Where the chat stood before this message, or before the first one that the user does not see any more. */
    private var then: Standing? = null

    /** The user wants the code of that point too, and only this job can still take it back. */
    private var wantsCodeBack = false
    private var pullRequest: PullRequestState? = null

    /** Null when nobody had to open the pull request again. */
    private var reopened: Boolean? = null

    /** The pull requests that the chat made after the point to which the user went back. */
    private var later: Map<String, Fate> = emptyMap()

    /** What the client's history has beyond the stored chat. */
    private var elsewhere: List<ConversationSpec.Turn> = emptyList()

    /** Where the chat stood when the model got this message, and what the user said while it worked. */
    private var start: Standing? = null
    private val heard = ArrayList<Pair<String, Standing?>>()
    private var withdrawn = false

    /** Some of the code of the earlier point is in this worktree alone, so the next delivery has to bring it along. */
    private var unsent = false

    /** The commit that this job started from. The newest one of the open pull request, when the chat has one. */
    var startHead = ""
        private set

    /** The pull request the chat already has, while it is open: the work of this job goes into it. */
    val openPullRequest: String? get() = stored?.standing?.prUrl?.takeIf { continuesPullRequest }
    /** True when the model still has what was said before this message. */
    val goesOn: Boolean get() = stored?.messages?.isNotEmpty() == true
    val continuesPullRequest: Boolean get() = pullRequest == PullRequestState.OPEN

    /** True when the open pull request goes on from an earlier point, so what GitHub says about it now is about code that goes. */
    val takesBack: Boolean get() = continuesPullRequest && course == Course.BACK && stored?.standing?.head != whole?.standing?.head

    /**
     * Loads the chat. Returns the branch of its pull request while that is open, because a follow-up belongs there, or
     * null when the job's own branch is the right one.
     */
    suspend fun begin(): String? {
        locked = store.lock(chat.id)
        val own = load(chat.id)
        val found = own ?: load(chat.splitFrom) ?: return null
        val shown = shownPartOf(found, isOwn = own != null)
        if (shown == null) {
            if (own == null) return null
            // The pull request stays the one of the chat, whatever became of the talk.
            course = Course.UNCLEAR
            stored = found.copy(messages = emptyList(), standing = found.standing.withoutPlace().copy(unfinished = ""), said = emptyList())
        } else {
            val gone = found.said.getOrNull(shown.said)
            // Going back before the last message that a job heard is dealt with.
            wantsCodeBack = gone != null && chat.wentBack?.let { it.at >= shown.next && !it.keepsCode } == true
            course = courseOf(own != null, gone, shown)
            then = if (gone == null) found.standing else gone.before
            stored = partOf(found, shown.said)
            // The replies right behind the last message are the ones of the stored conversation itself.
            elsewhere = chat.history.drop(shown.next).dropWhile { !it.fromUser }
        }
        whole = found
        val now = stored!!.standing
        if (course == Course.BACK) later = since().map { it.prUrl }.filter { it.isNotBlank() && it != now.prUrl }.distinct().associateWith { withdraw(it) }
        if (now.prUrl.isBlank() || now.branch.isBlank()) return null
        // GitHub not answering says nothing. Nearly always the user goes on with a pull request that is still open.
        pullRequest = pullRequests.stateOf(now.prUrl) ?: PullRequestState.OPEN
        if (pullRequest == PullRequestState.CLOSED && wasOpenThen(now)) {
            reopened = pullRequests.reopen(now.prUrl)
            if (reopened == true) pullRequest = PullRequestState.OPEN
        }
        return now.branch.takeIf { continuesPullRequest }
    }

    private fun load(id: String): StoredConversation? = store.load(id)?.takeIf { it.repo.equals(repo, ignoreCase = true) }

    private fun shownPartOf(
        found: StoredConversation,
        isOwn: Boolean,
    ): ShownPart? =
        ShownPart.of(found.said, chat) ?: when {
            // Nothing is left of what the jobs of this chat heard.
            chat.wentBack != null || !isOwn -> ShownPart(0, 0)
            // A client that does not show what was said goes on where the last job stopped.
            chat.history.isEmpty() -> ShownPart(found.said.size, 0)
            else -> null
        }

    /** [gone] is the first message of the stored chat that the user does not see any more. */
    private fun courseOf(
        isOwn: Boolean,
        gone: Said?,
        shown: ShownPart,
    ): Course {
        val back = chat.wentBack
        return when {
            !isOwn -> Course.SPLIT
            // The job that was cut off had this very message saved already.
            gone == null || resumed && gone.text == StoredConversation.fingerprint(chat.message) -> Course.ONWARD
            wantsCodeBack && gone.before != null -> Course.BACK
            back != null && back.at >= shown.next && back.keepsCode -> Course.BACK_WITHOUT_CODE
            else -> Course.UNCLEAR
        }
    }

    /** The stored chat up to its first [count] messages. */
    private fun partOf(
        found: StoredConversation,
        count: Int,
    ): StoredConversation {
        val cut = found.cutTo(count)
        return when (course) {
            Course.ONWARD, Course.BACK_WITHOUT_CODE -> cut
            Course.UNCLEAR -> cut.copy(standing = cut.standing.copy(head = then?.head ?: found.standing.head, unfinished = then?.unfinished.orEmpty()))
            Course.BACK -> cut.copy(standing = then!!)
            // The pull request belongs to the other chat, and so does every earlier one.
            Course.SPLIT -> cut.copy(standing = (then ?: found.standing).copy(branch = "", prUrl = ""), said = cut.said.map { it.copy(before = it.before?.copy(branch = "", prUrl = "")) })
        }
    }

    private suspend fun withdraw(url: String): Fate =
        when (pullRequests.stateOf(url)) {
            PullRequestState.MERGED -> Fate.MERGED
            PullRequestState.CLOSED -> Fate.CLOSED_BEFORE
            else -> if (pullRequests.close(url)) Fate.CLOSED_NOW else Fate.STILL_OPEN
        }

    /** True when the chat itself closed the pull request of [then], but only after that point. */
    private fun wasOpenThen(then: Standing): Boolean =
        course == Course.BACK && !then.withdrawn && since().any { it.withdrawn && it.prUrl == then.prUrl }

    /** Where the chat stood after the point to which the user went back. */
    private fun since(): List<Standing> = whole!!.let { all -> all.said.drop(stored!!.said.size + 1).mapNotNull { it.before } + all.standing }

    /** [worker] names the endpoint and model of this job, and [cacheLifetimeMs] says how long that provider remembers a conversation. */
    suspend fun open(
        worker: String,
        cacheLifetimeMs: Long,
    ): Opening {
        val settled = settle()
        if (startHead.isEmpty()) startHead = if (resumed) beforeCheckpoints() else headNow()
        val notes = arrayListOf(stored?.pending.orEmpty(), noteOf(settled.notes + settled.where))
        val last = stored?.takeIf { it.messages.size > 1 }
        if (last == null) {
            beginAnew()
            notes += transcript()
            start = standingBefore(0, 0L)
            return Opening(emptyList(), 0L, joined(notes), settled.news)
        }
        if (last.worker != worker) notes += "[harness] The model behind you is now ${worker.substringAfterLast('|')}."
        notes += transcript("Also said in this chat since your last reply:", elsewhere)
        val counted = last.standing.contextTokens
        val paused = clock() - last.savedAtMs > cacheLifetimeMs && counted > MIN_SHORTENED_TOKENS
        val messages =
            when {
                paused -> HistoryCompactor.shortened(last.messages, KEEP_AFTER_PAUSE)
                last.worker != worker -> HistoryCompactor.withoutReasoning(last.messages)
                else -> last.messages
            }
        val tokens = if (messages === last.messages) counted else counted * sizeOf(messages) / sizeOf(last.messages).coerceAtLeast(1L)
        start = standingBefore(messages.size, tokens)
        return Opening(messages, tokens, joined(notes), settled.news)
    }

    /** Where the chat stood before this message. The worktree of a [resumed] job already has some of the work for it. */
    private fun standingBefore(
        messages: Int,
        contextTokens: Long,
    ): Standing? =
        when {
            !resumed -> standingNow(messages, contextTokens)
            whole == null -> fork()?.let { Standing("", "", it, "", messages, contextTokens) }
            else -> then?.copy(messages = messages, contextTokens = contextTokens)
        }

    /** Only takes the chat back, for a user who says nothing yet. The next job goes on from there. */
    suspend fun goBack(): CodeNews? {
        val left = stored
        if (left == null || course == Course.ONWARD) return null
        val settled = settle()
        if (startHead.isEmpty()) startHead = headNow()
        val now = stored!!.standing
        val standing = if (unsent) standingNow(now.messages, now.contextTokens) else null
        store.save(chat.id, left.copy(standing = standing ?: now, pending = joined(listOf(left.pending, noteOf(settled.notes)))))
        return settled.news
    }

    /** Brings the worktree to where the chat stands. */
    private suspend fun settle(): Settled {
        val now = stored?.standing
        return when {
            resumed -> Settled(listOf("You were cut off while you worked on this message. What you had done is in the worktree."))
            now == null -> Settled()
            course == Course.BACK -> takeBack(now)
            course == Course.SPLIT -> splitOff(now)
            course == Course.BACK_WITHOUT_CODE ->
                Settled(listOf("The user went back to this point of the chat, but the code stays: it still has what you did after it."), where = whereWeAre(now, seen = then ?: now))
            course == Course.UNCLEAR && continuesPullRequest -> asItIs(now, if (wantsCodeBack) listOf(whyNot(EarlierCode.Reason.LOST)) else emptyList())
            else -> Settled(where = whereWeAre(now))
        }
    }

    /** The code goes back with the chat, to where it stood [then]. */
    private suspend fun takeBack(then: Standing): Settled {
        val notes = ArrayList<String>()
        val done = ArrayList<String>()
        val left = ArrayList<String>()
        var titles = emptyList<String>()
        for ((url, fate) in later) {
            when (fate) {
                Fate.CLOSED_NOW -> done += "${named(url)} kapatıldı"
                Fate.CLOSED_BEFORE -> Unit
                Fate.STILL_OPEN -> left += "${named(url)} kapatılamadı, GitHub'da açık duruyor"
                Fate.MERGED -> {
                    left += "${named(url)} birleştirilmiş, değişikliği ana dalda"
                    notes += mergedLater(url)
                }
            }
        }
        when (reopened) {
            true -> done += "${named(then.prUrl)} yeniden açıldı"
            false -> left += "${named(then.prUrl)} yeniden açılamadı, değişikliği yeni bir PR'a girecek"
            null -> Unit
        }
        if (pullRequest == PullRequestState.MERGED && since().any { it.prUrl == then.prUrl && it.head != then.head }) {
            left += "${named(then.prUrl)} birleştirilmiş, sonraki değişiklikler ana dalda"
            notes += mergedLater(then.prUrl)
        }
        if (continuesPullRequest) {
            val newest = headNow()
            when (val result = code.takeBackTo(then.head, fork().orEmpty())) {
                EarlierCode.Result.Unchanged -> Unit
                is EarlierCode.Result.Impossible -> return asItIs(then, left + whyNot(result.reason))
                is EarlierCode.Result.TakenBack -> {
                    titles = result.titles
                    done += "${named(then.prUrl)}: ${if (titles.isEmpty()) "sonraki değişiklikler" else "${titles.size} değişiklik"} geri alındı"
                    notes += "The user went back to this point of the chat. What you did after it is taken back."
                    if (!pullRequests.sendBack(then.branch, then.head)) {
                        startHead = newest
                        unsent = true
                        left += "GitHub'a gönderilemedi, sıradaki değişiklikle gidecek"
                    }
                }
            }
        } else if (!code.has(then.head)) {
            return Settled(notes, newsOf(done, left + whyNot(EarlierCode.Reason.LOST)))
        }
        val dropped = whole!!.standing.unfinished
        if (done.isEmpty() && left.isEmpty() && dropped.isNotBlank() && dropped != then.unfinished) done += "teslim edilmemiş değişiklik bırakıldı"
        val now = if (reopened == false) then.copy(branch = "", prUrl = "") else then
        stored = stored!!.copy(standing = now)
        return Settled(notes, newsOf(done, left, titles), whereWeAre(now))
    }

    /** The later changes stay in the open pull request, and the model has to judge what of them is still wanted. [why] is for the user. */
    private fun asItIs(
        now: Standing,
        why: List<String>,
    ): Settled {
        stored = stored?.copy(standing = now.copy(unfinished = ""))
        return Settled(listOf(maybeUnwanted(now)), newsOf(emptyList(), why))
    }

    /** The new chat starts with everything that the other one had changed until then. */
    private fun splitOff(then: Standing): Settled {
        val notes = arrayListOf("The user split this chat off from another one at this point. Its work goes to a branch and a pull request of its own.")
        if (!code.has(then.head)) return Settled(notes, CodeNews("Kod ana daldan başlıyor: ${whyNot(EarlierCode.Reason.LOST)}", failed = true))
        val work = undelivered(then)
        val isBack = work != null && bringBack(work)
        val files = tree.changedFiles()
        if (isBack && files.isNotEmpty()) notes += "What you had changed until then is in the worktree, uncommitted: ${listed(files)}."
        if (work != null && !isBack) notes += "What you had changed until then is not in the worktree. ${shows(work)}"
        notes += whatChanged(then)
        val news =
            when {
                work == null || isBack && files.isEmpty() -> null
                isBack -> if (isFilm) CodeNews("Filmin dosyaları o anki hâliyle geldi") else CodeNews("Kod o anki hâliyle geldi: ${files.size} dosya, henüz teslim edilmedi", files.take(MAX_LISTED))
                else -> CodeNews("Kod ana daldan başlıyor: o anki hâli geri getirilemedi", failed = true)
            }
        return Settled(notes, news)
    }

    /** What was said before this message, for a model that has not seen the conversation itself. */
    fun transcript(): String = transcript("What was said in this chat before, oldest first:", chat.history)

    /** The model starts a conversation of its own, so no earlier point of the old one can be found in it. */
    fun beginAnew() {
        stored = stored?.let { all -> all.copy(said = all.said.map { it.copy(before = it.before?.withoutPlace()) }) }
        start = start?.withoutPlace()
        heard.replaceAll { (text, before) -> text to before?.withoutPlace() }
    }

    /** The user said [text] while the job ran. The conversation has [messages] before it. */
    fun hear(
        text: String,
        messages: Int,
        contextTokens: Long,
        delivered: Delivered,
    ) {
        heard += text to standingNow(messages, contextTokens, delivered)
    }

    /** Keeps the conversation for the next job of the chat. */
    fun save(
        messages: List<JSONObject>,
        contextTokens: Long,
        worker: String,
        delivered: Delivered,
    ) {
        val kept = masked(withAnswers(withNewestPictures(messages)))
        val standing = standingNow(kept.size, contextTokens, delivered) ?: return
        val said = (listOf(chat.message to start) + heard).map { (text, before) -> Said(StoredConversation.fingerprint(text), before?.let { if (standsAt(it.messages, text, messages)) it else it.withoutPlace() }) }
        store.save(chat.id, StoredConversation(repo, worker, kept, standing, (stored?.said.orEmpty() + said).takeLast(MAX_SAID), savedAtMs = clock()))
    }

    /** False when turns before it were taken out of the conversation since. */
    private fun standsAt(
        place: Int,
        text: String,
        messages: List<JSONObject>,
    ): Boolean = messages.getOrNull(place)?.let { it.optString("role") == "user" && text.trim() in PictureParts.read(it).text } == true

    private fun standingNow(
        messages: Int,
        contextTokens: Long,
        delivered: Delivered? = null,
    ): Standing? {
        val now = headNow().ifEmpty { return null }
        // Commits that never left the worktree, such as merged swarm branches, count as unfinished too.
        val head = if (startHead.isBlank() || delivered?.commit == now) now else startHead
        val before = stored?.standing
        val isNew = delivered != null && delivered.prUrl.isNotBlank()
        return Standing(
            branch = if (isNew) delivered!!.branch else before?.branch.orEmpty(),
            prUrl = if (isNew) delivered!!.prUrl else before?.prUrl.orEmpty(),
            head = head,
            unfinished = if (now == head && tree.changedFiles().isEmpty()) "" else tree.snapshot().orEmpty(),
            messages = messages,
            contextTokens = contextTokens,
            withdrawn = withdrawn || !isNew && before?.withdrawn == true,
        )
    }

    /** The pull request of the chat is closed and the worktree stands without its change, so nothing of it waits for the next job. */
    fun startOver() {
        startHead = headNow()
        withdrawn = true
    }

    /** Lets the next job of the chat begin. */
    fun end() {
        if (locked) store.unlock(chat.id)
        locked = false
    }

    /** Puts back a change that was not delivered, and says which files the model finds and what happened to its pull request. */
    private fun whereWeAre(
        then: Standing,
        seen: Standing = then,
    ): List<String> {
        val notes = ArrayList<String>()
        val work = undelivered(then)
        if (work != null) {
            notes +=
                if (bringBack(work)) {
                    if (isFilm) "The files of the film are in the folder as they were last." else "Your last change was not delivered. It is in the worktree again, uncommitted: ${listed(tree.changedFiles())}."
                } else {
                    "Your last change was not delivered and is not in the worktree. ${shows(work)}"
                }
        } else if (then.prUrl.isNotBlank()) {
            notes +=
                when (pullRequest) {
                    PullRequestState.MERGED -> "Your earlier pull request ${then.prUrl} is merged. The worktree is on the newest base branch, and a new change gets a pull request of its own."
                    PullRequestState.CLOSED -> "Your earlier pull request ${then.prUrl} was closed without being merged. The worktree is on the newest base branch, without that change."
                    else -> "The worktree is on ${then.branch} with your earlier change, pull request ${then.prUrl}. A new change is added to it.${fork()?.let { " git diff ${it.take(SHORT_SHA)} shows all that it brings." }.orEmpty()}"
                }
        }
        return notes + whatChanged(seen)
    }

    /** What is not as the model saw it when the chat stood at [seen]. Of a base branch that moved on, only the files it knows from this chat matter. */
    private fun whatChanged(seen: Standing): String {
        val now = if (tree.changedFiles().isEmpty()) TreeState.HEAD else tree.snapshot().orEmpty()
        val moved = run("git", "diff", "--name-only", "-z", "--no-renames", seen.unfinished.ifBlank { seen.head }, now)?.split('\u0000')
        if (moved == null) return "Files may have changed since you read them, so read what you need again."
        val known = stored?.messages.orEmpty().joinToString("\n") { it.toString().replace("\\/", "/") }
        return moved.filter { it.isNotEmpty() && it in known }.let { if (it.isEmpty()) "" else "These files changed since you last saw them: ${listed(it)}." }
    }

    /** The later changes are still there, and it is not known which of them the user still wants. */
    private fun maybeUnwanted(last: Standing): String =
        "The user went back to an earlier point of this chat, so what you did after it may not be wanted any more. It is still in the worktree, which is on ${last.branch}, " +
            "pull request ${last.prUrl}${fork()?.let { ": git log -p ${it.take(SHORT_SHA)}..HEAD shows it commit by commit" }.orEmpty()}. " +
            "If this message asks for a change, take back what the chat no longer asks for and add the new change to the pull request."

    private fun mergedLater(url: String): String =
        "The user went back to this point of the chat, but what you did after it is merged with pull request $url. It is in the base branch and stays there unless the user asks to take it back."

    private fun whyNot(reason: EarlierCode.Reason): String =
        when (reason) {
            EarlierCode.Reason.OTHERS_WORK -> "PR'ın dalında başkasının commit'i de var"
            EarlierCode.Reason.CONFLICT -> "o anki hâli ana daldaki yeni değişikliklerle çakışıyor"
            EarlierCode.Reason.LOST -> "o anki hâli artık bulunamıyor"
        }

    private fun newsOf(
        done: List<String>,
        left: List<String>,
        details: List<String> = emptyList(),
    ): CodeNews? =
        when {
            done.isEmpty() && left.isEmpty() -> null
            done.isEmpty() -> CodeNews("Kod olduğu gibi kaldı: ${left.joinToString("; ")}", failed = true)
            isFilm -> CodeNews("Filmin dosyaları o anki hâline döndü")
            else -> CodeNews((listOf("Kod o ana döndü") + done + left).joinToString(" · "), details, failed = left.isNotEmpty())
        }

    private fun named(url: String): String = "PR #${url.substringAfterLast('/')}"

    /** What the next delivery has to bring along. Without a pull request that has some of it, that is all the chat had changed. */
    private fun undelivered(then: Standing): EarlierCode.Work? =
        when {
            then.prUrl.isBlank() -> code.workBy(then)
            then.unfinished.isBlank() -> null
            else -> EarlierCode.Work(then.head, then.unfinished)
        }

    private fun shows(work: EarlierCode.Work): String = "git diff ${work.from.take(SHORT_SHA)} ${work.tree.take(SHORT_SHA)} shows it."

    /** Puts an undelivered change on the newest commit, or on the one it was made on when it does not fit there. */
    private fun bringBack(work: EarlierCode.Work): Boolean {
        if (headNow() == work.from) return tree.restore(work.tree) != null
        val change = code.commit(work.tree, parent = work.from, "unfinished") ?: return false
        if (run("git", "cherry-pick", "--no-commit", change) != null) return run("git", "reset", "-q") != null
        run("git", "reset", "-q", "--hard")
        // On the branch of an open pull request the newest commits stay, whoever made them.
        if (continuesPullRequest) return false
        return run("git", "checkout", "-q", "--detach", work.from) != null && tree.restore(work.tree) != null
    }

    /** The newest commit that a job which was cut off did not make to keep its work. */
    private fun beforeCheckpoints(): String =
        run("git", "log", "-n", "100", "--format=%H %s")
            ?.lineSequence()
            ?.firstOrNull { !it.substringAfter(' ').startsWith(JobResumeService.CHECKPOINT_PREFIX) }
            ?.substringBefore(' ')
            .orEmpty()

    private fun headNow(): String = run("git", "rev-parse", "--verify", TreeState.HEAD)?.trim().orEmpty()

    private fun run(vararg args: String): String? = git(args.toList()).takeIf { it.exitCode == 0 }?.output

    private fun noteOf(sentences: List<String>): String = sentences.filter { it.isNotEmpty() }.let { if (it.isEmpty()) "" else "[harness] " + it.joinToString(" ") }

    private fun joined(notes: List<String>): String = notes.filter { it.isNotEmpty() }.joinToString("\n\n")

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
            val attached = if (turn.pictures == 0) "" else " [${turn.pictures} attached picture${if (turn.pictures > 1) "s" else ""}, no longer shown]"
            lines.addFirst((if (turn.fromUser) "User: " else "You: ") + text + attached)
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
