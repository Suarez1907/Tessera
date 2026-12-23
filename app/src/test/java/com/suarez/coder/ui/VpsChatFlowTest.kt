package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Provider
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** One chat with a runner that keeps conversations: every message is a job, and what is said during a job reaches it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VpsChatFlowTest {
    /** Plays the runner. The events of job `n` are [script]`[n]`, and only the first [out] of all events have happened yet. */
    private class Runner : Dispatcher() {
        val created = CopyOnWriteArrayList<JSONObject>()
        val heard = CopyOnWriteArrayList<String>()

        /** How many pictures came with each of [heard]. */
        val seen = CopyOnWriteArrayList<Int>()
        val script = CopyOnWriteArrayList<List<Pair<String, JSONObject>>>()

        @Volatile var out = Int.MAX_VALUE

        @Volatile var accepting = true

        @Volatile var liveAsked = false

        private fun waitFor(ready: () -> Boolean) {
            val end = System.currentTimeMillis() + 8_000
            while (!ready() && System.currentTimeMillis() < end) Thread.sleep(5)
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path == "/health" -> MockResponse().setBody("""{"ok":true,"persistent_runner":true}""")
                path == "/v2/jobs" && request.method == "POST" -> {
                    waitFor { accepting }
                    created += JSONObject(request.body.readUtf8())
                    MockResponse().setBody("""{"jobId":"job-${created.size}","status":"queued"}""")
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

    private val runner = Runner()
    private val server = MockWebServer().apply { dispatcher = runner }
    private lateinit var vm: ChatViewModel

    private fun event(
        kind: String,
        vararg fields: Pair<String, Any?>,
    ) = kind to JSONObject().put("type", kind).apply { fields.forEach { (k, v) -> put(k, v) } }

    private fun call(
        step: Int,
        tool: String,
        target: String,
    ) = event("tool_call", "step" to step, "tool" to tool, "target" to target, "message" to "[1] $tool")

    private fun result(
        step: Int,
        tool: String,
        target: String,
    ) = event("tool_result", "step" to step, "tool" to tool, "target" to target, "message" to "tool_result", "preview" to "ok")

    private fun answered(
        answer: String,
        vararg more: Pair<String, Any?>,
    ) = event("completed", "message" to "Yanıtlandı", "status" to "completed", "terminal" to true, "answered" to true, "answer" to answer, *more)

    private fun pump(until: () -> Boolean) {
        val main = Shadows.shadowOf(Looper.getMainLooper())
        var ticks = 0
        while (!until() && ticks++ < 800) {
            Thread.sleep(5)
            main.idleFor(Duration.ofMillis(10))
        }
        main.idle()
        assertTrue("still waiting; the chat is ${vm.messages.map { it.toString().take(90) }}", until())
    }

    private fun said() = vm.messages.mapNotNull { (it as? ChatMessage.User)?.let { m -> "U: ${m.text}" } ?: (it as? ChatMessage.Assistant)?.let { m -> "A: ${m.text}" } }

    private fun notices() = vm.messages.mapNotNull { (it as? ChatMessage.Notice)?.text }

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

    @Test
    fun aMessageIsAJobOfTheChatAndOnlyWhatTheUserCaresForShows() {
        runner.script +=
            listOf(
                event("status", "message" to "İş başladı: o/r@main"),
                event("worktree", "message" to "Worktree hazır · main"),
                event("harness_mode", "message" to "Çekirdek harness aktif", "mode" to "core"),
                event("cache", "message" to "KV-cache · tur 1 · %81", "round" to 1, "cachePct" to 81),
                event("live", "call" to 1, "offset" to 0, "text" to "Önce koda"),
                event("assistant", "message" to "Önce koda bakıyorum.", "progress" to true),
                call(1, "read_file", "a.py"),
                result(1, "read_file", "a.py"),
                event("core_note", "message" to "The tests pass on your latest edits."),
                event("job_summary", "message" to "İş özeti · completed · 1 dosya"),
                event(
                    "completed",
                    "message" to "Teslimat tamamlandı",
                    "status" to "completed",
                    "terminal" to true,
                    "answer" to "Süzme eklendi.",
                    "ciStatus" to "GREEN",
                    "prUrl" to "https://github.com/o/r/pull/7",
                    "files" to JSONArray().put(JSONObject().put("path", "a.py").put("added", 3).put("removed", 0)),
                ),
            )
        vm.send("listeye süzme ekle")
        pump { !vm.running && said().size == 3 }

        val conversation = runner.created.single().getJSONObject("conversation")
        assertEquals(vm.currentSessionId, conversation.getString("id"))
        assertEquals("listeye süzme ekle", conversation.getString("message"))
        assertTrue(runner.liveAsked)
        assertEquals(listOf("U: listeye süzme ekle", "A: Önce koda bakıyorum.", "A: Süzme eklendi.\n\nPR: https://github.com/o/r/pull/7"), said())
        assertEquals(listOf("Okuma: a.py"), notices())
        assertEquals("GREEN", vm.messages.filterIsInstance<ChatMessage.Assistant>().last().delivery!!.ci)
        assertNull(vm.streamingText)
        assertEquals(7, vm.prForSession(vm.currentSessionId)!!.second)
    }

    @Test
    fun theChatKeepsWhatTheAgentSaw() {
        val seen = result(1, "view_page", "index.html").also { it.second.put("picture", 1) }
        val lost = result(2, "view_page", "index.html").also { it.second.put("picture", 2) }
        runner.script += listOf(seen, lost, answered("Sayfa hazır."))
        vm.send("sayfa nasıl görünüyor?")
        pump { !vm.running && said().size == 2 }

        val (first, second) = vm.messages.mapNotNull { (it as? ChatMessage.Notice)?.step?.picture }.map { runBlocking { vm.loadSight(it) } }
        assertEquals("a picture", first!!.readText())
        assertNull("the runner does not have it any more", second)
        server.shutdown()
        assertEquals("it stays without the runner", first, runBlocking { vm.loadSight(vm.messages.firstNotNullOf { (it as? ChatMessage.Notice)?.step?.picture }) })
        vm.sessionStore.delete(vm.currentSessionId)
        assertFalse("it goes with its chat", first.exists())
    }

    @Test
    fun whatIsSaidDuringAJobReachesItAndStaysInTheChat() {
        runner.out = 1
        runner.script += listOf(call(1, "read_file", "a.py"), result(1, "read_file", "a.py"), call(2, "edit_file", "a.py"), result(2, "edit_file", "a.py"), answered("İkisi de tamam."))
        vm.send("listeye süzme ekle")
        pump { notices().isNotEmpty() }

        // Longer than what used to count as a remark, and a wish of its own: it belongs to this conversation all the same.
        val wish = "README'ye de yeni seçeneği ekle, " + "örnek komutla birlikte ".repeat(10).trim()
        vm.send(wish)
        pump { runner.heard.isNotEmpty() }
        runner.out = Int.MAX_VALUE
        pump { !vm.running }

        assertEquals(listOf(wish), runner.heard.toList())
        assertEquals(listOf("U: listeye süzme ekle", "U: $wish", "A: İkisi de tamam."), said())
        assertEquals(listOf("Okuma: a.py", "Düzenleme: a.py"), notices())
        assertEquals(1, runner.created.size)
    }

    @Test
    fun whatIsSaidWhileTheJobIsBeingSetUpIsNotLost() {
        runner.accepting = false
        runner.script += listOf(call(1, "read_file", "a.py"), result(1, "read_file", "a.py"), answered("Tamam."))
        runner.out = 1
        vm.send("listeye süzme ekle")
        pump { vm.running }
        vm.send("bir de README")
        runner.accepting = true
        pump { runner.heard.isNotEmpty() }
        runner.out = Int.MAX_VALUE
        pump { !vm.running }

        assertEquals("listeye süzme ekle", runner.created.single().getJSONObject("conversation").getString("message"))
        assertEquals(listOf("bir de README"), runner.heard.toList())
        assertEquals(listOf("U: listeye süzme ekle", "U: bir de README", "A: Tamam."), said())
    }

    @Test
    fun whatTheJobDidNotReadAnyMoreIsTheNextMessage() {
        runner.out = 1
        runner.script += listOf(call(1, "read_file", "a.py"), answered("Süzme eklendi.", "unreadMessages" to JSONArray().put("README'ye de yaz").put("örnekle")))
        runner.script += listOf(call(1, "edit_file", "README.md"), answered("README de güncel."))
        vm.send("listeye süzme ekle")
        pump { notices().isNotEmpty() }
        vm.send("README'ye de yaz")
        vm.send("örnekle")
        pump { runner.heard.size == 2 }
        runner.out = Int.MAX_VALUE
        pump { !vm.running && runner.created.size == 2 && said().size == 4 }

        val next = runner.created.last().getJSONObject("conversation")
        assertEquals("README'ye de yaz\n\nörnekle", next.getString("message"))
        assertEquals("Süzme eklendi.", next.getJSONArray("history").getJSONObject(1).getString("text"))
        assertEquals(listOf("U: listeye süzme ekle", "A: Süzme eklendi.", "U: README'ye de yaz\n\nörnekle", "A: README de güncel."), said())
        assertFalse(vm.running)
    }

    @Test
    fun picturesReachTheRunnerAlsoDuringAJob() {
        val shot = File.createTempFile("shot", ".jpg").apply { writeText("x") }.path
        runner.out = 2
        val words = "Üstte kırmızı bir uyarı: Bağlantı yok"
        runner.script +=
            listOf(
                event("pictures", "count" to 1, "model" to "nova", "message" to "ergo görsel göremiyor; görseli ona nova anlattı", "words" to words),
                call(1, "read_file", "a.py"),
                answered("Uyarıyı düzelttim.", "unreadMessages" to JSONArray().put("(Ekran görüntüsüne bak.)")),
            )
        runner.script += listOf(answered("Bu da tamam."))

        vm.attachments += shot
        assertTrue(vm.send("bu uyarı neden çıkıyor?"))
        pump { notices().size == 2 }
        assertNull("a blind model has eyes on the runner", vm.visionWarning)
        vm.attachments += shot
        vm.send("")
        pump { runner.heard.isNotEmpty() }
        runner.out = Int.MAX_VALUE
        pump { !vm.running && runner.created.size == 2 && said().size == 4 }

        assertEquals(1, runner.created.first().getJSONObject("conversation").getJSONArray("images").length())
        assertEquals(words, vm.messages.filterIsInstance<ChatMessage.Notice>().first().detail)
        assertEquals(listOf("(Ekran görüntüsüne bak.)") to listOf(1), runner.heard.toList() to runner.seen.toList())
        assertEquals("the job ended before it looked", 1, runner.created.last().getJSONObject("conversation").getJSONArray("images").length())
        assertEquals(listOf("U: bu uyarı neden çıkıyor?", "A: Uyarıyı düzelttim.", "U: (Ekran görüntüsüne bak.)", "A: Bu da tamam."), said())
        assertTrue(vm.attachments.isEmpty())
    }

    @Test
    fun aDocumentThatIsStillBeingReadKeepsTheDraft() {
        vm.docs += ChatViewModel.DocAttachment(id = 1, name = "a.pdf", busy = "okunuyor")
        assertFalse(vm.send("bunu özetle"))
        assertEquals(emptyList<String>(), said())
        vm.docs.clear()
    }

    @Test
    fun aStoppedJobDoesNotGoOnByItself() {
        runner.out = 1
        runner.script +=
            listOf(
                call(1, "run_shell", "sleep 60"),
                event("cancelled", "message" to "İş durduruldu.", "status" to "cancelled", "terminal" to true, "unreadMessages" to JSONArray().put("dur")),
            )
        vm.send("listeye süzme ekle")
        pump { notices().isNotEmpty() }
        vm.send("dur")
        pump { runner.heard.isNotEmpty() }
        runner.out = Int.MAX_VALUE
        pump { !vm.running }

        assertEquals(1, runner.created.size)
        assertEquals(listOf("Komut: sleep 60 · başarısız", "İş durduruldu."), notices())
        assertEquals(listOf("U: listeye süzme ekle", "U: dur"), said())
    }

    @Test
    fun aFixedVpsModeTalksToTheRunnerTheSameWay() {
        vm.settings.executionMode = ExecutionMode.VPS_PERSISTENT
        vm.refreshSettings()
        runner.script += listOf(answered("Merhaba!"))
        vm.send("merhaba")
        pump { !vm.running && said().size == 2 }

        assertEquals("merhaba", runner.created.single().getJSONObject("conversation").getString("message"))
        assertEquals(listOf("U: merhaba", "A: Merhaba!"), said())
        assertEquals(emptyList<String>(), notices())
    }
}
