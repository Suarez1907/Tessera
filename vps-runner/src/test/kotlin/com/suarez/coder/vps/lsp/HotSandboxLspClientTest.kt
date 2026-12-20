package com.suarez.coder.vps.lsp

import com.suarez.coder.vps.VpsLocalTools
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class HotSandboxLspClientTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() {
        runCatching { server.shutdown() }
    }

    private fun client(timeoutMs: Long = 2_000L) =
        HotSandboxLspClient(server.url("/").toString(), "tok-123", "acme/app", "main", OkHttpClient(), timeoutMs)

    private val definitionAnswer =
        JSONObject()
            .put("ok", true)
            .put("tool", "kotlin-language-server")
            .put(
                "result",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("uri", "file:///opt/workspaces/_repos/app/src/Core.kt")
                        .put("range", JSONObject().put("start", JSONObject().put("line", 11).put("character", 4))),
                ),
            ).toString()

    @Test
    fun successSendsAuthAndPositionAndReturnsRepoRelativeLocation() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(definitionAnswer))

        val out = client().definition("src/Main.kt", 3, 7, "fun main() {}")

        val ok = out as HotSandboxLspClient.Outcome.Found
        assertEquals("definition: src/Core.kt:12:4", ok.text)
        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/v1/lsp/query", req.path)
        assertEquals("Bearer tok-123", req.getHeader("Authorization"))
        val body = JSONObject(req.body.readUtf8())
        assertEquals("acme/app", body.getString("repo"))
        assertEquals("main", body.getString("branch"))
        assertEquals("definition", body.getString("action"))
        assertEquals(3, body.getInt("line"))
        assertEquals(7, body.getInt("character"))
        assertEquals("fun main() {}", body.getString("content"))
    }

    @Test
    fun noDefinitionFoundSuggestsRgSearch() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(JSONObject().put("ok", true).put("result", JSONObject.NULL).toString()))
        val msg = (client().definition("src/Main.kt", 0, 0, null) as HotSandboxLspClient.Outcome.Failed).message
        assertTrue(msg, msg.contains("no definition") && msg.contains("rg_search"))
    }

    @Test
    fun badRequestIsOneLineWithRgSearchHint() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("{\"detail\":\"line and character must be integers\"}"))
        val msg = (client().definition("src/Main.kt", 3, 7, null) as HotSandboxLspClient.Outcome.Failed).message
        assertTrue(msg, msg.contains("400"))
        assertTrue(msg, msg.contains("rg_search"))
        assertFalse(msg.contains("\n"))
    }

    @Test
    fun timeoutIsReportedAndDoesNotThrow() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(definitionAnswer).setBodyDelay(3, TimeUnit.SECONDS))
        val msg = (client(timeoutMs = 300L).definition("src/Main.kt", 0, 0, null) as HotSandboxLspClient.Outcome.Failed).message
        assertTrue(msg, msg.contains("timed out"))
        assertTrue(msg, msg.contains("rg_search"))
    }

    @Test
    fun serverDownIsReportedAndDoesNotThrow() {
        val url = server.url("/").toString()
        server.shutdown()
        val c = HotSandboxLspClient(url, "tok-123", "acme/app", "main", OkHttpClient(), 2_000L)
        val msg = (c.definition("src/Main.kt", 0, 0, null) as HotSandboxLspClient.Outcome.Failed).message
        assertTrue(msg, msg.contains("unreachable"))
        assertTrue(msg, msg.contains("rg_search"))
    }

    @Test
    fun fromEnvNeedsBothUrlAndToken() {
        val http = OkHttpClient()
        assertEquals(null, HotSandboxLspClient.fromEnv({ null }, "acme/app", "main", http))
        assertEquals(null, HotSandboxLspClient.fromEnv({ if (it == "HOT_SANDBOX_URL") "http://x" else null }, "acme/app", "main", http))
        assertTrue(
            HotSandboxLspClient.fromEnv(
                { if (it == "HOT_SANDBOX_URL") "http://x" else if (it == "HOT_SANDBOX_TOKEN") "t" else null },
                "acme/app",
                "main",
                http,
            ) != null,
        )
    }

    @Test
    fun toolReturnsSandboxAnswerForAWorkerFileWithItsUnsavedText() {
        val root = tmp.newFolder("wt")
        File(root, "src").mkdirs()
        File(root, "src/Main.kt").writeText("fun main() {}\n")
        server.enqueue(MockResponse().setResponseCode(200).setBody(definitionAnswer))
        val tools = VpsLocalTools(root, lspClient = client())

        val out = tools.findDefinition("src/Main.kt", 1, 4)

        assertEquals("definition: src/Core.kt:12:4", out)
        assertEquals("fun main() {}\n", JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).getString("content"))
    }

    @Test
    fun toolWithoutSandboxSaysSoAndSuggestsRgSearch() {
        val out = VpsLocalTools(tmp.newFolder("nosandbox")).findDefinition("src/Main.kt", 1, 0)
        assertTrue(out, out.contains("rg_search"))
        assertFalse(out.contains("\n"))
    }
}
