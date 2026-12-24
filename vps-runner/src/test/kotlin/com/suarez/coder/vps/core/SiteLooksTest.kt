package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SiteLooksTest {
    private val seen = mutableListOf<String>()

    private fun sites(data: String? = "- GET https://shop.example/api/match?id=1 200") = SiteLooks { page -> data.also { seen += page } }

    @Test
    fun atTheSecondCommandTheBrowserLooksAtThePageOnce() {
        val sites = sites()
        assertEquals("", sites.afterCommand("obscura fetch https://www.shop.example/match/1 --eval \"document.title\""))
        assertEquals("another site", "", sites.afterCommand("curl -s https://news.example/"))
        val told = sites.afterCommand("curl -s -A 'Mozilla/5.0' 'https://shop.example/api/match?id=1' -o .tessera/tmp/m.json; wc -c .tessera/tmp/m.json")
        assertEquals("the page and not its data", listOf("https://www.shop.example/match/1"), seen)
        assertTrue(told, "opened https://www.shop.example/match/1 as well" in told && "\n- GET https://shop.example/api/match?id=1 200\n" in told && "view_page" in told)
        assertEquals("once for each site", "", (1..5).joinToString("") { sites.afterCommand("curl -s https://shop.example/$it") })
        assertEquals(1, seen.size)
        for (n in 1..5) repeat(2) { sites.afterCommand("curl -s https://site$n.example/") }
        assertEquals("a job that visits many sites is not held up at each", 3, seen.size)
    }

    @Test
    fun theBrowserOpensPagesOnly() {
        for (data in listOf(
            "https://api.shop.example/matches",
            "https://shop.example/api/matches?day=1",
            "https://shop.example/data/teams.json?v=2",
            "https://shop.example/main-AB12.js",
            "https://shop.example/match/\$id",
            "https://shop.example/match/{id}",
        )) {
            assertEquals(data, "", sites().let { sites -> (1..3).joinToString("") { sites.afterCommand("curl -s \"$data\" | head -c 300") } })
        }
        assertEquals(emptyList<String>(), seen)
        for (page in listOf("https://shop.example", "https://shop.example/", "https://shop.example/match.html?id=1.25", "https://shop.example/index.php", "https://shop.example/v1.2/matches/today")) {
            seen.clear()
            sites().let { sites -> repeat(2) { sites.afterCommand("curl -s '$page' | head -c 300") } }
            assertEquals(listOf(page), seen)
        }
    }

    @Test
    fun nothingIsSaidWithoutDataAndToOneWhoHasLookedOrHasNoBrowser() {
        assertEquals("", sites(data = null).let { none -> (1..4).joinToString("") { none.afterCommand("curl -s https://shop.example/$it") } })
        assertEquals("and it is not tried again", 1, seen.size)
        seen.clear()
        val looked = sites()
        assertTrue(looked.opened("https://www.shop.example/"))
        assertFalse("a page of the project", looked.opened("index.html") || looked.opened("http://localhost:5173/"))
        assertEquals("", (1..4).joinToString("") { looked.afterCommand("curl -s https://shop.example/$it") })
        assertEquals("", SiteLooks(null).let { none -> (1..4).joinToString("") { none.afterCommand("curl -s https://shop.example/$it") } })
        assertEquals(emptyList<String>(), seen)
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
        val sites = sites()
        assertFalse("a log of the project's own tests", sites.isAboutASite("grep -n FAILED .tessera/tmp/test.log"))
        sites.afterCommand("curl -s https://shop.example/ -o .tessera/tmp/page.html")
        assertTrue(sites.isAboutASite("grep -o 'odds[^,]*' .tessera/tmp/page.html"))
    }
}
