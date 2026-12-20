package com.suarez.coder.vps.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class VpsWebToolsTest {
    /** The SSRF check resolves the host before the fetcher runs. A fixed public address keeps these tests off DNS. */
    private val publicResolver: (String) -> List<java.net.InetAddress> = { listOf(java.net.InetAddress.getByName("93.184.216.34")) }

    private fun htmlFetcher(
        html: String,
        status: Int = 200,
        contentType: String = "text/html; charset=utf-8",
    ): HttpFetcher =
        HttpFetcher { _ ->
            WebRawResponse(
                status = status,
                headers = mapOf("Content-Type" to contentType),
                body = html.toByteArray(Charsets.UTF_8),
            )
        }

    private fun <T> assertNotNull(value: T?): T {
        org.junit.Assert.assertNotNull(value)
        return value!!
    }

    // ---------- DuckDuckGo parsing & uddg decoding ----------

    @Test
    fun parsesDuckDuckGoResultsWithUddgRedirectDecoding() {
        val html =
            """
            <div class="result">
              <a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fdeveloper.android.com%2Fguide%2Ftopics%2Fui&rut=abc">Jetpack Compose&nbsp;docs</a>
              <a class="result__snippet" href="#">Official <b>guide</b> for &quot;Compose&quot; UI</a>
            </div>
            <div class="result">
              <a rel="nofollow" class="result__a" href="https://kotlinlang.org/docs/coroutines-overview.html">Coroutines overview</a>
              <a class="result__snippet" href="#">Learn about coroutines</a>
            </div>
            <div class="result result--ad">
              <a class="result__a" href="/y.js">ads</a>
            </div>
            """.trimIndent()
        val result = VpsWebTools.webSearch("compose docs", maxResults = 5, fetcher = htmlFetcher(html))
        assertNull(result.error)
        assertEquals(2, result.hits.size)
        assertEquals("Jetpack Compose docs", result.hits[0].title)
        assertEquals("https://developer.android.com/guide/topics/ui", result.hits[0].url)
        assertEquals("Official guide for \"Compose\" UI", result.hits[0].snippet)
        assertEquals("https://kotlinlang.org/docs/coroutines-overview.html", result.hits[1].url)
        assertFalse(result.truncated)
    }

    @Test
    fun cleanTargetUrlDecodesUddgAndCompletesProtocolRelativeHref() {
        assertEquals(
            "https://example.com/a b?x=1",
            VpsWebTools.cleanTargetUrl("//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fa%20b%3Fx%3D1&rut=zz"),
        )
        assertEquals("https://example.com/direct", VpsWebTools.cleanTargetUrl("//example.com/direct"))
        assertEquals("https://example.com/plain", VpsWebTools.cleanTargetUrl("https://example.com/plain"))
    }

    @Test
    fun searchRespectsMaxResultsAndFlagsTruncation() {
        val hits =
            (1..4).joinToString("\n") { i ->
                """
                <a class="result__a" href="https://example.com/$i">Result $i</a>
                <a class="result__snippet" href="#">Snippet $i</a>
                """.trimIndent()
            }
        val result = VpsWebTools.webSearch("x", maxResults = 2, fetcher = htmlFetcher(hits))
        assertEquals(2, result.hits.size)
        assertTrue(result.truncated)
    }

    @Test
    fun searchReportsHttpErrorAndEmptyQuery() {
        val err = VpsWebTools.webSearch("x", fetcher = htmlFetcher("nope", status = 503))
        assertNotNull(err.error)
        assertTrue(err.error!!.contains("503"))

        val blank = VpsWebTools.webSearch("   ", fetcher = htmlFetcher("<html></html>"))
        assertNotNull(blank.error)
        assertTrue(blank.hits.isEmpty())
    }

    @Test
    fun searchRequestUsesDuckDuckGoEndpointAndEncodedQuery() {
        var seen: WebRequest? = null
        VpsWebTools.webSearch(
            "kotlin & jvm",
            fetcher =
                HttpFetcher { req ->
                    seen = req
                    WebRawResponse(200, emptyMap(), ByteArray(0))
                },
        )
        val req = assertNotNull(seen)
        assertTrue(req.url.startsWith(VpsWebTools.SEARCH_ENDPOINT + "?q="))
        assertTrue(req.url.contains("kotlin+%26+jvm") || req.url.contains("kotlin%20%26%20jvm"))
        assertEquals(VpsWebTools.DEFAULT_USER_AGENT, req.headers["User-Agent"])
    }

    // ---------- HTML to text ----------

    @Test
    fun htmlToTextStripsScriptsStylesAndTagsAndDecodesEntities() {
        val html =
            """
            <html><head>
            <script>var x = "<should not appear>";</script>
            <style>body { color: red; }</style>
            <noscript>enable js</noscript>
            </head>
            <body>
              <h1>Heading &amp; title</h1>
              <p>First   paragraph with <b>bold</b> text.</p>
              <p>Second &#252;nite &gt;quoted&lt; &quot;value&quot;.</p>
              <ul><li>alpha</li><li>beta</li></ul>
            </body></html>
            """.trimIndent()
        val (text, truncated) = VpsWebTools.htmlToText(html, maxChars = 8_000)
        assertFalse(truncated)
        assertFalse(text.contains("should not appear"))
        assertFalse(text.contains("color: red"))
        assertFalse(text.contains("enable js"))
        assertFalse(text.contains("<b>"))
        assertTrue(text.contains("Heading & title"))
        assertTrue(text.contains("First paragraph with bold text."))
        assertTrue(text.contains("Second ünite >quoted< \"value\"."))
        assertTrue(text.contains("alpha"))
        assertTrue(text.contains("beta"))
    }

    @Test
    fun htmlToTextTruncatesCleanlyToMaxChars() {
        val html = "<p>" + "word ".repeat(500) + "</p>"
        val (text, truncated) = VpsWebTools.htmlToText(html, maxChars = 100)
        assertTrue(truncated)
        assertTrue(text.length <= 100)
        assertFalse(text.endsWith(" "))
    }

    @Test
    fun plainToTextCollapsesWhitespaceAndTruncates() {
        val (text, truncated) = VpsWebTools.plainToText("a\r\n\r\n\r\n\r\nb   c", maxChars = 8_000)
        assertEquals("a\n\nb c", text)
        assertFalse(truncated)

        val (cut, wasCut) = VpsWebTools.plainToText("x".repeat(50), maxChars = 10)
        assertTrue(wasCut)
        assertEquals(10, cut.length)
    }

    @Test
    fun webFetchReturnsPlainTextForNonHtmlContent() {
        val result =
            VpsWebTools.webFetch(
                "https://example.com/robots.txt",
                fetcher =
                    HttpFetcher { _ ->
                        WebRawResponse(
                            200,
                            mapOf("Content-Type" to "text/plain"),
                            "User-agent: *\nDisallow:\n".toByteArray(),
                        )
                    },
                resolver = publicResolver,
            )
        assertNull(result.error)
        assertEquals(200, result.status)
        assertEquals("User-agent: *\nDisallow:", result.text)
    }

    @Test
    fun webFetchReportsHttpErrorStatus() {
        val result =
            VpsWebTools.webFetch(
                "https://example.com/x",
                fetcher = htmlFetcher("gone", status = 404),
                resolver = publicResolver,
            )
        assertNotNull(result.error)
        assertEquals(404, result.status)
    }

    // ---------- SSRF blocking ----------

    @Test
    fun ssrfBlocksLoopbackAndLocalhost() {
        assertBlocked("http://127.0.0.1/admin")
        assertBlocked("http://127.0.0.7:8080/")
        assertBlocked("http://localhost/secret")
        assertBlocked("https://sub.localhost/x")
        assertBlocked("http://[::1]/x")
    }

    @Test
    fun ssrfBlocksCloudMetadataAndRfc1918() {
        assertBlocked("http://169.254.169.254/latest/meta-data/")
        assertBlocked("http://10.0.0.1/internal")
        assertBlocked("http://172.16.5.5/")
        assertBlocked("http://192.168.1.1/")
        assertBlocked("http://[fe80::1]/")
        assertBlocked("http://[fd12::34]/")
        assertBlocked("http://224.0.0.1/")
        assertBlocked("http://0.0.0.0/")
    }

    @Test
    fun ssrfBlocksNonHttpSchemes() {
        assertBlocked("file:///etc/passwd")
        assertBlocked("ftp://example.com/file")
        assertBlocked("gopher://example.com/")
        assertBlocked("not a url")
    }

    @Test
    fun ssrfAllowsPublicAddresses() {
        // DNS çözümlenmez; resolver enjekte edilerek deterministik doğrulanır.
        VpsWebTools.assertSafeUrl("https://example.com/docs") {
            listOf(InetAddress.getByName("93.184.216.34"))
        }
    }

    @Test
    fun webFetchNeverCallsFetcherWhenSsrfBlocked() {
        var called = false
        val result =
            VpsWebTools.webFetch(
                "http://169.254.169.254/latest/meta-data/",
                fetcher = {
                    called = true
                    WebRawResponse(200, emptyMap(), ByteArray(0))
                },
            )
        assertFalse(called)
        assertNotNull(result.error)
        assertTrue(result.error!!.contains("SSRF"))
    }

    // ---------- redirects are re-checked on every hop ----------

    @Test
    fun redirect_into_a_private_address_is_blocked_before_the_second_request() {
        val requested = mutableListOf<String>()
        val result =
            VpsWebTools.webFetch(
                "http://93.184.216.34/start",
                fetcher = { req ->
                    requested += req.url
                    WebRawResponse(302, mapOf("Location" to "http://169.254.169.254/latest/meta-data/"), ByteArray(0))
                },
            )
        assertNotNull(result.error)
        assertTrue(result.error!!.contains("SSRF"))
        assertEquals(listOf("http://93.184.216.34/start"), requested)
    }

    @Test
    fun public_redirect_is_followed_and_final_url_is_reported() {
        val requested = mutableListOf<String>()
        val result =
            VpsWebTools.webFetch(
                "http://93.184.216.34/start",
                fetcher = { req ->
                    requested += req.url
                    if (requested.size == 1) {
                        WebRawResponse(301, mapOf("Location" to "/final"), ByteArray(0))
                    } else {
                        WebRawResponse(200, mapOf("Content-Type" to "text/html"), "<p>Done</p>".toByteArray())
                    }
                },
            )
        assertNull(result.error)
        assertEquals(listOf("http://93.184.216.34/start", "http://93.184.216.34/final"), requested)
        assertEquals("http://93.184.216.34/final", result.finalUrl)
        assertEquals("Done", result.text)
    }

    @Test
    fun redirect_loop_stops_after_the_hop_limit() {
        var calls = 0
        val result =
            VpsWebTools.webFetch(
                "http://93.184.216.34/loop",
                fetcher = { _ ->
                    calls++
                    WebRawResponse(302, mapOf("Location" to "http://93.184.216.34/loop"), ByteArray(0))
                },
            )
        assertNotNull(result.error)
        assertEquals(VpsWebTools.MAX_REDIRECTS + 1, calls)
    }

    @Test
    fun search_request_is_not_ssrf_checked_on_the_first_hop_but_redirects_are() {
        // The DuckDuckGo endpoint is fixed, so only a redirect away from it is checked.
        val result =
            VpsWebTools.webSearch(
                "tessera",
                fetcher = { _ ->
                    WebRawResponse(302, mapOf("Location" to "http://127.0.0.1/admin"), ByteArray(0))
                },
            )
        assertNotNull(result.error)
        assertTrue(result.hits.isEmpty())
    }

    private fun assertBlocked(url: String) {
        val result =
            VpsWebTools.webFetch(
                url,
                fetcher = {
                    throw AssertionError("fetcher SSRF engellenen URL için çağrılmamalıydı: $url")
                },
            )
        assertNotNull("SSRF engeli bekleniyordu: $url", result.error)
        assertTrue("Hata SSRF/bağlantı kaynaklı olmalı: ${result.error}", result.error!!.isNotBlank())
    }
}
