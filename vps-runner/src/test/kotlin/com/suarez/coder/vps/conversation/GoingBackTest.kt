package com.suarez.coder.vps.conversation

import com.suarez.coder.vps.VpsLocalTools
import com.suarez.coder.vps.core.CoreTestRepo
import com.suarez.coder.vps.core.TreeState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The user goes back to an earlier point of a chat, or splits a new one off there. Git is real; GitHub is a list of pull requests. */
class GoingBackTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val store by lazy { ConversationStore(File(tmp.root, "chats")) }
    private val repo by lazy {
        CoreTestRepo(tmp.newFolder("wt").canonicalFile).apply {
            write("a.txt", "one\n")
            write("b.txt", "b\n")
            commit()
            git("branch", "-M", "main")
        }
    }

    private fun git(args: List<String>): TreeState.Result {
        val p = ProcessBuilder(args).directory(repo.root).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        return TreeState.Result(p.waitFor(), out)
    }

    // ---- GitHub -------------------------------------------------------------------------------------------------------

    private class Pull(
        val branch: String,
        var state: PullRequestState = PullRequestState.OPEN,
    )

    private val pulls = LinkedHashMap<String, Pull>()
    private var takesPushes = true
    private var reopens = true

    private val gitHub =
        object : ChatPullRequests {
            override suspend fun stateOf(url: String) = pulls.getValue(url).state

            override suspend fun close(url: String): Boolean {
                pulls.getValue(url).state = PullRequestState.CLOSED
                return true
            }

            override suspend fun reopen(url: String): Boolean {
                if (reopens) pulls.getValue(url).state = PullRequestState.OPEN
                return reopens
            }

            override suspend fun sendBack(
                branch: String,
                then: String,
            ): Boolean {
                if (takesPushes) repo.git("branch", "-f", branch, "HEAD")
                return takesPushes
            }
        }

    private fun pull(number: Int) = "https://github.com/o/r/pull/$number"

    /** The files of a pull request that differ from the main branch. */
    private fun changeOf(number: Int) = repo.git("diff", "--name-only", "main...${pulls.getValue(pull(number)).branch}").lines().filter { it.isNotEmpty() }

    // ---- the chat -----------------------------------------------------------------------------------------------------

    /** What the client shows, and what it says about going back. */
    private var shown = emptyList<ConversationSpec.Turn>()
    private var wentBack: ConversationSpec.WentBack? = null
    private var splitFrom = ""
    private var id = "c1"

    private fun before(message: String) = shown.take(shown.indexOfLast { it.fromUser && it.text == message })

    private fun jobOf(
        message: String,
        goesBackOnly: Boolean = false,
    ): JobConversation {
        val spec = ConversationSpec(id, message, shown, wentBack = wentBack, splitFrom = splitFrom, goesBackOnly = goesBackOnly)
        val job = JobConversation(spec, "o/r", store, TreeState(repo.root, git = ::git), ::git, gitHub, { it }, fork = { repo.git("merge-base", "HEAD", "main").trim() })
        val branch = runBlocking { job.begin() }
        repo.git("checkout", "-q", "-f", "--detach", branch ?: "main")
        repo.git("clean", "-fdq")
        return job
    }

    /** Commits what is in the worktree as the harness does, and puts it into the pull request of the chat or a new one. */
    private fun deliver(
        job: JobConversation,
        title: String,
    ): JobConversation.Delivered {
        val url = job.openPullRequest ?: pull(pulls.size + 1)
        val branch = pulls.getOrPut(url) { Pull("feat/x${pulls.size + 1}") }.branch
        repo.git("add", "-A")
        // No two deliveries of a chat fall into the same second.
        repo.git(*(VpsLocalTools.GIT_IDENTITY + listOf("commit", "-q", "--date=${1_800_000_000 + shown.size * 60}", "-m", title)).toTypedArray())
        repo.git("branch", "-f", branch, "HEAD")
        return JobConversation.Delivered(branch, url, repo.git("rev-parse", "HEAD").trim())
    }

    /** What the job of a message does in the worktree, given what the model has been told so far. */
    private class Turn(
        val job: JobConversation,
        val messages: MutableList<JSONObject>,
    )

    /** One message of the user and the job for it. The change that [work] makes is delivered, unless the job [isStopped]. */
    private fun say(
        message: String,
        isStopped: Boolean = false,
        work: Turn.() -> Unit = {},
    ): JobConversation.Opening {
        val job = jobOf(message)
        val opening = runBlocking { job.open("w", cacheLifetimeMs = 300_000) }
        val messages = opening.earlier.toMutableList()
        if (messages.isEmpty()) messages += JSONObject().put("role", "system").put("content", "sys")
        messages += JSONObject().put("role", "user").put("content", "$message\n\n${opening.context}")
        Turn(job, messages).work()
        messages += JSONObject().put("role", "assistant").put("content", "answer to $message")
        val hasChange = repo.git("status", "--porcelain").isNotBlank()
        val delivered = if (hasChange && !isStopped) deliver(job, message) else JobConversation.Delivered("feat/none", "", "")
        job.save(messages, 1_000L * messages.size, "w", delivered)
        job.end()
        shown = shown + ConversationSpec.Turn(true, message) + ConversationSpec.Turn(false, "answer to $message")
        return opening
    }

    private fun write(
        path: String,
        text: String,
    ): Turn.() -> Unit = { repo.write(path, text) }

    /** The user goes back to the point before [message]. */
    private fun goBackTo(
        message: String,
        keepsCode: Boolean = false,
    ) {
        shown = before(message)
        wentBack = ConversationSpec.WentBack(shown.size, keepsCode)
    }

    /** The same, and the runner is told at once. */
    private fun tapBackTo(message: String): JobConversation.CodeNews? {
        goBackTo(message)
        val job = jobOf("", goesBackOnly = true)
        return runBlocking { job.goBack() }.also { job.end() }
    }

    private fun splitAt(message: String) {
        shown = before(message)
        splitFrom = id
        id += "-split"
    }

    private fun JobConversation.Opening.asked() = earlier.filter { it.getString("role") == "user" }.map { it.getString("content").lineSequence().first() }

    private fun pushByOthers(
        branch: String,
        path: String,
        text: String,
    ) {
        repo.git("checkout", "-q", "-f", branch)
        repo.write(path, text)
        repo.commit()
        repo.git("checkout", "-q", "--detach")
    }

    // ---- back ---------------------------------------------------------------------------------------------------------

    @Test
    fun theCodeGoesBackWithTheChatAndThePullRequestStays() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        val later = repo.git("rev-parse", "feat/x1").trim()
        goBackTo("b too")

        val opening = say("a new file instead") {
            assertEquals("two\n", repo.read("a.txt"))
            assertEquals("b\n", repo.read("b.txt"))
            repo.write("c.txt", "c\n")
        }

        assertEquals("Kod o ana döndü · PR #1: 1 değişiklik geri alındı", opening.news!!.text)
        assertEquals(listOf("b too"), opening.news.details)
        assertFalse(opening.news.failed)
        assertEquals("the model never hears of what came after that point", listOf("a should be two"), opening.asked())
        assertEquals(2_000L + 1_000L, opening.contextTokens)
        assertTrue(opening.context, "What you did after it is taken back." in opening.context && "The worktree is on feat/x1 with your earlier change" in opening.context)
        assertEquals(listOf("a.txt", "c.txt"), changeOf(1))
        assertEquals("nothing is lost, and nobody's copy of the branch breaks", 0, git(listOf("git", "merge-base", "--is-ancestor", later, "feat/x1")).exitCode)
        assertEquals(1, pulls.size)
    }

    @Test
    fun theCodeGoesBackAtOnceAndTheNextMessageGoesOnFromThere() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))

        assertEquals("Kod o ana döndü · PR #1: 1 değişiklik geri alındı", tapBackTo("b too")!!.text)
        assertEquals("before the user has said anything", listOf("a.txt"), changeOf(1))

        val opening = say("a new file instead", work = write("c.txt", "c\n"))
        assertNull(opening.news)
        assertEquals(listOf("a should be two"), opening.asked())
        assertTrue(opening.context, "What you did after it is taken back." in opening.context)
        assertEquals(listOf("a.txt", "c.txt"), changeOf(1))

        val last = say("and now?")
        assertEquals(listOf("a should be two", "a new file instead"), last.asked())
        assertFalse("it is said once", "taken back" in last.context)
    }

    @Test
    fun goingBackTwiceBeforeSayingAnythingWorksToo() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        say("and c", work = write("c.txt", "c\n"))
        assertEquals(listOf("and c"), tapBackTo("and c")!!.details)
        assertEquals("PR #1: 2 değişiklik geri alındı", tapBackTo("b too")!!.text.substringAfter(" · "))
        assertEquals(listOf("a.txt"), changeOf(1))
        assertNull("there is nothing left to take back", tapBackTo("b too".also { shown = shown + ConversationSpec.Turn(true, it) }))
        assertEquals(listOf("a should be two"), say("go on").asked())
    }

    @Test
    fun aPullRequestThatWasMadeLaterIsClosed() {
        say("hi")
        say("a should be two", work = write("a.txt", "two\n"))

        assertEquals("Kod o ana döndü · PR #1 kapatıldı", tapBackTo("a should be two")!!.text)
        assertEquals(PullRequestState.CLOSED, pulls.getValue(pull(1)).state)

        val opening = say("b should be bb") {
            assertEquals("one\n", repo.read("a.txt"))
            repo.write("b.txt", "bb\n")
        }
        assertEquals(listOf("hi"), opening.asked())
        assertFalse(opening.context, "pull/1" in opening.context)
        assertEquals(listOf("b.txt"), changeOf(2))
    }

    @Test
    fun theFirstMessageCanBeTakenBackAsWell() {
        say("a should be two", work = write("a.txt", "two\n"))
        assertEquals("Kod o ana döndü · PR #1 kapatıldı", tapBackTo("a should be two")!!.text)
        val opening = say("b should be bb", work = write("b.txt", "bb\n"))
        assertEquals(0, opening.earlier.size)
        assertEquals("", opening.context)
        assertEquals(listOf("b.txt"), changeOf(2))
        assertEquals(listOf("b should be bb"), say("and?").asked())
    }

    @Test
    fun whatIsMergedStaysAndEverybodyIsTold() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        repo.git("branch", "-f", "main", "feat/x1")
        pulls.getValue(pull(1)).state = PullRequestState.MERGED

        val news = tapBackTo("b too")!!
        assertEquals("Kod olduğu gibi kaldı: PR #1 birleştirilmiş, sonraki değişiklikler ana dalda", news.text)
        assertTrue(news.failed)
        val opening = say("go on")
        assertTrue(opening.context, "is merged with pull request ${pull(1)}" in opening.context)
        assertTrue(opening.context, "b.txt" !in opening.context.substringAfter("These files changed", ""))

        assertEquals("PR #1 birleştirilmiş, değişikliği ana dalda", tapBackTo("a should be two")!!.text.substringAfter(": "))
    }

    @Test
    fun aPullRequestThatTheChatClosedItselfOpensAgain() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("take it all back") {
            repo.git("checkout", "-q", "--detach", "main")
            pulls.getValue(pull(1)).state = PullRequestState.CLOSED
            job.startOver()
        }

        assertEquals("Kod o ana döndü · PR #1 yeniden açıldı", tapBackTo("take it all back")!!.text)
        val opening = say("b too", work = write("b.txt", "bb\n"))
        assertTrue(opening.context, "on feat/x1 with your earlier change" in opening.context)
        assertEquals(listOf("a.txt", "b.txt"), changeOf(1))
        assertEquals(1, pulls.size)
    }

    @Test
    fun aPullRequestThatCannotOpenAgainGetsASuccessor() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("take it all back") {
            repo.git("checkout", "-q", "--detach", "main")
            pulls.getValue(pull(1)).state = PullRequestState.CLOSED
            job.startOver()
        }
        reopens = false

        val news = tapBackTo("take it all back")!!
        assertTrue(news.failed)
        assertTrue(news.text, news.text.endsWith("PR #1 yeniden açılamadı, değişikliği yeni bir PR'a girecek"))
        val opening = say("b too", work = write("b.txt", "bb\n"))
        assertTrue(opening.context, "in the worktree again, uncommitted: a.txt." in opening.context)
        assertEquals(listOf("a.txt", "b.txt"), changeOf(2))
    }

    @Test
    fun theUserClosedThePullRequestAndItStaysClosed() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        pulls.getValue(pull(1)).state = PullRequestState.CLOSED
        assertNull(tapBackTo("b too"))
        assertEquals(PullRequestState.CLOSED, pulls.getValue(pull(1)).state)
        assertTrue("closed without being merged" in say("go on").context)
    }

    @Test
    fun theWorkOfOthersIsNotTakenBack() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        pushByOthers("feat/x1", "c.txt", "theirs\n")

        val news = tapBackTo("b too")!!
        assertEquals("Kod olduğu gibi kaldı: PR'ın dalında başkasının commit'i de var", news.text)
        assertTrue(news.failed)
        assertEquals(listOf("a.txt", "b.txt", "c.txt"), changeOf(1))
        val opening = say("a new file instead")
        assertTrue(opening.context, "take back what the chat no longer asks for" in opening.context)
        assertEquals(listOf("a should be two"), opening.asked())
    }

    @Test
    fun aRebaseMakesNoCommitUnknownAndTheNewBaseStays() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        pushByOthers("main", "c.txt", "new on main\n")
        repo.git("checkout", "-q", "feat/x1")
        repo.git(*(VpsLocalTools.GIT_IDENTITY + listOf("rebase", "-q", "main")).toTypedArray())
        repo.git("checkout", "-q", "--detach")

        assertEquals("only one of the two is taken back, though both have another id now", listOf("b too"), tapBackTo("b too")!!.details)
        assertEquals(listOf("a.txt"), changeOf(1))
        assertEquals("new on main\n", repo.git("show", "feat/x1:c.txt"))
    }

    @Test
    fun codeThatDoesNotFitTheNewBaseAnyMoreStaysAsItIs() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("and now three", work = write("a.txt", "three\n"))
        pushByOthers("main", "a.txt", "zero\n")
        repo.git("checkout", "-q", "feat/x1")
        repo.git(*(VpsLocalTools.GIT_IDENTITY + listOf("merge", "-q", "-X", "ours", "-m", "main came in", "main")).toTypedArray())
        repo.git("checkout", "-q", "--detach")

        val news = tapBackTo("and now three")!!
        assertEquals("Kod olduğu gibi kaldı: o anki hâli ana daldaki yeni değişikliklerle çakışıyor", news.text)
        assertEquals("three\n", repo.git("show", "feat/x1:a.txt"))
    }

    @Test
    fun whatGitHubDidNotTakeGoesAlongWithTheNextChange() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        takesPushes = false
        val news = tapBackTo("b too")!!
        assertTrue(news.failed)
        assertTrue(news.text, news.text.endsWith("GitHub'a gönderilemedi, sıradaki değişiklikle gidecek"))
        assertEquals(listOf("a.txt", "b.txt"), changeOf(1))

        takesPushes = true
        val opening = say("a new file instead", work = write("c.txt", "c\n"))
        assertTrue(opening.context, "in the worktree again, uncommitted: b.txt." in opening.context)
        assertEquals(listOf("a.txt", "c.txt"), changeOf(1))
    }

    @Test
    fun aChangeThatWasNeverDeliveredIsDropped() {
        say("hi")
        say("a should be two", isStopped = true, work = write("a.txt", "two\n"))
        assertEquals("Kod o ana döndü · teslim edilmemiş değişiklik bırakıldı", tapBackTo("a should be two")!!.text)
        val opening = say("b should be bb") { assertEquals("one\n", repo.read("a.txt")) }
        assertFalse(opening.context, "not delivered" in opening.context)
    }

    @Test
    fun anUndeliveredChangeOfThatPointIsThereAgain() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", isStopped = true, work = write("b.txt", "bb\n"))
        say("and c", work = write("c.txt", "c\n"))
        assertEquals("both are delivered with the last message", listOf("a.txt", "b.txt", "c.txt"), changeOf(1))

        tapBackTo("and c")
        assertEquals(listOf("a.txt"), changeOf(1))
        val opening = say("go on") { assertEquals("bb\n" to false, repo.read("b.txt") to File(repo.root, "c.txt").exists()) }
        assertTrue(opening.context, "in the worktree again, uncommitted: b.txt." in opening.context)
    }

    @Test
    fun onlyTheTalkGoesBackWhenTheUserWantsThat() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        goBackTo("b too", keepsCode = true)
        val opening = say("explain b") { assertEquals("bb\n", repo.read("b.txt")) }
        assertNull(opening.news)
        assertEquals(listOf("a should be two"), opening.asked())
        assertTrue(opening.context, "but the code stays" in opening.context)
        assertEquals(listOf("a.txt", "b.txt"), changeOf(1))
    }

    @Test
    fun theSameWordsAreToldApartByWhatStandsBeforeThem() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("go on", work = write("b.txt", "bb\n"))
        say("go on", work = write("c.txt", "c\n"))
        assertEquals(1, tapBackTo("go on")!!.details.size)
        assertEquals(listOf("a.txt", "b.txt"), changeOf(1))
        assertEquals(2, tapBackTo("go on")!!.details.size)
        assertEquals(listOf("a.txt"), changeOf(1))
        assertEquals(listOf("a should be two"), say("go on").asked())
    }

    @Test
    fun aMessageThatAJobHeardIsAPointToGoBackToAsWell() {
        say("a should be two") {
            repo.write("a.txt", "two\n")
            job.hear("b too", messages.size, 7_000, JobConversation.Delivered("feat/none", "", ""))
            messages += JSONObject().put("role", "user").put("content", "b too")
            repo.write("b.txt", "bb\n")
        }
        shown = listOf(ConversationSpec.Turn(true, "a should be two"), ConversationSpec.Turn(true, "b too"), ConversationSpec.Turn(false, "answer"))

        assertEquals("Kod o ana döndü · PR #1 kapatıldı", tapBackTo("b too")!!.text)
        val opening = say("a new file instead", work = write("c.txt", "c\n"))
        assertEquals(listOf("a should be two"), opening.asked())
        assertEquals(7_000, opening.contextTokens)
        assertTrue(opening.context, "in the worktree again, uncommitted: a.txt." in opening.context)
        assertEquals(listOf("a.txt", "c.txt"), changeOf(2))
    }

    @Test
    fun afterAChangeOfModelTheCodeStillGoesBack() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too") {
            repo.write("b.txt", "bb\n")
            job.beginAnew()
            messages.subList(1, messages.size).clear()
            messages += JSONObject().put("role", "user").put("content", "take over")
        }
        tapBackTo("b too")
        val opening = say("a new file instead")
        assertEquals("the stronger model has a conversation of its own", 0, opening.earlier.size)
        assertTrue(opening.context, "User: a should be two" in opening.context && "b too" !in opening.context)
        assertEquals(listOf("a.txt"), changeOf(1))
    }

    @Test
    fun theClientGoesOnSendingWhereTheUserWentBackAndNothingIsTakenBackTwice() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        goBackTo("b too")
        say("a new file instead", work = write("c.txt", "c\n"))
        val opening = say("another one", work = write("d.txt", "d\n"))
        assertNull(opening.news)
        assertEquals(listOf("a should be two", "a new file instead"), opening.asked())
        assertEquals(listOf("a.txt", "c.txt", "d.txt"), changeOf(1))
    }

    @Test
    fun withoutAWordFromTheClientNothingIsTakenBack() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        shown = before("b too")
        val opening = say("a new file instead")
        assertNull(opening.news)
        assertEquals(listOf("a.txt", "b.txt"), changeOf(1))
        assertTrue(opening.context, "take back what the chat no longer asks for" in opening.context)
    }

    // ---- a new chat from an earlier point ------------------------------------------------------------------------------

    @Test
    fun aSplitChatStartsWithTheCodeOfThatPoint() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        splitAt("b too")

        val opening = say("a new file instead") {
            assertEquals("two\n" to "b\n", repo.read("a.txt") to repo.read("b.txt"))
            repo.write("c.txt", "c\n")
        }
        assertEquals("Kod o anki hâliyle geldi: 1 dosya, henüz teslim edilmedi", opening.news!!.text)
        assertEquals(listOf("a should be two"), opening.asked())
        assertTrue(opening.context, "What you had changed until then is in the worktree, uncommitted: a.txt." in opening.context)
        assertFalse(opening.context, "These files changed" in opening.context)
        assertEquals("the other chat keeps its own", listOf("a.txt", "b.txt"), changeOf(1))
        assertEquals(listOf("a.txt", "c.txt"), changeOf(2))

        val next = say("and now?")
        assertEquals(listOf("a should be two", "a new file instead"), next.asked())
        assertTrue(next.context, "on feat/x2 with your earlier change" in next.context)
    }

    @Test
    fun aSplitChatWithoutCodeIsAnOrdinaryOne() {
        say("hi")
        say("how are you?")
        splitAt("how are you?")
        val opening = say("what is new?")
        assertNull(opening.news)
        assertEquals(listOf("hi"), opening.asked())
    }

    @Test
    fun aSplitChatNeedsNothingOfWhatIsMerged() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        repo.git("branch", "-f", "main", "feat/x1")
        splitAt("b too")
        val opening = say("a new file instead") { assertEquals("", repo.git("status", "--porcelain")) }
        assertNull(opening.news)
    }

    @Test
    fun goingBackInASplitChatReachesBehindTheSplit() {
        say("a should be two", work = write("a.txt", "two\n"))
        say("b too", work = write("b.txt", "bb\n"))
        say("and c", work = write("c.txt", "c\n"))
        splitAt("and c")
        say("a new file instead", work = write("d.txt", "d\n"))
        assertEquals(listOf("a.txt", "b.txt", "d.txt"), changeOf(2))

        assertEquals("Kod o ana döndü · PR #2 kapatıldı", tapBackTo("b too")!!.text)
        val opening = say("go on") { assertEquals("two\n" to "b\n", repo.read("a.txt") to repo.read("b.txt")) }
        assertEquals(listOf("a should be two"), opening.asked())
        assertEquals("the first chat has nothing to do with it", PullRequestState.OPEN, pulls.getValue(pull(1)).state)
    }
}
