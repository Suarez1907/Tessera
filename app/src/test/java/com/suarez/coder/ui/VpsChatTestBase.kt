package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Provider
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.robolectric.Shadows
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** A chat of the app with a stand-in for the runner. */
abstract class VpsChatTestBase {
    /** Plays the runner. The events of job `n` are [script]`[n]`, and only the first [out] of all events have happened yet. */
    protected class Runner : Dispatcher() {
        private val jobs = AtomicInteger()
        val created = CopyOnWriteArrayList<JSONObject>()

        /** The requests to take the code back. They are jobs too. */
        val wentBack = CopyOnWriteArrayList<JSONObject>()

        /** What the next requests to take the code back are answered with instead of a job. */
        val refusals = CopyOnWriteArrayList<Pair<Int, String>>()
        val stopped = CopyOnWriteArrayList<String>()

        /** What the runner was told while the user typed, or null for one that does not know about it yet. */
        @Volatile var warmed: CopyOnWriteArrayList<JSONObject>? = CopyOnWriteArrayList()

        /** What the runner says its abilities are when a job is made ready, and what it was sent since. Null is an older runner. */
        @Volatile var has: String? = null
        val shared = CopyOnWriteArrayList<JSONObject>()

        /** How often the app asked whether the runner is there. */
        val healthChecks = AtomicInteger()
        val heard = CopyOnWriteArrayList<String>()

        /** How many pictures came with each of [heard]. */
        val seen = CopyOnWriteArrayList<Int>()
        val script = CopyOnWriteArrayList<List<Pair<String, JSONObject>>>()

        @Volatile var out = Int.MAX_VALUE

        @Volatile var accepting = true

        @Volatile var liveAsked = false

        private fun newJob() = MockResponse().setBody("""{"jobId":"job-${jobs.incrementAndGet()}","status":"queued"}""")

        private fun waitFor(ready: () -> Boolean) {
            val end = System.currentTimeMillis() + 8_000
            while (!ready() && System.currentTimeMillis() < end) Thread.sleep(5)
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path == "/v2/jobs/warm" && warmed != null -> {
                    warmed!! += JSONObject(request.body.readUtf8())
                    MockResponse().setResponseCode(202).setBody(JSONObject().put("ok", true).put("abilities", has).toString())
                }
                path == "/v2/abilities" && request.method == "PUT" -> {
                    shared += JSONObject(request.body.readUtf8())
                    has = shared.last().getString("stamp")
                    MockResponse().setBody("""{"ok":true}""")
                }
                path == "/health" -> MockResponse().also { healthChecks.incrementAndGet() }.setBody("""{"ok":true,"persistent_runner":true}""")
                path == "/v2/jobs" && request.method == "POST" -> {
                    waitFor { accepting }
                    created += JSONObject(request.body.readUtf8())
                    newJob()
                }
                path == "/v2/jobs/go-back" -> {
                    waitFor { accepting }
                    wentBack += JSONObject(request.body.readUtf8())
                    refusals.removeFirstOrNull()?.let { (code, body) -> MockResponse().setResponseCode(code).setBody(body) } ?: newJob()
                }
                path.endsWith("/control") -> {
                    stopped += path.substringAfter("/v2/jobs/").substringBefore('/')
                    out = Int.MAX_VALUE
                    MockResponse().setBody("""{"ok":true,"status":"cancelled"}""")
                }
                path.endsWith("/messages") -> {
                    val message = JSONObject(request.body.readUtf8())
                    seen += message.optJSONArray("images")?.length() ?: 0
                    heard += message.getString("text")
                    MockResponse().setBody("""{"ok":true}""")
                }
                path.endsWith("/pictures/1") -> MockResponse().setBody("a picture")
                path.endsWith("/events") -> {
                    liveAsked = request.getHeader("X-Tessera-Live") == "1"
                    val events = script[path.substringAfter("job-").substringBefore('/').toInt() - 1]
                    val from = request.getHeader("Last-Event-ID")?.toInt() ?: 0
                    waitFor { minOf(out, events.size) > from }
                    val body =
                        events.withIndex().drop(from).take(minOf(out, events.size) - from).joinToString("") { (i, e) ->
                            val id = if (e.first == "live") "" else "id: ${i + 1}\n"
                            "${id}event: ${e.first}\ndata: ${e.second}\n\n"
                        }
                    MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    protected val runner = Runner()
    protected val server = MockWebServer().apply { dispatcher = runner }
    protected lateinit var vm: ChatViewModel

    protected fun event(
        kind: String,
        vararg fields: Pair<String, Any?>,
    ) = kind to JSONObject().put("type", kind).apply { fields.forEach { (k, v) -> put(k, v) } }

    protected fun call(
        step: Int,
        tool: String,
        target: String,
    ) = event("tool_call", "step" to step, "tool" to tool, "target" to target, "message" to "[1] $tool")

    protected fun result(
        step: Int,
        tool: String,
        target: String,
    ) = event("tool_result", "step" to step, "tool" to tool, "target" to target, "message" to "tool_result", "preview" to "ok")

    protected fun answered(
        answer: String,
        vararg more: Pair<String, Any?>,
    ) = event("completed", "message" to "Yanıtlandı", "status" to "completed", "terminal" to true, "answered" to true, "answer" to answer, *more)

    protected fun pump(until: () -> Boolean) {
        val main = Shadows.shadowOf(Looper.getMainLooper())
        var ticks = 0
        while (!until() && ticks++ < 800) {
            Thread.sleep(5)
            main.idleFor(Duration.ofMillis(10))
        }
        main.idle()
        assertTrue("still waiting; the chat is ${vm.messages.map { it.toString().take(90) }}", until())
    }

    protected fun said() = vm.messages.mapNotNull { (it as? ChatMessage.User)?.let { m -> "U: ${m.text}" } ?: (it as? ChatMessage.Assistant)?.let { m -> "A: ${m.text}" } }

    protected fun notices() = vm.messages.mapNotNull { (it as? ChatMessage.Notice)?.text }

    @Before
    fun start() {
        server.start()
        ChatViewModel.testPersistentRunnerFactoryOverride = { baseUrl, token ->
            PersistentVpsRunnerClient(baseUrl, token, http = OkHttpClient(), maxReconnectAttempts = 3, reconnectBackoffMs = 5L)
        }
        ChatViewModel.testNpuSemanticHintsOverride = { _, _ -> null }
        val app = ApplicationProvider.getApplicationContext<Application>()
        vm =
            ChatViewModel(app).apply {
                settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
                settings.npuGuidedVpsExecution = true
                settings.sandboxUrl = server.url("/").toString().trimEnd('/')
                settings.sandboxToken = "tok"
                settings.provider = Provider.DEEPSEEK
                settings.deepseekKey = "test-local-key"
                settings.defaultRepo = "o/r"
                settings.defaultBranch = "main"
                settings.contextRepo = ""
                settings.githubToken = ""
                settings.tier0Classify = false
                settings.specApproval = false
                settings.autoMergeOnGreenCi = false
                messages.clear()
                refreshSettings()
            }
    }

    @After
    fun stop() {
        vm.settings.sandboxUrl = ""
        vm.settings.sandboxToken = ""
        vm.settings.autoMergeOnGreenCi = false
        ChatViewModel.testPersistentRunnerFactoryOverride = null
        ChatViewModel.testNpuSemanticHintsOverride = null
        server.shutdown()
    }
}
