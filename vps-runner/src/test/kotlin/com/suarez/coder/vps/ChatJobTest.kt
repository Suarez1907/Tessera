package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationSpec
import com.suarez.coder.vps.llm.UserMessage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.concurrent.thread

/** A chat on the core harness: every message is a job, and the model decides what the message needs. */
class ChatJobTest : CoreJobTestBase() {
    private val said = ArrayList<ConversationSpec.Turn>()
    private var sent = 0

    /** Sends [message] as the app does: a job of its own on a branch of its own, with what the user sees above it. */
    private fun say(
        message: String,
        vararg bindings: VpsModelBinding,
        history: List<ConversationSpec.Turn> = said.toList(),
        waitForCi: Boolean = false,
        during: (VpsJobRegistry.Job) -> Unit = {},
    ): VpsJobRegistry.Job {
        sent++
        val job =
            run(
                spec(*bindings, prompt = "As one text, for runners without chats: $message")
                    .copy(newBranch = "feat/chat-$sent", waitForCi = waitForCi, conversation = ConversationSpec("chat-1", message, history)),
                jobId = "job-$sent",
                during = during,
            )
        said += ConversationSpec.Turn(true, message)
        said += ConversationSpec.Turn(false, job.end().let { it.optString("answer").ifBlank { it.optString("message") } })
        return job
    }

    private fun VpsJobRegistry.Job.end() = JSONObject(events.last().data)

    private fun on(
        branch: String,
        file: String,
    ): String? = runCatching { git(origin, "show", "$branch:src/main/kotlin/demo/$file.kt") }.getOrNull()

    private fun remoteBranches() = git(origin, "branch", "--format=%(refname:short)").trim().lines()

    private fun builds() = File(workspaces, "gradle.log").takeIf { it.exists() }?.readLines().orEmpty()

    private fun lastSeen() = messages(requests.last())

    @Test
    fun talkIsAnsweredAndNothingElseHappens() {
        reply(text = "Merhaba! Ne yapalım?")

        val job = say("merhaba")

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.end().getBoolean("answered"))
        assertEquals("Merhaba! Ne yapalım?", job.end().getString("answer"))
        assertTrue(job.end().isNull("prUrl"))
        assertEquals("one call is all it takes", 1, requests.size)
        assertEquals("talk is no run that failed", 0, job.payloads("benchmark_summary").size)
        assertTrue(lastSeen()[0], "running chat" in lastSeen()[0])
        assertTrue("the model reads what the user wrote", "merhaba" in lastSeen()[1] && "As one text" !in lastSeen()[1])
        assertEquals(emptyList<String>(), builds())
        assertEquals(listOf("main"), remoteBranches())
        assertNull(pullRequest)
        assertEquals("the worktree is gone", emptyList<String>(), workspaces.walk().filter { it.name == "Hello.kt" }.map { it.path }.toList())
    }

    @Test
    fun aQuestionAboutTheCodeIsLookedUpAndNothingIsChanged() {
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"), text = "Bakıyorum.")
        reply(text = "`hello()` returns \"hello\" (src/main/kotlin/demo/Hello.kt:3).")

        val job = say("hello() ne döndürüyor?")

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.end().getString("answer"), "Hello.kt:3" in job.end().getString("answer"))
        assertEquals("Bakıyorum.", job.payloads("assistant").first { it.optBoolean("progress") }.getString("message"))
        assertEquals(emptyList<String>(), builds().filter { "test" in it.lowercase() })
        assertEquals(listOf("main"), remoteBranches())
    }

    @Test
    fun talkTurnsIntoWorkAndAFollowUpGoesOnInTheSameConversationAndPullRequest() {
        reply(text = "Selam!")
        say("selam")

        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))
        val work = say("hello() \"hello world\" döndürsün")
        assertEquals(work.trace(), "completed", work.status)
        assertFalse(work.end().optBoolean("answered"))
        assertEquals("hello() now greets the world.", work.end().getString("answer"))
        assertTrue(on("feat/chat-2", "Hello").orEmpty().contains("\"hello world\""))
        val title = pullRequest!!.getString("title")

        reply(edit("\"bye\"", "\"goodbye\"", "Bye"))
        reply(call("finish", "summary" to "bye() says goodbye."))
        val more = say("bye() de \"goodbye\" desin")
        assertEquals(more.trace(), "completed", more.status)

        for (i in 1 until requests.size) {
            val before = messages(requests[i - 1])
            assertEquals("request ${i + 1} repeats everything before it, so the provider's cache holds over the whole chat", before, messages(requests[i]).take(before.size))
        }
        assertEquals("both changes are on the branch of the first", listOf("feat/chat-2", "main"), remoteBranches().sorted())
        assertTrue(on("feat/chat-2", "Hello").orEmpty().contains("\"hello world\"") && on("feat/chat-2", "Bye").orEmpty().contains("\"goodbye\""))
        assertEquals(9, pullRequest!!.getInt("number"))
        assertEquals(title, pullRequest!!.getString("title"))
        val body = pullRequest!!.getString("body")
        assertTrue(body, body.indexOf("bye() says goodbye.") in 0 until body.indexOf("Earlier in this pull request"))
        assertTrue(body, body.indexOf("hello() now greets the world.") > body.indexOf("Earlier in this pull request"))
        val asked = messages(requests[3]).last()
        assertTrue(asked, "pull/9" in asked && "A new change is added to it" in asked)
    }

    @Test
    fun workThatWasStoppedIsThereAgainForTheNextMessage() {
        lateinit var running: VpsJobRegistry.Job
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("run_shell", "command" to "./gradlew test"), before = { registry.control(running, "cancel") })
        val stopped = say("hello() \"hello world\" döndürsün") { running = it }
        assertEquals("cancelled", stopped.status)
        assertEquals(listOf("main"), remoteBranches())

        reply(call("finish", "summary" to "hello() now greets the world."))
        val job = say("devam et")

        assertEquals(job.trace(), "completed", job.status)
        val note = lastSeen().last { "devam et" in it }
        assertTrue(note, "was not delivered. It is in the worktree again" in note && "Hello.kt" in note)
        assertTrue(on("feat/chat-2", "Hello").orEmpty().contains("\"hello world\""))
    }

    @Test
    fun aCommandEndsWithTheJobThatIsStopped() {
        lateinit var running: VpsJobRegistry.Job
        reply(call("run_shell", "command" to "echo started > started; sleep 100"))
        thread(isDaemon = true) {
            while (!File(workspaces, "job-1/started").exists()) Thread.sleep(20)
            registry.control(running, "cancel")
        }

        val startedAt = System.nanoTime()
        val job = say("bir dakika bekle") { running = it }

        assertEquals(job.trace(), "cancelled", job.status)
        assertTrue("the next message need not wait for it", (System.nanoTime() - startedAt) / 1_000_000_000 < 40)
    }

    @Test
    fun afterAMergeTheNextChangeGetsAPullRequestOfItsOwn() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"))
        say("hello() \"hello world\" döndürsün")
        git(origin, "update-ref", "refs/heads/main", "feat/chat-1")
        git(origin, "branch", "-D", "feat/chat-1")
        pullRequest!!.put("state", "closed").put("merged", true)

        reply(edit("\"bye\"", "\"goodbye\"", "Bye"))
        reply(call("finish", "summary" to "done"))
        val job = say("bye() de \"goodbye\" desin")

        assertEquals(job.trace(), "completed", job.status)
        val asked = messages(requests[2]).last()
        assertTrue(asked, "pull/9 is merged" in asked)
        assertEquals(10, pullRequest!!.getInt("number"))
        assertEquals(listOf("feat/chat-2", "main"), remoteBranches().sorted())
        assertTrue(on("feat/chat-2", "Hello").orEmpty().contains("\"hello world\""))
    }

    @Test
    fun anEditedMessageStartsAgainFromWhatTheUserSees() {
        reply(text = "Mavi güzel.")
        say("en sevdiğin renk ne?")

        reply(text = "Kırmızı güzel.")
        val edited = listOf(ConversationSpec.Turn(true, "en sevdiğin sıcak renk ne?"), ConversationSpec.Turn(false, "Turuncu."))
        say("başka?", history = edited)

        assertEquals("system prompt and one message", 2, requests.last().getJSONArray("messages").length())
        val asked = lastSeen().last()
        assertTrue(asked, "User: en sevdiğin sıcak renk ne?" in asked && "You: Turuncu." in asked && "Mavi" !in asked)
    }

    @Test
    fun anotherModelGoesOnWithoutTheThoughtsOfTheFirst() {
        reply(text = "Selam!", reasoning = "A greeting.")
        say("selam")
        assertFalse(requests.last().toString().contains("A greeting."))

        reply(text = "İyiyim.")
        say("nasılsın?")
        assertTrue("the same model reads its own thoughts", requests.last().toString().contains("A greeting."))

        reply(text = "Hoşça kal.")
        say("görüşürüz", binding("worker", "qwen4-35b-a3b"))
        assertTrue(lastSeen().any { "Selam!" in it })
        assertFalse(requests.last().toString().contains("A greeting."))
    }

    @Test
    fun aMessageThatArrivesWithTheAnswerIsAnsweredToo() {
        lateinit var running: VpsJobRegistry.Job
        reply(text = "Selam!", before = { running.inbox.add(UserMessage("Bir de saat kaç?")) })
        reply(text = "Saati bilmiyorum.")

        val job = say("selam") { running = it }

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("Saati bilmiyorum.", job.end().getString("answer"))
        assertTrue(job.trace(), job.payloads("assistant").any { it.getString("message") == "Selam!" })
        assertTrue(lastSeen().last(), "Bir de saat kaç?" in lastSeen().last())
    }

    /** A job in a repository with CI. [messages] reach it one by one, each while it waits for the checks of its last push. */
    private fun sayWithCi(
        message: String,
        vararg messages: String,
    ): VpsJobRegistry.Job {
        val clone = File(tmp.newFolder(), "work")
        git(clone.parentFile, "clone", "-q", origin.path, clone.path)
        File(clone, ".github/workflows/ci.yml").apply { parentFile.mkdirs() }.writeText("on: push\n")
        git(clone, "add", "-A")
        git(clone, "-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "ci")
        git(clone, "push", "-q", "origin", "main")
        lateinit var running: VpsJobRegistry.Job
        val waiting = ArrayDeque(messages.toList())
        checkRuns = {
            val next = waiting.removeFirstOrNull()
            if (next != null) running.inbox.add(UserMessage(next))
            JSONArray().apply { if (next == null && running.inbox.isEmpty()) put(JSONObject("""{"id":1,"name":"test","status":"completed","conclusion":"success"}""")) }
        }
        return say(message, waitForCi = true) { running = it }
    }

    @Test
    fun theWorkIsShownBeforeCiEndsAndAQuestionInBetweenIsAnswered() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("run_shell", "command" to "./gradlew test --tests '*HelloTest'"))
        reply(call("finish", "summary" to "hello() now greets the world."))
        reply(text = "Yalnızca bir dosya değişti.")

        val job = sayWithCi("hello() \"hello world\" döndürsün", "Kaç dosya değişti?")

        assertEquals(job.trace(), "completed", job.status)
        val shown = job.payloads("delivered").first()
        assertEquals("hello() now greets the world.", shown.getString("message"))
        assertEquals("PENDING", shown.getString("ciStatus"))
        assertEquals(9, shown.getInt("prNumber"))
        assertEquals("src/main/kotlin/demo/Hello.kt", shown.getJSONArray("files").getJSONObject(0).getString("path"))
        assertTrue(shown.toString(), shown.getJSONArray("checks").getJSONObject(0).getBoolean("passed"))
        val asked = lastSeen().last()
        assertTrue(asked, "Kaç dosya değişti?" in asked && "pull/9" in asked)
        assertEquals("Yalnızca bir dosya değişti.", job.payloads("assistant").last().getString("message"))
        assertEquals("Yalnızca bir dosya değişti.", job.end().getString("answer"))
        assertEquals("GREEN", job.end().getString("ciStatus"))
        assertEquals(9, job.end().getInt("prNumber"))
        assertEquals("the question changed nothing", "1", git(origin, "rev-list", "--count", "main..feat/chat-1").trim())
    }

    @Test
    fun whatWasSaidDuringAJobIsNotToldAgain() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))
        reply(text = "Yalnızca bir dosya değişti.")
        sayWithCi("hello() \"hello world\" döndürsün", "Kaç dosya\n değişti?")
        said.add(1, ConversationSpec.Turn(true, "Kaç dosya\n değişti?"))

        reply(text = "Rica ederim.")
        val job = say("teşekkürler")

        assertEquals(job.trace(), "completed", job.status)
        val last = lastSeen().last()
        assertTrue(last, "teşekkürler" in last && "Also said in this chat" !in last)
        assertTrue("the chat goes on where it was", lastSeen().any { "Yalnızca bir dosya" in it })
    }

    @Test
    fun aWishDuringCiJoinsTheSamePullRequest() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))
        reply(edit("\"bye\"", "\"goodbye\"", "Bye"))
        reply(call("finish", "summary" to "bye() says goodbye."))

        val job = sayWithCi("hello() \"hello world\" döndürsün", "bye() de \"goodbye\" desin")

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf("hello() now greets the world.", "bye() says goodbye."), job.payloads("delivered").map { it.getString("message") })
        assertEquals("bye() says goodbye.", job.end().getString("answer"))
        assertEquals(9, job.end().getInt("prNumber"))
        assertEquals("GREEN", job.end().getString("ciStatus"))
        assertTrue(on("feat/chat-1", "Hello").orEmpty().contains("\"hello world\"") && on("feat/chat-1", "Bye").orEmpty().contains("\"goodbye\""))
    }

    @Test
    fun theAnswerCanBeWatchedWhileItIsWritten() {
        val stream =
            listOf(
                """data: {"choices":[{"delta":{"role":"assistant","content":"Mer"}}]}""",
                """data: {"choices":[{"delta":{"content":"haba!"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1000,"completion_tokens":5}}""",
                "data: [DONE]",
            ).joinToString("\n\n", postfix = "\n\n")
        replies += { JSONObject().put(STREAM, stream) }

        lateinit var running: VpsJobRegistry.Job
        val job = say("merhaba") { running = it }

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("Merhaba!", job.end().getString("answer"))
        val shown = running.live.newsFor(LiveReply.Seen())!!
        assertEquals(1, shown.getInt("call"))
        assertTrue(shown.toString(), "Merhaba!".startsWith(shown.getString("text")))
    }

    @Test
    fun aSecretInTheChatIsNotStored() {
        val secret = "ghp_" + "Z9y8X7w6V5u4T3s2R1q0P9o8N7m6L5k4J3i2"
        reply(text = "Bunu bir yere yazma.")
        say("token bu: $secret")
        val kept = File(workspaces.parentFile, "tool-endpoints/conversations/chat-1.json").readText()
        assertTrue(kept, "token bu:" in kept)
        assertFalse(kept, secret in kept)
        assertFalse(kept, "__TESSERA_SECRET" in kept)
    }

    @Test
    fun theChatOfAJobIsReadFromTheRequest() {
        val chat = ConversationSpec("chat-1", "selam")
        val request = JSONObject("""{"repo":"o/r","baseBranch":"main","prompt":"selam"}""")
        assertNull("a job that names no chat stays as it was", VpsJobSpec.fromJson(request, "job-1").conversation)
        request.put("conversation", JSONObject("""{"id":"chat-1","message":" selam ","history":[{"role":"user","text":"a"},{"role":"assistant","text":"b"},{"role":"user","text":"  "}]}"""))
        val read = VpsJobSpec.fromJson(request, "job-1").conversation
        assertEquals(chat.copy(history = listOf(ConversationSpec.Turn(true, "a"), ConversationSpec.Turn(false, "b"))), read)
        assertNull(ConversationSpec.fromJson(JSONObject("""{"id":"../x","message":"selam"}""")))
        assertNull(ConversationSpec.fromJson(JSONObject("""{"id":"chat-1","message":" "}""")))
    }
}
