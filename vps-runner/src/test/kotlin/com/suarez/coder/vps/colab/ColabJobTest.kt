package com.suarez.coder.vps.colab

import com.suarez.coder.vps.ChatJobTestBase
import com.suarez.coder.vps.VpsHttpServer
import com.suarez.coder.vps.VpsJobContext
import com.suarez.coder.vps.VpsJobEngine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Google Colab in real jobs, and what the app sees of it. */
class ColabJobTest : ChatJobTestBase() {
    private lateinit var fake: FakeColab
    private lateinit var kept: Colab

    @Before
    fun signedIn() {
        fake = FakeColab(tmp.newFolder("google")).signedIn()
        kept = fake.colab()
        colab = kept
    }

    @After
    fun close() = kept.closeAll()

    private fun toolNames() = JSONArray(requests.last().getJSONArray("tools").toString()).let { tools -> (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") } }

    @Test
    fun aChatWorksOnItsMachineAcrossMessages() {
        reply(call("run_on_colab", "machine" to "t4", "command" to "mkdir -p out && ls src/main/kotlin/demo > out/files.txt && echo trained", "send" to JSONArray(listOf(".")), "fetch" to JSONArray(listOf("out"))))
        reply(call("run_shell", "command" to "cat out/files.txt"))
        reply(text = "Model hazır.")
        val job = say("modeli eğit")
        assertTrue(toolNames().toString(), "run_on_colab" in toolNames())
        val seen = lastSeen().joinToString("\n").replace("\\n", "\n")
        assertTrue(seen, " on t4 (" in seen && "\ntrained\n[harness] In the worktree now (0.0 MB): out/files.txt" in seen && "\nBye.kt\n" in seen)
        val step = job.events.first { it.type == "tool_call" }.let { JSONObject(it.data) }
        assertEquals("run_on_colab", step.getString("tool"))
        assertTrue(step.toString(), step.toString().contains("t4 · mkdir"))
        assertEquals("the machine waits for the next message", 1, fake.machines.size)

        reply(call("run_on_colab", "command" to "cat out/files.txt | wc -l"))
        reply(text = "Bitti.")
        say("kaç dosya vardı?")
        assertEquals(1, fake.calls.count { it.startsWith("new ") })

        kept.disconnect()
        assertEquals(emptyMap<String, Any>(), fake.machines)
        reply(text = "Selam.")
        say("selam")
        assertFalse("run_on_colab" in toolNames())
    }

    @Test
    fun theAppSignsInAndSeesTheMachinesOverTheServer() {
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) = Unit
            }
        val server = VpsHttpServer(requestedPort = 0, token = "admin", jobsToken = "jobs", engine = engine, envProvider = { null }, toolWorkspacesRoot = tmp.newFolder("server"), colab = kept)
        server.start()
        try {
            fun ask(
                method: String,
                path: String = "",
                body: String? = null,
                token: String = "admin",
            ): Pair<Int, JSONObject> {
                val request = Request.Builder().url("http://127.0.0.1:${server.port}/v2/colab$path").header("Authorization", "Bearer $token").method(method, body?.toRequestBody()).build()
                return OkHttpClient().newCall(request).execute().use { it.code to JSONObject(it.body!!.string()) }
            }
            assertEquals(401, ask("GET", token = "jobs").first)
            ColabTool(kept, "chat", tmp.newFolder("w"), files = { emptyList() }).use(JSONObject().put("command", "true").put("machine", "l4"))
            val on = ask("GET").second
            assertEquals("ON", on.getString("state"))
            val machine = on.getJSONArray("machines").getJSONObject(0)
            assertEquals("l4", machine.getString("machine"))
            assertEquals(ColabMachine.entries.size, on.getJSONArray("kinds").length())
            assertEquals(400, ask("DELETE", "/machines/other").first)
            assertEquals(0, ask("DELETE", "/machines/${machine.getString("name")}").second.getJSONArray("machines").length())
            assertEquals(25.0, ask("PUT", body = """{"jobLimit":25}""").second.getDouble("jobLimit"), 0.0)
            assertEquals(400, ask("PUT", body = "{}").first)
            assertEquals("OFF", ask("DELETE").second.getString("state"))
            assertEquals("nobody asked for a code", 400, ask("POST", "/code", """{"code":"4/good"}""").first)
            assertTrue(ask("POST", "/connect", "").second.getString("state") in setOf("INSTALLING", "WAITING"))
            assertEquals(405, ask("POST", "/other", "").first)
        } finally {
            server.stop()
        }
    }
}
