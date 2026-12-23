package com.suarez.coder.vps.web

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * A web search for a server. General search engines ask visitors from a data centre to prove that they are human, so the
 * runner gets nothing from them. This one asks sources that offer a search to programs, all at once: Stack Overflow, GitHub,
 * MDN, Hacker News and Wikipedia. Where DuckDuckGo does answer, its results come first.
 */
internal class OpenWebSearch(
    private val fetcher: HttpFetcher = DefaultHttpFetcher,
    /** Lets GitHub answer; without a token it turns away whole data centres. It goes to GitHub only. */
    private val githubToken: String = "",
    private val githubApi: String = "https://api.github.com",
    private val closed: AtomicLong = engineClosedUntil,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Results(
        val source: String,
        val hits: List<WebSearchHit>,
    )

    private class Source(
        val name: String,
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val read: (JSONObject) -> List<WebSearchHit>,
    )

    /** What each source found, the general engine first. Sources that found nothing or did not answer are left out. */
    fun search(query: String): List<Results> {
        val asked = query.trim().take(MAX_QUERY_CHARS)
        if (asked.isEmpty()) return emptyList()
        val engine = if (clock() < closed.get()) emptyList() else listOf("Web" to inBackground { engine(asked) })
        val open = sources(URLEncoder.encode(asked, "UTF-8")).map { source -> source.name to inBackground { ask(source) } }
        return (engine + open).map { (name, hits) -> Results(name, foundBy(hits)) }.filter { it.hits.isNotEmpty() }
    }

    private fun foundBy(source: CompletableFuture<List<WebSearchHit>>): List<WebSearchHit> =
        try {
            source.get()
        } catch (_: ExecutionException) {
            emptyList()
        }

    private fun engine(query: String): List<WebSearchHit> {
        val watched =
            HttpFetcher { request ->
                // It wants to see a human. Asking on would only be a nuisance.
                fetcher.fetch(request).also { if (it.status == ASKS_FOR_A_HUMAN) closed.set(clock() + ENGINE_PAUSE_MS) }
            }
        return VpsWebTools.webSearch(query, MAX_ENGINE_HITS, watched).hits
    }

    private fun sources(q: String): List<Source> {
        val github = if (githubToken.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer $githubToken", "Accept" to "application/vnd.github+json")
        return listOf(
            Source("Stack Overflow", "https://api.stackexchange.com/2.3/search/excerpts?order=desc&sort=relevance&site=stackoverflow&pagesize=4&q=$q") { answer ->
                answer.list("items").map {
                    val id = it.optLong("answer_id").takeIf { id -> id > 0 }
                    val kind = if (id == null) "question" else if (it.optBoolean("is_accepted")) "accepted answer" else "answer"
                    WebSearchHit("${it.text("title")} ($kind, score ${it.optInt("score")})", "https://stackoverflow.com/${if (id == null) "q/${it.optLong("question_id")}" else "a/$id"}", it.text("excerpt"))
                }
            },
            Source("GitHub issues", "$githubApi/search/issues?per_page=4&q=$q+is:issue", github) { answer ->
                answer.list("items").map { WebSearchHit("${it.text("title")} (${it.text("state")})", it.text("html_url"), it.text("body")) }
            },
            Source("GitHub repositories", "$githubApi/search/repositories?per_page=3&q=$q", github) { answer ->
                answer.list("items").map { WebSearchHit("${it.text("full_name")} (${it.optInt("stargazers_count")} stars, last push ${it.text("pushed_at").take(10)})", it.text("html_url"), it.text("description")) }
            },
            Source("MDN", "https://developer.mozilla.org/api/v1/search?locale=en-US&size=3&q=$q") { answer ->
                // It always answers with something; below this score it has nothing to do with the question.
                answer.list("documents").filter { it.optDouble("score", 0.0) >= MIN_MDN_SCORE }.map { WebSearchHit(it.text("title"), "https://developer.mozilla.org${it.text("mdn_url")}", it.text("summary")) }.take(3)
            },
            Source("Hacker News", "https://hn.algolia.com/api/v1/search?tags=story&hitsPerPage=3&query=$q") { answer ->
                answer.list("hits").map { WebSearchHit("${it.text("title")} (${it.text("created_at").take(10)}, ${it.optInt("points")} points)", it.text("url").ifEmpty { "https://news.ycombinator.com/item?id=${it.text("objectID")}" }, "") }
            },
            Source("Wikipedia", "https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=2&srsearch=$q") { answer ->
                answer.optJSONObject("query")?.list("search").orEmpty().map { WebSearchHit(it.text("title"), "https://en.wikipedia.org/wiki/${URLEncoder.encode(it.text("title").replace(' ', '_'), "UTF-8")}", it.text("snippet")) }
            },
        )
    }

    private fun ask(source: Source): List<WebSearchHit> {
        val answer = fetcher.fetch(WebRequest(source.url, headers = mapOf("User-Agent" to USER_AGENT) + source.headers, connectTimeoutMs = 5_000, readTimeoutMs = LIMIT_MS.toInt()))
        if (answer.status !in 200..299) return emptyList()
        return source
            .read(JSONObject(answer.body.toString(StandardCharsets.UTF_8)))
            .filter { it.title.isNotBlank() && it.url.startsWith("http") }
            .map { WebSearchHit(plain(it.title, MAX_TITLE_CHARS), it.url, plain(it.snippet, MAX_SNIPPET_CHARS)) }
    }

    private fun plain(
        html: String,
        maxChars: Int,
    ): String = VpsWebTools.htmlToText(html, maxChars).first.replace('\n', ' ')

    private fun <T> inBackground(work: () -> T): CompletableFuture<T> =
        CompletableFuture.supplyAsync({ work() }) { Thread(it, "web-search").apply { isDaemon = true }.start() }.orTimeout(LIMIT_MS, TimeUnit.MILLISECONDS)

    companion object {
        private const val USER_AGENT = "TesseraResearch/1.0"
        private const val LIMIT_MS = 8_000L
        private const val MAX_QUERY_CHARS = 200
        private const val MAX_ENGINE_HITS = 6
        private const val MAX_TITLE_CHARS = 160
        private const val MAX_SNIPPET_CHARS = 240

        /** Of six test queries the two about the web scored 99 and 294, and no unrelated result of the others came above 77. */
        private const val MIN_MDN_SCORE = 85.0
        private const val ENGINE_PAUSE_MS = 6L * 60 * 60 * 1000

        /** The status of DuckDuckGo's page with a riddle instead of results. */
        private const val ASKS_FOR_A_HUMAN = 202

        /** When to try the general engine again, for all jobs of this runner. */
        private val engineClosedUntil = AtomicLong(0)

        private fun JSONObject.list(key: String): List<JSONObject> = (optJSONArray(key) ?: JSONArray()).let { items -> (0 until items.length()).mapNotNull { items.optJSONObject(it) } }

        private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key).trim()
    }
}
