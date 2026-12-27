package com.suarez.coder.vps

import com.suarez.coder.vps.abilities.Abilities
import com.suarez.coder.vps.colab.Colab
import com.suarez.coder.vps.film.FilmStudio
import com.suarez.coder.vps.routing.ModelRateBudgetScheduler
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * For tests of whole jobs on the core harness: a real git repository stands in for GitHub, a small script for Gradle, and
 * a scripted server for the models. Only the model's replies are made up; worktree, tools, checks, commit and push are real.
 */
abstract class CoreJobTestBase {
    @get:Rule
    val tmp = TemporaryFolder()

    protected lateinit var llm: MockWebServer
    protected lateinit var github: MockWebServer
    protected lateinit var origin: File
    protected lateinit var workspaces: File

    /** The pull request on the made-up GitHub; null until a job opens one. */
    protected var pullRequest: JSONObject? = null

    protected var canClosePullRequests = true

    /** What GitHub CI shows for a commit. Made up when it is asked for; with no runs the job goes on waiting. */
    protected var checkRuns: () -> JSONArray = { JSONArray() }

    /** What GitHub's jobs printed, by the id of their check run. */
    protected val jobLogs = HashMap<Int, String>()

    /** One entry per model call: the reply, made when the call arrives. */
    protected val replies = ConcurrentLinkedQueue<() -> JSONObject>()

    /** Answers by what a request says, for jobs whose calls come in no fixed order. */
    protected var answer: (JSONObject) -> JSONObject? = { null }
    protected val requests = CopyOnWriteArrayList<JSONObject>()

    /** What the model makes of a request in another language than that of the code, asked beside the scripted calls. */
    @Volatile protected var words = "-"
    protected val wordQuestions = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        workspaces = tmp.newFolder("worktrees").canonicalFile
        origin = seedOrigin(tmp.newFolder("origin").canonicalFile)
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = JSONObject(request.body.readUtf8())
                    if ("You translate messages so that a search" in body.optJSONArray("messages")?.optJSONObject(0)?.optString("content").orEmpty()) {
                        wordQuestions += body.getJSONArray("messages").getJSONObject(1).getString("content")
                        return MockResponse().setResponseCode(200).setBody(response(text = words).toString())
                    }
                    requests += body
                    val reply = answer(body) ?: replies.poll()?.invoke()
                    return if (reply == null) {
                        MockResponse().setResponseCode(400).setBody("""{"error":{"message":"no reply left"}}""")
                    } else if (reply.has(STATUS)) {
                        MockResponse().setResponseCode(reply.getInt(STATUS)).setBody(JSONObject().put("error", JSONObject().put("message", reply.optString(ERROR, "try later"))).toString())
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
                override fun dispatch(request: RecordedRequest): MockResponse = answerAsGitHub(request)
            }
        github.start()
    }

    private fun answerAsGitHub(request: RecordedRequest): MockResponse {
        val path = request.path.orEmpty().substringAfter("/Tessera")
        val open = pullRequest?.takeIf { it.getString("state") == "open" }

        fun json(
            code: Int,
            body: Any,
        ) = MockResponse().setResponseCode(code).setBody(body.toString())
        return when {
            request.method == "POST" && path == "/pulls" -> {
                if (open != null) return json(422, """{"message":"A pull request already exists"}""")
                val asked = JSONObject(request.body.readUtf8())
                val made =
                    JSONObject()
                        .put("number", (pullRequest?.getInt("number") ?: 8) + 1)
                        .put("state", "open")
                        .put("draft", true)
                        .put("title", asked.getString("title"))
                        .put("body", asked.getString("body"))
                        .put("branch", asked.getString("head"))
                pullRequest = made.put("html_url", "https://github.com/Suarez1907/Tessera/pull/${made.getInt("number")}")
                json(201, made)
            }
            request.method == "PATCH" && path == "/pulls/${pullRequest?.getInt("number")}" -> {
                val asked = JSONObject(request.body.readUtf8())
                if (asked.optString("state") == "closed" && !canClosePullRequests) return json(403, """{"message":"Resource not accessible"}""")
                asked.keys().forEach { pullRequest!!.put(it, asked.get(it)) }
                json(200, pullRequest!!)
            }
            path == "/pulls/${pullRequest?.getInt("number")}" -> {
                val pr = pullRequest!!
                val branch = git(origin, "for-each-ref", "--format=%(objectname)", "refs/heads/${pr.getString("branch")}").trim()
                // GitHub remembers the last commit of a branch that is gone.
                if (branch.isNotEmpty()) pr.put("head", JSONObject().put("sha", branch))
                json(200, pr)
            }
            path.startsWith("/actions/jobs/") -> jobLogs[path.split('/')[3].toInt()]?.let { MockResponse().setResponseCode(200).setBody(it) } ?: json(404, "{}")
            path.startsWith("/pulls?head=") -> json(200, JSONArray(listOfNotNull(open)))
            path.startsWith("/commits/") && "/check-runs" in path -> json(200, JSONObject().put("check_runs", checkRuns()))
            else -> json(200, "[]")
        }
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
    }

    // ---- the repository ----------------------------------------------------------------------------------------------

    /** The build passes when Hello.kt says "hello world" and, if its test is asked for, Bye.kt says "goodbye". Every call is noted next to the worktree. */
    protected val buildScript =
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

    protected fun seedOrigin(dir: File): File {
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

    protected fun git(
        dir: File,
        vararg args: String,
    ): String {
        val p = ProcessBuilder(listOf("git") + args).directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "git ${args.joinToString(" ")}: $out" }
        return out
    }

    /** Runs commands for real, with the local repository in the place of github.com. */
    protected val localGitHub =
        object : VpsLocalTools.CommandRunner {
            override fun run(
                args: List<String>,
                workdir: File,
            ) = run(args, workdir, emptyMap())

            override fun run(
                args: List<String>,
                workdir: File,
                environment: Map<String, String>,
            ) = VpsLocalTools.DefaultCommandRunner.run(args.map { if (it == "https://github.com/Suarez1907/Tessera.git") origin.path else it }, workdir, environment)
        }

    private val programs by lazy { tmp.newFolder("programs") }

    /** A program that the commands of a job find before the one of this machine. `cp` writes it, so no test process runs half of it. */
    protected fun program(
        name: String,
        body: String,
    ) {
        val source = File(programs, "$name.txt").apply { writeText("#!/bin/bash\n$body\n") }
        val target = File(programs, name).path
        check(ProcessBuilder("bash", "-c", "cp '${source.path}' '$target' && chmod +x '$target'").start().waitFor() == 0)
    }

    // ---- the models --------------------------------------------------------------------------------------------------

    protected var callId = 0

    protected fun call(
        name: String,
        vararg args: Pair<String, Any>,
    ): JSONObject =
        JSONObject().put("id", "call_${callId++}").put("type", "function").put(
            "function",
            JSONObject().put("name", name).put("arguments", JSONObject().apply { args.forEach { put(it.first, it.second) } }.toString()),
        )

    protected fun response(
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

    protected fun reply(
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

    protected fun edit(
        old: String,
        new: String,
        file: String = "Hello",
    ) = call("edit_file", "path" to "src/main/kotlin/demo/$file.kt", "old_string" to old, "new_string" to new)

    protected fun binding(
        role: String,
        model: String,
    ) = VpsModelBinding(role = role, provider = "test", model = model, baseUrl = llm.url("/v1").toString().trimEnd('/'), apiKey = "sk-test-key-123456")

    protected fun spec(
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

    protected val registry = VpsJobRegistry()

    /** What the runner offers its jobs beyond their own tools. */
    protected var abilities: Abilities? = null
    protected var colab: Colab? = null
    protected var studio: FilmStudio? = null

    /** Time that passes at once, for jobs that wait for a provider. */
    protected class SkippedTime {
        var now = 1_000_000L
            private set

        fun skip(ms: Long) {
            now += ms
        }
    }

    protected fun VpsJobRegistry.Job.outagePauses(): List<Long> =
        payloads("llm_retry").filter { it.optString("reason") == "provider_outage" }.map { it.getLong("delayMs") }

    protected fun run(
        spec: VpsJobSpec,
        clock: SkippedTime? = null,
        jobId: String = "job-core",
        during: (VpsJobRegistry.Job) -> Unit = {},
    ): VpsJobRegistry.Job {
        val wait: suspend (Long) -> Unit = { if (clock == null) delay(it) else clock.skip(it) }
        val runner =
            VpsWheelJobRunner(
                workspacesRoot = workspaces,
                githubApiBase = github.url("/").toString().trimEnd('/'),
                toolsFactory = { _, dir ->
                    val path = "${programs.path}:${System.getenv("PATH")}"
                    VpsLocalTools(root = dir, commandRunner = localGitHub, githubApiBase = github.url("/").toString().trimEnd('/'), envProvider = { if (it == "PATH") path else null })
                },
                envProvider = { null },
                ciWatcher = VpsGitHubCiWatcher(githubApiBase = github.url("/").toString().trimEnd('/'), envProvider = { null }, sleeper = { delay(5) }),
                retrySleeper = wait,
                pacingSleeper = wait,
                rateBudgetScheduler = ModelRateBudgetScheduler(clockMs = { clock?.now ?: System.currentTimeMillis() }, envProvider = { null }),
                abilities = abilities,
                colab = colab,
                studio = studio,
            )
        val job = registry.create(spec, jobId)
        during(job)
        runCatching {
            runBlocking {
                job.coroutine = coroutineContext[Job]
                runner.run(VpsJobContext(job, registry))
            }
        }
        return job
    }

    protected fun VpsJobRegistry.Job.payloads(type: String): List<JSONObject> = events.filter { it.type == type }.map { JSONObject(it.data) }

    protected fun VpsJobRegistry.Job.trace(): String = events.joinToString("\n") { "${it.type} ${it.data.take(300)}" }

    protected fun messages(request: JSONObject): List<String> = request.getJSONArray("messages").let { m -> (0 until m.length()).map { m.getJSONObject(it).toString() } }

    protected fun pushed(path: String): String? = runCatching { git(origin, "show", "feat/core-job:$path") }.getOrNull()

    protected companion object {
        /** A scripted reply with this key is sent as an event stream, exactly as it stands. */
        const val STREAM = "stream"
        const val STATUS = "_status"

        /** What the server says to a [STATUS]. */
        const val ERROR = "_error"
    }
}
