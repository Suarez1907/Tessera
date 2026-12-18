package com.suarez.coder.vps.web

import com.suarez.coder.vps.chat.ChatToolCall
import com.suarez.coder.vps.chat.ChatToolExecutor
import com.suarez.coder.vps.chat.ChatTurnRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

class VpsChatWebToolsTest {
    private val root: File = Files.createTempDirectory("chat-web-tools-").toFile()
    private val request = ChatTurnRequest(message = "hi", repo = null, baseBranch = "main", modelProfile = null, turnId = "t1", clientMessageId = "c1")

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private val searchHtml =
        """
        <div class="result"><a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fdocs&amp;rut=abc">Example Docs</a>
        <a class="result__snippet">The official docs.</a></div>
        """.trimIndent()

    private fun fetcher(status: Int = 200, body: String = searchHtml): HttpFetcher =
        HttpFetcher { _ ->
            WebRawResponse(status, mapOf("Content-Type" to "text/html; charset=utf-8"), body.toByteArray(Charsets.UTF_8))
        }

    /** A browser whose runner returns a fixed success and never starts Node. */
    private fun fakeBrowser(stdout: String = okJson("Page body")): VpsBrowserTools =
        VpsBrowserTools(
            runner = { _, _, _, _ -> BrowserProcessOutput(exitCode = 0, stdout = stdout + "\n", stderr = "") },
            screenshotRoot = root,
            resolver = { host -> InetAddress.getAllByName(host).toList() },
        )

    private fun okJson(text: String) =
        JSONObject()
            .put("ok", true)
            .put("finalUrl", "https://93.184.216.34/page")
            .put("title", "Page title")
            .put("text", text)
            .put("truncated", false)
            .put("blockedRequests", 0)
            .toString()

    private fun executors(
        http: HttpFetcher = fetcher(),
        browser: VpsBrowserTools = fakeBrowser(),
    ): Map<String, ChatToolExecutor> = VpsChatWebTools(fetcher = http, browser = browser).executors()

    private fun exec(
        tools: Map<String, ChatToolExecutor>,
        name: String,
        args: String,
    ) = tools.getValue(name).execute(ChatToolCall("call-1", name, args), request)

    @Test
    fun registers_the_web_and_browser_tools_under_their_chat_names() {
        assertEquals(
            setOf("web_search", "web_fetch", "browser_open", "browser_interact", "browser_screenshot"),
            executors().keys,
        )
    }

    @Test
    fun web_search_returns_hits_and_chat_sources() {
        val result = exec(executors(), "web_search", """{"query":"tessera docs"}""")
        assertFalse(result.isError)
        assertTrue(result.content.contains("Example Docs"))
        assertEquals(listOf("https://example.com/docs"), result.sources.map { it.url })
        assertEquals("Example Docs", result.sources.single().title)
    }

    @Test
    fun web_search_failure_is_an_error_result() {
        val result = exec(executors(http = fetcher(status = 503, body = "")), "web_search", """{"query":"x"}""")
        assertTrue(result.isError)
        assertTrue(result.sources.isEmpty())
    }

    @Test
    fun web_fetch_blocks_private_targets_and_reports_an_error() {
        var calls = 0
        val tools =
            executors(
                http = { _ ->
                    calls++
                    WebRawResponse(200, emptyMap(), ByteArray(0))
                },
            )
        val result = exec(tools, "web_fetch", """{"url":"http://127.0.0.1/admin"}""")
        assertTrue(result.isError)
        assertTrue(result.content.contains("SSRF"))
        assertEquals(0, calls)
    }

    @Test
    fun browser_open_returns_page_text_and_a_source() {
        val result = exec(executors(), "browser_open", """{"url":"https://93.184.216.34/start"}""")
        assertFalse(result.content, result.isError)
        assertTrue(result.content.contains("Page body"))
        assertEquals("https://93.184.216.34/page", result.sources.single().url)
    }

    @Test
    fun browser_open_surfaces_a_missing_playwright_error_to_the_model() {
        val browser =
            VpsBrowserTools(
                runner = { _, _, _, _ -> throw java.io.IOException("no node") },
                screenshotRoot = root,
                resolver = { host -> InetAddress.getAllByName(host).toList() },
            )
        val result = exec(executors(browser = browser), "browser_open", """{"url":"https://93.184.216.34/"}""")
        assertTrue(result.isError)
        assertTrue(result.content.contains("node_unavailable"))
        assertTrue(result.sources.isEmpty())
    }

    @Test
    fun browser_interact_passes_action_arguments_through() {
        val result =
            exec(
                executors(),
                "browser_interact",
                """{"url":"https://93.184.216.34/","action":"click","selector":"#more"}""",
            )
        assertFalse(result.content, result.isError)
    }

    @Test
    fun browser_interact_rejects_a_missing_action() {
        val result = exec(executors(), "browser_interact", """{"url":"https://93.184.216.34/"}""")
        assertTrue(result.isError)
        assertTrue(result.content.contains("action"))
    }

    @Test
    fun browser_screenshot_writes_into_the_root_and_names_the_file() {
        val browser =
            VpsBrowserTools(
                runner = { _, stdin, _, _ ->
                    File(JSONObject(stdin).getString("outputPath")).writeBytes(byteArrayOf(1, 2, 3))
                    BrowserProcessOutput(exitCode = 0, stdout = okJson("") + "\n", stderr = "")
                },
                screenshotRoot = root,
                resolver = { host -> InetAddress.getAllByName(host).toList() },
            )
        val result =
            exec(
                executors(browser = browser),
                "browser_screenshot",
                """{"url":"https://93.184.216.34/","outputPath":"home.png"}""",
            )
        assertFalse(result.content, result.isError)
        assertTrue(result.content.contains("home.png"))
        assertTrue(File(root, "home.png").isFile)
        assertTrue(result.sources.isEmpty())
    }

    @Test
    fun browser_screenshot_rejects_a_traversal_path() {
        val result =
            exec(
                executors(),
                "browser_screenshot",
                """{"url":"https://93.184.216.34/","outputPath":"../../etc/x.png"}""",
            )
        assertTrue(result.isError)
        assertTrue(result.content.contains("invalid_argument"))
    }

    @Test
    fun malformed_or_missing_arguments_are_errors_not_exceptions() {
        val tools = executors()
        listOf("web_search", "web_fetch", "browser_open", "browser_interact", "browser_screenshot").forEach { name ->
            val notJson = exec(tools, name, "not json")
            assertTrue("$name: not JSON", notJson.isError)
            val empty = exec(tools, name, "{}")
            assertTrue("$name: missing args", empty.isError)
        }
    }

    @Test
    fun default_executors_use_the_given_screenshot_folder() {
        val tools = VpsChatWebTools.defaultExecutors(root)
        assertEquals(5, tools.size)
        val result =
            tools.getValue("browser_screenshot").execute(
                ChatToolCall("c", "browser_screenshot", """{"url":"http://127.0.0.1/","outputPath":"a.png"}"""),
                request,
            )
        assertTrue(result.isError)
        assertTrue(result.content.contains("ssrf_blocked"))
    }
}
