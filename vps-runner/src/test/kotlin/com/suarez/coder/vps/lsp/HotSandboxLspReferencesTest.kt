package com.suarez.coder.vps.lsp

import com.suarez.coder.vps.VpsLocalTools
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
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

/** `references` on [HotSandboxLspClient] and [VpsLocalTools.findReferences], against a MockWebServer. */
class HotSandboxLspReferencesTest {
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

    private fun location(uri: String, line0: Int, character: Int): JSONObject =
        JSONObject()
            .put("uri", uri)
            .put("range", JSONObject().put("start", JSONObject().put("line", line0).put("character", character)))

    private val referencesAnswer: String =
        JSONObject()
            .put("ok", true)
            .put("tool", "kotlin-language-server")
            .put(
                "result",
                JSONArray()
                    .put(location("file:///opt/workspaces/_repos/app/src/Core.kt", 11, 4))
                    .put(location("file:///opt/workspaces/_repos/app/src/Other.kt", 0, 9)),
            ).toString()

    @Test
    fun successSendsReferencesActionAndReturnsOneLinePerUsage() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(referencesAnswer))

        val out = client().references("src/Main.kt", 3, 7, "fun main() {}")

        assertEquals(
            "reference: src/Core.kt:12:4\nreference: src/Other.kt:1:9",
            (out as HotSandboxLspClient.Outcome.Found).text,
        )
        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/v1/lsp/query", req.path)
        assertEquals("Bearer tok-123", req.getHeader("Authorization"))
        val body = JSONObject(req.body.readUtf8())
        assertEquals("references", body.getString("action"))
        assertEquals("src/Main.kt", body.getString("path"))
        assertEquals(3, body.getInt("line"))
        assertEquals(7, body.getInt("character"))
        assertEquals("fun main() {}", body.getString("content"))
    }

    @Test
    fun noUsagesSaysSoAndSuggestsRgSearch() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(JSONObject().put("ok", true).put("result", JSONArray()).toString()))
        val msg = (client().references("src/Main.kt", 0, 0, null) as HotSandboxLspClient.Outcome.Failed).message
        assertTrue(msg, msg.contains("no reference") && msg.contains("rg_search"))
    }

    @Test
    fun moreThan200UsagesAreCappedWithAMarker() {
        val many = JSONArray()
        repeat(205) { many.put(location("file:///w/app/src/F$it.kt", it, 0)) }
        server.enqueue(MockResponse().setResponseCode(200).setBody(JSONObject().put("ok", true).put("result", many).toString()))

        val text = (client().references("src/Main.kt", 0, 0, null) as HotSandboxLspClient.Outcome.Found).text
        val lines = text.lines()
        assertEquals(201, lines.size)
        assertTrue(lines.last(), lines.last().startsWith("REFERENCES_TRUNCATED"))
    }

    @Test
    fun badRequestIsOneLineWithRgSearchHint() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("{\"detail\":\"line and character must be integers\"}"))
        val msg = (client().references("src/Main.kt", 3, 7, null) as HotSandboxLspClient.Outcome.Failed).message
        assertTrue(msg, msg.contains("400"))
        assertTrue(msg, msg.contains("rg_search"))
        assertFalse(msg.contains("\n"))
    }

    @Test
    fun timeoutIsReportedAndDoesNotThrow() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(referencesAnswer).setBodyDelay(3, TimeUnit.SECONDS))
        val msg = (client(timeoutMs = 300L).references("src/Main.kt", 0, 0, null) as HotSandboxLspClient.Outcome.Failed).message
        assertTrue(msg, msg.contains("timed out"))
        assertTrue(msg, msg.contains("rg_search"))
    }

    @Test
    fun serverDownIsReportedAndDoesNotThrow() {
        val url = server.url("/").toString()
        server.shutdown()
        val c = HotSandboxLspClient(url, "tok-123", "acme/app", "main", OkHttpClient(), 2_000L)
        val msg = (c.references("src/Main.kt", 0, 0, null) as HotSandboxLspClient.Outcome.Failed).message
        assertTrue(msg, msg.contains("unreachable"))
        assertTrue(msg, msg.contains("rg_search"))
    }

    @Test
    fun toolSendsTheWorkersUnsavedTextAndOneBasedLine() {
        val root = tmp.newFolder("wt")
        File(root, "src").mkdirs()
        File(root, "src/Main.kt").writeText("fun main() {}\n")
        server.enqueue(MockResponse().setResponseCode(200).setBody(referencesAnswer))

        val out = VpsLocalTools(root, lspClient = client()).findReferences("src/Main.kt", 1, 4)

        assertEquals("reference: src/Core.kt:12:4\nreference: src/Other.kt:1:9", out)
        val body = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals(0, body.getInt("line"))
        assertEquals("fun main() {}\n", body.getString("content"))
    }

    @Test
    fun toolWithoutSandboxSaysSoAndSuggestsRgSearch() {
        val out = VpsLocalTools(tmp.newFolder("nosandbox")).findReferences("src/Main.kt", 1, 0)
        assertTrue(out, out.contains("rg_search"))
        assertFalse(out.contains("\n"))
    }
}
