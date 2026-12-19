package com.suarez.coder.vps.web

import com.suarez.coder.vps.tools.ProcessOutput
import com.suarez.coder.vps.tools.ProcessRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

class CleanWebMarkdownExtractorTest {
    private val calls = mutableListOf<List<String>>()
    private var pageSeenByCli: String? = null
    private var cliOutput = ProcessOutput(exitCode = 0, stdout = "# From trafilatura\n\nBody text")
    private var cliUnavailable = false

    private val fakeRunner =
        ProcessRunner { command, _, _ ->
            calls += command
            // The page is written to the input directory before the CLI runs, so the fake can read it back.
            pageSeenByCli = File(command[2], "page.html").takeIf { it.isFile }?.readText(Charsets.UTF_8)
            if (cliUnavailable) throw IOException("Cannot run program \"trafilatura\"")
            cliOutput
        }

    @Before
    fun setUp() {
        calls.clear()
        pageSeenByCli = null
        cliOutput = ProcessOutput(exitCode = 0, stdout = "# From trafilatura\n\nBody text")
        cliUnavailable = false
    }

    private fun extractor(
        env: Map<String, String> = mapOf(CleanWebMarkdownExtractor.FLAG to "1"),
        runner: ProcessRunner = fakeRunner,
        maxOutputChars: Int = CleanWebMarkdownExtractor.DEFAULT_MAX_OUTPUT_CHARS,
    ) = CleanWebMarkdownExtractor(
        processRunner = runner,
        envProvider = { env[it] },
        maxOutputChars = maxOutputChars,
    )

    @Test
    fun `flag off by default and the CLI is never run`() {
        for (env in listOf(emptyMap(), mapOf(CleanWebMarkdownExtractor.FLAG to "0"), mapOf(CleanWebMarkdownExtractor.FLAG to "maybe"))) {
            val html = "<p>Hello world</p>"

            val result = extractor(env = env).extract(html)

            assertFalse(result.ok)
            assertEquals("", result.markdown)
            assertNull(result.engine)
            assertEquals(CleanWebMarkdownExtractor.REASON_DISABLED, result.fallbackReason)
            assertEquals(html.length, result.originalChars)
            assertEquals(0, result.extractedChars)
            assertEquals(0.0, result.savingsPct, 0.0)
            assertFalse(result.truncated)
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `truthy flag values enable extraction`() {
        for (value in listOf("1", "true", " YES ", "On")) {
            val result = extractor(env = mapOf(CleanWebMarkdownExtractor.FLAG to value)).extract("<p>Hi</p>")

            assertTrue("flag value '$value' should enable the extractor", result.ok)
        }
    }

    @Test
    fun `trafilatura success returns its markdown and reads the page from a temp input dir`() {
        val html = "<html><body><article><h1>Title</h1><p>Body</p></article></body></html>"

        val result = extractor().extract(html)

        assertTrue(result.ok)
        assertEquals("# From trafilatura\n\nBody text", result.markdown)
        assertEquals(CleanWebMarkdownExtractor.ENGINE_TRAFILATURA, result.engine)
        assertNull(result.fallbackReason)
        assertFalse(result.truncated)
        assertEquals(1, calls.size)
        val command = calls.single()
        assertEquals("trafilatura", command[0])
        assertEquals("--input-dir", command[1])
        assertEquals("--output-format", command[3])
        assertEquals("markdown", command[4])
        assertEquals(html, pageSeenByCli)
        assertFalse("temp input dir should be removed after the run", File(command[2]).exists())
    }

    @Test
    fun `unavailable CLI falls back to the builtin stripper and removes boilerplate`() {
        cliUnavailable = true

        val result = extractor().extract(FIXTURE_PAGE)

        assertTrue(result.ok)
        assertEquals(CleanWebMarkdownExtractor.ENGINE_BUILTIN, result.engine)
        assertEquals(CleanWebMarkdownExtractor.REASON_TRAFILATURA_UNAVAILABLE, result.fallbackReason)
        assertEquals(EXPECTED_FALLBACK_MARKDOWN, result.markdown)
        for (removed in listOf("do-not-include", "color:red", "tracking pixel", "Home", "Sidebar", "Copyright")) {
            assertFalse("'$removed' should be stripped", result.markdown.contains(removed))
        }
    }

    @Test
    fun `builtin stripper keeps headings links code blocks and lists`() {
        cliUnavailable = true

        val markdown = extractor().extract(FIXTURE_PAGE).markdown

        assertTrue(markdown.contains("## Usage"))
        assertTrue(markdown.contains("[package](https://example.com/install)"))
        assertTrue(markdown.contains("`run(<name>)`"))
        assertTrue(markdown.contains("- First step\n- Second step"))
        assertTrue(markdown.contains("```\nfun main() {\n    println(\"hi\")\n}\n```"))
    }

    @Test
    fun `builtin stripper decodes entities without treating them as tags`() {
        cliUnavailable = true

        val result = extractor().extract("<p>Tom &amp; Jerry &lt;b&gt; &#65;&#x42; &amp;lt;</p>")

        assertEquals("Tom & Jerry <b> AB &lt;", result.markdown)
    }

    @Test
    fun `builtin stripper treats an unclosed script as running to the end`() {
        cliUnavailable = true

        val result = extractor().extract("<p>Visible</p><script>secret()")

        assertEquals("Visible", result.markdown)
    }

    @Test
    fun `nonzero CLI exit falls back and records the exit code`() {
        cliOutput = ProcessOutput(exitCode = 2, stdout = "# ignored")

        val result = extractor().extract("<h2>Fallback</h2><p>Text</p>")

        assertTrue(result.ok)
        assertEquals(CleanWebMarkdownExtractor.ENGINE_BUILTIN, result.engine)
        assertEquals("${CleanWebMarkdownExtractor.REASON_TRAFILATURA_EXIT_PREFIX}2", result.fallbackReason)
        assertEquals("## Fallback\n\nText", result.markdown)
    }

    @Test
    fun `CLI timeout falls back`() {
        cliOutput = ProcessOutput(exitCode = -1, stdout = "", timedOut = true)

        val result = extractor().extract("<p>Slow page</p>")

        assertEquals(CleanWebMarkdownExtractor.ENGINE_BUILTIN, result.engine)
        assertEquals(CleanWebMarkdownExtractor.REASON_TRAFILATURA_TIMEOUT, result.fallbackReason)
    }

    @Test
    fun `blank CLI output falls back`() {
        cliOutput = ProcessOutput(exitCode = 0, stdout = "  \n ")

        val result = extractor().extract("<p>Only text</p>")

        assertEquals(CleanWebMarkdownExtractor.ENGINE_BUILTIN, result.engine)
        assertEquals(CleanWebMarkdownExtractor.REASON_TRAFILATURA_EMPTY, result.fallbackReason)
        assertEquals("Only text", result.markdown)
    }

    @Test
    fun `runner exception never escapes extract`() {
        val crashing = ProcessRunner { _, _, _ -> throw IllegalStateException("boom") }

        val result = extractor(runner = crashing).extract("<p>Still works</p>")

        assertTrue(result.ok)
        assertEquals(CleanWebMarkdownExtractor.ENGINE_BUILTIN, result.engine)
        assertEquals(CleanWebMarkdownExtractor.REASON_TRAFILATURA_UNAVAILABLE, result.fallbackReason)
    }

    @Test
    fun `blank input is rejected without running the CLI`() {
        val result = extractor().extract("   \n\t ")

        assertFalse(result.ok)
        assertEquals(CleanWebMarkdownExtractor.REASON_EMPTY_INPUT, result.fallbackReason)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `input with only boilerplate reports empty content`() {
        cliUnavailable = true

        val result = extractor().extract("<nav>menu</nav><footer>legal</footer>")

        assertFalse(result.ok)
        assertEquals(CleanWebMarkdownExtractor.REASON_EMPTY_CONTENT, result.fallbackReason)
        assertEquals("", result.markdown)
    }

    @Test
    fun `CLI output is truncated at maxOutputChars`() {
        cliOutput = ProcessOutput(exitCode = 0, stdout = "a".repeat(50_000))

        val result = extractor(maxOutputChars = 30_000).extract("<p>big</p>")

        assertTrue(result.ok)
        assertTrue(result.truncated)
        assertEquals(30_000, result.markdown.length)
        assertEquals(30_000, result.extractedChars)
        assertEquals("a".repeat(30_000), result.markdown)
    }

    @Test
    fun `builtin output is truncated at maxOutputChars`() {
        cliUnavailable = true
        val html = "<p>" + "word ".repeat(10_000) + "</p>"

        val result = extractor(maxOutputChars = 1_000).extract(html)

        assertTrue(result.ok)
        assertEquals(CleanWebMarkdownExtractor.ENGINE_BUILTIN, result.engine)
        assertTrue(result.truncated)
        assertEquals(1_000, result.markdown.length)
        assertEquals(1_000, result.extractedChars)
    }

    @Test
    fun `truncation never splits a surrogate pair`() {
        cliUnavailable = true

        // "ab" then one emoji. The emoji is two chars, so a cut at 3 would split it.
        val result = extractor(maxOutputChars = 3).extract("<p>ab\uD83D\uDE00</p>")

        assertTrue(result.truncated)
        assertEquals("ab", result.markdown)
    }

    @Test
    fun `savingsPct compares extracted chars with the input HTML`() {
        cliOutput = ProcessOutput(exitCode = 0, stdout = "y".repeat(50))

        val result = extractor().extract("x".repeat(200))

        assertEquals(200, result.originalChars)
        assertEquals(50, result.extractedChars)
        assertEquals(75.0, result.savingsPct, 0.0)
    }

    @Test
    fun `savingsPct rounds to one decimal`() {
        cliOutput = ProcessOutput(exitCode = 0, stdout = "y".repeat(100))

        val result = extractor().extract("x".repeat(300))

        assertEquals(66.7, result.savingsPct, 0.0)
    }

    @Test
    fun `savingsPct is computed for the builtin stripper too`() {
        cliUnavailable = true
        // Input is 120 chars. The nav block is removed, leaving "hi" (2 chars).
        val html = "<nav>" + "n".repeat(100) + "</nav><p>hi</p>"

        val result = extractor().extract(html)

        assertEquals(120, result.originalChars)
        assertEquals("hi", result.markdown)
        assertEquals(98.3, result.savingsPct, 0.0)
    }

    private companion object {
        val FIXTURE_PAGE =
            """
            <!DOCTYPE html>
            <html>
            <head><title>Docs</title><style>body{color:red}</style></head>
            <body>
            <!-- tracking pixel -->
            <script>var secret = "do-not-include";</script>
            <nav><a href="/home">Home</a> <a href="/about">About</a></nav>
            <aside>Sidebar ad text</aside>
            <article>
              <h1>Getting   Started</h1>
              <p>Install the <a href="https://example.com/install">package</a> &amp; run it.</p>
              <h2>Usage</h2>
              <p>Call <code>run(&lt;name&gt;)</code> to start.</p>
              <ul>
                <li>First step</li>
                <li>Second step</li>
              </ul>
            <pre><code>fun main() {
                println("hi")
            }</code></pre>
            </article>
            <footer>Copyright 2026 Tessera</footer>
            </body>
            </html>
            """.trimIndent()

        val EXPECTED_FALLBACK_MARKDOWN =
            """
            Docs

            # Getting Started

            Install the [package](https://example.com/install) & run it.

            ## Usage

            Call `run(<name>)` to start.

            - First step
            - Second step

            ```
            fun main() {
                println("hi")
            }
            ```
            """.trimIndent()
    }
}
