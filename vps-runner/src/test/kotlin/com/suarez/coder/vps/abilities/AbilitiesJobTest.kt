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
