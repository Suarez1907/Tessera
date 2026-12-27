package com.suarez.coder.vps.film

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import kotlin.concurrent.thread

/** Answers have the shape that Google's own pages describe. */
class VideoModelTest {
    @get:Rule val tmp = TemporaryFolder()
    private val google = MockWebServer()
    private val asked = ArrayList<RecordedRequest>()
    private val pauses = ArrayList<Long>()
    private var answers = ArrayDeque<MockResponse>()

    @Before
    fun start() {
        google.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    synchronized(asked) {
                        asked += request
                        answers.removeFirst()
                    }
            }
        google.start()
    }

    @After fun stop() = google.shutdown()

    private val model by lazy { VideoModel(google.url("/v1beta/openai").toString(), "key-1") { pauses += it } }
    private val clip get() = File(tmp.root, "takes/a.mp4")

    private fun take(
        quality: VideoModel.Quality = VideoModel.Quality.DRAFT,
        first: File? = null,
    ) = VideoModel.Take("A boat at sea.", 8, isTall = false, quality, first)

    private fun json(
        text: String,
        code: Int = 200,
    ) = MockResponse().setResponseCode(code).setBody(text)

    private fun video(part: String) = json("""{"status":"completed","steps":[{"type":"thought"},{"type":"model_output","content":[{"type":"video","mime_type":"video/mp4",$part}]}]}""")

    private fun refused(
        code: Int,
        why: String,
    ) = json("""{"error":{"code":$code,"message":"$why"}}""", code)

    @Test
    fun aSmallClipComesWithTheAnswer() {
        answers += video(""""data":"${Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))}"""")

        model.film(take(), clip)

        assertArrayEquals(byteArrayOf(1, 2, 3), clip.readBytes())
        val request = asked.single()
        assertEquals("only the host of the address counts", "/v1beta/interactions", request.path)
        assertEquals("key-1", request.getHeader("x-goog-api-key"))
        val body = JSONObject(request.body.readUtf8())
        assertEquals("gemini-omni-1.2-flash", body.getString("model"))
        assertEquals("""{"type":"video","aspect_ratio":"16:9","resolution":"360p","duration":"8s"}""".let(::JSONObject).toString(), body.getJSONObject("response_format").toString())
        assertEquals("A boat at sea.", body.getJSONArray("input").getJSONObject(0).getString("text"))
        assertFalse("nothing is kept at Google that need not be", body.getBoolean("store"))
    }

    @Test
    fun aLargeClipIsFetchedWhenItIsReady() {
        answers += video(""""uri":"https://generativelanguage.googleapis.com/v1beta/files/abc-1:download?alt=media"""")
        answers += json("""{"name":"files/abc-1","state":"PROCESSING"}""")
        answers += json("""{"name":"files/abc-1","state":"ACTIVE"}""")
        answers += MockResponse().setBody(Buffer().write(byteArrayOf(7, 8)))
        val first = File(tmp.root, "last.png").apply { writeBytes(byteArrayOf(9)) }

        model.film(take(VideoModel.Quality.GOOD, first), clip)

        assertArrayEquals(byteArrayOf(7, 8), clip.readBytes())
        val body = JSONObject(asked[0].body.readUtf8())
        assertEquals("uri", body.getJSONObject("response_format").getString("delivery"))
        assertTrue("without that there is no address", body.getBoolean("store"))
        val picture = body.getJSONArray("input").getJSONObject(0)
        assertEquals("image/png", picture.getString("mime_type"))
        assertEquals("CQ==", picture.getString("data"))
        assertEquals("image_to_video", body.getJSONObject("generation_config").getJSONObject("video_config").getString("task"))
        assertEquals("/v1beta/files/abc-1:download?alt=media", asked.last().path)
        assertEquals(1, pauses.size)
    }

    @Test
    fun aBusyModelIsAskedAgainButNotForEver() {
        answers += refused(429, "Too many requests").setHeader("Retry-After", "7")
        answers += refused(503, "Overloaded")
        answers += video(""""data":"AQ=="""")

        model.film(take(), clip)

        assertEquals(listOf(7_000L, 30_000L), pauses)
        repeat(4) { answers += refused(503, "Overloaded") }
        val problem = assertThrows(IOException::class.java) { model.film(take(), File(tmp.root, "b.mp4")) }
        assertTrue(problem.message, "503" in problem.message!!)
        assertFalse(File(tmp.root, "b.mp4").exists())
    }

    @Test
    fun anAccountThatCannotBeUsedIsSaidInPlainWords() {
        fun saying(answer: MockResponse): String {
            answers += answer
            return assertThrows(VideoModel.NoAccess::class.java) { model.film(take(), clip) }.message!!
        }
        assertTrue(saying(refused(400, "API key not valid. Please pass a valid API key.")).startsWith("Google, Gemini anahtarını kabul etmedi."))
        assertTrue("a free key is no reason to wait", saying(refused(429, "Quota exceeded for metric free_tier_requests, limit: 0")).startsWith("Bu Gemini anahtarında ödeme açık değil."))
        assertTrue("[key]" in saying(refused(403, "The key key-1 is blocked")))
        assertTrue(pauses.isEmpty())
        answers += refused(404, "models/gemini-omni-1.2-flash is not found")
        assertThrows(VideoModel.NoAccess::class.java) { model.checkKey() }
        answers += refused(500, "Internal error")
        model.checkKey()
    }

    @Test
    fun aRefusedShotSaysWhy() {
        answers += json("""{"status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"I can't show this person."}]}]}""")
        val problem = assertThrows(IOException::class.java) { model.film(take(), clip) }
        assertTrue(problem.message, "I can't show this person." in problem.message!!)
        assertFalse(problem is VideoModel.NoAccess)
    }

    @Test
    fun aStoppedJobEndsTheCall() {
        answers += MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        var ended: Throwable? = null
        val job = thread { ended = runCatching { model.film(take(), clip) }.exceptionOrNull() }
        while (synchronized(asked) { asked.isEmpty() }) Thread.sleep(10)
        job.interrupt()
        job.join(5_000)
        assertTrue("$ended", ended is InterruptedException)
    }
}
