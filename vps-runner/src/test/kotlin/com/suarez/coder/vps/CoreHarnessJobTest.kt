package com.suarez.coder.vps

import com.suarez.coder.vps.routing.ModelRateBudgetScheduler
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Whole jobs on the core harness: a real git repository stands in for GitHub, a small script for Gradle, and a scripted
 * server for the models. Only the model's replies are made up; worktree, tools, checks, commit and push are real.
 */
class CoreHarnessJobTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var origin: File
    private lateinit var workspaces: File

    /** One entry per model call: the reply, made when the call arrives. */
    private val replies = ConcurrentLinkedQueue<() -> JSONObject>()

    /** Answers by what a request says, for jobs whose calls come in no fixed order. */
    private var answer: (JSONObject) -> JSONObject? = { null }
    private val requests = CopyOnWriteArrayList<JSONObject>()

    @Before
    fun setUp() {
        workspaces = tmp.newFolder("worktrees").canonicalFile
        origin = seedOrigin(tmp.newFolder("origin").canonicalFile)
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = JSONObject(request.body.readUtf8())
                    requests += body
                    val reply = answer(body) ?: replies.poll()?.invoke()
                    return if (reply == null) {
                        MockResponse().setResponseCode(400).setBody("""{"error":{"message":"no reply left"}}""")
                    } else if (reply.has(STATUS)) {
                        MockResponse().setResponseCode(reply.getInt(STATUS)).setBody("""{"error":{"message":"try later"}}""")
                    } else if (reply.has(STREAM)) {
                        MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(reply.getString(STREAM))
                    } else {
                        MockResponse().setResponseCode(200).setBody(reply.toString())
                    }
                }
            }
        llm.start()
        github = MockWebServer()
        github.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.method == "POST" && request.path.orEmpty().endsWith("/pulls")) {
                        MockResponse().setResponseCode(201).setBody("""{"number":9,"html_url":"https://github.com/Suarez1907/Tessera/pull/9","draft":true}""")
                    } else {
                        MockResponse().setResponseCode(200).setBody("[]")
                    }
            }
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
    }

    // ---- the repository ----------------------------------------------------------------------------------------------

    /** The build passes when Hello.kt says "hello world" and, if its test is asked for, Bye.kt says "goodbye". Every call is noted next to the worktree. */
    private val buildScript =
        """
        #!/bin/bash
        echo "${'$'}@" >> ../gradle.log
        ok=1
        check() {
          grep -q "${'$'}2" "src/main/kotlin/demo/${'$'}1.kt" && return
          ok=0
          echo "${'$'}1Test > greets() FAILED"
          echo "    org.junit.ComparisonFailure: expected:<${'$'}2> but was something else"
        }
        case "${'$'}*" in *ByeTest*) check Bye goodbye ;; esac
        case "${'$'}*" in *HelloTest*) check Hello 'hello world' ;; *ByeTest*) ;; *) check Hello 'hello world' ;; esac
        if [ ${'$'}ok = 1 ]; then echo "BUILD SUCCESSFUL in 1s"; exit 0; fi
        echo "BUILD FAILED in 1s"
        exit 1
        """.trimIndent() + "\n"

    private fun seedOrigin(dir: File): File {
        val seed = File(dir, "seed").apply { mkdirs() }

        fun write(
            path: String,
            text: String,
        ) = File(seed, path).apply { parentFile.mkdirs() }.writeText(text)
        write(".gitignore", "/build/\n.tessera/\n")
        write("settings.gradle.kts", "rootProject.name = \"demo\"\n")
        write("build.gradle.kts", "plugins { kotlin(\"jvm\") }\n")
        write("gradlew", buildScript)
        write("src/main/kotlin/demo/Hello.kt", "package demo\n\nfun hello() = \"hello\"\n")
        write("src/main/kotlin/demo/Bye.kt", "package demo\n\nfun bye() = \"bye\"\n")
        write("src/test/kotlin/demo/HelloTest.kt", "package demo\n\nclass HelloTest {\n    @Test\n    fun greets() = check(hello() == \"hello world\")\n}\n")
        write("src/test/kotlin/demo/ByeTest.kt", "package demo\n\nclass ByeTest {\n    @Test\n    fun greets() = check(bye() == \"goodbye\")\n}\n")
        git(seed, "init", "-q", "-b", "main")
        git(seed, "add", "-A")
        git(seed, "update-index", "--chmod=+x", "gradlew")
        git(seed, "-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "seed")
        val bare = File(dir, "Tessera.git")
        git(dir, "clone", "-q", "--bare", seed.path, bare.path)
        return bare
    }

    private fun git(
        dir: File,
        vararg args: String,
    ): String {
        val p = ProcessBuilder(listOf("git") + args).directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "git ${args.joinToString(" ")}: $out" }
        return out
    }

    /** Runs commands for real, with the local repository in the place of github.com. */
    private val localGitHub =
        VpsLocalTools.CommandRunner { args, workdir ->
            VpsLocalTools.DefaultCommandRunner.run(args.map { if (it == "https://github.com/Suarez1907/Tessera.git") origin.path else it }, workdir)
        }

    // ---- the models --------------------------------------------------------------------------------------------------

    private var callId = 0

    private fun call(
        name: String,
        vararg args: Pair<String, Any>,
    ): JSONObject =
        JSONObject().put("id", "call_${callId++}").put("type", "function").put(
            "function",
            JSONObject().put("name", name).put("arguments", JSONObject().apply { args.forEach { put(it.first, it.second) } }.toString()),
        )

    private fun response(
        vararg calls: JSONObject,
        text: String = "",
        reasoning: String? = null,
    ): JSONObject {
        val message = JSONObject().put("role", "assistant").put("content", text)
        reasoning?.let { message.put("reasoning", it) }
        if (calls.isNotEmpty()) message.put("tool_calls", JSONArray(calls.toList()))
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", message).put("finish_reason", if (calls.isEmpty()) "stop" else "tool_calls")))
            .put(
                "usage",
                JSONObject().put("prompt_tokens", 1_000).put("completion_tokens", 50).put("prompt_tokens_details", JSONObject().put("cached_tokens", 900)),
            )
    }

    private fun reply(
        vararg calls: JSONObject,
        text: String = "",
        reasoning: String? = null,
        before: () -> Unit = {},
    ) {
        replies += {
            before()
            response(*calls, text = text, reasoning = reasoning)
        }
    }

    private fun edit(
        old: String,
        new: String,
        file: String = "Hello",
    ) = call("edit_file", "path" to "src/main/kotlin/demo/$file.kt", "old_string" to old, "new_string" to new)

    private fun binding(
        role: String,
        model: String,
    ) = VpsModelBinding(role = role, provider = "test", model = model, baseUrl = llm.url("/v1").toString().trimEnd('/'), apiKey = "sk-test-key-123456")

    private fun spec(
        vararg bindings: VpsModelBinding,
        evalOnly: Boolean = false,
        readOnly: Boolean = false,
        swarm: Boolean = false,
        prompt: String = "hello() must return \"hello world\".",
        flags: Map<String, Boolean> = emptyMap(),
    ) = VpsJobSpec(
        repo = "Suarez1907/Tessera",
        baseBranch = "main",
        newBranch = "feat/core-job",
        prompt = prompt,
        enableCriticReview = false,
        autoRebase = false,
        waitForCi = false,
        bindings = bindings.toList().ifEmpty { listOf(binding("worker", "deepseek-v4.1-flash")) },
        githubToken = "ghp_" + "JobFakeToken1234567890",
        apiKey = "sk-fallback-123456",
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        model = "deepseek-v4.1-flash",
        readOnly = readOnly,
        evalOnly = evalOnly,
        parallelSwarmEnabled = swarm,
        evalVerifyCommand = if (evalOnly) "./gradlew test" else "",
        harness = "core",
        harnessFlags = flags,
    )

    /** Time that passes at once, for jobs that wait for a provider. */
    private class SkippedTime {
        var now = 1_000_000L
            private set

        fun skip(ms: Long) {
            now += ms
        }
    }

    private fun VpsJobRegistry.Job.outagePauses(): List<Long> =
        payloads("llm_retry").filter { it.optString("reason") == "provider_outage" }.map { it.getLong("delayMs") }

    private fun run(
        spec: VpsJobSpec,
        clock: SkippedTime? = null,
        during: (VpsJobRegistry.Job) -> Unit = {},
    ): VpsJobRegistry.Job {
        val wait: suspend (Long) -> Unit = { if (clock == null) delay(it) else clock.skip(it) }
        val runner =
            VpsWheelJobRunner(
                workspacesRoot = workspaces,
                githubApiBase = github.url("/").toString().trimEnd('/'),
                toolsFactory = { _, dir ->
                    VpsLocalTools(root = dir, commandRunner = localGitHub, githubApiBase = github.url("/").toString().trimEnd('/'), envProvider = { null })
                },
                envProvider = { null },
                retrySleeper = wait,
                pacingSleeper = wait,
                rateBudgetScheduler = ModelRateBudgetScheduler(clockMs = { clock?.now ?: System.currentTimeMillis() }, envProvider = { null }),
            )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-core")
        during(job)
        runCatching { runBlocking { runner.run(VpsJobContext(job, registry)) } }
        return job
    }

    private fun VpsJobRegistry.Job.payloads(type: String): List<JSONObject> = events.filter { it.type == type }.map { JSONObject(it.data) }

    private fun VpsJobRegistry.Job.trace(): String = events.joinToString("\n") { "${it.type} ${it.data.take(300)}" }

    private fun messages(request: JSONObject): List<String> = request.getJSONArray("messages").let { m -> (0 until m.length()).map { m.getJSONObject(it).toString() } }

    private fun pushed(path: String): String? = runCatching { git(origin, "show", "feat/core-job:$path") }.getOrNull()

    // ---- the jobs ----------------------------------------------------------------------------------------------------

    @Test
    fun aReplayJobIsWorkedOnAndScoredAndNothingLeavesTheMachine() {
        reply(
            call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"),
            call("run_shell", "command" to "./gradlew test 2>&1 | tail -5"),
            reasoning = "The greeting must live in Hello.kt.",
        )
        reply(edit("\"hello\"", "\"hello world\""), call("run_shell", "command" to "./gradlew test 2>&1 | tail -5"))
        reply(call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true).copy(evalVerifyCommand = "echo \"proxy=[\$https_proxy]\"; ./gradlew test"))

        assertEquals(job.trace(), "completed", job.status)
        val done = JSONObject(job.events.last().data)
        assertEquals("core", done.getString("harness"))
        assertEquals("completed", done.getString("stopReason"))
        assertEquals("hello() now greets the world.", done.getString("summary"))
        assertEquals("[\"src/main/kotlin/demo/Hello.kt\"]", done.getJSONArray("changedFiles").toString())
        val score = job.payloads("eval_result").single()
        assertTrue(score.getBoolean("passed"))
        assertTrue("the agent works without the network, the verify command has it", score.getString("output").contains("proxy=[${System.getenv("https_proxy").orEmpty()}]"))
        assertEquals(0, github.requestCount)
        assertEquals("only main exists on the remote", "main", git(origin, "branch", "--format=%(refname:short)").trim())

        // The failing run was behind a pipe. The model still saw that it failed.
        assertTrue(messages(requests[1]).last().contains("exit=1"))
        // Every request of the conversation repeats the one before it word for word, so the provider's cache holds.
        assertEquals(3, requests.size)
        for (i in 1 until 3) {
            val before = messages(requests[i - 1])
            assertEquals(before, messages(requests[i]).take(before.size))
            assertEquals(requests[0].getJSONArray("tools").toString(), requests[i].getJSONArray("tools").toString())
        }
        assertEquals(16_384, requests[0].optInt("max_tokens", requests[0].optInt("max_completion_tokens")))
        // The model reads its own thoughts of the earlier turns, thinks long, and samples as its maker advises.
        assertEquals("The greeting must live in Hello.kt.", requests[2].getJSONArray("messages").getJSONObject(2).getString("reasoning_content"))
        assertEquals("high", requests[0].getString("reasoning_effort"))
        assertFalse(requests[0].has("temperature"))

        assertEquals("the job statistics count the core's tools too", 5, job.payloads("benchmark_summary").single().getInt("totalSteps"))
        assertTrue(job.payloads("job_summary").single().toString().contains("\"tool\":\"edit_file\""))
    }

    @Test
    fun aProviderThatIsDownForMinutesDoesNotCostTheWork() {
        reply(edit("\"hello\"", "\"hello world\""))
        repeat(9) { replies += { JSONObject().put(STATUS, 503) } }
        reply(call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true), SkippedTime())

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf(15_000L, 30_000L), job.outagePauses())
        assertEquals("the call is repeated as it was", 1, requests.drop(1).map { messages(it) }.distinct().size)
    }

    @Test
    fun aProviderThatStaysDownEndsTheJob() {
        repeat(100) { replies += { JSONObject().put(STATUS, 503) } }

        val job = run(spec(evalOnly = true), SkippedTime())

        assertEquals("error", job.status)
        assertTrue(job.trace(), JSONObject(job.events.last().data).getString("message").contains("LLM HTTP 503"))
        assertEquals("a quarter of an hour is enough", 945_000L, job.outagePauses().sum())
    }

    @Test
    fun aThoughtThatWasCutIsFollowedByAnActWithLittleThinking() {
        val thought = "data: " + JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0).put("delta", JSONObject().put("reasoning_content", "so ".repeat(7_000))))) + "\n\n"
        replies += { JSONObject().put(STREAM, thought + "data: [DONE]\n\n") }
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf("high", "low", "high"), requests.map { it.getString("reasoning_effort") })
        assertTrue("the thought is not lost", requests[1].getJSONArray("messages").toString().contains("so so so"))
    }

    @Test
    fun aStreamThatBreaksOffIsAskedForAgain() {
        reply(edit("\"hello\"", "\"hello world\""))
        replies += { JSONObject().put(STREAM, "data: [DONE]\n\n") }
        replies += { JSONObject().put(STREAM, "data: {\"error\":{\"message\":\"server overloaded\",\"type\":\"server_error\"}}\n\n") }
        reply(call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true), SkippedTime())

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("the model hears nothing of it", 1, requests.drop(1).map { messages(it) }.distinct().size)
    }

    @Test
    fun aCallWithBrokenArgumentsGoesBackAsJsonEveryServerTakes() {
        fun raw(arguments: Any) =
            reply(JSONObject().put("id", "c${replies.size}").put("type", "function").put("function", JSONObject().put("name", "run_shell").put("arguments", arguments)))
        raw("")
        raw("{'command': 'echo one',}")
        raw("{\"command\": \"echo tw")
        raw(JSONObject().put("command", "echo three"))
        reply(edit("\"hello\"", "\"hello world\""), call("finish", "summary" to "done"))

        val job = run(spec(evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        val sent = messages(requests.last()).map { JSONObject(it) }
        val arguments = sent.mapNotNull { it.optJSONArray("tool_calls") }.map { it.getJSONObject(0).getJSONObject("function").get("arguments") }
        assertEquals(listOf<Any>("{}", """{"command":"echo one"}""", "{}", """{"command":"echo three"}"""), arguments)
        val results = sent.filter { it.optString("role") == "tool" }.map { it.getString("content") }
        assertTrue(results[1], results[1].contains("one"))
        assertTrue(results[2], results[2].startsWith("ERROR: the arguments of this call were cut off"))
        assertTrue(results[3], results[3].contains("three"))
    }

    @Test
    fun aModelThatOnlyThinksIsCalledBackToWorkWithItsThoughts() {
        val chunk = JSONObject("""{"choices":[{"index":0,"delta":{"reasoning_content":"${"think ".repeat(100)}"}}]}""")
        val end = """{"choices":[{"index":0,"delta":{},"finish_reason":"length"}]}"""
        val endless = JSONObject().put(STREAM, "data: $chunk\n\n".repeat(100) + "data: $end\n\n")
        repeat(3) { replies += { endless } }
        reply(edit("\"hello\"", "\"hello world\""), call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        val conversation = requests[3].getJSONArray("messages")
        val roles = (0 until conversation.length()).map { conversation.getJSONObject(it).getString("role") }
        assertEquals(listOf("system", "user", "assistant", "user", "assistant", "user", "assistant", "user"), roles)
        val lengths = listOf(2, 4, 6).map { conversation.getJSONObject(it).getString("reasoning_content").length }
        assertEquals("twice it is called back early, the third time it may think to its end", listOf(20_400, 20_400, 60_000), lengths)
        assertTrue(conversation.getJSONObject(3).getString("content").contains("Your thoughts so far are kept"))
        assertEquals(5_100, job.payloads("cache").first().getInt("outputTokens"))
    }

    @Test
    fun anOrdinaryJobEndsInADraftPrAndAWrongFinishIsSentBackFirst() {
        reply(edit("\"hello\"", "\"hello moon\""), call("finish", "summary" to "done"))
        reply(edit("\"hello moon\"", "\"hello world\""), call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec())

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(2, requests.size)
        assertTrue(messages(requests[1]).last(), messages(requests[1]).last().contains("greets() FAILED"))
        assertTrue(pushed("src/main/kotlin/demo/Hello.kt").orEmpty().contains("hello world"))
        assertEquals("https://github.com/Suarez1907/Tessera/pull/9", JSONObject(job.events.last().data).getString("prUrl"))
        assertEquals(listOf("landing", "loop", "start", "batch", "map", "suite", "wrapup", "contract", "verify", "tests_first", "stuck", "checkpoint"), layersOf(job))
        val builds = File(workspaces, "gradle.log").readLines()
        assertTrue("the finish ran only the test that covers the change: $builds", ":test --tests *.HelloTest" in builds)
    }

    @Test
    fun aResumedJobChecksWhatItHadDoneBefore() {
        val seed = File(origin.parentFile, "seed")
        git(seed, "checkout", "-q", "-b", "feat/core-job")
        File(seed, "src/main/kotlin/demo/Hello.kt").writeText("package demo\n\nfun hello() = \"hello moon\"\n")
        git(seed, "add", "src")
        git(seed, "-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "wip(vps): checkpoint turn 3")
        git(seed, "push", "-q", origin.path, "feat/core-job")
        reply(call("finish", "summary" to "The earlier job had done it."))
        reply(edit("\"hello moon\"", "\"hello world\""), call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec().copy(resumedFromJobId = "job-old", resumeHeadSha = git(seed, "rev-parse", "HEAD").trim()))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(messages(requests[1]).last(), messages(requests[1]).last().contains("greets() FAILED"))
        assertTrue(pushed("src/main/kotlin/demo/Hello.kt").orEmpty().contains("hello world"))
        val builds = File(workspaces, "gradle.log").readLines()
        assertEquals("both finishes ran the test that covers the change: $builds", 2, builds.count { it == ":test --tests *.HelloTest" })
    }

    @Test
    fun aStuckCheapModelHandsTheWorkOverAndNotItsConversation() {
        reply(edit("\"hello\"", "\"hello moon\""), call("run_shell", "command" to "./gradlew test"))
        repeat(7) { reply() } // one more than the core puts up with
        reply(edit("\"hello moon\"", "\"hello world\""), call("finish", "summary" to "fixed by the second model"))

        val job = run(spec(binding("worker", "deepseek-v4.1-flash"), binding("escalation", "gpt-5.5"), evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.payloads("eval_result").single().getBoolean("passed"))
        assertEquals("deepseek-v4.1-flash", requests.first().getString("model"))
        val last = requests.last()
        assertEquals(job.trace(), "gpt-5.5", last.getString("model"))
        val seen = messages(last)
        assertEquals("system message and task, nothing of the first conversation", 2, seen.size)
        assertTrue(seen[1], seen[1].contains("hello() must return") && seen[1].contains("src/main/kotlin/demo/Hello.kt") && seen[1].contains("greets() FAILED"))
    }

    @Test
    fun aLayerThatFailsDoesNotStopTheJob() {
        reply(edit("\"hello\"", "\"hello world\""), call("finish", "summary" to "done"))
        // The review gets an error from the server: no reply is left for it.

        val job = run(spec(evalOnly = true, flags = mapOf("TESSERA_CORE_REVIEW" to true)))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.payloads("eval_result").single().getBoolean("passed"))
        assertEquals("review", job.payloads("core_layer_off").single().getString("layer"))
    }

    @Test
    fun swarmBranchesWorkOnTheirOwnFilesAndTheMainConversationFinishes() {
        val part = { id: String, file: String ->
            """{"id":"$id","title":"$file","ownedPaths":["src/main/kotlin/demo/$file.kt"],"moduleScope":"src","instructions":"Change $file.kt","verifyCommand":"","dependsOn":[]}"""
        }
        val split = """{"sharedInterfaceContract":"none","subtasks":[${part("a", "Hello")},${part("b", "Bye")}],"integrationVerifyCommand":""}"""
        answer = { request ->
            val messages = messages(request)
            val task = messages[1]
            when {
                "PARALEL SWARM DAG" in messages[0] -> response(text = split)
                "[PARALEL SWARM ALT GÖREVİ a]" in task && messages.size == 2 -> response(edit("\"hello\"", "\"hello world\""), edit("\"bye\"", "\"mine now\"", "Bye"))
                "[PARALEL SWARM ALT GÖREVİ b]" in task && messages.size == 2 -> response(edit("\"bye\"", "\"goodbye\"", "Bye"))
                else -> response(call("finish", "summary" to "done"))
            }
        }

        val job = run(spec(swarm = true, prompt = "hello() must return \"hello world\" and bye() must return \"goodbye\"."))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.trace(), pushed("src/main/kotlin/demo/Hello.kt").orEmpty().contains("\"hello world\""))
        assertTrue(job.trace(), pushed("src/main/kotlin/demo/Bye.kt").orEmpty().contains("\"goodbye\""))
        val refused = job.payloads("tool_result").map { it.getString("preview") }.single { it.startsWith("BLOCKED") }
        assertTrue(refused, "Bye.kt belongs to another branch" in refused)
        val main = requests.map { messages(it) }.first { "[SWARM v2" in it[1] }
        assertTrue(main[1], "hello() must return" in main[1])
        val builds = File(workspaces, "gradle.log").readLines()
        assertTrue("the last conversation checked the work of both branches: $builds", ":test --tests *.ByeTest --tests *.HelloTest" in builds)
    }

    @Test
    fun aQuestionIsAnsweredWithoutTouchingTheRepository() {
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"))
        reply(call("finish", "summary" to "It returns \"hello\", see src/main/kotlin/demo/Hello.kt:3."))

        val job = run(spec(readOnly = true, prompt = "What does hello() return?"))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.trace(), JSONObject(job.events.last().data).toString().contains("Hello.kt:3"))
        val tools = requests[0].getJSONArray("tools").let { t -> (0 until t.length()).map { t.getJSONObject(it).getJSONObject("function").getString("name") } }
        assertFalse(tools.toString(), "edit_file" in tools || "write_file" in tools)
        assertFalse("nothing was built", File(workspaces, "gradle.log").exists())
        assertEquals("main", git(origin, "branch", "--format=%(refname:short)").trim())
    }

    @Test
    fun aMessageSentDuringTheJobReachesTheModel() {
        lateinit var running: VpsJobRegistry.Job
        reply(edit("\"hello\"", "\"hello world\""), before = { running.inbox.add("Please also keep the function public.") })
        reply(call("finish", "summary" to "done"))

        val job = run(spec(evalOnly = true)) { running = it }

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(messages(requests[1]).any { it.contains("Please also keep the function public.") })
    }

    private fun layersOf(job: VpsJobRegistry.Job): List<String> =
        job.payloads("harness_mode").first().getJSONArray("layers").let { l -> (0 until l.length()).map { l.getString(it) } }

    private companion object {
        /** A scripted reply with this key is sent as an event stream, exactly as it stands. */
        const val STREAM = "stream"
        const val STATUS = "_status"
    }
}
