package com.suarez.coder.vps.web

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Paths

class VpsBrowserToolsTest {
    private val root: File = Files.createTempDirectory("browser-shots-").toFile()
    private val outside: File = Files.createTempDirectory("browser-outside-").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
        outside.deleteRecursively()
    }

    /** Records every call and answers with [respond]. No process is started. */
    private class FakeRunner(
        private val respond: (command: List<String>, stdin: String) -> BrowserProcessOutput,
    ) : BrowserProcessRunner {
        val commands = mutableListOf<List<String>>()
        val stdins = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()

        override fun run(
            command: List<String>,
            stdin: String,
            timeoutMs: Long,
            maxStdoutBytes: Int,
        ): BrowserProcessOutput {
            commands += command
            stdins += stdin
            timeouts += timeoutMs
            return respond(command, stdin)
        }
    }

    private fun ok(
        text: String = "Hello world",
        title: String = "Example",
        finalUrl: String = "https://example.com/",
        truncated: Boolean = false,
        blocked: Int = 0,
    ): BrowserProcessOutput {
        val json =
            JSONObject()
                .put("ok", true)
                .put("finalUrl", finalUrl)
                .put("title", title)
                .put("text", text)
                .put("truncated", truncated)
                .put("blockedRequests", blocked)
        return BrowserProcessOutput(exitCode = 0, stdout = json.toString() + "\n", stderr = "")
    }

    private fun failed(code: String, message: String): BrowserProcessOutput {
        val json = JSONObject().put("ok", false).put("code", code).put("message", message)
        return BrowserProcessOutput(exitCode = 0, stdout = json.toString() + "\n", stderr = "")
    }

    private fun tools(
        runner: BrowserProcessRunner,
        timeoutMs: Long = VpsBrowserTools.DEFAULT_TIMEOUT_MS,
    ) = VpsBrowserTools(
        runner = runner,
        screenshotRoot = root,
        timeoutMs = timeoutMs,
        resolver = ::fakeResolve,
    )

    /** IP literals resolve to themselves, like the system resolver. Names resolve to a public address, so no DNS. */
    private fun fakeResolve(host: String): List<InetAddress> =
        if (host.startsWith("[") || host.contains(':') || host.all { it.isDigit() || it == '.' }) {
            InetAddress.getAllByName(host).toList()
        } else {
            listOf(InetAddress.getByName("93.184.216.34"))
        }

    private fun stdinJson(runner: FakeRunner): JSONObject = JSONObject(runner.stdins.single())

    // ---------- SSRF: blocked before Node starts ----------

    @Test
    fun open_blocks_private_loopback_and_metadata_targets_without_starting_node() {
        val runner = FakeRunner { _, _ -> throw AssertionError("node must not start for a blocked URL") }
        val t = tools(runner)
        listOf(
            "http://127.0.0.1/admin",
            "http://127.0.0.7:8080/",
            "http://localhost/secret",
            "http://app.localhost/",
            "http://[::1]/x",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/internal",
            "http://172.16.5.5/",
            "http://192.168.1.1/",
            "http://100.64.0.1/",
            "http://[fe80::1]/",
            "http://[fd12::34]/",
            "http://0.0.0.0/",
        ).forEach { url ->
            val result = t.open(url)
            assertEquals("ssrf_blocked for $url", "ssrf_blocked", result.errorCode)
            assertNotNull(result.error)
        }
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun open_blocks_non_http_schemes() {
        val runner = FakeRunner { _, _ -> throw AssertionError("node must not start") }
        val t = tools(runner)
        listOf("file:///etc/passwd", "ftp://example.com/file", "javascript:alert(1)", "data:text/html,hi", "not a url").forEach { url ->
            assertEquals(url, "ssrf_blocked", t.open(url).errorCode)
        }
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun open_blocks_hostname_that_resolves_to_a_private_address() {
        val runner = FakeRunner { _, _ -> throw AssertionError("node must not start") }
        val t =
            VpsBrowserTools(
                runner = runner,
                screenshotRoot = root,
                resolver = { listOf(InetAddress.getByName("10.1.2.3")) },
            )
        val result = t.open("https://internal.example.com/dashboard")
        assertEquals("ssrf_blocked", result.errorCode)
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun interact_and_screenshot_apply_the_same_ssrf_check() {
        val runner = FakeRunner { _, _ -> throw AssertionError("node must not start") }
        val t = tools(runner)
        assertEquals("ssrf_blocked", t.interact("http://127.0.0.1/", "read").errorCode)
        assertEquals("ssrf_blocked", t.interact("http://169.254.169.254/", "click", selector = "a").errorCode)
        assertEquals("ssrf_blocked", t.screenshot("http://192.168.0.1/", "page.png").errorCode)
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun empty_or_oversized_url_is_rejected_as_invalid_argument() {
        val runner = FakeRunner { _, _ -> throw AssertionError("node must not start") }
        val t = tools(runner)
        assertEquals("invalid_argument", t.open("   ").errorCode)
        assertEquals("invalid_argument", t.open("https://example.com/" + "a".repeat(VpsBrowserTools.MAX_URL_CHARS)).errorCode)
        assertTrue(runner.commands.isEmpty())
    }

    // ---------- command building ----------

    @Test
    fun command_is_node_eval_with_the_script_and_the_url_only_in_stdin() {
        val hostile = "https://example.com/a?q=1;rm%20-rf%20/&x=%24(id)"
        val runner = FakeRunner { _, _ -> ok() }
        tools(runner).open(hostile)

        val command = runner.commands.single()
        assertEquals(3, command.size)
        assertEquals("node", command[0])
        assertEquals("-e", command[1])
        assertEquals(VpsBrowserTools.NODE_RUNNER_SCRIPT, command[2])
        assertFalse("the URL must not appear in argv", command.any { it.contains("rm%20") || it.contains("example.com") })

        val input = stdinJson(runner)
        assertEquals("open", input.getString("op"))
        assertEquals(hostile, input.getString("url"))
        assertEquals(VpsBrowserTools.DEFAULT_MAX_CHARS, input.getInt("maxChars"))
    }

    @Test
    fun node_gets_a_timeout_shorter_than_the_process_timeout() {
        val runner = FakeRunner { _, _ -> ok() }
        tools(runner, timeoutMs = 60_000L).open("https://example.com/")
        assertEquals(60_000L, runner.timeouts.single())
        assertEquals(50_000L, stdinJson(runner).getLong("timeoutMs"))
    }

    @Test
    fun open_parses_title_text_and_final_url() {
        val runner = FakeRunner { _, _ -> ok(text = "Body text", title = "Doc", finalUrl = "https://example.com/final") }
        val result = tools(runner).open("https://example.com/start")
        assertNull(result.error)
        assertEquals("browser_open", result.operation)
        assertEquals("Doc", result.title)
        assertEquals("Body text", result.text)
        assertEquals("https://example.com/final", result.finalUrl)
        assertFalse(result.truncated)
    }

    // ---------- interact ----------

    @Test
    fun interact_sends_click_type_and_read_payloads() {
        val runner = FakeRunner { _, _ -> ok() }
        val t = tools(runner)

        assertNull(t.interact("https://example.com/", "CLICK", selector = " #go ").error)
        var input = stdinJson(runner)
        assertEquals("interact", input.getString("op"))
        assertEquals("click", input.getString("action"))
        assertEquals("#go", input.getString("selector"))

        assertNull(t.interact("https://example.com/", "type", selector = "input[name=q]", text = "tessera").error)
        input = JSONObject(runner.stdins[1])
        assertEquals("type", input.getString("action"))
        assertEquals("tessera", input.getString("text"))

        assertNull(t.interact("https://example.com/", "read").error)
        input = JSONObject(runner.stdins[2])
        assertEquals("read", input.getString("action"))
        assertEquals("", input.getString("selector"))
    }

    @Test
    fun interact_rejects_bad_arguments_before_starting_node() {
        val runner = FakeRunner { _, _ -> throw AssertionError("node must not start for invalid arguments") }
        val t = tools(runner)
        val url = "https://example.com/"
        assertEquals("invalid_argument", t.interact(url, "drag", selector = "#x").errorCode)
        assertEquals("invalid_argument", t.interact(url, "click").errorCode)
        assertEquals("invalid_argument", t.interact(url, "click", selector = "   ").errorCode)
        assertEquals("invalid_argument", t.interact(url, "click", selector = "a\nb").errorCode)
        assertEquals("invalid_argument", t.interact(url, "click", selector = "a".repeat(VpsBrowserTools.MAX_SELECTOR_CHARS + 1)).errorCode)
        assertEquals("invalid_argument", t.interact(url, "type", selector = "#q").errorCode)
        assertEquals("invalid_argument", t.interact(url, "type", selector = "#q", text = "").errorCode)
        assertEquals("invalid_argument", t.interact(url, "type", selector = "#q", text = "x".repeat(VpsBrowserTools.MAX_TEXT_CHARS + 1)).errorCode)
        assertTrue(runner.commands.isEmpty())
    }

    // ---------- output truncation ----------

    @Test
    fun long_page_text_is_cut_to_max_chars_and_flagged() {
        val runner = FakeRunner { _, _ -> ok(text = "x".repeat(10_000)) }
        val result = tools(runner).open("https://example.com/", maxChars = 500)
        assertEquals(500, result.text.length)
        assertTrue(result.truncated)
    }

    @Test
    fun max_chars_is_clamped_to_the_allowed_range() {
        val runner = FakeRunner { _, _ -> ok(text = "y".repeat(50_000)) }
        val t = tools(runner)
        assertEquals(VpsBrowserTools.MIN_MAX_CHARS, t.open("https://example.com/", maxChars = 1).text.length)
        assertEquals(VpsBrowserTools.MAX_MAX_CHARS, t.open("https://example.com/", maxChars = 10_000_000).text.length)
    }

    @Test
    fun truncation_reported_by_node_is_kept_in_the_result() {
        val runner = FakeRunner { _, _ -> ok(text = "short", truncated = true) }
        assertTrue(tools(runner).open("https://example.com/").truncated)
    }

    @Test
    fun oversized_runner_stdout_is_an_error_not_a_partial_parse() {
        val runner =
            FakeRunner { _, _ ->
                BrowserProcessOutput(exitCode = 0, stdout = "{\"ok\":true,\"text\":\"cut", stderr = "", stdoutTruncated = true)
            }
        val result = tools(runner).open("https://example.com/")
        assertEquals("output_too_large", result.errorCode)
    }

    // ---------- timeout and missing dependencies ----------

    @Test
    fun timed_out_process_is_reported_as_timeout() {
        val runner = FakeRunner { _, _ -> BrowserProcessOutput(exitCode = -1, stdout = "", stderr = "", timedOut = true) }
        val result = tools(runner, timeoutMs = 30_000L).open("https://example.com/")
        assertEquals("timeout", result.errorCode)
        assertTrue(result.error!!.contains("30 seconds"))
    }

    @Test
    fun missing_playwright_is_a_structured_error() {
        val runner = FakeRunner { _, _ -> failed("playwright_unavailable", "Playwright is not installed for Node.") }
        val result = tools(runner).open("https://example.com/")
        assertEquals("playwright_unavailable", result.errorCode)
        assertEquals("Playwright is not installed for Node.", result.error)
        assertEquals("browser_open failed (playwright_unavailable): Playwright is not installed for Node.", result.render())
    }

    @Test
    fun missing_chromium_tells_the_operator_how_to_install_it() {
        val runner = FakeRunner { _, _ -> failed("chromium_unavailable", "Executable doesn't exist") }
        val result = tools(runner).open("https://example.com/")
        assertEquals("chromium_unavailable", result.errorCode)
        assertTrue(result.error!!.contains("npx playwright install chromium"))
    }

    @Test
    fun missing_node_binary_is_reported_without_throwing() {
        val runner = FakeRunner { _, _ -> throw IOException("Cannot run program \"node\"") }
        val result = tools(runner).open("https://example.com/")
        assertEquals("node_unavailable", result.errorCode)
        assertTrue(result.error!!.contains("Node.js"))
    }

    @Test
    fun crash_without_json_reports_exit_code_and_stderr_tail() {
        val runner =
            FakeRunner { _, _ ->
                BrowserProcessOutput(exitCode = 1, stdout = "", stderr = "Error: segfault in renderer\n")
            }
        val result = tools(runner).open("https://example.com/")
        assertEquals("browser_error", result.errorCode)
        assertTrue(result.error!!.contains("code 1"))
        assertTrue(result.error!!.contains("segfault"))
    }

    @Test
    fun non_json_stdout_is_a_browser_error() {
        val runner = FakeRunner { _, _ -> BrowserProcessOutput(exitCode = 0, stdout = "warning: something\n", stderr = "") }
        assertEquals("browser_error", tools(runner).open("https://example.com/").errorCode)
    }

    // ---------- screenshot path confinement ----------

    @Test
    fun screenshot_rejects_paths_that_escape_or_are_not_png() {
        val runner = FakeRunner { _, _ -> throw AssertionError("node must not start for an invalid path") }
        val t = tools(runner)
        listOf(
            "../escape.png",
            "sub/../../escape.png",
            "/etc/passwd.png",
            "shot.txt",
            "",
            "dir\\shot.png",
            "bad\u0000.png",
        ).forEach { path ->
            val result = t.screenshot("https://example.com/", path)
            assertEquals("path '$path'", "invalid_argument", result.errorCode)
        }
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun screenshot_rejects_symlink_that_points_outside_the_root() {
        Files.createSymbolicLink(root.toPath().resolve("link"), outside.toPath())
        val runner = FakeRunner { _, _ -> throw AssertionError("node must not start for a symlink escape") }
        assertEquals("invalid_argument", tools(runner).screenshot("https://example.com/", "link/x.png").errorCode)
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun screenshot_writes_under_root_and_reports_relative_path_and_size() {
        val runner =
            FakeRunner { _, stdin ->
                val target = File(JSONObject(stdin).getString("outputPath"))
                target.writeBytes(ByteArray(2048) { 1 })
                ok(finalUrl = "https://example.com/")
            }
        val result = tools(runner).screenshot("https://example.com/", "shots/home.png")
        assertNull(result.error)
        assertEquals("browser_screenshot", result.operation)
        assertEquals(Paths.get("shots", "home.png").toString(), result.screenshotPath)
        assertEquals(2048L, result.screenshotBytes)

        val written = File(stdinJson(runner).getString("outputPath"))
        assertTrue(written.canonicalPath.startsWith(root.canonicalPath + File.separator))
        assertTrue(result.render().contains("shots/home.png"))
    }

    @Test
    fun screenshot_reports_error_when_node_claims_success_but_no_file_exists() {
        val runner = FakeRunner { _, _ -> ok() }
        val result = tools(runner).screenshot("https://example.com/", "missing.png")
        assertEquals("browser_error", result.errorCode)
        assertTrue(result.error!!.contains("no screenshot"))
    }

    @Test
    fun resolve_screenshot_file_accepts_nested_png_names() {
        val t = tools(FakeRunner { _, _ -> ok() })
        val file = requireNotNull(t.resolveScreenshotFile("a/b/c.PNG"))
        assertTrue(file.path.startsWith(root.canonicalPath + File.separator))
    }

    // ---------- process runner plumbing (real processes, no Node) ----------

    @Test
    fun system_runner_passes_stdin_through_and_returns_stdout() {
        assumeTrue(File("/bin/cat").exists())
        val out = SystemBrowserProcessRunner.run(listOf("/bin/cat"), "{\"ok\":true}\n", 10_000L, 1024)
        assertFalse(out.timedOut)
        assertEquals(0, out.exitCode)
        assertEquals("{\"ok\":true}\n", out.stdout)
    }

    @Test
    fun system_runner_kills_a_process_that_outlives_the_timeout() {
        assumeTrue(File("/bin/sleep").exists())
        val started = System.currentTimeMillis()
        val out = SystemBrowserProcessRunner.run(listOf("/bin/sleep", "30"), "", 300L, 1024)
        assertTrue(out.timedOut)
        assertTrue("should return well before the sleep ends", System.currentTimeMillis() - started < 15_000L)
    }

    @Test
    fun system_runner_caps_stdout_and_flags_truncation() {
        assumeTrue(File("/bin/sh").exists())
        val out = SystemBrowserProcessRunner.run(listOf("/bin/sh", "-c", "head -c 5000 /dev/zero | tr '\\0' a"), "", 10_000L, 100)
        assertTrue(out.stdoutTruncated)
        assertEquals(100, out.stdout.length)
    }

    @Test
    fun system_runner_throws_when_the_executable_is_missing() {
        try {
            SystemBrowserProcessRunner.run(listOf("/nonexistent/tessera-node"), "", 1_000L, 1024)
            fail("expected IOException")
        } catch (_: IOException) {
            // expected
        }
    }

    // ---------- opt-in end to end: real Node, Playwright and Chromium ----------

    /**
     * Runs the real script. Needs Node, Playwright and Chromium, and network access to example.com, so it only runs
     * when TESSERA_BROWSER_E2E=1 is set. Install with `npx playwright install chromium`.
     */
    @Test
    fun end_to_end_open_and_screenshot_with_real_chromium_when_enabled() {
        assumeTrue(System.getenv("TESSERA_BROWSER_E2E") == "1")
        val t = VpsBrowserTools(screenshotRoot = root)

        val blocked = t.open("http://127.0.0.1:9/")
        assertEquals("ssrf_blocked", blocked.errorCode)

        val page = t.open("https://example.com/")
        assertNull(page.error)
        assertEquals("Example Domain", page.title)
        assertTrue(page.text.contains("documentation examples"))

        val shot = t.screenshot("https://example.com/", "e2e/example.png")
        assertNull(shot.error)
        assertTrue(File(root, "e2e/example.png").length() > 0L)
    }

    // ---------- rendering ----------

    @Test
    fun render_open_result_includes_url_title_and_text() {
        val result = BrowserResult(operation = "browser_open", url = "https://example.com/", finalUrl = "https://example.com/", title = "Doc", text = "Body")
        val rendered = result.render()
        assertTrue(rendered.contains("URL: https://example.com/"))
        assertTrue(rendered.contains("Title: Doc"))
        assertTrue(rendered.endsWith("Body"))
    }

    @Test
    fun render_blocked_requests_and_truncation_are_visible_to_the_model() {
        val result =
            BrowserResult(
                operation = "browser_open",
                url = "https://example.com/",
                finalUrl = "https://example.com/",
                text = "Body",
                truncated = true,
                blockedRequests = 2,
            )
        val rendered = result.render()
        assertTrue(rendered.contains("Blocked requests: 2"))
        assertTrue(rendered.contains("truncated"))
    }
}
