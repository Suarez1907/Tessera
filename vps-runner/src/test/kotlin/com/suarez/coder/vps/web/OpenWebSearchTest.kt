package com.suarez.coder.vps.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class OpenWebSearchTest {
    private val asked = ConcurrentHashMap<String, WebRequest>()
    private val closed = AtomicLong(0)
    private var now = 1_000L

    /** Answers by a part of the address; everything else is a 404. */
    private fun search(
        answers: Map<String, String>,
        engineStatus: Int = 200,
    ) = OpenWebSearch(
        fetcher = { request ->
            asked[request.url.substringAfter("://").substringBefore("/") + request.url.substringAfter("://").substringAfter("/").substringBefore("?").let { "/$it" }] = request
            val body = answers.entries.firstOrNull { it.key in request.url }?.value
            val status = if ("duckduckgo" in request.url) engineStatus else if (body == null) 404 else 200
            WebRawResponse(status, emptyMap(), body.orEmpty().toByteArray())
        },
        githubToken = "t0ken",
        closed = closed,
        clock = { now },
    )

    @Test
    fun everySourceIsReadInItsOwnShape() {
        val found =
            search(
                mapOf(
                    "stackexchange" to
                        """{"items":[{"item_type":"answer","answer_id":7,"question_id":5,"score":541,"is_accepted":true,"title":"Cancel a fetch() &quot;request&quot;","excerpt":"use <span>AbortController</span>\nhere"},{"item_type":"question","question_id":9,"score":2,"title":"Other","excerpt":""}]}""",
                    "search/issues" to """{"items":[{"title":"Crash on start","state":"closed","html_url":"https://github.com/a/b/issues/1","body":null}]}""",
                    "search/repositories" to """{"items":[{"full_name":"square/okhttp","stargazers_count":46000,"pushed_at":"2026-12-20T10:00:00Z","html_url":"https://github.com/square/okhttp","description":"HTTP client"}]}""",
                    "developer.mozilla" to """{"documents":[{"title":"AbortSignal","mdn_url":"/en-US/docs/Web/API/AbortSignal","score":110.2,"summary":"A signal"},{"title":"Lazy loading","mdn_url":"/x","score":71,"summary":"no"}]}""",
                    "hn.algolia" to """{"hits":[{"title":"Raft","points":411,"created_at":"2014-05-01T00:00:00Z","url":null,"objectID":"42"}]}""",
                    "wikipedia" to """{"query":{"search":[{"title":"Raft (algorithm)","snippet":"<b>Raft</b> is a consensus algorithm"}]}}""",
                ),
            ).search("cancel fetch")

        assertEquals(listOf("Stack Overflow", "GitHub issues", "GitHub repositories", "MDN", "Hacker News", "Wikipedia"), found.map { it.source })
        assertEquals(WebSearchHit("Cancel a fetch() \"request\" (accepted answer, score 541)", "https://stackoverflow.com/a/7", "use AbortController here"), found[0].hits[0])
        assertEquals("https://stackoverflow.com/q/9", found[0].hits[1].url)
        assertEquals(WebSearchHit("Crash on start (closed)", "https://github.com/a/b/issues/1", ""), found[1].hits.single())
        assertEquals("square/okhttp (46000 stars, last push 2026-12-20)", found[2].hits.single().title)
        assertEquals("a page that has nothing to do with the words is left out", listOf("AbortSignal"), found[3].hits.map { it.title })
        assertEquals(WebSearchHit("Raft (2014-05-01, 411 points)", "https://news.ycombinator.com/item?id=42", ""), found[4].hits.single())
        assertEquals("https://en.wikipedia.org/wiki/Raft_%28algorithm%29", found[5].hits.single().url)
    }

    @Test
    fun theTokenGoesToGitHubAlone() {
        search(emptyMap()).search("anything")
        val withToken = asked.values.filter { it.headers.containsKey("Authorization") }.map { it.url.substringAfter("://").substringBefore("/") }
        assertEquals(listOf("api.github.com", "api.github.com"), withToken)
    }

    @Test
    fun oneSourceThatFailsDoesNotHideTheOthers() {
        val found =
            OpenWebSearch(
                fetcher = { request ->
                    if ("stackexchange" in request.url) error("connection reset")
                    WebRawResponse(200, emptyMap(), if ("wikipedia" in request.url) """{"query":{"search":[{"title":"Raft","snippet":"x"}]}}""".toByteArray() else "<html>".toByteArray())
                },
                closed = closed,
            ).search("raft")
        assertEquals(listOf("Wikipedia"), found.map { it.source })
    }

    @Test
    fun anEngineThatWantsToSeeAHumanIsLeftAloneForHours() {
        val blocked = search(emptyMap(), engineStatus = 202)
        fun engineWasAsked() = asked.keys.any { "duckduckgo" in it }

        blocked.search("one")
        assertTrue(engineWasAsked())
        asked.clear()
        now += 60_000
        blocked.search("two")
        assertTrue("asked again although it had turned us away", !engineWasAsked())
        now += 7L * 60 * 60 * 1000
        blocked.search("three")
        assertTrue("never tried again", engineWasAsked())
    }
}
