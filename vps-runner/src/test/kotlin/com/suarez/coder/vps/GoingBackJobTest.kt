package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationSpec
import com.suarez.coder.vps.llm.UserMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Going back to an earlier point of a chat, and splitting one off there, with whole jobs. */
class GoingBackJobTest : ChatJobTestBase() {
    private fun VpsJobRegistry.Job.news() = payloads("code_back").single()

    private fun files(branch: String) = git(origin, "diff", "--name-only", "main...$branch").lines().filter { it.isNotEmpty() }

    private fun writes(path: String) = arrayOf(call("write_file", "path" to path, "content" to "text\n"), call("finish", "summary" to "$path is there."))

    /** Two messages, each with a change that is delivered into the same pull request. */
    private fun twoChanges() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))
        say("hello() \"hello world\" döndürsün")
        reply(*writes("NOTES.md"))
        say("NOTES.md yaz")
        assertEquals(listOf("NOTES.md", "src/main/kotlin/demo/Hello.kt"), files("feat/chat-1"))
    }

    @Test
    fun theCodeAndThePullRequestGoBackAtOnceWithoutAskingAModel() {
        twoChanges()
        val calls = requests.size
        val text = pullRequest!!.getString("body")
        assertTrue(text, "NOTES.md is there." in text)

        val back = goBackTo("NOTES.md yaz")!!

        assertEquals(back.trace(), "completed", back.status)
        assertEquals("no model is asked", calls, requests.size)
        assertEquals("Kod o ana döndü · PR #9: 1 değişiklik geri alındı", back.news().getString("message"))
        assertFalse(back.news().getBoolean("failed"))
        assertEquals(1, back.news().getJSONArray("details").length())
        assertEquals(back.news().getString("message"), back.end().getString("answer"))
        assertTrue(back.end().getBoolean("answered") && back.end().isNull("prUrl"))
        assertEquals("the pull request is ready to be merged as it was then", listOf("src/main/kotlin/demo/Hello.kt"), files("feat/chat-1"))
        val shorter = pullRequest!!.getString("body")
        assertTrue(shorter, "hello() now greets the world." in shorter && "NOTES.md" !in shorter)
        assertEquals("open", pullRequest!!.getString("state"))
        assertEquals("no branch of the job itself", listOf("feat/chat-1", "main"), remoteBranches().sorted())
        assertFalse("the worktree is gone", File(workspaces, "job-3").exists())

        reply(*writes("OTHER.md"))
        val next = say("OTHER.md yaz")
        assertEquals(next.trace(), "completed", next.status)
        assertEquals(emptyList<Any>(), next.payloads("code_back"))
        val seen = lastSeen()
        assertTrue("the model goes on where the user is", seen.any { "now greets the world" in it } && seen.none { "NOTES.md" in it })
        assertTrue(seen.last(), "What you did after it is taken back." in seen.last() && "pull/9" in seen.last())
        assertEquals(listOf("OTHER.md", "src/main/kotlin/demo/Hello.kt"), files("feat/chat-1"))
        val body = pullRequest!!.getString("body")
        assertTrue(body, body.indexOf("OTHER.md is there.") in 0 until body.indexOf("hello() now greets the world."))
    }

    @Test
    fun theNextMessageTakesTheCodeBackWhenNobodyDidBefore() {
        twoChanges()
        goBackTo("NOTES.md yaz", isTold = false)

        reply(*writes("OTHER.md"))
        val next = say("OTHER.md yaz")

        assertEquals(next.trace(), "completed", next.status)
        assertEquals("Kod o ana döndü · PR #9: 1 değişiklik geri alındı", next.news().getString("message"))
        assertEquals(listOf("OTHER.md", "src/main/kotlin/demo/Hello.kt"), files("feat/chat-1"))
        assertTrue(lastSeen().none { "NOTES.md" in it })
        val body = pullRequest!!.getString("body")
        assertTrue(body, "OTHER.md is there." in body && "hello() now greets the world." in body && "NOTES.md is there." !in body)
    }

    @Test
    fun thePullRequestOfTheFirstChangeIsClosedWhenTheUserGoesBackBehindIt() {
        reply(text = "Selam!")
        say("selam")
        reply(*writes("NOTES.md"))
        say("NOTES.md yaz")

        val back = goBackTo("NOTES.md yaz")!!
        assertEquals("Kod o ana döndü · PR #9 kapatıldı", back.news().getString("message"))
        assertEquals("closed", pullRequest!!.getString("state"))

        reply(*writes("OTHER.md"))
        say("OTHER.md yaz")
        assertEquals(10, pullRequest!!.getInt("number"))
        assertEquals(listOf("OTHER.md"), files(pullRequest!!.getString("branch")))
    }

    @Test
    fun aMessageThatTheJobHeardIsAPointToGoBackTo() {
        lateinit var running: VpsJobRegistry.Job
        reply(call("write_file", "path" to "NOTES.md", "content" to "text\n"), before = { running.inbox.add(UserMessage("OTHER.md de yaz")) })
        reply(*writes("OTHER.md"))
        say("NOTES.md yaz") { running = it }
        said.add(1, ConversationSpec.Turn(true, "OTHER.md de yaz"))
        assertEquals(listOf("NOTES.md", "OTHER.md"), files("feat/chat-1"))

        val back = goBackTo("OTHER.md de yaz")!!
        assertEquals("Kod o ana döndü · PR #9 kapatıldı", back.news().getString("message"))

        reply(call("finish", "summary" to "NOTES.md is there."))
        val next = say("bu kadarı yeter")
        assertEquals(next.trace(), "completed", next.status)
        val seen = lastSeen()
        assertTrue("the conversation ends right before it", seen[seen.size - 2].let { "\"role\":\"tool\"" in it } && seen.none { "OTHER.md" in it })
        assertTrue(seen.last(), "in the worktree again, uncommitted: NOTES.md." in seen.last())
        assertEquals(listOf("NOTES.md"), files(pullRequest!!.getString("branch")))
    }

    @Test
    fun aNewChatFromAnEarlierPointHasAPullRequestOfItsOwn() {
        twoChanges()
        val first = pullRequest!!
        splitFrom = chatId
        chatId = "chat-2"
        while (said.size > 2) said.removeLast()

        // GitHub's stand-in knows one open pull request at a time.
        first.put("state", "closed")
        reply(*writes("OTHER.md"))
        val job = say("OTHER.md yaz")

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("Kod o anki hâliyle geldi: 1 dosya, henüz teslim edilmedi", job.news().getString("message"))
        assertTrue(lastSeen().any { "now greets the world" in it } && lastSeen().none { "NOTES.md" in it })
        assertEquals(10, pullRequest!!.getInt("number"))
        assertEquals(listOf("OTHER.md", "src/main/kotlin/demo/Hello.kt"), files(pullRequest!!.getString("branch")))
        assertEquals("the first chat keeps its own", listOf("NOTES.md", "src/main/kotlin/demo/Hello.kt"), files("feat/chat-1"))
    }

    @Test
    fun goingBackOnlyTakesAChatThatIsKept() {
        wentBack = null
        said += ConversationSpec.Turn(true, "selam")
        val back = goBackTo("selam")!!
        assertEquals(back.trace(), "completed", back.status)
        assertEquals("nothing is known of this chat, so nothing can be taken back", emptyList<Any>(), back.payloads("code_back"))
        assertEquals(0, requests.size)
    }
}
