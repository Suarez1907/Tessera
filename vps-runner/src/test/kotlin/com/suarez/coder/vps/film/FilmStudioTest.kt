package com.suarez.coder.vps.film

import com.suarez.coder.vps.VpsHttpServer
import com.suarez.coder.vps.VpsWheelJobRunner
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FilmStudioTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val home by lazy { tmp.newFolder("studio") }
    private var now = 1_000L

    private fun rendered(
        title: String,
        content: String = "film",
    ): File =
        tmp.newFolder().apply {
            File(this, "film.mp4").writeText(content)
            File(this, "poster.jpg").writeText("poster")
            File(this, "film.json").writeText(JSONObject().put("title", title).put("width", 1080).put("height", 1920).put("seconds", 8.5).put("bytes", content.length).put("hasSound", true).toString())
        }

    private fun FilmStore.make(
        id: String,
        title: String,
        content: String = "film",
    ) = publish(id, rendered(title, content), "tree", " Bir film yap\nkısa olsun ", "job-1", 0.02).also { now += 1_000 }

    @Test
    fun aFilmKeepsItsLastVersions() {
        val store = FilmStore(home) { now }
        repeat(10) { store.make("chat-1", "Deneme", "film ${it + 1}") }

        val film = store.film("chat-1")!!
        assertEquals((3..10).toList(), film.versions.map { it.n })
        assertEquals(1_000L, film.createdAtMs)
        assertNull("old files go", store.file("chat-1", "2.mp4"))
        assertEquals("film 10", store.file("chat-1", "10.mp4")!!.readText())
        assertEquals("Bir film yap\nkısa olsun", film.newest!!.wish)
        assertTrue(film.newest!!.hasSound)
    }

    @Test
    fun theNewestFilmStandsFirstAndABrokenOneIsLeftOut() {
        val store = FilmStore(home) { now }
        store.make("chat-1", "Eski")
        store.make("chat-2", "Yeni")
        store.make("chat-1", "")
        File(home, "chat-3").mkdirs()
        File(home, "chat-3/film.json").writeText("{")

        assertEquals(listOf("chat-1", "chat-2"), store.films().map { it.id })
        assertEquals("without a new title the old one stays", "Eski", store.film("chat-1")!!.title)
        assertTrue(store.delete("chat-1"))
        assertFalse(store.delete("chat-1"))
        assertFalse(store.delete(".."))
        assertNull(store.file("..", "1.mp4"))
        assertNull(store.file("chat-2", "../film.json"))
    }

    @Test
    fun clipsKeepTheOrderTheyCameIn() {
        val clips = FilmClips(tmp.newFolder("footage")) { now }

        fun add(content: String) = clips.add("film-1", content.byteInputStream(Charsets.ISO_8859_1)).name
        assertEquals("clip-1.mp4", add(MP4))
        assertEquals("clip-2.mov", add("0000ftypqt  0000"))
        assertEquals("clip-3.webm", add("\u001A\u0045\u00DF\u00A3 and the rest of it"))
        assertTrue(clips.remove("film-1", "clip-1.mp4"))
        assertFalse(clips.remove("film-1", "../film-1/clips/clip-2.mov"))
        assertEquals("a number is not used twice while a later clip is there", "clip-4.mp4", add(MP4))
        repeat(7) { add(MP4) }
        assertEquals("ten comes after nine", listOf("clip-9.mp4", "clip-10.mp4", "clip-11.mp4"), clips.of("film-1").map { it.name }.takeLast(3))
        assertThrows(java.io.IOException::class.java) { add("<html>not a video</html>") }
        assertThrows(IllegalArgumentException::class.java) { clips.of("..") }
        assertEquals("nothing is left of what was refused", clips.of("film-1").size, clips.of("film-1").first().parentFile.list()!!.size)
    }

    @Test
    fun footageOfOldFilmsGoes() {
        val home = tmp.newFolder("footage")
        val clips = FilmClips(home) { now }
        val old = clips.add("film-old", MP4.byteInputStream())
        clips.add("film-new", MP4.byteInputStream())
        now = System.currentTimeMillis()
        old.setLastModified(now - 31L * 24 * 60 * 60 * 1000)
        clips.forgetOld()
        assertEquals(listOf("film-new"), home.list()!!.toList())
    }

    @Test
    fun theServerShowsTheFilms() {
        val studio = FilmStudio(home)
        File(home, "tools/hyperframes/node_modules/hyperframes/dist").mkdirs()
        File(home, "tools/hyperframes/node_modules/hyperframes/dist/cli.js").writeText("")
        File(home, "tools/voice").mkdirs()
        File(home, "tools/voice/ABOUT").writeText("Türkçe anlatıcılar")
        File(home, "skills/maps").mkdirs()
        File(home, "skills/maps/SKILL.md").writeText("---\nname: maps\ndescription: Films about places.\n---\n")
        File(home, "skills/maps/ABOUT").writeText("Haritalı filmler")
        File(home, "skills/looks").mkdirs()
        File(home, "skills/looks/SKILL.md").writeText("---\nname: looks\ndescription: Looks for films that earn nothing.\nnamed-only: true\n---\n")
        studio.putCommands()
        assertEquals("the model chooses only among these", listOf("- maps: Films about places."), studio.skillLines())
        assertEquals(listOf("looks"), studio.namedSkills())
        studio.films.make("chat-1", "Deneme", "0123456789")
        val engine = VpsWheelJobRunner(workspacesRoot = tmp.newFolder("worktrees"), envProvider = { null })
        val server = VpsHttpServer(requestedPort = 0, token = "admin", readToken = "read", engine = engine, envProvider = { null }, toolWorkspacesRoot = tmp.newFolder("server"), studio = studio)
        server.start()
        try {
            val http = OkHttpClient()

            fun ask(
                path: String,
                method: String = "GET",
                token: String = "read",
                body: String? = null,
            ) = http.newCall(Request.Builder().url("http://127.0.0.1:${server.port}$path").header("Authorization", "Bearer $token").method(method, body?.toRequestBody()).build()).execute()

            val list = ask("/v2/films").use { JSONObject(it.body!!.string()) }
            assertTrue(list.toString(), list.getBoolean("ready"))
            assertEquals("Deneme", list.getJSONArray("films").getJSONObject(0).getString("title"))
            assertEquals("Türkçe anlatıcılar", list.getJSONArray("tools").getJSONObject(0).getString("about"))
            assertEquals("Haritalı filmler", list.getJSONArray("skills").getJSONObject(1).getString("about"))
            ask("/v2/films/chat-1/1.mp4").use {
                assertEquals("video/mp4", it.header("Content-Type"))
                assertArrayEquals("0123456789".toByteArray(), it.body!!.bytes())
            }
            assertEquals(404, ask("/v2/films/chat-1/2.mp4").use { it.code })
            assertEquals("someone who may only read deletes nothing", 401, ask("/v2/films/chat-1", "DELETE").use { it.code })
            assertEquals(400, ask("/v2/jobs", "POST", "admin", """{"film":{},"prompt":"Bir film yap"}""").use { it.code })
            assertTrue("the app offers footage only when the server says so", list.getBoolean("footage"))
            assertEquals("someone who may only read adds nothing", 401, ask("/v2/films/chat-1/clips", "POST", body = MP4).use { it.code })
            ask("/v2/films/chat-1/clips", "POST", "admin", MP4).close()
            val clips = ask("/v2/films/chat-1/clips", "POST", "admin", MP4).use { JSONObject(it.body!!.string()).getJSONArray("clips") }
            assertEquals(listOf("clip-1.mp4", "clip-2.mp4"), clips.map { (it as JSONObject).getString("name") })
            ask("/v2/films/chat-1/clips", "POST", "admin", "just some words").use {
                assertEquals(400, it.code)
                assertTrue(JSONObject(it.body!!.string()).getString("error").startsWith("Bu dosya bir video değil."))
            }
            assertEquals(200, ask("/v2/films/chat-1/clips/clip-1.mp4", "DELETE", "admin").use { it.code })
            assertEquals(1, ask("/v2/films/chat-1/clips").use { JSONObject(it.body!!.string()).getJSONArray("clips").length() })
            assertEquals(200, ask("/v2/films/chat-1", "DELETE", "admin").use { it.code })
            assertTrue("its clips go with it", studio.clips.of("chat-1").isEmpty())
            assertEquals(404, ask("/v2/films/chat-1/1.mp4").use { it.code })
        } finally {
            server.stop()
        }
    }

    @Test
    fun theCommandsComeWithTheRunner() {
        val studio = FilmStudio(home)
        studio.putCommands()
        assertFalse("nothing without the engine", File(home, "tools/bin/film").exists())
        File(home, "tools/hyperframes/node_modules/hyperframes/dist").mkdirs()
        File(home, "tools/hyperframes/node_modules/hyperframes/dist/cli.js").writeText("")
        studio.putCommands()

        val help = ProcessBuilder(File(home, "tools/bin/film").path, "help").redirectErrorStream(true).start()
        val text = help.inputStream.bufferedReader().readText()
        assertEquals(text, 0, help.waitFor())
        for (command in Regex("film (check|shots|render|say|voices|music|sfx|blocks|add|skill)").findAll(FilmPrompt.system("x", listOf("- maps: x"))).map { it.value }.toSet()) assertTrue(command, command in text)
    }

    private companion object {
        /** The first bytes of an MP4 file. */
        const val MP4 = "0000ftypisom0000"
    }
}
