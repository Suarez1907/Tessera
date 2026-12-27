package com.suarez.coder.vps

import com.suarez.coder.vps.core.pictureOf
import com.suarez.coder.vps.film.FilmSpec
import com.suarez.coder.vps.film.FilmStudio
import com.suarez.coder.vps.film.VideoModel
import com.suarez.coder.vps.llm.Picture
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Base64
import java.util.Collections

/** Chats that make a film. A small script stands in for the engine; worktree, files, versions and the talk with the model are real. */
class FilmJobTest : ChatJobTestBase() {
    private lateinit var home: File

    /** What it says about a film is in the film itself. */
    private val engine =
        """
        #!/bin/bash
        out=.tessera/tmp/film; mkdir -p ${'$'}out
        echo "${'$'}*" >> "${'$'}STUDIO/calls.log"
        case "${'$'}1" in
          check)
            [ -f index.html ] || { echo "ERROR There is no index.html in this folder yet. It is the film."; echo "FAILED: 1 error"; exit 1; }
            if grep -q BROKEN index.html; then echo "ERROR #title is outside the frame at 2.0s"; echo "FAILED: 1 error"; exit 1; fi
            grep -q DULL index.html && echo "note  nothing moves between 2s and 6s"
            echo "OK: 1920x1080, 6 s";;
          shots)
            cp "${'$'}STUDIO/sheet.jpg" ${'$'}out/sheet.jpg
            echo "${'$'}out/sheet.jpg: the film at 0.2s, 3s, 5.8s. Look at it with read_file.";;
          join) mkdir -p assets/footage; cat ${'$'}2 ${'$'}3 | tr -d "'" > assets/footage/scene.mp4; head -c 6000000 /dev/zero >> assets/footage/scene.mp4; echo "assets/footage/scene.mp4: 1280x720, 24 fps, 15.96 s. Shots: 1 at 0, 2 at 8.";;
          lastframe) echo "end of ${'$'}(cat "${'$'}2")" > "${'$'}4";;
          render)
            if grep -q CRASHES index.html; then echo "the page crashed"; exit 1; fi
            echo 100 > ${'$'}out/progress
            cp index.html ${'$'}out/film.mp4; cp "${'$'}STUDIO/sheet.jpg" ${'$'}out/poster.jpg
            title=${'$'}(sed -n 's/.*<title>\(.*\)<.title>.*/\1/p' index.html)
            echo "{\"title\":\"${'$'}title\",\"width\":1920,\"height\":1080,\"seconds\":6,\"bytes\":7,\"hasSound\":false}" > ${'$'}out/film.json;;
        esac
        """.trimIndent() + "\n"

    @Before
    fun setUpStudio() {
        home = tmp.newFolder("studio").canonicalFile
        File(home, "tools/hyperframes/node_modules/hyperframes/dist").mkdirs()
        File(home, "tools/hyperframes/node_modules/hyperframes/dist/cli.js").writeText("")
        File(home, "tools/bin").mkdirs()
        File(home, "tools/film.txt").writeText(engine)
        check(ProcessBuilder("bash", "-c", "cp '$home/tools/film.txt' '$home/tools/bin/film' && chmod +x '$home/tools/bin/film'").start().waitFor() == 0)
        File(home, "tools/sheet.jpg").writeBytes(pictureOf(40, 20, format = "jpg"))
        File(home, "start/vendor").mkdirs()
        File(home, "start/vendor/gsap.min.js").writeText("// gsap\n")
        File(home, "skills/maps").mkdirs()
        File(home, "skills/maps/SKILL.md").writeText("---\nname: maps\ndescription: Films about places.\n---\nDraw the coast first.\n")
        studio = FilmStudio(home)
        film = FilmSpec(width = 1920, height = 1080, seconds = 6)
    }

    private val sees get() = binding("worker", "kimi-k3.1-pro")

    private fun page(
        title: String,
        body: String = "",
    ) = "<title>$title</title>\n$body\n"

    private fun write(
        title: String,
        body: String = "",
    ) = call("write_file", "path" to "index.html", "content" to page(title, body))

    private fun finish(words: String) = call("finish", "summary" to words)

    private fun engineCalls() = File(home, "tools/calls.log").takeIf { it.isFile }?.readLines().orEmpty()

    private fun VpsJobRegistry.Job.film(): JSONObject = end().getJSONObject("film")

    private fun stored(n: Int) = studio!!.films.file(chatId, "$n.mp4")?.readText()

    @Test
    fun aFilmIsLookedAtBeforeItIsRendered() {
        reply(write("Güneş"), finish("Güneş doğuyor."))
        reply(finish("Güneş doğuyor, 6 saniye."))

        val job = say("Güneşin doğuşunu anlat", sees)

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("Güneş doğuyor, 6 saniye.", job.end().getString("answer"))
        assertEquals("Güneş", job.film().getString("title"))
        assertEquals(page("Güneş"), stored(1))
        assertTrue("the poster too", studio!!.films.file(chatId, "1.jpg")!!.isFile)
        assertEquals(listOf("check", "shots", "check", "render"), engineCalls())

        val system = requests[0].getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(system, "You are the film studio" in system && "- maps: Films about places." in system)
        assertFalse("nothing about code and pull requests", "pull request" in system || "Gradle" in system)
        assertTrue("what the user chose", "1920 x 1080, about 6 seconds" in messages(requests[0]).last())
        val shown = requests[1].getJSONArray("messages").let { it.getJSONObject(it.length() - 1) }
        assertTrue("the frames follow the rejection: $shown", "image_url" in shown.toString() && "0.2s, 3s, 5.8s" in shown.toString())
        assertEquals("the user sees them too", "0.2s, 3s, 5.8s", job.payloads("film_frames").single().getString("times"))
        assertNull("no pull request", pullRequest)
        assertTrue("nor a branch on GitHub", remoteBranches().single() == "main")
    }

    @Test
    fun aFilmThatDoesNotPlayGoesBackWithTheReason() {
        reply(write("Güneş", "BROKEN"), finish("Bitti."))
        reply(write("Güneş", "DULL"), finish("Bitti."))
        reply(write("Güneş", "better"), finish("Bitti."))
        reply(finish("Şimdi oldu."))

        val job = say("Güneşin doğuşunu anlat", sees)

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(lastOf(requests[1]), "#title is outside the frame at 2.0s" in lastOf(requests[1]))
        assertTrue("what the check only wonders about comes with the frames", "nothing moves between 2s and 6s" in messages(requests[2]).takeLast(2).toString())
        assertEquals(page("Güneş", "better"), stored(1))
        assertEquals("a changed film is looked at again, but not for ever", 2, engineCalls().count { it == "shots" })
    }

    @Test
    fun aRenderThatFailsIsRepaired() {
        reply(write("Güneş", "CRASHES"), finish("Bitti."))
        reply(finish("Bitti."))
        reply(write("Güneş"), finish("Bitti."))
        reply(finish("Oldu."))

        val job = say("Güneşin doğuşunu anlat", sees)

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(lastOf(requests[2]), "the page crashed" in lastOf(requests[2]))
        assertEquals(1, job.film().getJSONArray("versions").length())
    }

    @Test
    fun theNextMessageChangesTheFilmAndAnEarlierVersionCanBeTakenUpAgain() {
        reply(write("Mavi"), finish("Mavi."))
        reply(finish("Mavi."))
        say("Bir film yap", sees)
        reply(call("read_file", "path" to "index.html"))
        reply(call("edit_file", "path" to "index.html", "old_string" to "Mavi", "new_string" to "Kırmızı"), finish("Kırmızı."))
        reply(finish("Kırmızı oldu."))

        val second = say("Kırmızı olsun", sees)

        assertEquals(second.trace(), "completed", second.status)
        assertEquals(page("Kırmızı"), stored(2))
        assertFalse("the note is about a film", "not delivered" in messages(requests[2]).toString())
        assertEquals("the conversation is repeated as it was", messages(requests[1]).first(), messages(requests[2]).first())

        film = film!!.copy(from = 1)
        reply(call("read_file", "path" to "index.html"))
        reply(call("edit_file", "path" to "index.html", "old_string" to "Mavi", "new_string" to "Mavi gece"), finish("Gece."))
        reply(finish("Mavi gece."))
        val third = say("İlk hâline dön, gece olsun", sees)

        assertEquals(third.trace(), "completed", third.status)
        assertEquals(page("Mavi gece"), stored(3))
        assertEquals(listOf(1, 2, 3), third.film().getJSONArray("versions").let { v -> (0 until v.length()).map { v.getJSONObject(it).getInt("n") } })
        assertTrue("version 1" in messages(requests[5]).last())
    }

    @Test
    fun aQuestionAboutTheFilmIsOnlyAnswered() {
        reply(write("Mavi"), finish("Mavi."))
        reply(finish("Mavi."))
        say("Bir film yap", sees)
        reply(text = "Altı saniye.")

        val job = say("Kaç saniye oldu?", sees)

        assertEquals("Altı saniye.", job.end().getString("answer"))
        assertFalse(job.end().has("film"))
        assertEquals(1, studio!!.films.film(chatId)!!.versions.size)
    }

    @Test
    fun picturesOfTheUserBecomeFilesOfTheFilm() {
        val bytes = pictureOf(40, 20)
        attached = listOf(Picture("image/png", Base64.getEncoder().encodeToString(bytes)))
        reply(call("run_shell", "command" to "cp assets/user-1.png .tessera/tmp/copy.png && wc -c < assets/user-1.png"))
        reply(write("Logo", "<img src=assets/user-1.png>"), finish("Logo."))
        reply(finish("Logo."))

        val job = say("Logomu canlandır", sees)

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(messages(requests[0]).toString(), "assets/user-1.png (40 x 20)" in messages(requests[0]).toString())
        assertTrue(lastOf(requests[1]), "${bytes.size}" in lastOf(requests[1]))
    }

    @Test
    fun aWorkerWithoutRoomShowsWhatItHas() {
        maxTurns = 2
        reply(write("Güneş"))
        reply(call("read_file", "path" to "index.html"))
        reply(text = "Film kaba hâliyle hazır, renkler eksik.")

        val job = say("Güneşin doğuşunu anlat", sees)

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(page("Güneş"), stored(1))
        assertTrue(job.end().getString("answer"), "Devam et" in job.end().getString("answer"))
    }

    @Test
    fun goingBackTakesTheFilmBackToo() {
        reply(write("Mavi"), finish("Mavi."))
        reply(finish("Mavi."))
        say("Bir film yap", sees)
        reply(write("Kırmızı"), finish("Kırmızı."))
        reply(finish("Kırmızı."))
        say("Kırmızı olsun", sees)

        val back = goBackTo("Kırmızı olsun")!!
        assertEquals("Filmin dosyaları o anki hâline döndü", back.end().getString("answer"))
        wentBack = null
        reply(call("run_shell", "command" to "cat index.html"))
        reply(text = "Mavi.")
        say("Hangi renkte?", sees)

        assertTrue(lastOf(requests.last()), "Mavi" in lastOf(requests.last()))
    }

    @Test
    fun aMachineWithoutTheStudioSaysSo() {
        studio = null
        val job = say("Bir film yap", sees)

        assertEquals("error", job.status)
        assertTrue(job.trace(), "film stüdyosu kurulu değil" in job.trace())
    }

    @Test
    fun aRequestForAFilmNeedsNoRepository() {
        val request =
            JSONObject()
                .put("prompt", "Bir film yap")
                .put("conversation", JSONObject().put("id", "chat-7").put("message", "Bir film yap"))
                .put("film", JSONObject().put("width", 1081).put("height", 1920).put("seconds", 900).put("sound", "voice").put("fps", 7))
                .put("modelBindings", JSONArray())
        val spec = VpsJobSpec.fromJson(request, "job-1") { null }

        assertEquals(FilmStudio.REPO, spec.repo)
        assertEquals("film/chat-7", spec.newBranch)
        assertEquals(FilmSpec(width = 1080, height = 1920, seconds = 180, sound = FilmSpec.Sound.VOICE), spec.film)
        assertEquals("[studio] The user chose: 1080 x 1920, about 180 seconds, with a narrator, music under the voice.", spec.film!!.describe())
    }

    private fun lastOf(request: JSONObject) = messages(request).last()

    /** Pretends to be Google: every clip says which prompt it was made from. */
    private fun google(answer: (JSONObject) -> MockResponse): MockWebServer =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        shots += request.path!!
                        return if (request.method == "GET") MockResponse().setBody("{}") else answer(JSONObject(request.body.readUtf8()))
                    }
                }
            start()
        }

    private val shots = Collections.synchronizedList(ArrayList<String>())

    private fun footageKey(google: MockWebServer) = VpsModelBinding(role = "footage", provider = "gemini", model = "gemini-omni-1.2-flash", baseUrl = google.url("/v1beta").toString(), apiKey = "google-secret-key")

    @Test
    fun aRealLookingFilmIsShotInOneChain() {
        film = film!!.copy(seconds = 16, footage = VideoModel.Quality.DRAFT)
        val asked = Collections.synchronizedList(ArrayList<String>())
        val google =
            google { body ->
                asked += body.toString()
                MockResponse().setBody("""{"steps":[{"type":"model_output","content":[{"type":"video","data":"${Base64.getEncoder().encodeToString("clip ${asked.size}\n".toByteArray())}"}]}]}""")
            }
        val twoShots = """[{"prompt":"A boat leaves the harbour.","seconds":8},{"prompt":"It passes the lighthouse.","seconds":8}]"""
        reply(call("shoot_footage", "name" to "scene", "look" to "Dawn, 35 mm.", "shots" to JSONArray(twoShots)))
        reply(write("Tekne", "<video src=assets/footage/scene.mp4>"), finish("Tekne açılıyor."))
        reply(finish("Tekne açılıyor."))

        val job = say("Bir teknenin yola çıkışı", sees, footageKey(google))
        google.shutdown()

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(2, asked.size)
        val first = JSONObject(asked[1]).getJSONArray("input").getJSONObject(0)
        assertEquals("the second shot begins where the first ended", "end of clip 1\n", String(Base64.getDecoder().decode(first.getString("data"))))
        assertTrue(messages(requests[0]).last(), "at most 20 s for this message" in messages(requests[0]).last())
        assertTrue(lastOf(requests[1]), "Shots: 1 at 0, 2 at 8." in lastOf(requests[1]))
        assertEquals(listOf("0/2", "1/2", "2/2"), job.payloads("film_step").filter { it.optString("step") == "shoot" }.map { "${it.getInt("done")}/${it.getInt("all")}" })
        val cost = job.film().getJSONArray("versions").getJSONObject(0).getDouble("costUsd")
        assertTrue("the footage is part of the cost: $cost", cost >= 16 * 0.0232)
        assertFalse("the key stays here", "google-secret-key" in requests.toString() || "google-secret-key" in job.trace())

        // The large file is part of the version, so the next message still has it.
        film = film!!.copy(footage = null)
        reply(call("run_shell", "command" to "wc -c < assets/footage/scene.mp4"))
        reply(text = "Duruyor.")
        say("Sahne duruyor mu?", sees)
        assertTrue(lastOf(requests.last()), lastOf(requests.last()).contains(Regex("60000\\d\\d")))
    }

    @Test
    fun aRefusedGoogleKeyEndsTheJobBeforeItCostsAnything() {
        film = film!!.copy(footage = VideoModel.Quality.GOOD)
        val none = say("Bir tekne", sees)
        assertEquals("error", none.status)
        assertTrue(none.trace(), "Gemini anahtarı gerekiyor" in none.trace())

        val google = MockWebServer().apply { enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"API key not valid."}}""")) }
        val refused = say("Bir tekne", sees, footageKey(google))
        google.shutdown()
        assertEquals("error", refused.status)
        assertTrue(refused.trace(), "Google, Gemini anahtarını kabul etmedi." in refused.trace())
        assertTrue("the worker was not asked", requests.isEmpty())
    }

    @Test
    fun aKeyWithoutPaymentEndsTheJobInTheMiddle() {
        film = film!!.copy(footage = VideoModel.Quality.GOOD)
        val google = google { MockResponse().setResponseCode(429).setBody("""{"error":{"message":"Quota exceeded: free_tier_requests, limit: 0"}}""") }
        reply(call("shoot_footage", "name" to "scene", "shots" to JSONArray("""[{"prompt":"A boat.","seconds":6}]""")))
        val job = say("Bir tekne", sees, footageKey(google))
        google.shutdown()
        assertEquals("error", job.status)
        assertTrue(job.trace(), "ödeme açık değil" in job.trace())
        assertEquals(1, requests.size)

        film = film!!.copy(footage = null)
        reply(text = "Çizerek yapabilirim.")
        assertEquals("the chat goes on", "completed", say("Peki ne yapabilirsin?", sees).status)
    }

    @Test
    fun clipsThatTheUserAddedAreFilesOfTheFilm() {
        film = film!!.copy(isFilmedByUser = true)
        reply(text = "1. çekim, 8 sn.")
        say("Bir teknenin yola çıkışı", sees)
        assertTrue(messages(requests[0]).last(), "Google Flow" in messages(requests[0]).last())
        val clip = byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray() + ByteArray(20)
        repeat(2) { studio!!.clips.add(chatId, clip.inputStream()) }
        reply(call("run_shell", "command" to "film join assets/clips/clip-1.mp4 assets/clips/clip-2.mp4 -o assets/footage/scene"))
        reply(write("Tekne", "<video src=assets/footage/scene.mp4>"), finish("Hazır."))
        reply(finish("Hazır."))

        val job = say("Klipler hazır", sees)

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(messages(requests[1]).last(), "in the order they came: assets/clips/clip-1.mp4, assets/clips/clip-2.mp4" in messages(requests[1]).last())
        assertTrue(lastOf(requests[2]), "assets/footage/scene.mp4: 1280x720" in lastOf(requests[2]))
        reply(text = "Evet.")
        say("Güzel mi?", sees)
        assertFalse("they are told of once", "The user added clips" in messages(requests.last()).last())
    }
}
