package com.suarez.coder.ui

import android.os.Looper
import com.suarez.coder.data.FilmChat
import com.suarez.coder.data.FilmChats
import com.suarez.coder.data.Provider
import com.suarez.coder.execution.FilmWish
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ModelRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FilmControllerTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val asked = CopyOnWriteArrayList<Pair<String, String>>()
    private val answers = ConcurrentHashMap<String, () -> MockResponse>()
    private val ready = ArrayList<String>()

    @Before
    fun start() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val what = "${request.method} ${request.path}"
                    asked += what to request.body.readUtf8()
                    return answers[what]?.invoke() ?: MockResponse().setResponseCode(404)
                }
            }
        server.start()
        answers["GET /v2/films"] = { MockResponse().setBody("""{"ready":true,"films":[],"tools":[{"name":"manim","about":"Formüller"}],"skills":[]}""") }
    }

    @After
    fun stop() {
        scope.cancel()
        server.shutdown()
    }

    private var savedModel = ""
    private val models by lazy {
        FilmModels(saved = savedModel, save = { savedModel = it }, ofChat = { ModelRef(Provider.AMD_TOKENLAB, "muse-ember-1.1") }, usable = {
            listOf(ModelRef(Provider.AZURE_AI, "MAI-Thinking-1"), ModelRef(Provider.AWS_BEDROCK, "global.amazon.ergo-1.0"))
        })
    }

    private val store get() = FilmChats(folder.root.resolve("films.json"))

    private fun controller(hasRunner: Boolean = true): FilmController {
        val client = PersistentVpsRunnerClient(server.url("/").toString(), "token")
        return FilmController(
            scope = scope,
            client = { client.takeIf { hasRunner } },
            request = { conversation, wish -> PersistentVpsRunnerClient.CreateJobRequest(repo = "", baseBranch = "", prompt = conversation.message, conversation = conversation, film = wish) },
            models = models,
            store = store,
            cache = folder.root.resolve("cache"),
            onReady = { title, _ -> ready += title },
        )
    }

    private fun until(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!what()) {
            check(System.currentTimeMillis() < end) { "timed out; asked: ${asked.map { it.first }}" }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun events(vararg all: Pair<String, String>) = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(all.withIndex().joinToString("") { (i, e) -> "id: ${i + 1}\nevent: ${e.first}\ndata: ${e.second}\n\n" })

    private fun bodyOf(what: String) = JSONObject(asked.last { it.first == what }.second)

    private fun filmOf(
        id: String,
        versions: Int,
    ) = """{"ready":true,"films":[{"id":"$id","title":"Su Döngüsü","width":1080,"height":1920,"createdAtMs":1,"versions":[${(1..versions).joinToString { """{"n":$it,"seconds":15.2,"bytes":2000000,"hasSound":true,"atMs":$it,"wish":"x","costUsd":0.1}""" }}]}]}"""

    @Test
    fun aFilmIsMadeAndChangedInOneTalk() {
        val films = controller()
        answers["POST /v2/jobs"] = { MockResponse().setBody("""{"jobId":"job-1","status":"queued"}""") }
        lateinit var id: String
        answers["GET /v2/jobs/job-1/events"] = {
            answers["GET /v2/films"] = { MockResponse().setBody(filmOf(id, 1)) }
            events(
                "tool_call" to """{"tool":"run_shell","target":"film say \"Merhaba\"","step":1}""",
                "film_frames" to """{"times":[0.5],"picture":2}""",
                "film_step" to """{"step":"render","percent":40}""",
                "completed" to """{"answer":"Film hazır: üç sahne.","film":{"version":{"n":1}}}""",
            )
        }
        films.make("Su döngüsünü anlat", FilmWish(FilmWish.Shape.TALL, 15, FilmWish.Sound.VOICE))
        id = films.open!!
        until { films.workOn(id) == null }

        val sent = bodyOf("POST /v2/jobs")
        assertEquals("""{"width":1080,"height":1920,"seconds":15,"sound":"voice","lang":"tr","from":0}""", sent.getJSONObject("film").toString())
        assertEquals(id, sent.getJSONObject("conversation").getString("id"))
        assertEquals(listOf("Su döngüsünü anlat", "Film hazır: üç sahne."), films.item(id)!!.chat!!.talk.map { it.text })
        assertEquals(1, films.item(id)!!.chat!!.talk.last().version)
        assertEquals("the film has its own name now", "Su Döngüsü", films.item(id)!!.title)
        assertEquals(listOf("Su Döngüsü"), ready)

        films.say(id, "Müziği kıs", from = 1)
        until { films.workOn(id) == null }
        val second = bodyOf("POST /v2/jobs")
        assertEquals(1, second.getJSONObject("film").getInt("from"))
        assertEquals(2, second.getJSONObject("conversation").getJSONArray("history").length())
        assertEquals("the talk is kept", 4, store.load().single().talk.size)
    }

    @Test
    fun aMessageDuringTheWorkGoesToIt() {
        store.save(listOf(FilmChat("film-a", FilmWish(), listOf(FilmChat.Line(true, "Bir film")), job = "job-7")))
        answers["GET /v2/jobs/job-7/events"] = { MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE) }
        answers["POST /v2/jobs/job-7/messages"] = { MockResponse().setBody("""{"ok":true}""") }
        answers["POST /v2/jobs/job-7/control"] = { MockResponse().setBody("""{"ok":true}""") }
        val films = controller()
        films.refresh()
        until { films.there != null && asked.any { it.first == "GET /v2/jobs/job-7/events" } }
        assertEquals("a job from before the start of the app is watched again", "Bağlanılıyor", films.workOn("film-a")?.step)

        films.say("film-a", "Arka plan mavi olsun")
        until { asked.any { it.first == "POST /v2/jobs/job-7/messages" } }
        assertEquals("Arka plan mavi olsun", bodyOf("POST /v2/jobs/job-7/messages").getString("text"))
        assertFalse("no second job", asked.any { it.first == "POST /v2/jobs" })
        films.stop("film-a")
        until { asked.any { it.first == "POST /v2/jobs/job-7/control" } }
        assertEquals("cancel", bodyOf("POST /v2/jobs/job-7/control").getString("action"))
        assertEquals("Durduruluyor", films.workOn("film-a")?.step)
    }

    @Test
    fun whatGoesWrongIsSaidInTheTalk() {
        val films = controller()
        answers["POST /v2/jobs"] = { MockResponse().setResponseCode(503).setBody("""{"error":"no studio"}""") }
        films.make("Bir film", FilmWish())
        val id = films.open!!
        until { films.workOn(id) == null }
        val line = films.item(id)!!.chat!!.talk.last()
        assertTrue(line.isProblem)
        assertEquals("Sunucuda film stüdyosu kurulu değil.", line.text)

        answers["POST /v2/jobs"] = { MockResponse().setBody("""{"jobId":"job-2","status":"queued"}""") }
        answers["GET /v2/jobs/job-2/events"] = { events("failed" to """{"message":"Bütçe bitti"}""") }
        films.say(id, "Yeniden dene")
        until { films.workOn(id) == null }
        assertTrue("Bütçe bitti" in films.item(id)!!.chat!!.talk.last().text)
        assertEquals("what went wrong is not told to the model as its own words", 1, bodyOf("POST /v2/jobs").getJSONObject("conversation").getJSONArray("history").length())
    }

    @Test
    fun aRefusedKeyIsExplainedAndTheSameWishGoesToAnotherModel() {
        val films = controller()
        answers["POST /v2/jobs"] = { MockResponse().setBody("""{"jobId":"job-1","status":"queued"}""") }
        answers["GET /v2/jobs/job-1/events"] = {
            events("failed" to """{"message":"LLM HTTP 401 (implementer): {\"error\":{\"message\":\"Invalid Token Lab API key.\",\"code\":\"invalid_api_key\"}} (4sn · 0→0 · $0.00)"}""")
        }
        val picture = folder.newFile("one.jpg").apply { writeText("x") }.path
        films.make("Yapay zekâ belgeseli", FilmWish(seconds = 30), listOf(picture, folder.root.resolve("gone.jpg").path))
        val id = films.open!!
        until { films.workOn(id) == null }
        val said = films.item(id)!!.chat!!.talk.last()
        assertTrue(said.text, said.isProblem && said.text.startsWith("AMD Token Lab API anahtarını kabul etmedi"))
        assertTrue(films.canTryAgain(id))

        models.choose(ModelRef(Provider.AWS_BEDROCK, "global.amazon.ergo-1.0"))
        answers["GET /v2/jobs/job-1/events"] = { events("completed" to """{"answer":"Film hazır."}""") }
        films.tryAgain(id)
        until { films.workOn(id) == null }
        assertEquals("the failed try is gone from the talk", listOf("Yapay zekâ belgeseli", "Film hazır."), films.item(id)!!.chat!!.talk.map { it.text })
        assertEquals("only what is still there goes along", listOf(picture), films.item(id)!!.chat!!.talk.first().pictures)
        assertEquals(30, bodyOf("POST /v2/jobs").getJSONObject("film").getInt("seconds"))
        assertEquals("aws_bedrock/global.amazon.ergo-1.0", store.load().single().model)
        assertFalse(films.canTryAgain(id))
    }

    @Test
    fun theTroubleOfAModelIsSaidInPlainWords() {
        val azure = ModelRef(Provider.AZURE_AI, "MAI-Thinking-1")
        fun said(raw: String) = FilmTrouble.inWords(raw, azure)
        assertTrue(said("LLM HTTP 403 (implementer): no"), "Azure AI API anahtarını kabul etmedi" in said("LLM HTTP 403 (implementer): no"))
        assertTrue("bakiye" in said("LLM HTTP 402 (implementer): {}"))
        assertTrue(said("LLM HTTP 404 (implementer): {}"), said("LLM HTTP 404 (implementer): {}").startsWith("Azure AI ${shortModel(azure.model)} modelini bulamadı"))
        assertTrue("daha fazla istek" in said("LLM HTTP 429 (implementer): {}"))
        assertTrue("tarafında bir sorun" in said("LLM HTTP 503 (implementer): {}"))
        assertEquals("Azure AI isteği geri çevirdi: bad size", said("LLM HTTP 400 (implementer): bad size"))
        assertEquals("Bütçe bitti", said("Bütçe bitti (12sn · 10→20 · $0.40)"))
        assertTrue("without a known model", FilmTrouble.inWords("LLM HTTP 401 (implementer): x", null).startsWith("Modelin sağlayıcısı"))
    }

    @Test
    fun theModelOfTheFilmsIsKeptAndCanGoBackToTheChats() {
        assertEquals("muse-ember-1.1", models.next.model)
        assertEquals("the one that was tried comes first", "global.amazon.ergo-1.0", models.all().first().model)
        assertEquals(listOf("MAI-Thinking-1"), models.all("azure think").map { it.model })
        models.choose(models.all("azure").single())
        assertEquals("azure_ai/MAI-Thinking-1", savedModel)
        assertEquals("MAI-Thinking-1", models.next.model)
        models.choose(null)
        assertEquals("" to "muse-ember-1.1", savedModel to models.next.model)
    }

    @Test
    fun aRealLookingFilmTakesItsLengthFromTheWords() {
        val films = controller()
        answers["POST /v2/jobs"] = { MockResponse().setBody("""{"jobId":"job-1","status":"queued"}""") }
        answers["GET /v2/jobs/job-1/events"] = {
            events(
                "tool_call" to """{"tool":"shoot_footage","target":"scene · 6 çekim","step":1}""",
                "film_step" to """{"step":"shoot","done":2,"all":6}""",
                "error" to """{"message":"Bu Gemini anahtarında ödeme açık değil. (limit: 0)"}""",
            )
        }
        val steps = ArrayList<String>()
        films.make("1 dk'lık belgesel, 8 10 saniyelik parçalarla", FilmWish(look = FilmWish.Look.REAL))
        val id = films.open!!
        until {
            films.workOn(id)?.let { steps += it.step }
            films.workOn(id) == null
        }
        val film = bodyOf("POST /v2/jobs").getJSONObject("film")
        assertEquals(60, film.getInt("seconds"))
        assertEquals("""{"resolution":"720p"}""", film.getJSONObject("footage").toString())
        assertEquals("what Google said is told as it is", "Bu Gemini anahtarında ödeme açık değil. (limit: 0)", films.item(id)!!.chat!!.talk.last().text)

        films.choose(id, FilmWish.Look.FLOW)
        films.tryAgain(id)
        until { films.workOn(id) == null }
        assertEquals("""{"by":"user"}""", bodyOf("POST /v2/jobs").getJSONObject("film").getJSONObject("footage").toString())
        assertEquals("the choice is kept", FilmWish.Look.FLOW, store.load().single().wish.look)

        films.choose(id, FilmWish.Look.DRAWN)
        films.say(id, "Çizerek yap")
        until { films.workOn(id) == null }
        assertFalse(bodyOf("POST /v2/jobs").getJSONObject("film").has("footage"))
    }

    @Test
    fun theLengthOfAFilmIsTheLargestThatIsNamed() {
        val said = mapOf("1 dakikalık film" to 60, "yarım dakika" to 30, "1,5 dk" to 90, "Bir buçuk dakika" to 90, "45 sn" to 45, "8 10 saniyelik parçalar" to 10, "30. saniyede dur" to 0, "3 kedi" to 0, "10 dakika" to 180)
        assertEquals(said, said.mapValues { (text, _) -> FilmWish.secondsIn(text) })
        assertEquals("a drawn film finds it in the words itself", 0, FilmWish().withLengthOf("1 dakika").seconds)
    }

    @Test
    fun clipsGoToTheRunnerOneAfterTheOther() {
        val films = controller()
        val there = ArrayList<String>()

        fun told() = MockResponse().setBody("""{"ok":true,"clips":[${there.joinToString { """{"name":"$it","bytes":3}""" }}]}""")
        answers["POST /v2/films/film-1/clips"] = {
            there += "clip-${there.size + 1}.mp4"
            told()
        }
        answers["GET /v2/films/film-1/clips"] = { told() }
        answers["DELETE /v2/films/film-1/clips/clip-1.mp4"] = {
            there.removeAt(0)
            MockResponse().setBody("""{"ok":true}""")
        }
        films.addClips("film-1", listOf("one", "two").map { it.toRequestBody() })
        assertEquals(2, films.clipsUnderway("film-1"))
        until { films.clipsUnderway("film-1") == 0 }
        assertEquals(listOf("clip-1.mp4", "clip-2.mp4"), films.clipsOf("film-1"))
        assertEquals(listOf("one", "two"), asked.filter { it.first.startsWith("POST") }.map { it.second })

        films.removeClip("film-1", "clip-1.mp4")
        until { asked.last().first.startsWith("GET") }
        until { films.clipsOf("film-1") == listOf("clip-2.mp4") }

        answers["POST /v2/films/film-1/clips"] = { MockResponse().setResponseCode(400).setBody("""{"ok":false,"error":"Bu dosya bir video değil."}""") }
        films.addClips("film-1", listOf("three", "four").map { it.toRequestBody() })
        until { films.clipsUnderway("film-1") == 0 }
        assertTrue(films.clipTrouble("film-1")!!.contains("Bu dosya bir video değil."))
        assertEquals("the order would be wrong without it, so the next one waits", "three", asked.last { it.first.startsWith("POST") }.second)
    }

    @Test
    fun anOldRunnerAndNoRunnerAreExplained() {
        answers.remove("GET /v2/films")
        val old = controller()
        old.refresh()
        until { old.problem != null }
        assertTrue(old.problem!!, "güncellemek" in old.problem!!)
        assertNull(old.there)
        val none = controller(hasRunner = false)
        none.refresh()
        until { none.problem != null }
        assertTrue("Ayarlar" in none.problem!!)
    }

    @Test
    fun filesAreBroughtOnceAndDeletedWithTheFilm() {
        answers["GET /v2/films"] = { MockResponse().setBody(filmOf("film-b", 2)) }
        answers["GET /v2/films/film-b/2.mp4"] = { MockResponse().setBody("x".repeat(200_000)) }
        answers["DELETE /v2/films/film-b"] = { MockResponse().setBody("""{"ok":true}""") }
        val films = controller()
        films.refresh()
        until { films.there != null }
        assertEquals("a film that another phone made is here too", listOf("film-b"), films.items.map { it.id })
        val percents = ArrayList<Int>()
        val file = runBlocking { films.video("film-b", 2) { percents += it } }
        assertEquals(200_000L, file.length())
        assertEquals(100, percents.last())
        runBlocking { films.video("film-b", 2) {} }
        assertEquals(1, asked.count { it.first.endsWith("2.mp4") })
        assertNull("no picture is no reason to fail", runBlocking { films.poster("film-b", 1) })
        assertEquals("nothing is left of a failed one", listOf("2.mp4"), file.parentFile!!.list()!!.toList())

        films.delete("film-b")
        until { !file.exists() && asked.any { it.first == "DELETE /v2/films/film-b" } }
        assertTrue(films.items.isEmpty())
    }

    @Test
    fun stepsAreToldInPlainWords() {
        assertEquals("Müzik seçiyor", FilmSteps.of("run_shell", "film music \"sakin\""))
        assertEquals("Sahneleri yazıyor", FilmSteps.of("write_file", "index.html"))
        assertNull(FilmSteps.of("read_file", "index.html"))
    }
}
