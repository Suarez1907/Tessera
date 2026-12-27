package com.suarez.coder.ui.film

import android.os.Looper
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.suarez.coder.data.FilmChat
import com.suarez.coder.data.FilmChats
import com.suarez.coder.data.Provider
import com.suarez.coder.execution.FilmWish
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.ui.CoderTheme
import com.suarez.coder.ui.FilmController
import com.suarez.coder.ui.FilmModels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xhdpi")
class VideoScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val jobs = CopyOnWriteArrayList<JSONObject>()
    private val scope = CoroutineScope(Job() + Dispatchers.Main)

    @Before
    fun start() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when ("${request.method} ${request.path}") {
                        "GET /v2/films" -> MockResponse().setBody(if (hasFootage) FILMS.replaceFirst("{", "{\"footage\":true,") else FILMS)
                        "POST /v2/jobs" -> {
                            jobs += JSONObject(request.body.readUtf8())
                            MockResponse().setBody("""{"jobId":"job-1","status":"queued"}""")
                        }
                        "GET /v2/jobs/job-1/events" -> MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE)
                        "GET /v2/films/film-flow/clips" -> MockResponse().setBody("""{"ok":true,"clips":[{"name":"clip-1.mp4"},{"name":"clip-2.mp4"}]}""")
                        else -> MockResponse().setResponseCode(404)
                    }
            }
        server.start()
    }

    @After
    fun stop() {
        scope.coroutineContext[Job]?.cancel()
        server.shutdown()
    }

    private val models =
        FilmModels(saved = "", save = {}, ofChat = { ModelRef(Provider.AMD_TOKENLAB, "muse-ember-1.1") }, usable = {
            listOf(ModelRef(Provider.AZURE_AI, "MAI-Thinking-1"), ModelRef(Provider.AWS_BEDROCK, "global.amazon.ergo-1.0"))
        })

    private var canFilm = true
    private var hasFootage = true

    private fun open(vararg chats: FilmChat): FilmController {
        val store = FilmChats(folder.root.resolve("films.json")).apply { save(chats.toList()) }
        val client = PersistentVpsRunnerClient(server.url("/").toString(), "token")
        val films =
            FilmController(
                scope = scope,
                client = { client },
                request = { conversation, wish -> PersistentVpsRunnerClient.CreateJobRequest(repo = "", baseBranch = "", prompt = conversation.message, conversation = conversation, film = wish) },
                models = models,
                store = store,
                canFilm = { canFilm },
                cache = folder.root.resolve("cache"),
            )
        compose.setContent { CoderTheme("light") { VideoScreen(films) } }
        until { films.there != null }
        return films
    }

    private fun until(what: () -> Boolean) {
        val end = System.currentTimeMillis() + WAIT_MS
        while (!what()) {
            check(System.currentTimeMillis() < end) { "timed out" }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
            Thread.sleep(10)
        }
        compose.waitForIdle()
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun aFilmStartsWithAnIdeaAndTheChosenOptions() {
        val films = open()
        compose.onNodeWithContentDescription("Videoyu yap").assertIsNotEnabled()
        compose.onNodeWithText("Reels / Shorts").performScrollTo().performClick()
        compose.onNodeWithTag("film_input").assertTextContains("dikey bir video", substring = true)
        assertTrue("the idea brings its options along", shows("Dikey") && shows("15 sn") && shows("Anlatımlı"))
        compose.onNodeWithTag("film_choice_Süre").performScrollTo().performClick()
        compose.onNodeWithText("30 sn").performClick()
        compose.onNodeWithContentDescription("Videoyu yap").performClick()
        until { jobs.isNotEmpty() }
        val film = jobs.single().getJSONObject("film")
        assertEquals(listOf(1080, 1920, 30), listOf("width", "height", "seconds").map { film.getInt(it) })
        assertEquals("the page of the film is open", films.open, films.items.first { it.chat != null }.id)
        assertTrue(shows("Durdur"))
    }

    @Test
    fun theFilmsAndTheToolsOfTheStudioAreShown() {
        open()
        assertTrue(shows("Su Döngüsü") && shows("2 sürüm"))
        compose.onNodeWithTag("film_studio_row").performScrollTo().performClick()
        compose.waitForIdle()
        for (text in listOf("Film motoru", "HTML'den film", "anidoodle", "Elle çizilmiş")) assertTrue(text, shows(text))
    }

    @Test
    fun aChangeGoesOnFromTheVersionOnScreen() {
        open(FilmChat("film-a", FilmWish(FilmWish.Shape.TALL), listOf(FilmChat.Line(true, "Suyu anlat"), FilmChat.Line(false, "Hazır.", version = 2))))
        compose.onNodeWithText("Su Döngüsü").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse(shows("bu sürümün üzerine"))
        compose.onNodeWithText("Sürüm 1").performClick()
        assertTrue(shows("bu sürümün üzerine"))
        compose.onNodeWithTag("film_input").performTextInput("Daha yavaş olsun")
        compose.onNodeWithContentDescription("Gönder").performClick()
        until { jobs.isNotEmpty() }
        assertEquals(1, jobs.single().getJSONObject("film").getInt("from"))
        assertEquals("the shape stays", 1920, jobs.single().getJSONObject("film").getInt("height"))
    }

    @Test
    fun theModelIsChosenHereAndAFailedTryGoesToIt() {
        val trouble = FilmChat.Line(false, "AMD Token Lab API anahtarını kabul etmedi.", isProblem = true)
        val films = open(FilmChat("film-new", FilmWish(), listOf(FilmChat.Line(true, "Suyu anlat"), trouble)))
        compose.onNodeWithTag("film_choice_Model").assertTextContains("Muse Ember 1.1")
        films.open = "film-new"
        compose.waitForIdle()
        compose.onNodeWithTag("film_choice_Model").performClick()
        compose.waitForIdle()
        assertTrue(shows("Sohbetteki modelle aynı") && shows("Videoda denendi"))
        compose.onNodeWithTag("film_model_search").performTextInput("ergo")
        compose.waitForIdle()
        assertFalse(shows("Azure AI"))
        compose.onNodeWithText("Videoda denendi", substring = true).performClick()
        compose.waitForIdle()
        assertEquals("global.amazon.ergo-1.0", models.next.model)
        compose.onNodeWithTag("film_again").performScrollTo().performClick()
        until { jobs.isNotEmpty() }
        assertEquals("Suyu anlat", jobs.single().getJSONObject("conversation").getString("message"))
        assertFalse("the trouble is gone", shows("kabul etmedi"))
    }

    @Test
    fun whatARealLookingFilmCostsIsSaidBeforeItIsChosen() {
        open()
        compose.onNodeWithTag("film_input").performTextInput("1 dakikalık belgesel")
        compose.onNodeWithTag("film_choice_Görüntü").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(shows("720p · 60 sn ≈ 4,17 $") && shows("360p · 60 sn ≈ 1,39 $") && shows("1080p · 60 sn ≈ 6,26 $"))
        assertTrue(shows("Gemini API anahtarından ödenir"))
        compose.onNodeWithText("Gerçekçi çekim").performClick()
        compose.onNodeWithContentDescription("Videoyu yap").performClick()
        until { jobs.isNotEmpty() }
        val film = jobs.single().getJSONObject("film")
        assertEquals(60, film.getInt("seconds"))
        assertEquals("720p", film.getJSONObject("footage").getString("resolution"))
    }

    @Test
    fun withoutAGeminiKeyOnlyWhatIsPossibleCanBeChosen() {
        canFilm = false
        open()
        compose.onNodeWithTag("film_choice_Görüntü").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("film_choice_Görüntü_REAL").assertIsNotEnabled()
        assertTrue(shows("Gemini anahtarı ekle"))
        compose.onNodeWithTag("film_choice_Görüntü_FLOW").performClick()
        assertTrue(shows("Google Flow ile"))
    }

    @Test
    fun anOlderRunnerOffersNoFootage() {
        hasFootage = false
        open()
        assertTrue(shows("Biçim"))
        assertFalse(shows("Görüntü"))
    }

    @Test
    fun clipsFromFlowAreJoinedWithOneTap() {
        val films = open(FilmChat("film-flow", FilmWish(look = FilmWish.Look.FLOW), listOf(FilmChat.Line(true, "Bir tekne"), FilmChat.Line(false, "1. çekim"))))
        films.open = "film-flow"
        until { films.clipsOf("film-flow").size == 2 }
        assertTrue(shows("1. klip") && shows("2. klip") && shows("Klip ekle"))
        compose.onNodeWithTag("film_join").performScrollTo().performClick()
        until { jobs.isNotEmpty() }
        assertEquals("Klipler hazır, bu sırayla birleştir ve filmi tamamla.", jobs.single().getJSONObject("conversation").getString("message"))
        assertEquals("user", jobs.single().getJSONObject("film").getJSONObject("footage").getString("by"))
    }

    @Test
    fun deletingAsksFirst() {
        val films = open(FilmChat("film-a", FilmWish(), listOf(FilmChat.Line(true, "Suyu anlat"))))
        films.open = "film-a"
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Videoyu sil").performClick()
        assertTrue(shows("Galeriye kaydettiklerin kalır"))
        assertEquals("film-a", films.open)
        compose.onNodeWithText("Sil").performClick()
        until { films.open == null }
        assertTrue(films.items.isEmpty())
    }

    @Test
    fun fileNamesHoldNothingStrange() {
        assertEquals("Su Döngüsü 3 sahne.mp4", FilmFiles.fileName("Su Döngüsü: 3/sahne?"))
        assertEquals("Tessera.mp4", FilmFiles.fileName("//"))
        assertEquals("1:05", clock(65_400))
    }

    private companion object {
        const val WAIT_MS = 10_000L
        val FILMS =
            """{"ready":true,"films":[{"id":"film-a","title":"Su Döngüsü","width":1080,"height":1920,"createdAtMs":1,"versions":[
                {"n":1,"seconds":15.0,"bytes":2000000,"hasSound":true,"atMs":1,"wish":"x","costUsd":0.1},
                {"n":2,"seconds":15.0,"bytes":2100000,"hasSound":true,"atMs":2,"wish":"y","costUsd":0.05}]}],
                "tools":[{"name":"hyperframes","about":"HTML'den film"}],"skills":[{"name":"anidoodle","about":"Elle çizilmiş gibi"}]}"""
    }
}
