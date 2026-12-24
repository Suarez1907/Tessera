package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SiteLooksTest {
    @Test
    fun theSecondCommandAtTheSameSiteIsToldAboutTheBrowserOnce() {
        val sites = SiteLooks(hasBrowser = true)
        assertEquals("", sites.afterCommand("obscura fetch https://www.shop.example/match/1 --eval \"document.title\""))
        assertEquals("another site", "", sites.afterCommand("curl -s https://news.example/"))
        val note = sites.afterCommand("curl -s -A 'Mozilla/5.0' 'https://shop.example/api/match?id=1' -o .tessera/tmp/m.json; wc -c .tessera/tmp/m.json")
        assertTrue(note, note.startsWith("\n[harness] Looking for where shop.example gets its data? Open the page with view_page"))
        assertEquals("it does not nag", "", (1..5).joinToString("") { sites.afterCommand("curl -s https://shop.example/$it") })
    }

    @Test
    fun nothingIsSaidToOneWhoHasLookedOrHasNoBrowser() {
        val looked = SiteLooks(hasBrowser = true)
        assertTrue(looked.opened("https://www.shop.example/"))
        assertFalse("a page of the project", looked.opened("index.html") || looked.opened("http://localhost:5173/"))
        assertEquals("", (1..4).joinToString("") { looked.afterCommand("curl -s https://shop.example/$it") })
        assertEquals("", SiteLooks(hasBrowser = false).let { none -> (1..4).joinToString("") { none.afterCommand("curl -s https://shop.example/$it") } })
    }

    @Test
    fun aCommandIsAboutASiteWhenItGetsSomethingFromThere() {
        assertEquals("shop.example", SiteLooks.siteOf("python3 - <<'PY'\nimport requests\nprint(requests.get('https://shop.example/api').json())\nPY"))
        for (other in listOf(
            "./gradlew test",
            "curl -s http://localhost:8080/health",
            "curl -s http://127.0.0.1:8080/",
            "curl -L https://github.com/a/b/releases/download/v1/tool.tar.gz -o tool.tar.gz",
            "curl -s https://pypi.org/pypi/requests/json",
            "grep -rn 'https://shop.example' src",
        )) {
            assertNull(other, SiteLooks.siteOf(other))
        }
        val sites = SiteLooks(hasBrowser = true)
        assertFalse("a log of the project's own tests", sites.isAboutASite("grep -n FAILED .tessera/tmp/test.log"))
        sites.afterCommand("curl -s https://shop.example/ -o .tessera/tmp/page.html")
        assertTrue(sites.isAboutASite("grep -o 'odds[^,]*' .tessera/tmp/page.html"))
    }
}
