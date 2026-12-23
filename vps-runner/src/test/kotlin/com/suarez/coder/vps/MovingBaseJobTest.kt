package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Jobs whose base branch moves on while they work. */
class MovingBaseJobTest : CoreJobTestBase() {
    private var sent = 0

    /** Someone else's change reaches `main` on GitHub. */
    private fun moveMain(
        path: String,
        text: String,
        branch: String = "main",
    ) {
        val dir = tmp.newFolder("someone${++sent}")
        git(dir, "clone", "-q", "-b", branch, origin.path, ".")
        File(dir, path).writeText(text)
        git(dir, "add", "-A")
        git(dir, "-c", "user.name=s", "-c", "user.email=s@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "theirs")
        git(dir, "push", "-q", "origin", branch)
    }

    private fun rebased(
        spec: VpsJobSpec,
        retries: Int = 2,
    ) = spec.copy(autoRebase = true, maxRebaseRetries = retries)

    private fun say(
        message: String,
        autoRebase: Boolean = false,
    ): VpsJobRegistry.Job =
        run(spec(prompt = message).copy(newBranch = "feat/chat-${++sent}", autoRebase = autoRebase, conversation = ConversationSpec("chat-1", message)), jobId = "job-$sent")

    private val solved = "package demo\n\nfun hello() = \"hello world\"\n\nfun loud() = hello().uppercase()\n"
    private val theirs = "package demo\n\nfun hello() = \"hello\"\n\nfun loud() = hello().uppercase()\n"

    private fun parents(branch: String) = git(origin, "rev-list", "--parents", "-1", branch).trim().split(' ').drop(1)

    @Test
    fun theWorkerSolvesAConflictWithTheMovedBase() {
        reply(call("run_shell", "command" to "sed -i 's/\"hello\"/\"hello world\"/' src/main/kotlin/demo/Hello.kt"))
        reply(call("finish", "summary" to "done"), before = { moveMain("src/main/kotlin/demo/Hello.kt", theirs.replace("\"hello\"", "\"hello there\"")) })
        reply(call("write_file", "path" to "src/main/kotlin/demo/Hello.kt", "content" to solved))
        reply(call("finish", "summary" to "Both changes are in."))

        val job = run(rebased(spec()))

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(solved, pushed("src/main/kotlin/demo/Hello.kt"))
        val told = messages(requests[2]).last()
        assertTrue(told, "- src/main/kotlin/demo/Hello.kt" in told && "is being merged into it" in told)
        assertEquals(listOf("CONFLICT", "UP_TO_DATE"), job.payloads("rebase").map { it.getString("kind") })
        assertEquals("a merge of the work with main, so nothing on GitHub is rewritten", git(origin, "rev-parse", "main").trim(), parents("feat/core-job").last())
        assertEquals("the pull request brings nothing of the others", "src/main/kotlin/demo/Hello.kt\n", git(origin, "diff", "--name-only", "main...feat/core-job"))
        assertEquals(1, job.payloads("job_summary").size)
    }

    @Test
    fun workThatDoesNotConflictIsRebasedQuietly() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"), before = { moveMain("NOTES.md", "theirs\n") })

        val job = run(rebased(spec()))

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf("CLEAN"), job.payloads("rebase").map { it.getString("kind") })
        assertEquals(listOf(git(origin, "rev-parse", "main").trim()), parents("feat/core-job"))
        assertEquals("theirs\n", pushed("NOTES.md"))
        assertEquals(2, requests.size)
    }

    @Test
    fun aConflictThatStaysUnsolvedStillDeliversTheWork() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"), before = { moveMain("src/main/kotlin/demo/Hello.kt", theirs.replace("\"hello\"", "\"hello there\"")) })
        repeat(3) { reply(call("finish", "summary" to "done")) }

        val job = run(rebased(spec(), retries = 1))

        assertEquals(job.trace(), "completed", job.status)
        val delivered = pushed("src/main/kotlin/demo/Hello.kt").orEmpty()
        assertTrue(delivered, "\"hello world\"" in delivered && "<<<<" !in delivered)
        assertTrue(job.events.last().data, "çatışma gösterebilir" in job.events.last().data)
    }

    @Test
    fun theWorkerMergesTheBaseItselfWhenTheUserAsksForIt() {
        reply(edit("\"hello\"", "\"hello world\""), call("finish", "summary" to "done"))
        val first = say("hello() \"hello world\" döndürsün")
        assertEquals(first.trace(), "completed", first.status)
        val delivered = git(origin, "rev-parse", "feat/chat-1").trim()
        moveMain("src/main/kotlin/demo/Hello.kt", theirs.replace("\"hello\"", "\"hello there\""))

        reply(call("run_shell", "command" to "git merge main"))
        reply(call("finish", "summary" to "too early"))
        reply(call("write_file", "path" to "src/main/kotlin/demo/Hello.kt", "content" to solved))
        reply(call("finish", "summary" to "Çakışma çözüldü."))
        val job = say("çakışmayı çöz", autoRebase = true)

        assertEquals(job.trace(), "completed", job.status)
        assertFalse(job.end().optBoolean("prClosed"))
        val asked = messages(requests[1]).last()
        assertTrue(asked, "conflicts with the newest main in src/main/kotlin/demo/Hello.kt. To solve that, run git merge main" in asked)
        val refused = messages(requests[3]).last()
        assertTrue(refused, "Conflict markers are left in src/main/kotlin/demo/Hello.kt" in refused)
        assertEquals(solved, git(origin, "show", "feat/chat-1:src/main/kotlin/demo/Hello.kt"))
        assertEquals("one merge commit on what was there", listOf(delivered, git(origin, "rev-parse", "main").trim()), parents("feat/chat-1"))
        assertEquals("Tessera VPS <vps@tessera.local>", git(origin, "log", "-1", "--format=%an <%ae>", "feat/chat-1").trim())
    }

    /** A chat with an open pull request whose next job runs while someone else pushes [text] to the same branch. */
    private fun someoneElsePushes(
        path: String,
        text: String,
    ): VpsJobRegistry.Job {
        reply(edit("\"hello\"", "\"hello world\""), call("finish", "summary" to "done"))
        say("hello() \"hello world\" döndürsün")
        reply(edit("\"bye\"", "\"goodbye\"", "Bye"))
        reply(call("finish", "summary" to "bye() says goodbye"), before = { moveMain(path, text, branch = "feat/chat-1") })
        return say("bye() de \"goodbye\" desin")
    }

    @Test
    fun aCommitThatSomeoneElsePushedToTheBranchMeanwhileIsKept() {
        val job = someoneElsePushes("NOTES.md", "theirs\n")

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("theirs\n", git(origin, "show", "feat/chat-1:NOTES.md"))
        assertTrue("\"goodbye\"" in git(origin, "show", "feat/chat-1:src/main/kotlin/demo/Bye.kt"))
    }

    @Test
    fun aCommitOfSomeoneElseThatDoesNotFitIsNotOverwritten() {
        val bye = "src/main/kotlin/demo/Bye.kt"
        val job = someoneElsePushes(bye, "package demo\n\nfun bye() = \"see you\"\n")

        assertEquals(job.trace(), "error", job.status)
        assertTrue(job.end().getString("message"), bye in job.end().getString("message") && "Üzerlerine yazılmadı" in job.end().getString("message"))
        assertTrue("\"see you\"" in git(origin, "show", "feat/chat-1:$bye"))

        reply(text = "Bir bakayım.")
        val next = say("ne oldu?")
        assertEquals(next.trace(), "completed", next.status)
        val note = messages(requests.last()).last { "ne oldu?" in it }
        assertTrue(note, "was not delivered" in note)
    }

    @Test
    fun aJobThatIsStoppedInTheMiddleOfAMergeKeepsItsWork() {
        lateinit var running: VpsJobRegistry.Job
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"), before = { moveMain("src/main/kotlin/demo/Hello.kt", theirs.replace("\"hello\"", "\"hello there\"")) })
        reply(call("list_files", "path" to "."), before = { registry.control(running, "cancel") })
        val message = "hello() \"hello world\" döndürsün"
        val stopped = run(rebased(spec(prompt = message)).copy(newBranch = "feat/chat-1", conversation = ConversationSpec("chat-1", message)), jobId = "job-1") { running = it }
        assertEquals(stopped.trace(), "cancelled", stopped.status)

        reply(text = "Yarım kaldı.")
        val next = say("ne durumda?")

        assertEquals(next.trace(), "completed", next.status)
        val note = messages(requests.last()).last { "ne durumda?" in it }
        // The base branch has the other change now, so the work does not fit on it by itself.
        assertTrue(note, "was not delivered" in note)
        assertFalse(note, "<<<<" in note)
    }

    private fun VpsJobRegistry.Job.end() = JSONObject(events.last().data)
}
