package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsModelBinding
import com.suarez.coder.vps.llm.Picture
import com.suarez.coder.vps.llm.PictureParts
import com.suarez.coder.vps.llm.UserMessage
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Plays a fixed list of model replies and records what the loop sent and emitted. */
internal class ScriptedHost(
    private vararg val replies: () -> CoreReply,
) : CoreHost {
    val requests = ArrayList<List<String>>()
    val events = ArrayList<Pair<String, JSONObject>>()
    val inbox = ArrayDeque<List<UserMessage>>()
    var answer: CoreReply? = null
    val questions = ArrayList<String>()
    override var architect: String? = null

    /** So many pictures it still keeps for clients. */
    var keeps = 0

    /** True when the files are again as they were before the job's change. */
    var takenBack = false

    override fun isTakenBack(): Boolean = takenBack

    override suspend fun callWorker(
        messages: List<JSONObject>,
        tools: JSONArray,
    ): CoreReply {
        requests += messages.map { it.toString() }
        return replies.getOrElse(requests.size - 1) { error("no reply left for call ${requests.size}") }()
    }

    override fun keepPicture(picture: Picture): Int? = if (keeps > 0) keeps-- else null

    override suspend fun ask(
        purpose: String,
        system: String,
        user: String,
    ): CoreReply? {
        questions += user
        return answer
    }

    override fun emit(
        type: String,
        payload: JSONObject,
    ) {
        events += type to payload
    }

    override suspend fun userMessages(): List<UserMessage> = inbox.removeFirstOrNull().orEmpty()

    fun lastSeen(): String = requests.last().last()

    companion object {
        private var id = 0

        fun call(
            name: String,
            vararg args: Pair<String, Any>,
        ): CoreToolCall = CoreToolCall("call-${id++}", name, JSONObject().apply { args.forEach { put(it.first, it.second) } })

        fun reply(
            vararg calls: CoreToolCall,
            text: String = "",
            cost: Double = 0.01,
            reasoning: String? = null,
            truncated: Boolean = false,
        ): () -> CoreReply =
            {
                val raw = JSONObject().put("role", "assistant").put("content", text)
                if (reasoning != null) raw.put("reasoning_content", reasoning)
                if (calls.isNotEmpty()) {
                    raw.put(
                        "tool_calls",
                        JSONArray(
                            calls.map {
                                JSONObject().put("id", it.id).put("type", "function").put("function", JSONObject().put("name", it.name).put("arguments", it.args.toString()))
                            },
                        ),
                    )
                }
                CoreReply(text, raw, calls.toList(), promptTokens = 1_000, completionTokens = 50, cachedTokens = 900, costUsd = cost, truncated = truncated)
            }
    }
}

class CoreLoopTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy {
        CoreTestRepo(tmp.newFolder("wt").canonicalFile).apply {
            write("a.txt", "one\ntwo\n")
            commit()
        }
    }

    private fun reply(
        vararg calls: CoreToolCall,
        text: String = "",
        cost: Double = 0.01,
        reasoning: String? = null,
        truncated: Boolean = false,
    ) = ScriptedHost.reply(*calls, text = text, cost = cost, reasoning = reasoning, truncated = truncated)

    private fun call(
        name: String,
        vararg args: Pair<String, Any>,
    ) = ScriptedHost.call(name, *args)

    private fun loop(
        host: CoreHost,
        layers: List<CoreLayer> = emptyList(),
        limits: CoreLimits = CoreLimits(maxTurns = 20),
        dropReasoning: Boolean = false,
        talk: Boolean = false,
    ) = CoreLoop(repo.toolbox, layers, limits, host, dropReasoning = dropReasoning, talk = talk)

    private fun talk(
        host: ScriptedHost,
        session: CoreSession = CoreSession("sys", "do it"),
        layers: List<CoreLayer> = emptyList(),
    ): CoreOutcome = runBlocking { loop(host, layers, talk = true).run(session) }

    @Test
    fun aChangeThatWasTakenBackNeedsNoChecks() {
        val strict =
            object : CoreLayer {
                override val id = "strict"
                override val cost = LayerCost.FREE

                override suspend fun onFinish(
                    session: CoreSession,
                    summary: String,
                ) = listOf("Test it first.")
            }
        val edit = call("write_file", "path" to "a.txt", "content" to "one\n")
        for (takenBack in listOf(false, true)) {
            repo.write("a.txt", "one\ntwo\n")
            val finish = ScriptedHost(reply(edit, call("finish", "summary" to "undone")), reply(text = "Tests are missing.")).also { it.takenBack = takenBack }
            runCatching { talk(finish, layers = listOf(strict)) }
            assertEquals("finish, taken back: $takenBack", !takenBack, finish.requests.last().any { "Test it first." in it })

            repo.write("a.txt", "one\ntwo\n")
            val answer = ScriptedHost(reply(edit), reply(text = "It is undone.")).also { it.takenBack = takenBack }
            val outcome = runCatching { talk(answer) }.getOrNull()
            assertEquals("answer, taken back: $takenBack", if (takenBack) CoreStop.ANSWERED else null, outcome?.stop)
        }
    }

    private fun run(
        host: ScriptedHost,
        session: CoreSession = CoreSession("sys", "do it"),
        layers: List<CoreLayer> = emptyList(),
        limits: CoreLimits = CoreLimits(maxTurns = 20),
    ): CoreOutcome = runBlocking { loop(host, layers, limits).run(session) }

    @Test
    fun worksUntilFinish() {
        val host =
            ScriptedHost(
                reply(call("read_file", "path" to "a.txt"), call("rg_search", "pattern" to "two")),
                reply(call("edit_file", "path" to "a.txt", "old_string" to "two", "new_string" to "2")),
                reply(call("finish", "summary" to "changed two to 2")),
            )
        val out = run(host)

        assertEquals(CoreStop.FINISHED, out.stop)
        assertEquals("changed two to 2", out.summary)
        assertEquals(listOf("a.txt"), out.changedFiles)
        assertEquals(3, out.turns)
        assertEquals(4, out.toolCalls)
        assertEquals("one\n2\n", repo.read("a.txt"))
        assertEquals(0.03, out.costUsd, 1e-9)
    }

    @Test
    fun aTextIsTheSummaryOfAFinishWithoutOne() {
        val host = ScriptedHost(reply(text = "It is line 3."), reply(call("finish", "summary" to "")))
        val out = run(host)
        assertEquals(CoreStop.FINISHED, out.stop)
        assertEquals("It is line 3.", out.summary)
        assertTrue(host.requests[1].last(), host.requests[1].last().contains("with an empty summary the text you just wrote is kept"))
    }

    @Test
    fun oldMessagesKeepTheirBytes() {
        val host =
            ScriptedHost(
                reply(call("read_file", "path" to "a.txt"), reasoning = "think"),
                reply(call("run_shell", "command" to "echo hi")),
                reply(call("finish", "summary" to "ok")),
            )
        run(host, layers = listOf(StuckLayer(), LandingLayer(CoreLimits(maxTurns = 3)) { 0.0 }))
        for (n in 1 until host.requests.size) {
            assertEquals("call ${n + 1} must start with everything call $n sent", host.requests[n - 1], host.requests[n].take(host.requests[n - 1].size))
        }
        assertTrue(host.requests[1].any { it.contains("reasoning_content") })
    }

    @Test
    fun everyToolCallGetsAResult() {
        val host =
            ScriptedHost(
                reply(call("finish", "summary" to "done"), call("run_shell", "command" to "touch late.txt")),
            )
        val session = CoreSession("sys", "do it")
        run(host, session)
        val results = session.messages.filter { it.optString("role") == "tool" }
        assertEquals(2, results.size)
        assertTrue(results[1].getString("content").startsWith("SKIPPED"))
        assertFalse("nothing runs after an accepted finish", repo.root.resolve("late.txt").exists())
    }

    @Test
    fun aFailedEditSkipsTheTestAndTheFinishBehindIt() {
        repo.gradlew("echo ran > ran.txt")
        val host =
            ScriptedHost(
                reply(
                    call("edit_file", "path" to "a.txt", "old_string" to "nope", "new_string" to "x"),
                    call("run_shell", "command" to "./gradlew :core:test"),
                    call("finish", "summary" to "done"),
                ),
                reply(call("finish", "summary" to "really done")),
            )
        val session = CoreSession("sys", "do it")
        val out = run(host, session)
        val results = session.messages.filter { it.optString("role") == "tool" }.map { it.getString("content") }
        assertTrue(results[0], results[0].startsWith("ERROR: a.txt not changed"))
        assertTrue(results[1], results[1].startsWith("SKIPPED: the edit of a.txt"))
        assertTrue(results[2], results[2].startsWith("FINISH REJECTED: the edit of a.txt"))
        assertFalse(repo.root.resolve("ran.txt").exists())
        assertEquals("really done", out.summary)
    }

    @Test
    fun aLongHistoryStaysWholeWhereCachedTokensAreCheap() {
        assertEquals(240_000L, CoreLimits.compactAtTokensFor(1_048_568, cachedPriceShare = 0.03))
        assertEquals("a tenth of the price adds up", 150_000L, CoreLimits.compactAtTokensFor(1_048_576, cachedPriceShare = 0.1))
        assertEquals("the window comes first", 114_688L, CoreLimits.compactAtTokensFor(163_840, cachedPriceShare = 0.02))
        assertEquals(150_000L, CoreLimits.compactAtTokensFor(0))

        fun share(provider: String, model: String) = CoreLimits.cachedPriceShareOf(VpsModelBinding("worker", provider, model))
        assertEquals("the same model costs a tenth on Azure", 0.1, share("azure", "DeepSeek-V4.1-Flash"), 1e-9)
        for (cheap in listOf(share("amd_tokenlab", "DeepSeek-V4.1-Flash"), share("AMD_TOKENLAB", "Qwen4-35B-A3B"), share("deepseek", "deepseek-flash"), share("bedrock", "us.amazon.ergo-1.0"))) {
            assertTrue("$cheap", cheap in 0.0..0.05)
        }
        assertEquals("nothing is known about a free model", 1.0, share("nvidia_nim", "nvidia/nemotron-3-ultra-550b"), 1e-9)

        fun limit(model: String) = CoreLimits.compactAtTokensOf(VpsModelBinding("worker", "anthropic", model))
        assertEquals(240_000L, limit("claude-opus-5-6"))
        assertEquals("beyond 100,000 tokens every token of this one costs five times as much", 85_000L, limit("claude-haiku-5-5"))
    }

    @Test
    fun aPauseIsAsLongAsTheProviderForgets() {
        fun minutes(
            provider: String,
            model: String,
            url: String = "",
        ) = CoreLimits.cacheLifetimeMsOf(VpsModelBinding("worker", provider, model, url)) / 60_000
        for (ergo in listOf("us.amazon.ergo-1.0", "global.amazon.ergo-1.0")) assertEquals(ergo, 30L, minutes("aws_bedrock", ergo))
        assertEquals("Nova has the usual five", 5L, minutes("aws_bedrock", "us.amazon.nova-2-lite-v1:0"))
        assertEquals(5L, minutes("anthropic", "claude-opus-5-6"))
        assertEquals("only Bedrock's own calls carry the mark", 5L, minutes("openrouter", "us.amazon.ergo-1.0", "https://openrouter.ai/api/v1"))
        assertEquals(360L, minutes("deepseek", "deepseek-flash", "https://api.deepseek.com/v1"))
    }

    @Test
    fun aLayerCanRunAnotherCommandAndSaysSo() {
        val layer =
            object : CoreLayer {
                override val id = "swap"
                override val cost = LayerCost.FREE

                override suspend fun onCommand(
                    command: String,
                    session: CoreSession,
                ) = if (command == "echo all") CommandSwap("echo some", "Only some ran.") else null
            }
        val host = ScriptedHost(reply(call("run_shell", "command" to "echo all"), call("run_shell", "command" to "echo other")), reply(call("finish", "summary" to "ok")))
        run(host, layers = listOf(layer))
        val seen = host.requests.last().joinToString("\n")
        assertTrue(seen, Regex("""exit=0 [^"]*some\\n\[harness] Only some ran\.""").containsMatchIn(seen))
        assertTrue("the call itself stays as the model sent it", seen.contains("echo all"))
        assertTrue(seen, Regex("""exit=0 [^"]*other"""").containsMatchIn(seen))
    }

    @Test
    fun theLastEditItsTestAndTheFinishFitIntoOneReply() {
        repo.gradlew("grep -q three a.txt")
        val step = { old: String, new: String ->
            reply(
                call("edit_file", "path" to "a.txt", "old_string" to old, "new_string" to new),
                call("run_shell", "command" to "./gradlew :core:test"),
                call("finish", "summary" to "now it is $new"),
            )
        }
        val session = CoreSession("sys", "do it")
        val out = run(ScriptedHost(step("one", "1"), step("two", "three")), session)
        val results = session.messages.filter { it.optString("role") == "tool" }.map { it.getString("content") }
        assertTrue(results[2], results[2].startsWith("FINISH REJECTED: the check in this reply failed."))
        assertEquals("OK: Finished.", results[5])
        assertEquals("now it is three", out.summary)
        assertEquals("the loop itself sees the failed check, so no layer had to", 0, session.finishRejections)
    }

    @Test
    fun emptyRepliesAreAnsweredAndNotRepeated() {
        val host =
            ScriptedHost(
                reply(reasoning = "long thought", truncated = true),
                reply(truncated = true),
                { throw IOException("Model boş yanıt döndürdü") },
                reply(call("finish", "summary" to "ok")),
            )
        val out = run(host)
        assertEquals(CoreStop.FINISHED, out.stop)
        assertTrue(host.requests[1].any { it.contains("long thought") })
        assertTrue(host.requests[1].last().contains("Your thoughts so far are kept"))
        assertTrue(host.requests[2].last().contains("output limit"))
        assertTrue(host.requests[3].last().contains("Continue."))
    }

    @Test
    fun aWrittenCallThatBrokeOffIsAskedForAgain() {
        val half = "{\"name\":\"edit_file\",\"arguments\":{\"path\":\"index.html\",\"edits\":[{\"new_string\":\"<html>"
        val host =
            ScriptedHost(
                reply(text = half),
                reply(call("read_file", "path" to "README.md"), text = half),
                reply(call("finish", "summary" to "ok")),
            )
        assertEquals(CoreStop.FINISHED, run(host).stop)
        assertTrue(host.requests[1].last(), host.requests[1].last().contains("You wrote a call to edit_file into your text"))
        assertTrue(host.requests[2].last(), host.requests[2].last().contains("You wrote a call to edit_file into your text"))
        assertFalse("the half does not go along with every later request", host.requests.flatten().any { "<html>" in it })
    }

    @Test
    fun givesUpAfterTooManyEmptyReplies() {
        val host = ScriptedHost(*Array(CoreLoop.MAX_EMPTY_REPLIES + 1) { reply() })
        assertEquals(CoreStop.EMPTY, run(host).stop)
    }

    @Test
    fun otherErrorsEndTheRun() {
        val host = ScriptedHost({ throw IOException("HTTP 500") })
        try {
            run(host)
            fail("expected the error")
        } catch (e: IOException) {
            assertEquals("HTTP 500", e.message)
        }
    }

    @Test
    fun plainTextIsRemindedOnceAndThenCountsAsFinish() {
        val host = ScriptedHost(reply(text = "I will now edit"), reply(text = "All done."))
        val out = run(host)
        assertEquals(CoreStop.FINISHED, out.stop)
        assertEquals("All done.", out.summary)
        assertTrue(host.requests[1].last().contains("Text alone does nothing"))
    }

    @Test
    fun stopsAtTheBudgetAndTheTurnLimit() {
        val work = { reply(call("run_shell", "command" to "true"), cost = 0.4)() }
        assertEquals(CoreStop.BUDGET, run(ScriptedHost(work, work, work, work), limits = CoreLimits(maxTurns = 20, maxBudgetUsd = 1.0)).stop)
        assertEquals(CoreStop.TURNS, run(ScriptedHost(work, work, work), limits = CoreLimits(maxTurns = 2)).stop)
    }

    @Test
    fun aQuestionThatUsesUpTheBudgetIsAnsweredWithWhatWasFound() {
        val look = { reply(call("run_shell", "command" to "true"), cost = 0.6)() }
        val small = CoreLimits(maxTurns = 20, maxBudgetUsd = 1.0)

        fun ask(
            vararg last: () -> CoreReply,
            session: CoreSession = CoreSession("sys", "why?"),
        ): Pair<ScriptedHost, CoreOutcome> = ScriptedHost(look, look, *last).let { host -> host to runBlocking { loop(host, limits = small, talk = true).run(session) } }
        val chat = CoreSession("sys", "why?")
        val (host, out) = ask(reply(text = "Found it in A.kt:3."), session = chat)
        assertEquals(CoreStop.ANSWERED to "Found it in A.kt:3.", out.stop to out.summary)
        assertTrue(host.requests.last().last(), "is used up, so this is your last reply" in host.requests.last().last())
        assertEquals("the chat goes on from the answer", "Found it in A.kt:3.", chat.messages.last().getString("content"))

        // A model that wants to look on gets no more tools, and its call must not stay open in the chat.
        assertEquals(CoreStop.ANSWERED to "It is A.", ask(reply(call("finish", "summary" to "It is A."))).second.let { it.stop to it.summary })
        val silent = CoreSession("sys", "why?")
        assertEquals(CoreStop.BUDGET, ask(look, session = silent).second.stop)
        assertEquals("tool", silent.messages.last().getString("role"))
        assertEquals("a job that is no talk ends as before", CoreStop.BUDGET, run(ScriptedHost(look, look), limits = small).stop)

        // The number of steps can run out long before the money does.
        val steps = ScriptedHost(look, look, reply(text = "So far: it is in A.kt."))
        val stepped = runBlocking { loop(steps, limits = CoreLimits(maxTurns = 2), talk = true).run(CoreSession("sys", "why?")) }
        assertEquals(CoreStop.ANSWERED to "So far: it is in A.kt.", stepped.stop to stepped.summary)
    }

    /** One job of a user looked for a field that was empty in its example for 120 replies and ended without a word. */
    @Test
    fun aChatThatGoesInCirclesEndsWithWhatItFound() {
        class Standstill : CoreLayer {
            override val id = "standstill"
            override val cost = LayerCost.FREE

            override suspend fun afterTurn(session: CoreSession): String {
                session.standstills++
                return ""
            }
        }
        val look = reply(call("run_shell", "command" to "true"))

        fun ask(
            vararg replies: () -> CoreReply,
            talk: Boolean = true,
        ): Pair<ScriptedHost, CoreOutcome> = ScriptedHost(*replies).let { host -> host to runBlocking { loop(host, layers = listOf(Standstill()), talk = talk).run(CoreSession("sys", "where?")) } }
        val (host, out) = ask(look, look, look, reply(text = "stats is null for this match."))
        assertEquals(CoreStop.ANSWERED to "stats is null for this match.", out.stop to out.summary)
        assertTrue(host.requests.last().last(), "learned nothing new, so no tool runs for this reply" in host.requests.last().last())
        assertTrue(host.events.any { it.first == "status" && "aynı yerde dönüyor" in it.second.getString("message") })

        // A model that wants to look on may do so, and is asked again after as many notes.
        val (stubborn, late) = ask(look, look, look, look, look, look, look, reply(text = "Not there."))
        assertEquals(CoreStop.ANSWERED to "Not there.", late.stop to late.summary)
        assertEquals(listOf(4, 8), stubborn.requests.mapIndexedNotNull { i, request -> (i + 1).takeIf { "learned nothing new" in request.last() } })

        // Who asked for a change gets the change: the model writes down what it will do, and does it.
        val change = reply(call("write_file", "path" to "b.txt", "content" to "x\n"))
        val (worker, done) = ask(look, look, look, reply(text = "I will write b.txt.\n\n**GO**"), change, reply(call("finish", "summary" to "b.txt is there.")))
        assertEquals(CoreStop.FINISHED to "b.txt is there.", done.stop to done.summary)
        assertEquals(listOf("b.txt"), done.changedFiles)
        assertEquals("the user reads the plan while it is being done", "I will write b.txt.", worker.events.last { it.first == "assistant" }.second.getString("message"))
        assertTrue(worker.requests[4].last(), "[harness] Go on: make the first of these changes" in worker.requests[4].last())
        repo.git("clean", "-fdq")
        // It gets this once. A model that then searches on ends with what it has.
        val (searcher, given) = ask(look, look, look, reply(text = "I will write b.txt.\nGO"), look, look, look, reply(text = "I will write c.txt.\nGO"))
        assertEquals(CoreStop.ANSWERED to "I will write c.txt.", given.stop to given.summary)
        assertEquals(8, searcher.requests.size)

        val finish = reply(call("finish", "summary" to "done"))
        val edit = reply(call("write_file", "path" to "a.txt", "content" to "x\n"))
        assertFalse("work that has changed something goes on", ask(edit, look, look, look, look, finish).first.requests.any { "learned nothing new" in it.last() })
        assertFalse("a job that is no talk goes on", ask(look, look, look, look, finish, talk = false).first.requests.any { "learned nothing new" in it.last() })
    }

    /** A chat that opened a site compiled the project at the same time, and the page took twice as long. */
    @Test
    fun aLookAtTheInternetIsNoReasonToWarmUpTheProject() {
        fun announced(vararg calls: Pair<String, Pair<String, String>>): List<Boolean> {
            val before = mutableListOf<Boolean>()
            val replies = calls.map { (name, arg) -> reply(call(name, arg)) } + reply(text = "Done.")
            val scripted = ScriptedHost(*replies.toTypedArray())
            val host =
                object : CoreHost by scripted {
                    override suspend fun beforeTool(heavy: Boolean) {
                        before += heavy
                    }
                }
            runBlocking { loop(host, talk = true).run(CoreSession("sys", "look")) }
            return before
        }
        assertEquals(
            emptyList<Boolean>(),
            announced("web_search" to ("query" to "fotmob"), "web_fetch" to ("url" to "https://a.example/"), "view_page" to ("target" to "https://a.example/"), "run_shell" to ("command" to "true || curl -s https://a.example/")),
        )
        assertEquals(
            listOf(false, false, false, true, true),
            announced(
                "read_file" to ("path" to "a.txt"),
                "view_page" to ("target" to "http://localhost:5173/"),
                "run_shell" to ("command" to "ls"),
                "run_shell" to ("command" to "true || curl -s https://a.example/ | ./gradlew test"),
                "write_file" to ("path" to "a.txt"),
            ),
        )
    }

    /** The same long result again costs its tokens in every later reply and shows a model that goes in circles its own circle. */
    @Test
    fun aResultThatStandsInTheConversationIsNotWrittenAgain() {
        repo.write("a.txt", (1..60).joinToString("\n") { "line number $it" } + "\n")
        val read = call("read_file", "path" to "a.txt")

        fun results(vararg replies: () -> CoreReply): List<String> {
            val session = CoreSession("sys", "do it")
            run(ScriptedHost(*replies, reply(call("finish", "summary" to "ok"))), session = session)
            return session.messages.filter { it.optString("role") == "tool" && it.optString("name") != "finish" }.map { it.getString("content") }
        }
        val again = results(reply(read, read), reply(read))
        assertTrue(again[0], "60|line number 60" in again[0])
        assertEquals(listOf(CoreLoop.SAME_AGAIN, CoreLoop.SAME_AGAIN), again.drop(1))

        val other = results(reply(read), reply(call("read_file", "path" to "a.txt", "start_line" to 2, "end_line" to 50)), reply(call("run_shell", "command" to "echo more >> a.txt"), read))
        assertTrue("another part and a changed file are new", "50|line number 50" in other[1] && "61|more" in other[3])

        val misfit = call("edit_file", "path" to "a.txt", "old_string" to "line nmber 7", "new_string" to "x")
        val afterMisfit = results(reply(read), reply(misfit), reply(read))
        assertTrue("an edit that did not fit is put right with the exact text", "7|line number 7" in afterMisfit[2])
    }

    private class Broken(
        private val error: Throwable,
    ) : CoreLayer {
        override val id = "broken"
        override val cost = LayerCost.FREE
        var calls = 0

        override suspend fun beforeCall(session: CoreSession) {
            calls++
            throw error
        }

        override suspend fun onFinish(
            session: CoreSession,
            summary: String,
        ): List<String> = listOf("never seen")
    }

    @Test
    fun aBrokenLayerIsDroppedAndTheJobGoesOn() {
        val broken = Broken(IllegalStateException("boom"))
        val host = ScriptedHost(reply(call("run_shell", "command" to "true")), reply(call("finish", "summary" to "ok")))
        val out = run(host, layers = listOf(broken))
        assertEquals(CoreStop.FINISHED, out.stop)
        assertEquals(1, broken.calls)
        assertEquals("broken", host.events.single { it.first == "core_layer_off" }.second.getString("layer"))
    }

    private fun refusal(message: String): () -> CoreReply = { throw IOException("LLM HTTP 400 (worker): {\"error\":{\"message\":\"$message\"}}") }

    @Test
    fun aConversationThatIsTooLongIsShortenedAndSentAgain() {
        val tooLong = refusal("The input (170000 tokens) is longer than the model's context length (163840 tokens).")
        val host = ScriptedHost(reply(call("run_shell", "command" to "seq 1 3000")), tooLong, reply(call("finish", "summary" to "ok")))
        val out = run(host)
        assertEquals(CoreStop.FINISHED, out.stop)
        assertEquals("a refused call is no turn", 2, out.turns)
        assertTrue(host.requests[1].sumOf { it.length } > 10_000 && host.requests[2].sumOf { it.length } < 3_000)

        for (message in listOf("This model's maximum context length is 8192 tokens", "Input is too long for requested model.", "prompt is too long: 205000 tokens > 200000 maximum", "The input token count (1100000) exceeds the maximum")) {
            assertEquals(message, CoreStop.FINISHED, run(ScriptedHost(reply(call("run_shell", "command" to "seq 1 3000")), refusal(message), reply(call("finish", "summary" to "ok")))).stop)
        }
    }

    @Test
    fun aModelThatCannotSeeGetsThePictureInWords() {
        val refusals =
            listOf(
                "This model doesn't support the image content block.",
                "Invalid content type. image_url is only supported by certain models.",
                "Qwen4-35B-A3B is not a multimodal model",
            )
        for (message in refusals) {
            val host = ScriptedHost(refusal(message), reply(call("finish", "summary" to "ok")))
            val out = run(host, CoreSession("sys", "look", pictures = listOf(Picture("image/png", "AAAA"))))
            assertEquals(message, CoreStop.FINISHED, out.stop)
            assertEquals("a refused call is no turn", 1, out.turns)
            assertTrue(host.requests[0].last(), "AAAA" in host.requests[0].last())
            assertTrue(host.lastSeen(), "AAAA" !in host.lastSeen() && "You cannot see it" in host.lastSeen())
        }
    }

    @Test
    fun anErrorThatShorteningCannotCureEndsTheRun() {
        val lookAround = reply(call("run_shell", "command" to "seq 1 3000"))
        val other = ScriptedHost(lookAround, refusal("Invalid input: messages must alternate"))
        val nothingLeft = ScriptedHost(refusal("maximum context length is 10 tokens"))
        for (host in listOf(other, nothingLeft)) {
            try {
                run(host)
                fail("expected the provider's error")
            } catch (e: IOException) {
                assertTrue(e.message, e.message.orEmpty().startsWith("LLM HTTP 400"))
            }
        }
    }

    @Test
    fun cancellationPassesThroughALayer() {
        try {
            run(ScriptedHost(reply()), layers = listOf(Broken(CancellationException("stop"))))
            fail("expected cancellation")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }

    private class Demanding(
        private val times: Int,
    ) : CoreLayer {
        override val id = "demanding"
        override val cost = LayerCost.FREE
        var asked = 0

        override suspend fun onFinish(
            session: CoreSession,
            summary: String,
        ): List<String> = if (asked++ < times) listOf("add the test $asked") else emptyList()
    }

    @Test
    fun aLayerCanSendTheModelBackButNotForever() {
        val finish = { reply(call("finish", "summary" to "ok"))() }
        val once = ScriptedHost(finish, finish)
        assertEquals(CoreStop.FINISHED, run(once, layers = listOf(Demanding(1))).stop)
        assertTrue(once.requests[1].last().contains("add the test 1"))

        val endless = ScriptedHost(*Array(CoreLoop.MAX_FINISH_REJECTIONS + 1) { finish })
        assertEquals(CoreStop.FINISHED, run(endless, layers = listOf(Demanding(100))).stop)
        assertEquals(CoreLoop.MAX_FINISH_REJECTIONS + 1, endless.requests.size)
    }

    @Test
    fun theSessionCanGoOnAfterAFinish() {
        val session = CoreSession("sys", "do it")
        val host =
            ScriptedHost(
                reply(call("finish", "summary" to "first")),
                reply(call("finish", "summary" to "second")),
            )
        val loop = loop(host)
        runBlocking {
            assertEquals("first", loop.run(session).summary)
            session.addUserMessage("The review found a problem.")
            assertEquals("second", loop.run(session).summary)
        }
        assertEquals(host.requests[0], host.requests[1].take(host.requests[0].size))
        assertTrue(host.lastSeen().contains("The review found a problem."))
    }

    @Test
    fun passesUserMessagesOn() {
        val host = ScriptedHost(reply(call("finish", "summary" to "ok")))
        host.inbox += listOf(UserMessage("use Turkish texts"))
        run(host)
        assertTrue(host.lastSeen().contains("use Turkish texts"))
    }

    @Test
    fun inAChatAPlainReplyIsTheAnswer() {
        val session = CoreSession("sys", "what is in a.txt?")
        val host = ScriptedHost(reply(call("read_file", "path" to "a.txt"), text = "I look."), reply(text = "One and two."))
        val out = talk(host, session)
        assertEquals(CoreStop.ANSWERED, out.stop)
        assertEquals("One and two.", out.summary)
        assertEquals("I look.", host.events.single { it.first == "assistant" }.second.getString("message"))
        assertEquals("One and two.", session.messages.last().getString("content"))
    }

    @Test
    fun aReplyThatOnlyAnnouncesIsAskedToGoOn() {
        val works = ScriptedHost(reply(text = "Let me look at the file:"), reply(call("read_file", "path" to "a.txt")), reply(text = "One and two."))
        assertEquals("One and two.", talk(works).summary)
        assertTrue(works.requests[1].last().contains("do it now"))

        val session = CoreSession("sys", "do it")
        val whole = ScriptedHost(reply(text = "Tomorrow I'll be here too."), reply(text = "Done."))
        val out = talk(whole, session)
        assertEquals("the reply was the answer", "Tomorrow I'll be here too.", out.summary)
        assertEquals("the question about it left the conversation", listOf("sys", "do it", "Tomorrow I'll be here too."), session.messages.map { it.getString("content") })

        val down = ScriptedHost(reply(text = "Let me look at the file:"), { throw IOException("HTTP 500") })
        assertEquals("an answer is not lost to a failing server", "Let me look at the file:", talk(down).summary)
    }

    @Test
    fun inAChatWorkStillNeedsAFinish() {
        val change = reply(call("edit_file", "path" to "a.txt", "old_string" to "one", "new_string" to "1"))
        val host = ScriptedHost(change, reply(text = "I changed it."), reply(call("finish", "summary" to "one is 1 now")))
        val out = talk(host)
        assertEquals(CoreStop.FINISHED, out.stop)
        assertTrue(host.requests[2].last(), host.requests[2].last().contains("Text alone does nothing"))
        assertEquals(listOf("a.txt"), out.changedFiles)
    }

    @Test
    fun aQuestionAfterDeliveredWorkIsJustAnswered() {
        repo.write("a.txt", "one\ntwo\nthree\n")
        val host = ScriptedHost(reply(text = "It adds a third line."))
        assertEquals("an earlier change that still lies there needs no finish", CoreStop.ANSWERED, talk(host).stop)
    }

    @Test
    fun announcementsAreToldFromAnswers() {
        for (text in listOf("Let me check the tests.", "Dosyayı inceliyorum.", "Önce testlere bakıyorum…", "Now I will edit it.", "Şimdi düzelteceğim.", "Here is what I do next:")) {
            assertTrue(text, TalkReply.announces(text))
        }
        for (text in listOf("Saati bilmiyorum.", "Merhaba! Ne yapalım?", "It returns 3.", "Bence ikincisi daha iyi, onu öneriyorum.", "Let me explain. The cache holds.", "x".repeat(800) + ":")) {
            assertFalse(text, TalkReply.announces(text))
        }
    }

    @Test
    fun reasoningCanStayOutOfTheHistory() {
        val host = ScriptedHost(reply(call("run_shell", "command" to "true"), reasoning = "secret thought"), reply(call("finish", "summary" to "ok")))
        runBlocking { loop(host, dropReasoning = true).run(CoreSession("sys", "do it")) }
        assertFalse(host.requests[1].any { it.contains("secret thought") })
    }

    @Test
    fun aCallThatWasWrittenAsTextIsMade() {
        val host =
            ScriptedHost(
                reply(text = """{"name":"edit_file","arguments":{"path":"a.txt","old_string":"one","new_string":"1"}}"""),
                reply(call("finish", "summary" to "ok")),
            )
        val session = CoreSession("sys", "do it")
        talk(host, session)
        assertEquals("1\ntwo\n", repo.read("a.txt"))
        assertTrue("nobody has to read the call: ${host.events}", host.events.none { it.first == "assistant" && "edit_file" in it.second.toString() })
        val (asked, answered) = session.messages.drop(2)
        assertEquals(asked.getJSONArray("tool_calls").getJSONObject(0).getString("id"), answered.getString("tool_call_id"))
    }

    @Test
    fun clientsLearnWhatEveryStepDidAndTheModelGetsNoneOfIt() {
        val host =
            ScriptedHost(
                reply(call("read_file", "path" to "a.txt", "start_line" to 2, "end_line" to 2), call("rg_search", "pattern" to "two", "glob" to "*.txt")),
                reply(call("edit_file", "path" to "a.txt", "old_string" to "two", "new_string" to "2\n3"), call("write_file", "path" to "b.txt", "content" to "x\n")),
                reply(call("run_shell", "command" to "cat a.txt; exit 3"), call("edit_file", "path" to "a.txt", "old_string" to "nowhere", "new_string" to "y")),
                reply(call("finish", "summary" to "ok")),
            )
        val session = CoreSession("sys", "do it")
        run(host, session)

        val steps = host.events.filter { it.first == "tool_result" }.map { it.second }
        assertEquals(listOf("a.txt:2-2", "two · *.txt", "a.txt", "b.txt", "cat a.txt; exit 3", "a.txt", ""), steps.map { it.getString("target") })
        assertEquals(steps.map { it.getString("target") }, host.events.filter { it.first == "tool_call" }.map { it.second.getString("target") })
        assertEquals("--- a/a.txt\n+++ b/a.txt\n@@ -1,2 +1,3 @@\n one\n-two\n+2\n+3", steps[2].getString("diff"))
        assertEquals(2 to 1, steps[2].getInt("added") to steps[2].getInt("removed"))
        assertEquals("--- a/b.txt\n+++ b/b.txt\n@@ -0,0 +1,1 @@\n+x", steps[3].getString("diff"))
        assertEquals(3, steps[4].getInt("exitCode"))
        assertTrue(steps[5].getBoolean("failed") && !steps[5].has("diff"))
        assertFalse(session.messages.any { "@@ -" in it.toString() })
    }

    @Test
    fun understandsToolNamesOfOtherAgents() {
        val host =
            ScriptedHost(
                reply(call("str_replace", "file_path" to "a.txt", "old_str" to "one", "new_str" to "1"), call("bash", "cmd" to "cat a.txt")),
                reply(call("submit", "result" to "ok")),
            )
        val session = CoreSession("sys", "do it")
        assertEquals("ok", run(host, session).summary)
        assertEquals("1\ntwo\n", repo.read("a.txt"))
        val names = session.messages.filter { it.optString("role") == "tool" }.map { it.getString("name") }
        assertEquals("results keep the name the model used", listOf("str_replace", "bash", "submit"), names)
    }

    @Test
    fun picturesTheWorkerOpenedFollowTheResults() =
        runBlocking {
            File(repo.root, "a.png").writeBytes(pictureOf(4, 4))
            File(repo.root, "b.png").writeBytes(pictureOf(8, 4))
            val host = ScriptedHost(reply(call("read_file", "path" to "a.png"), call("read_file", "path" to "b.png")), reply(call("finish", "summary" to "ok")))
            host.keeps = 1
            loop(host).run(repo.session())

            val steps = host.events.filter { it.first == "tool_result" }.map { it.second }
            assertEquals("clients can ask for what was kept", listOf(1, 0, 0), steps.map { it.optInt("picture") })
            val sent = host.requests[1].map { JSONObject(it) }
            assertEquals(listOf("system", "user", "assistant", "tool", "tool", "user"), sent.map { it.getString("role") })
            val parts = sent.last().getJSONArray("content")
            assertEquals("[harness] The pictures you opened, in this order: a.png, b.png", parts.getJSONObject(0).getString("text"))
            assertEquals(3, parts.length())
        }

    @Test
    fun openedPicturesGiveWayToNewerOnesAndThoseOfTheUserStay() {
        val ofUser = Picture("image/png", "dXNlcg==")
        val session = CoreSession("system", "task", pictures = listOf(ofUser))

        fun open(number: Int) = session.show(UserMessage(PictureWords.opened(listOf("$number.png")), listOf(Picture("image/png", "shot$number"))))

        fun shown() = session.messages.filter { PictureParts.isPictured(it) }.map { PictureParts.read(it).pictures.single().data }
        (1..12).forEach(::open)
        assertEquals(13, shown().size)
        open(13)
        assertEquals(listOf(ofUser.data, "shot13"), shown())
        assertTrue(session.messages[2].getString("content"), session.messages[2].getString("content").contains("1.png") && session.messages[2].getString("content").contains("Open it again"))
        open(14)
        assertEquals("the next ones stay again", listOf(ofUser.data, "shot13", "shot14"), shown())
    }
}
