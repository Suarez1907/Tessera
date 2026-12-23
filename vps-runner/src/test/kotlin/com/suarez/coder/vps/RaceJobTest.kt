package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationSpec
import com.suarez.coder.vps.llm.UserMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Whole jobs that several workers do at the same time. The main worker is the one whose first reply comes first. */
class RaceJobTest : CoreJobTestBase() {
    private val said = ArrayList<ConversationSpec.Turn>()
    private var sent = 0
    private val firstRequests = AtomicInteger()

    private fun say(
        message: String,
        runners: Int = 2,
        during: (VpsJobRegistry.Job) -> Unit = {},
    ): VpsJobRegistry.Job {
        sent++
        val job =
            run(
                spec(prompt = message).copy(newBranch = "feat/chat-$sent", raceRunners = runners, conversation = ConversationSpec("chat-1", message, said.toList())),
                jobId = "job-$sent",
                during = during,
            )
        said += ConversationSpec.Turn(true, message)
        said += ConversationSpec.Turn(false, JSONObject(job.events.last().data).optString("message"))
        return job
    }

    private fun on(
        branch: String,
        path: String,
    ): String? = runCatching { git(origin, "show", "$branch:$path") }.getOrNull()

    /** The main worker looks around first; every other one starts with the words [others]. What follows is up to [next]. */
    private fun script(
        others: String = "Hemen düzeltiyorum.",
        next: (request: JSONObject, isMain: Boolean, turn: Int) -> JSONObject?,
    ) {
        answer = { request ->
            val all = messages(request).joinToString("\n")
            val turn = messages(request).count { "\"role\":\"assistant\"" in it } + 1
            if (turn == 1 && firstRequests.getAndIncrement() == 0) {
                response(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"), text = MAIN)
            } else if (turn == 1) {
                next(request, false, 1)?.also { it.getJSONArray("choices").getJSONObject(0).getJSONObject("message").put("content", others) }
            } else {
                next(request, MAIN in all, turn)
            }
        }
    }

    private fun write(
        path: String,
        text: String,
    ) = call("write_file", "path" to path, "content" to text)

    private fun racers() = workspaces.walk().maxDepth(1).filter { "-race-" in it.name }.map { it.name }.toList()

    @Test
    fun theFirstGoodResultIsDeliveredAndTheChatGoesOnWithTheWinner() {
        val over = CountDownLatch(1)
        script { _, isMain, turn ->
            when {
                isMain && turn == 2 -> response(edit("\"hello\"", "\"hello slow\""), write("src/main/kotlin/demo/Stray.kt", "package demo\n"))
                isMain -> null.also { over.await(20, TimeUnit.SECONDS) }
                turn == 1 -> response(edit("\"hello\"", "\"hello world\""))
                turn == 2 -> response(call("finish", "summary" to "hello() now greets the world."))
                else -> response(text = "Rica ederim!")
            }
        }

        val job = say("hello() \"hello world\" döndürsün.")
        over.countDown()

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("package demo\n\nfun hello() = \"hello world\"\n", on("feat/chat-1", "src/main/kotlin/demo/Hello.kt"))
        assertNull("nothing of the loser is delivered", on("feat/chat-1", "src/main/kotlin/demo/Stray.kt"))
        val race = job.payloads("race")
        assertEquals(2, race.first().getInt("runners"))
        assertEquals(2, race.last().getInt("winner"))
        assertEquals("the steps of the other worker carry its number", setOf("", "2"), job.payloads("tool_call").map { it.optString("runner") }.toSet())
        assertEquals("nobody else talks to the user", emptyList<String>(), job.payloads("assistant").map { it.getString("message") }.filter { "Hemen" in it })
        val bill = JSONObject(job.events.last().data).getJSONArray("modelBreakdown").let { b -> (0 until b.length()).map { b.getJSONObject(it).getString("role") } }
        assertTrue(bill.toString(), "race" in bill && "worker" in bill)
        assertEquals("the copies are gone", emptyList<String>(), racers())
        assertEquals(listOf("feat/chat-1", "main"), git(origin, "branch", "--format=%(refname:short)").trim().lines().sorted())

        say("Teşekkürler!")
        val seen = messages(requests.last()).joinToString("\n")
        assertTrue(seen, "Hemen düzeltiyorum." in seen && MAIN !in seen)
    }

    @Test
    fun whenTheMainWorkerIsFirstTheOthersStopInTheMiddleOfTheirCommand() {
        val busy = CountDownLatch(1)
        script { _, isMain, turn ->
            when {
                isMain && turn == 2 -> response(edit("\"hello\"", "\"hello world\"")).also { busy.await(20, TimeUnit.SECONDS) }
                isMain -> response(call("finish", "summary" to "hello() now greets the world."))
                else -> response(call("run_shell", "command" to "sleep 100")).also { busy.countDown() }
            }
        }

        val startedAt = System.nanoTime()
        val job = say("hello() \"hello world\" döndürsün.")
        val seconds = (System.nanoTime() - startedAt) / 1_000_000_000

        assertEquals(job.trace(), "completed", job.status)
        assertTrue("nobody waited for the command: $seconds s", seconds < 40)
        assertEquals(1, job.payloads("race").last().getInt("winner"))
        assertTrue(on("feat/chat-1", "src/main/kotlin/demo/Hello.kt").orEmpty().contains("hello world"))
        assertEquals(emptyList<String>(), racers())
    }

    @Test
    fun talkAndQuestionsNeedNoRace() {
        answer = { response(text = "Merhaba!") }

        val job = say("merhaba", runners = 3)
        val question = say("hello() ne döndürüyor?", runners = 3)

        assertEquals(job.trace(), listOf("completed", "completed"), listOf(job.status, question.status))
        assertEquals(2, requests.size)
        assertEquals(emptyList<JSONObject>(), job.payloads("race") + question.payloads("race"))
    }

    @Test
    fun theUsersMessageGoesToTheMainWorkerWhichThenRunsAlone() {
        lateinit var running: VpsJobRegistry.Job
        val busy = CountDownLatch(1)
        script { request, isMain, turn ->
            when {
                isMain && turn == 2 -> {
                    busy.await(20, TimeUnit.SECONDS)
                    running.inbox.add(UserMessage("Bir de bye() \"goodbye\" desin."))
                    response(edit("\"hello\"", "\"hello world\""))
                }
                isMain && turn == 3 -> {
                    assertTrue("goodbye" in messages(request).last())
                    response(edit("\"bye\"", "\"goodbye\"", "Bye"))
                }
                isMain -> response(call("finish", "summary" to "Both are done."))
                else -> response(call("run_shell", "command" to "sleep 100")).also { busy.countDown() }
            }
        }

        val job = say("hello() \"hello world\" döndürsün.") { running = it }

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(on("feat/chat-1", "src/main/kotlin/demo/Bye.kt").orEmpty().contains("goodbye"))
        assertEquals("user_message", job.payloads("race").first { it.has("out") }.getString("out"))
    }

    @Test
    fun aJobThatIsMeasuredCanBeRacedToo() {
        // Without a chat the workers start together, so which of them is the main one does not show in the requests.
        val first = AtomicInteger()
        val over = CountDownLatch(1)
        answer = { request ->
            val turn = messages(request).count { "\"role\":\"assistant\"" in it } + 1
            when {
                turn == 1 && first.getAndIncrement() == 0 -> null.also { over.await(20, TimeUnit.SECONDS) }
                turn == 1 -> response(edit("\"hello\"", "\"hello world\""))
                else -> response(call("finish", "summary" to "hello() now greets the world."))
            }
        }

        val job = run(spec(evalOnly = true).copy(raceRunners = 2))
        over.countDown()

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.payloads("eval_result").single().getBoolean("passed"))
        assertEquals("[\"src/main/kotlin/demo/Hello.kt\"]", JSONObject(job.events.last().data).getJSONArray("changedFiles").toString())
        assertFalse(File(workspaces, "job-core-race-2").exists())
    }

    private companion object {
        const val MAIN = "Önce bakıyorum."
    }
}
