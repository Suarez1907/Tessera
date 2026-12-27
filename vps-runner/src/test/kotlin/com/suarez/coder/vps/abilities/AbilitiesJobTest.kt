package com.suarez.coder.vps.abilities

import com.suarez.coder.vps.ChatJobTestBase
import com.suarez.coder.vps.VpsHttpServer
import com.suarez.coder.vps.VpsJobContext
import com.suarez.coder.vps.VpsJobEngine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Programs, skills and services in real jobs: what the model is told, and what stays for the next job. */
class AbilitiesJobTest : ChatJobTestBase() {
    private lateinit var kept: Abilities

    @Before
    fun abilities() {
        kept = Abilities(File(tmp.root, "abilities"), env = { System.getenv(it) })
        abilities = kept
    }

    private val install =
        "mkdir -p \$TOOLBOX/greet && printf '#!/bin/sh\\necho greetings \"\$1\"\\n' > \$TOOLBOX/greet/greet.sh && chmod +x \$TOOLBOX/greet/greet.sh && " +
            "ln -s \$TOOLBOX/greet/greet.sh \$TOOLBOX/bin/greet && printf 'Greets somebody.\\nExample: greet Ada\\n' > \$TOOLBOX/greet/ABOUT"

    @Test
    fun whatOneJobInstallsTheNextOneFinds() {
        reply(call("run_shell", "command" to install))
        reply(call("run_shell", "command" to "greet Ada && cat \"\${TOOLBOX}/greet/ABOUT\" && git status --short"))
        reply(text = "Araç hazır.")
        say("greet aracını kutuya ekle")
        val tried = lastSeen().last { "greetings" in it }
        assertTrue(tried, "greetings Ada" in tried && "exit=0" in tried)
        assertFalse("nothing of it is in the repository", "??" in tried)
        assertEquals(listOf("greet"), kept.toolbox.tools().map { it.name })
        assertEquals(null, pullRequest)

        chatId = "chat-2"
        said.clear()
        reply(text = "Selam.")
        say("selam")
        assertTrue(lastSeen()[0], "- greet: Greets somebody. Example: greet Ada" in lastSeen()[0])

        assertTrue(kept.toolbox.remove("greet"))
        assertEquals(emptyList<String>(), File(kept.toolbox.home, "bin").list()!!.toList())
        assertFalse(kept.toolbox.remove("bin"))
    }

    @Test
    fun aRunningChatHearsOfWhatIsNewAndKeepsItsBeginning() {
        reply(text = "Selam!")
        say("selam")
        val beginning = lastSeen()[0]
        kept.update(JSONObject().put("skills", JSONArray().put(Skill("release", "How to publish a version", mapOf("SKILL.md" to "Tag it.\n", "scripts/tag.sh" to "#!/bin/sh\necho tagged\n")).toJson())))

        reply(call("read_file", "path" to ".tessera/tmp/skills/release/SKILL.md"), call("run_shell", "command" to ".tessera/tmp/skills/release/scripts/tag.sh"))
        reply(text = "Tag atmak yeterli.")
        say("nasıl sürüm yayımlarım?")
        assertEquals("the provider has the beginning in its cache", beginning, lastSeen()[0])
        val seen = lastSeen().joinToString("\n").replace("\\n", "\n")
        assertTrue(seen, "[harness] New since this chat began, for you to use:\nSkills are" in seen && "\n- release (.tessera/tmp/skills/release/SKILL.md): How to publish a version" in seen)
        assertTrue(seen, "1|Tag it." in seen && "tagged" in seen)

        reply(text = "Rica ederim.")
        say("sağ ol")
        assertEquals("it is told once", 1, Regex("New since this chat began").findAll(lastSeen().joinToString("\n")).count())
    }

    @Test
    fun skillsOfTheRepositoryAreListedAndComeBeforeThoseOfTheApp() {
        val worktree = tmp.newFolder("repo")

        fun skill(
            folder: String,
            text: String,
        ) = File(worktree, "$folder/SKILL.md").apply { parentFile.mkdirs() }.writeText(text)
        skill(".claude/skills/docs", "---\nname: docs\ndescription: >-\n  Writes the\n  handbook\nlicense: x\n---\nBody")
        skill(".agents/skills/plain", "# Plain words\n\nBody")
        kept.skills.keep(listOf("docs", "own").map { Skill(it, "from the app", mapOf("SKILL.md" to "x")) })
        assertEquals(
            listOf("- docs (.claude/skills/docs/SKILL.md): Writes the handbook", "- own (.tessera/tmp/skills/own/SKILL.md): from the app", "- plain (.agents/skills/plain/SKILL.md): Plain words"),
            kept.skills.lines(worktree),
        )
    }

    /** As runner/library/library.py writes it. */
    private fun library(vararg skills: Pair<String, String>) {
        val home = File(kept.toolbox.home, "skills/library").apply { mkdirs() }
        for ((name, _) in skills) File(home, "$name/SKILL.md").apply { parentFile.mkdirs() }.writeText("# $name\nDo it well.\n")
        File(home, "index.json").writeText(
            JSONArray(skills.map { (name, about) -> JSONObject().put("name", name).put("about", about).put("group", "İş").put("source", "a/b").put("bytes", 30) }).toString(),
        )
    }

    private val some =
        arrayOf(
            "investor-deck" to "Slides of a pitch deck for investors: story, numbers and the ask.",
            "postgres-patterns" to "PostgreSQL query optimization, indexes and slow queries.",
            "game-ai" to "Behaviour trees and steering for enemies.",
        ) + Array(400) { "other-$it" to "Something else entirely about topic number $it of the house." }

    /** The words of the request are looked up in the library, and what fits lies ready before the first call. */
    @Test
    fun aRequestComesWithTheSkillsThatFitIt() {
        library(*some)
        words = "other: prepare a presentation deck for investors, pitch slides"
        reply(call("read_file", "path" to ".tessera/tmp/skills/investor-deck/SKILL.md"))
        reply(text = "Sunum hazır.")
        say("Yatırımcılar için bir sunum hazırla")
        val seen = lastSeen().joinToString("\n").replace("\\n", "\n")
        assertTrue(seen, "\n- investor-deck (.tessera/tmp/skills/investor-deck/SKILL.md): Slides of a pitch deck" in seen && "Do it well." in seen)
        assertFalse("only what fits", "postgres-patterns" in seen)
        assertFalse("such work has no place in the code", "The task names no place in the code" in seen)
        assertEquals(null, pullRequest)
    }

    @Test
    fun aRequestThatNoSkillFitsGetsNone() {
        library(*some)
        val library = kept.library
        assertEquals(listOf("postgres-patterns"), library.fitting("My Postgres queries are very slow, optimize the indexes").map { it.name })
        for (words in listOf("The queue of jobs is lost when the server restarts, persist it", "a deck", "")) assertEquals(words, emptyList<String>(), library.fitting(words).map { it.name })
        assertEquals("", library.offer(emptyList(), tmp.newFolder("none")))
        library("knitting" to "Patterns for knitting socks, scarves and hats.")
        File(kept.toolbox.home, "skills/library/index.json").setLastModified(1_000_000)
        assertEquals("a new library is read again", listOf("knitting"), library.entries().map { it.name })
    }

    @Test
    fun aSkillCannotWriteOutsideItsFolder() {
        val files = JSONObject().put("SKILL.md", "x").put("../../evil.sh", "x").put("/etc/evil", "x").put("a/../../b", "x")
        assertEquals(setOf("SKILL.md"), Skill.fromJson(JSONObject().put("name", "a").put("files", files))!!.files.keys)
        assertEquals(null, Skill.fromJson(JSONObject().put("name", "../a").put("files", files)))
    }

    @Test
    fun theAppReadsAndChangesThemOverTheServer() {
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) = Unit
            }
        val server = VpsHttpServer(requestedPort = 0, token = "admin", jobsToken = "jobs", engine = engine, envProvider = { null }, toolWorkspacesRoot = tmp.newFolder("server"), abilities = kept)
        server.start()
        try {
            fun ask(
                method: String,
                path: String = "",
                body: String? = null,
                token: String = "admin",
            ): Pair<Int, JSONObject> {
                val request = Request.Builder().url("http://127.0.0.1:${server.port}/v2/abilities$path").header("Authorization", "Bearer $token").method(method, body?.toRequestBody()).build()
                return OkHttpClient().newCall(request).execute().use { it.code to JSONObject(it.body!!.string()) }
            }
            File(kept.toolbox.home, "greet").apply { mkdirs() }.resolve("ABOUT").writeText("Greets.")
            library("knitting" to "Patterns for socks")
            assertEquals("Patterns for socks", ask("GET", "/library").second.getJSONArray("skills").getJSONObject(0).getString("about"))
            File(kept.toolbox.home, "skills").deleteRecursively()
            val sent =
                JSONObject()
                    .put("stamp", "v1")
                    .put("skills", JSONArray().put(Skill("own", "Mine", mapOf("SKILL.md" to "x")).toJson()))
                    .put("services", JSONArray().put(ServiceConfig("gone", command = "/no/such/program", env = mapOf("KEY" to "secret-1")).toJson()))
            assertEquals(401, ask("PUT", body = sent.toString(), token = "jobs").first)
            assertEquals(200, ask("PUT", body = sent.toString()).first)
            val again = ask("POST", "/services/gone", "").second
            assertFalse(again.getBoolean("ok"))
            assertTrue(again.getString("error"), "/no/such/program" in again.getString("error"))

            val all = ask("GET").second
            assertEquals("Greets.", all.getJSONArray("tools").getJSONObject(0).getString("about"))
            assertEquals("own", all.getJSONArray("skills").getJSONObject(0).getString("name"))
            assertEquals("gone", all.getJSONArray("services").getJSONObject(0).getString("name"))
            assertFalse("keys stay on the server", "secret-1" in all.toString())
            assertEquals("v1", kept.stamp)
            ask("PUT", body = "{}")
            assertEquals("what is not sent stays", 1, ask("GET").second.getJSONArray("skills").length())
            assertEquals(200, ask("DELETE", "/tools/greet").first)
            assertEquals(404, ask("DELETE", "/tools/greet").first)
        } finally {
            server.stop()
        }
    }

    @Test
    fun aJobThatOnlyReadsGetsNoPrograms() {
        File(kept.toolbox.home, "greet").mkdirs()
        val offer = kept.offerTo(tmp.newFolder("read"), readOnly = true, hasNetwork = true)
        assertEquals(emptyList<String>(), offer.notes)
        assertEquals(listOf("- greet: no ABOUT file yet"), kept.offerTo(tmp.newFolder("write"), readOnly = false, hasNetwork = true).lines)
    }
}
