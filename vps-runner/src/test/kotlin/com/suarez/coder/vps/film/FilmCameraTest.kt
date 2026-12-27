package com.suarez.coder.vps.film

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.Collections

/** A clip of the pretended model says what it was made from, and its last frame which clip it ends, so a chain can be followed. */
class FilmCameraTest {
    @get:Rule val tmp = TemporaryFolder()
    private val google = MockWebServer()
    private val asked = Collections.synchronizedList(ArrayList<JSONObject>())
    private val commands = Collections.synchronizedList(ArrayList<String>())
    private val steps = Collections.synchronizedList(ArrayList<String>())
    private var paid = 0.0
    private val folder by lazy { tmp.newFolder("film") }
    private val takes by lazy { tmp.newFolder("takes") }

    @Before
    fun start() {
        google.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = JSONObject(request.body.readUtf8())
                    asked += body
                    val said = promptOf(body)
                    if ("FORBIDDEN" in said) return MockResponse().setBody("""{"steps":[{"type":"model_output","content":[{"type":"text","text":"Not this."}]}]}""")
                    if ("UNPAID" in said) return MockResponse().setResponseCode(429).setBody("""{"error":{"message":"free_tier limit: 0"}}""")
                    val clip = shotOf(body) + firstOf(body)?.let { " after ($it)" }.orEmpty()
                    val data = Base64.getEncoder().encodeToString(clip.toByteArray())
                    return MockResponse().setBody("""{"steps":[{"type":"model_output","content":[{"type":"video","data":"$data"}]}]}""")
                }
            }
        google.start()
    }

    @After fun stop() = google.shutdown()

    private fun inputs(body: JSONObject) = body.getJSONArray("input").let { list -> (0 until list.length()).map { list.getJSONObject(it) } }

    private fun promptOf(body: JSONObject) = inputs(body).single { it.getString("type") == "text" }.getString("text")

    /** The line that the test wrote. */
    private fun shotOf(body: JSONObject) = promptOf(body).lines().first { "attached" !in it }

    private fun firstOf(body: JSONObject) = inputs(body).firstOrNull { it.getString("type") == "image" }?.let { String(Base64.getDecoder().decode(it.getString("data"))) }

    /** What the picture says that the clip with [prompt] began with. */
    private fun beganWith(prompt: String) = firstOf(asked.single { shotOf(it) == prompt })

    private fun camera(wish: FilmSpec = FilmSpec(1920, 1080, seconds = 40, footage = VideoModel.Quality.DRAFT)) =
        FilmCamera(
            folder,
            wish,
            VideoModel(google.url("/").toString(), "key") {},
            takes,
            studio = { command ->
                commands += command
                val paths = Regex("'([^']+)'").findAll(command).map { it.groupValues[1] }.toList()
                if ("lastframe" in command) File(paths[1]).writeText("end of ${File(paths[0]).readText()}")
                0 to "assets/footage/scene.mp4: 640x360"
            },
            paid = { _, usd -> synchronized(this) { paid += usd } },
            progress = { done, all -> steps += "$done/$all" },
        )

    private fun shot(
        prompt: String,
        seconds: Int = 8,
        start: String? = null,
    ) = JSONObject().put("prompt", prompt).put("seconds", seconds).putOpt("start", start)

    private fun args(
        vararg shots: JSONObject,
        look: String = "",
    ) = JSONObject().put("name", "Scene").put("look", look).put("shots", JSONArray(shots.toList()))

    private fun joined() = commands.last { "film join" in it }.let { c -> Regex("'([^']+\\.mp4)'").findAll(c).map { File(it.groupValues[1]).readText() }.toList() }

    @Test
    fun everyShotBeginsWithTheLastFrameOfTheOneBefore() {
        val said = camera().use(args(shot("One"), shot("Two"), shot("Three", start = "cut"), shot("Four"), look = "A red coat."))

        assertEquals(null, beganWith("One"))
        assertEquals("end of One", beganWith("Two"))
        assertEquals("a cut begins anew", null, beganWith("Three"))
        assertEquals("end of Three", beganWith("Four"))
        assertEquals("in the order of the film, whatever was ready first", listOf("One", "Two after (end of One)", "Three", "Four after (end of Three)"), joined())
        assertTrue(commands.last(), commands.last().endsWith("-o assets/footage/scene --cuts 3"))
        assertTrue(asked.all { "Always the same: A red coat." in promptOf(it) && "One single continuous shot" in promptOf(it) })
        assertEquals(32 * 0.0232, paid, 1e-9)
        assertTrue(said, "18 s may still be filmed" in said)
        assertEquals("4/4", steps.last())
    }

    @Test
    fun onlyWhatChangedIsPaidForAgain() {
        camera().use(args(shot("One"), shot("Two"), shot("Three")))
        asked.clear()
        camera().use(args(shot("One"), shot("Two"), shot("Three, slower")))
        assertEquals(1, asked.size)
        assertEquals("end of Two after (end of One)", beganWith("Three, slower"))
        asked.clear()
        camera().use(args(shot("One, at night"), shot("Two"), shot("Three")))
        assertEquals("what goes on from a new shot is new too", 3, asked.size)
    }

    @Test
    fun oneRefusedShotDoesNotTakeTheOthersWithIt() {
        val problem = assertThrows(IOException::class.java) { camera().use(args(shot("One"), shot("FORBIDDEN"), shot("Three", start = "cut"))) }
        assertTrue(problem.message, "Shot 2:" in problem.message!! && "Not this." in problem.message!! && "2 of 3 shots are filmed and kept" in problem.message!!)
        asked.clear()
        camera().use(args(shot("One"), shot("Two"), shot("Three", start = "cut")))
        assertEquals(1, asked.size)
    }

    @Test
    fun theUserPaysForNoMoreThanWasSaid() {
        val wish = FilmSpec(1920, 1080, seconds = 16, footage = VideoModel.Quality.GOOD)
        assertEquals(20, FilmCamera.secondsOf(wish))
        assertEquals(20 * 0.0695, FilmCamera.usdOf(wish), 1e-9)
        val camera = camera(wish.copy(footage = VideoModel.Quality.DRAFT))
        val problem = assertThrows(IOException::class.java) { camera.use(args(shot("One"), shot("Two"), shot("Three"))) }
        assertTrue(problem.message, "more than the 20 s" in problem.message!! && "4 s are left" in problem.message!!)
        assertEquals(2, asked.size)
        camera.use(args(shot("One"), shot("Two"), shot("Three", seconds = 4)))
        assertEquals(3, asked.size)
        assertEquals("a film that is drawn costs none of this", 0.0, FilmCamera.usdOf(FilmSpec()), 0.0)
    }

    @Test
    fun aShotCanBeginWithAPictureOfTheUser() {
        File(folder, "assets").mkdirs()
        File(folder, "assets/user-1.jpg").writeText("my cat")
        camera().use(args(shot("One", start = "assets/user-1.jpg")))
        assertEquals("my cat", beganWith("One"))
        File(tmp.root, "secret.jpg").writeText("x")
        for (path in listOf("../secret.jpg", "assets/none.png", "index.html")) {
            assertThrows(IOException::class.java) { camera().use(args(shot("Two", start = path))) }
        }
        assertEquals(1, asked.size)
    }

    @Test
    fun aKeyWithoutPaymentEndsTheJob() {
        assertThrows(VideoModel.NoAccess::class.java) { camera().use(args(shot("UNPAID"))) }
    }

    @Test
    fun whatWeakModelsWriteIsUnderstood() {
        val shots = """[{"description":"One","duration":2},{"text":"Two","seconds":99}]"""
        camera(FilmSpec(1080, 1920, seconds = 40, footage = VideoModel.Quality.DRAFT)).use(JSONObject().put("shots", shots))
        val formats = asked.map { it.getJSONObject("response_format") }
        assertEquals(listOf("3s", "15s"), formats.map { it.getString("duration") })
        assertTrue(formats.all { it.getString("aspect_ratio") == "9:16" })
        assertFalse(steps.isEmpty())
        assertThrows(IOException::class.java) { camera().use(JSONObject()) }
    }
}
