package com.suarez.coder.vps.conversation

import com.suarez.coder.vps.core.CoreTestRepo
import com.suarez.coder.vps.core.TreeState
import com.suarez.coder.vps.resume.JobResumeService
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** One chat over several jobs, against a real repository. */
class JobConversationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_800_000_000_000L
    private val store by lazy { ConversationStore(File(tmp.root, "chats")) { now } }
    private val repo by lazy {
        CoreTestRepo(tmp.newFolder("wt").canonicalFile).apply {
            write("a.txt", "one\ntwo\n")
            write("b.txt", "b\n")
            commit()
        }
    }

    private fun git(args: List<String>): TreeState.Result {
        val p = ProcessBuilder(args).directory(repo.root).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        return TreeState.Result(p.waitFor(), out)
    }

    private fun user(text: String) = ConversationSpec.Turn(true, text)

    private fun model(text: String) = ConversationSpec.Turn(false, text)

    /** What GitHub says about the pull request of the chat. */
    private var state: PullRequestState? = PullRequestState.OPEN
    private val gitHub =
        object : ChatPullRequests {
            override suspend fun stateOf(url: String) = state

            override suspend fun close(url: String) = error("nothing goes back here")

            override suspend fun reopen(url: String) = error("nothing goes back here")

            override suspend fun sendBack(
                branch: String,
                then: String,
            ) = error("nothing goes back here")
        }

    private fun chat(
        message: String,
        vararg history: ConversationSpec.Turn,
        resumed: Boolean = false,
        repoName: String = "o/r",
    ) = JobConversation(ConversationSpec("c1", message, history.toList()), repoName, store, TreeState(repo.root, git = ::git), ::git, gitHub, { it }, { now }, resumed)

    private fun say(
        role: String,
        text: String,
    ) = JSONObject().put("role", role).put("content", text)

    private fun JobConversation.beginNow(): String? = runBlocking { begin() }

    private fun JobConversation.openNow(worker: String = "w") = runBlocking { open(worker, cacheLifetimeMs = 300_000) }

    private fun JobConversation.saveAndEnd(
        messages: List<JSONObject>,
        prUrl: String = "",
        pushed: String = "",
        contextTokens: Long = 5_000,
    ) {
        save(messages, contextTokens, "w", JobConversation.Delivered("feat/x", prUrl, pushed))
        end()
    }

    private fun head() = repo.git("rev-parse", "HEAD").trim()

    /** A first job that read a.txt and left [leave] behind. */
    private fun firstJob(leave: () -> Unit = {}) {
        val first = chat("look at a.txt")
        first.beginNow()
        first.openNow()
        leave()
        first.saveAndEnd(listOf(say("system", "sys"), say("user", "look at a.txt"), say("assistant", "a.txt has two lines")))
    }

    private val shown = arrayOf(user("look at a.txt"), model("a.txt has two lines"))

    @Test
    fun aNewChatStartsFromWhatTheClientShows() {
        val opening = chat("and now?", user("hi"), model("hello")).let { it.beginNow(); it.openNow() }
        assertEquals(0, opening.earlier.size)
        assertEquals("[harness] What was said in this chat before, oldest first:\nUser: hi\nYou: hello", opening.context)
    }

    @Test
    fun nothingIsSaidWhenNothingHappenedInBetween() {
        firstJob()
        val opening = chat("and b.txt?", *shown).let { it.beginNow(); it.openNow() }
        assertEquals(3, opening.earlier.size)
        assertEquals("", opening.context)
        assertEquals(5_000, opening.contextTokens)
    }

    @Test
    fun onlyFilesTheModelKnowsAreReportedAsChanged() {
        firstJob()
        repo.write("a.txt", "one\n")
        repo.write("b.txt", "c\n")
        repo.commit()
        val context = chat("and now?", *shown).let { it.beginNow(); it.openNow() }.context
        assertEquals("[harness] These files changed since you last saw them: a.txt.", context)
    }

    @Test
    fun anUnfinishedChangeIsPutOnTheNewestCommit() {
        firstJob { repo.write("a.txt", "one\n2\n") }
        repo.git("checkout", "-q", "--", ".")
        repo.write("b.txt", "newer\n")
        repo.commit()
        val context = chat("go on", *shown).let { it.beginNow(); it.openNow() }.context
        assertTrue(context, "in the worktree again, uncommitted: a.txt." in context)
        assertEquals("one\n2\n", repo.read("a.txt"))
        assertEquals("newer\n", repo.read("b.txt"))
    }

    @Test
    fun anUnfinishedChangeThatDoesNotFitComesBackOnItsOwnCommit() {
        val before = head()
        firstJob { repo.write("a.txt", "one\n2\n") }
        repo.write("a.txt", "one\nzwei\n")
        repo.commit()
        val context = chat("go on", *shown).let { it.beginNow(); it.openNow() }.context
        assertTrue(context, "in the worktree again" in context)
        assertEquals(before, head())
        assertEquals("one\n2\n", repo.read("a.txt"))
    }

    @Test
    fun onAnOpenPullRequestTheNewestCommitsStay() {
        val first = chat("look at a.txt")
        first.beginNow()
        first.openNow()
        val pushed = head()
        first.saveAndEnd(listOf(say("system", "sys"), say("user", "look at a.txt"), say("assistant", "a.txt has two lines")), prUrl = "https://github.com/o/r/pull/3", pushed = pushed)
        val second = chat("change it", *shown)
        assertEquals("feat/x", second.beginNow())
        assertTrue(second.continuesPullRequest)
        val opening = second.openNow()
        repo.write("a.txt", "one\n2\n")
        second.saveAndEnd(opening.earlier + say("user", "change it"))
        repo.write("a.txt", "one\nzwei\n")
        repo.commit()
        val theirs = head()

        val third = chat("go on", *shown, user("change it"), model("stopped"))
        third.beginNow()
        val context = third.openNow().context
        assertTrue(context, "is not in the worktree. git diff" in context)
        assertEquals(theirs, head())
        assertEquals("one\nzwei\n", repo.read("a.txt"))
        val shows = Regex("git diff \\w+ \\w+").find(context)!!.value
        assertTrue(shows, "+2" in repo.git(*shows.split(" ").drop(1).toTypedArray()))
    }

    @Test
    fun theFateOfThePullRequestIsTold() {
        fun next(state: PullRequestState?): Pair<String?, String> {
            val first = chat("change it")
            first.beginNow()
            first.openNow()
            first.saveAndEnd(listOf(say("system", "sys"), say("user", "change it"), say("assistant", "done")), prUrl = "https://github.com/o/r/pull/3", pushed = head())
            val then = chat("more", user("change it"), model("done"))
            this.state = state
            return (then.beginNow() to then.openNow().context).also { then.end() }
        }
        assertEquals("feat/x" to true, next(PullRequestState.OPEN).let { it.first to ("A new change is added to it" in it.second) })
        assertEquals("GitHub's silence changes nothing", "feat/x", next(null).first)
        assertEquals(null to true, next(PullRequestState.MERGED).let { it.first to ("is merged" in it.second) })
        assertEquals(null to true, next(PullRequestState.CLOSED).let { it.first to ("closed without being merged" in it.second) })
    }

    @Test
    fun whatWasSaidToOthersInBetweenIsAdded() {
        firstJob()
        val opening = chat("so?", *shown, user("is it raining?"), model("I cannot know.")).let { it.beginNow(); it.openNow() }
        assertEquals("[harness] Also said in this chat since your last reply:\nUser: is it raining?\nYou: I cannot know.", opening.context)
        assertEquals(3, opening.earlier.size)
    }

    @Test
    fun aChatThatWasTakenBackToAnEarlierPointStartsAgain() {
        firstJob()
        val opening = chat("so?", user("look at b.txt"), model("b")).let { it.beginNow(); it.openNow() }
        assertEquals(0, opening.earlier.size)
        assertTrue(opening.context, "User: look at b.txt" in opening.context)
    }

    @Test
    fun aChatThatWasTakenBackKeepsItsPullRequest() {
        val first = chat("look at a.txt")
        first.beginNow()
        first.openNow()
        first.saveAndEnd(listOf(say("system", "sys"), say("user", "look at a.txt"), say("assistant", "done")), prUrl = "https://github.com/o/r/pull/3", pushed = head())

        val second = chat("so?", user("look at b.txt"), model("b"))
        assertEquals("feat/x", second.beginNow())
        val opening = second.openNow()
        assertEquals(0, opening.earlier.size)
        assertTrue(opening.context, "The user went back" in opening.context && "on feat/x, pull request https://github.com/o/r/pull/3" in opening.context && "User: look at b.txt" in opening.context)
        // An answer delivers nothing, and the next message still belongs to the same pull request.
        second.saveAndEnd(listOf(say("system", "sys"), say("user", "so?"), say("assistant", "nothing")))
        val third = chat("go on", user("look at b.txt"), model("b"), user("so?"), model("nothing"))
        assertEquals("feat/x", third.beginNow())
        assertEquals(3, third.openNow().earlier.size)
        third.end()

        val merged = chat("so?", user("look at b.txt"), model("b"))
        state = PullRequestState.MERGED
        assertNull(merged.beginNow())
        assertFalse("The user went back" in merged.openNow().context)
    }

    @Test
    fun aFirstMessageThatWasCutOffKnowsItsWork() {
        val opening = chat("look at a.txt", resumed = true).let { it.beginNow(); it.openNow() }
        assertEquals("[harness] You were cut off while you worked on this message. What you had done is in the worktree.", opening.context)
    }

    @Test
    fun workFromBeforeACutOffIsStillUnfinishedAfterTheJob() {
        val before = head()
        repo.write("a.txt", "one\n2\n")
        repo.git("add", "-A")
        repo.git("-c", "user.name=t", "-c", "user.email=t@localhost", "commit", "-q", "-m", JobResumeService.commitMessage(3))
        val first = chat("change a.txt", resumed = true)
        first.beginNow()
        first.openNow()
        assertEquals("the checkpoint is no commit of the chat's own", before, first.startHead)
        first.saveAndEnd(listOf(say("system", "sys"), say("user", "change a.txt"), say("assistant", "a.txt has 2 now")))
        repo.git("reset", "-q", "--hard", before)

        val context = chat("go on", user("change a.txt"), model("stopped")).let { it.beginNow(); it.openNow() }.context
        assertTrue(context, "in the worktree again, uncommitted: a.txt." in context)
        assertEquals("one\n2\n", repo.read("a.txt"))
    }

    @Test
    fun aLongChatIsShortenedOnlyWhenTheProviderHasForgottenIt() {
        val messages = ArrayList<JSONObject>()
        messages += say("system", "sys")
        messages += say("user", "look at a.txt")
        repeat(20) { i ->
            messages += JSONObject().put("role", "assistant").put("content", "").put("reasoning_content", "thought $i").put("tool_calls", JSONArray().put(JSONObject("""{"id":"c$i","type":"function","function":{"name":"read_file","arguments":"{}"}}""")))
            messages += say("tool", "z".repeat(5_000)).put("tool_call_id", "c$i").put("name", "read_file")
        }
        val first = chat("look at a.txt")
        first.beginNow()
        first.openNow()
        first.saveAndEnd(messages, contextTokens = 60_000)

        now += 200_000
        val soon = chat("so?", user("look at a.txt")).let { c -> c.beginNow(); c.openNow().also { c.end() } }
        assertEquals(60_000, soon.contextTokens)
        assertTrue(soon.earlier.any { it.has("reasoning_content") })

        now += 200_000
        val later = chat("so?", user("look at a.txt")).let { c -> c.beginNow(); c.openNow().also { c.end() } }
        assertEquals(messages.size, later.earlier.size)
        assertTrue("${later.contextTokens}", later.contextTokens in 10_000..30_000)
        assertFalse(later.earlier.any { it.has("reasoning_content") })
        assertEquals("the newest outputs stay", 6, later.earlier.count { it.optString("content").length == 5_000 })
    }

    @Test
    fun anotherModelLearnsWhichOneItIs() {
        chat("hi").run {
            beginNow()
            openNow()
            saveAndEnd(listOf(say("system", "The model behind you is w."), say("user", "hi"), say("assistant", "hello")))
        }
        val same = chat("which model are you?", user("hi")).let { c -> c.beginNow(); c.openNow().also { c.end() } }
        val other = chat("which model are you?", user("hi")).let { c -> c.beginNow(); c.openNow("azure|https://x|kimi-k3").also { c.end() } }

        assertFalse(same.context, "The model behind you" in same.context)
        assertTrue(other.context, "The model behind you is now kimi-k3." in other.context)
    }

    @Test
    fun aCallThatWasCutOffGetsAnAnswer() {
        val first = chat("look at a.txt")
        first.beginNow()
        first.openNow()
        val call = JSONObject("""{"role":"assistant","content":"","tool_calls":[{"id":"c1","type":"function","function":{"name":"run_shell","arguments":"{}"}}]}""")
        first.saveAndEnd(listOf(say("system", "sys"), say("user", "look at a.txt"), call))
        val last = store.load("c1")!!.messages.last()
        assertEquals("tool" to "c1", last.getString("role") to last.getString("tool_call_id"))
        assertTrue(last.getString("content"), "stopped" in last.getString("content"))
    }

    @Test
    fun aChatBelongsToOneRepository() {
        firstJob()
        val other = chat("hi", repoName = "o/other")
        assertNull(other.beginNow())
        assertEquals(0, other.openNow().earlier.size)
    }
}
