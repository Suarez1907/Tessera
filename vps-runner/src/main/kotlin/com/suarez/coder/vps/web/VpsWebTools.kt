package com.suarez.coder.vps.web

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

/** Tek bir DuckDuckGo arama sonucu. */
data class WebSearchHit(
    val title: String,
    val url: String,
    val snippet: String,
)

/** `webSearch` çıktısı. [error] doluysa arama yapılamamış demektir. */
data class WebSearchResult(
    val query: String,
    val hits: List<WebSearchHit>,
    val truncated: Boolean,
    val error: String? = null,
)

/** `webFetch` çıktısı. [error] doluysa sayfa alınamamış demektir. */
data class WebFetchResult(
    val url: String,
    val finalUrl: String,
    val status: Int,
    val contentType: String,
    val text: String,
    val bytes: Int,
    val truncated: Boolean,
    val error: String? = null,
)

/** Enjekte edilebilir HTTP isteği. [maxBytes] aşılmazsa gövde o noktada kesilir. */
data class WebRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = mapOf("User-Agent" to VpsWebTools.DEFAULT_USER_AGENT),
    val connectTimeoutMs: Int = VpsWebTools.DEFAULT_TIMEOUT_MS,
    val readTimeoutMs: Int = VpsWebTools.DEFAULT_TIMEOUT_MS,
    val maxBytes: Int = VpsWebTools.MAX_BODY_BYTES,
)

/** Ham HTTP yanıtı. */
class WebRawResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
)

/**
 * HTTP taşıyıcı arayüz. Unit testlerde deterministik sahte yanıtlar enjekte etmek için kullanılır;
 * canlı ağ çağrısı gerekmez.
 */
fun interface HttpFetcher {
    fun fetch(req: WebRequest): WebRawResponse
}

/**
 * Sıfır API anahtarı ile internet araştırma araçları:
 * - [webSearch]: DuckDuckGo HTML (`https://html.duckduckgo.com/html/`) uç noktasını sorgular,
 *   `uddg=` yönlendirme parametrelerini çözer, başlık/URL/özet çıkarır.
 * - [webFetch]: sıkı SSRF koruması (yalnızca http/https; loopback, RFC1918, link-local,
 *   multicast/unspecified reddedilir) ile bir sayfayı indirir, HTML'i okunur düz metne çevirir.
 *
 * Harici HTML ayrıştırıcı bağımlılığı yoktur; regex tabanlı, toleranslı bir ayrıştırma kullanılır.
 */
object VpsWebTools {
    const val DEFAULT_TIMEOUT_MS = 10_000
    const val MAX_BODY_BYTES = 512 * 1024
    const val SEARCH_ENDPOINT = "https://html.duckduckgo.com/html/"
    const val MAX_REDIRECTS = 5
    private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
    internal val SYSTEM_RESOLVER: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }
    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0 Safari/537.36 TesseraResearch/1.0"

    private val RESULT_ANCHOR =
        Regex("""<a\b([^>]*)>(.*?)</a>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val HREF_ATTR = Regex("""href\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val SCRIPTISH_BLOCK =
        Regex("""(?is)<(script|style|noscript)\b[^>]*>.*?</\1\s*>""")
    private val BLOCK_LEVEL_TAGS =
        Regex(
            """(?i)</?(?:br|p|div|li|ul|ol|tr|table|thead|tbody|h[1-6]|blockquote|pre|section|article|header|footer|nav|aside|main|figure|figcaption|dl|dd|dt|hr)\b[^>]*>?""",
        )
    private val ANY_TAG = Regex("""<[^>]*>""")
    private val ENTITY = Regex("""&(#\d+|#[xX][0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]{1,10});""")
    private val SPACES = Regex("""[ \t\u000B\u000C\r]+""")
    private val BLANK_LINES = Regex("""\n{3,}""")

    /**
     * DuckDuckGo HTML arama uç noktasını sorgular. [fetcher] enjekte edilerek testlerde
     * canlı ağ olmadan deterministik çalışması sağlanır.
     */
    fun webSearch(
        query: String,
        maxResults: Int = 5,
        fetcher: HttpFetcher = DefaultHttpFetcher,
        connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): WebSearchResult {
        val q = query.trim()
        if (q.isEmpty()) return WebSearchResult(query, emptyList(), false, "Boş sorgu")
        val limit = maxResults.coerceIn(1, 20)
        val url = SEARCH_ENDPOINT + "?q=" + URLEncoder.encode(q, "UTF-8")
        return try {
            val (resp, _) =
                fetchChecked(
                    url = url,
                    fetcher = fetcher,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = readTimeoutMs,
                    maxBytes = MAX_BODY_BYTES,
                    checkFirstHop = false,
                )
            if (resp.status !in 200..299) {
                return WebSearchResult(q, emptyList(), false, "DuckDuckGo HTTP ${resp.status} yanıtı döndü")
            }
            val html = resp.body.toString(StandardCharsets.UTF_8)
            val all = parseDuckDuckGo(html)
            if (all.isEmpty()) {
                return WebSearchResult(q, emptyList(), false, "Sonuç bulunamadı (arama servisi boş yanıt verdi)")
            }
            WebSearchResult(q, all.take(limit), truncated = all.size > limit)
        } catch (t: Throwable) {
            WebSearchResult(q, emptyList(), false, t.message?.take(200) ?: t.javaClass.simpleName)
        }
    }

    /**
     * SSRF koruması: bağlantı KURULMADAN ÖNCE çağrılır. Yalnızca `http`/`https` şemaları,
     * çözümlenen adresler loopback/RFC1918/link-local/multicast/unspecified değilse geçer.
     *
     * @throws SecurityException URL güvenli değilse.
     */
    internal fun assertSafeUrl(
        url: String,
        resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    ) {
        val uri =
            try {
                URI(url)
            } catch (t: Throwable) {
                throw SecurityException("web_fetch SSRF engeli: URL çözümlenemedi")
            }
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") {
            throw SecurityException("web_fetch SSRF engeli: yalnızca http/https izinlidir (şema='$scheme')")
        }
        val host =
            uri.host
                ?.trim()
                ?.lowercase()
                .orEmpty()
        if (host.isBlank()) {
            throw SecurityException("web_fetch SSRF engeli: hostname boş")
        }
        if (host == "localhost" || host.endsWith(".localhost")) {
            throw SecurityException("web_fetch SSRF engeli: 'localhost' çözümlenemez")
        }
        val addresses =
            try {
                resolver(host)
            } catch (t: Throwable) {
                throw SecurityException("web_fetch: hostname çözümlenemedi: $host")
            }
        if (addresses.isEmpty()) {
            throw SecurityException("web_fetch SSRF engeli: '$host' için adres çözümlenemedi")
        }
        for (addr in addresses) {
            if (isBlockedAddress(addr)) {
                throw SecurityException(
                    "web_fetch SSRF engeli: '${addr.hostAddress}' yerel/özel bir adres",
                )
            }
        }
    }

    /** Loopback, unspecified, link-local (169.254/16, fe80::/10), RFC1918, multicast ve IPv6 ULA engellenir. */
    internal fun isBlockedAddress(addr: InetAddress): Boolean {
        if (
            addr.isLoopbackAddress ||
            addr.isAnyLocalAddress ||
            addr.isLinkLocalAddress ||
            addr.isMulticastAddress ||
            addr.isSiteLocalAddress
        ) {
            return true
        }
        val b = addr.address
        if (b.size == 4) {
            val first = b[0].toInt() and 0xFF
            // 0.0.0.0/8 ("this host") ve CGNAT 100.64.0.0/10.
            if (first == 0) return true
            if (first == 100 && (b[1].toInt() and 0xFF) in 64..127) return true
        } else if (b.size == 16) {
            // IPv6 unique-local fc00::/7.
            if ((b[0].toInt() and 0xFE) == 0xFC) return true
        }
        return false
    }

    /**
     * Bir URL'i indirir (SSRF kontrolü bağlantıdan önce), HTML'i düz metne çevirir ve
     * [maxChars] ile temiz biçimde kırpar.
     */
    fun webFetch(
        url: String,
        maxChars: Int = 8_000,
        fetcher: HttpFetcher = DefaultHttpFetcher,
        connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
        resolver: (String) -> List<InetAddress> = SYSTEM_RESOLVER,
        maxBytes: Int = MAX_BODY_BYTES,
    ): WebFetchResult {
        val target = url.trim()
        val limit = maxChars.coerceAtLeast(1)
        return try {
            val (resp, finalUrl) =
                fetchChecked(
                    url = target,
                    fetcher = fetcher,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = readTimeoutMs,
                    maxBytes = maxBytes,
                    resolver = resolver,
                )
            val contentType =
                resp.headers.entries
                    .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                    ?.value
                    .orEmpty()
            if (resp.status !in 200..299) {
                return WebFetchResult(
                    url = target,
                    finalUrl = target,
                    status = resp.status,
                    contentType = contentType,
                    text = "",
                    bytes = resp.body.size,
                    truncated = false,
                    error = "HTTP ${resp.status}",
                )
            }
            val raw = resp.body.toString(charsetFrom(contentType))
            val (text, truncated) =
                if (contentType.contains("html", ignoreCase = true) || raw.startsWith("<")) {
                    htmlToText(raw, limit)
                } else {
                    plainToText(raw, limit)
                }
            WebFetchResult(
                url = target,
                finalUrl = finalUrl,
                status = resp.status,
                contentType = contentType,
                text = text,
                bytes = resp.body.size,
                truncated = truncated,
            )
        } catch (t: Throwable) {
            WebFetchResult(
                url = target,
                finalUrl = target,
                status = 0,
                contentType = "",
                text = "",
                bytes = 0,
                truncated = false,
                error = t.message?.take(200) ?: t.javaClass.simpleName,
            )
        }
    }

    /**
     * Fetches [url] and follows redirects by hand, so every hop passes [assertSafeUrl] before it is requested.
     * An automatic redirect would let a public URL send the request to a loopback or RFC1918 address.
     * With [checkFirstHop] false the first request is not checked; only the redirect targets are.
     *
     * @return the final response and the URL it came from.
     */
    internal fun fetchChecked(
        url: String,
        fetcher: HttpFetcher,
        connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
        maxBytes: Int = MAX_BODY_BYTES,
        checkFirstHop: Boolean = true,
        resolver: (String) -> List<InetAddress> = SYSTEM_RESOLVER,
    ): Pair<WebRawResponse, String> {
        var current = url
        for (hop in 0..MAX_REDIRECTS) {
            if (hop > 0 || checkFirstHop) assertSafeUrl(current, resolver)
            val resp =
                fetcher.fetch(
                    WebRequest(
                        url = current,
                        connectTimeoutMs = connectTimeoutMs,
                        readTimeoutMs = readTimeoutMs,
                        maxBytes = maxBytes,
                    ),
                )
            val location =
                resp.headers.entries
                    .firstOrNull { it.key.equals("Location", ignoreCase = true) }
                    ?.value
                    ?.trim()
            if (resp.status !in REDIRECT_STATUSES || location.isNullOrEmpty()) return resp to current
            current = URI(current).resolve(location).toString()
        }
        throw SecurityException("web_fetch: yönlendirme sayısı sınırı aşıldı (>$MAX_REDIRECTS)")
    }

    /** DuckDuckGo HTML sayfasından başlık/URL/özet listesi çıkarır (harici parser yok). */
    internal fun parseDuckDuckGo(html: String): List<WebSearchHit> {
        val titles = ArrayList<WebSearchHit>()
        val snippets = ArrayList<String>()
        for (m in RESULT_ANCHOR.findAll(html)) {
            val attrs = m.groupValues[1]
            val inner = m.groupValues[2]
            if (!attrs.contains("result__a", ignoreCase = true) &&
                !attrs.contains("result__snippet", ignoreCase = true)
            ) {
                continue
            }
            val text = stripTags(inner).let { collapseInline(decodeEntities(it)) }.trim()
            if (attrs.contains("result__snippet", ignoreCase = true)) {
                snippets += text
                continue
            }
            val href =
                HREF_ATTR
                    .find(attrs)
                    ?.groupValues
                    ?.get(1)
                    .orEmpty()
            val target = cleanTargetUrl(href)
            if (target.isBlank() || !target.startsWith("http")) continue
            titles += WebSearchHit(title = text, url = target, snippet = "")
        }
        return titles.mapIndexed { index, hit ->
            hit.copy(snippet = snippets.getOrNull(index).orEmpty())
        }
    }

    /**
     * DuckDuckGo yönlendirme bağlantısını (`//duckduckgo.com/l/?uddg=<encoded>&rut=...`)
     * temiz hedef URL'ye çevirir; `uddg` yoksa href aynen döner (varsa `//` şeması tamamlanır).
     */
    internal fun cleanTargetUrl(rawHref: String): String {
        var href = decodeEntities(rawHref.trim())
        if (href.startsWith("//")) href = "https:$href"
        val queryIndex = href.indexOf('?')
        if (queryIndex > 0) {
            for (part in href.substring(queryIndex + 1).split('&')) {
                val eq = part.indexOf('=')
                if (eq > 0 && part.substring(0, eq) == "uddg") {
                    val decoded =
                        try {
                            URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                        } catch (t: Throwable) {
                            continue
                        }
                    if (decoded.startsWith("http://") || decoded.startsWith("https://")) return decoded
                }
            }
        }
        return href
    }

    /**
     * HTML'i okunur düz metne çevirir: `<script>`/`<style>`/`<noscript>` blokları, blok seviyesi
     * etiketler ve tüm HTML etiketleri temizlenir; yaygın varlıklar çözülür; aşırı boşluklar
     * sadeleşir; metin [maxChars] ile temiz biçimde kırpılır.
     *
     * @return (metin, kırpıldı mı) ikilisi.
     */
    internal fun htmlToText(
        html: String,
        maxChars: Int,
    ): Pair<String, Boolean> {
        val limit = maxChars.coerceAtLeast(1)
        var s = SCRIPTISH_BLOCK.replace(html, " ")
        s = BLOCK_LEVEL_TAGS.replace(s, "\n")
        // Etiketler boşluğa sadeleşir; bitişik kelimeler birleşmez ("<b>bold</b> text" -> "bold text").
        s = ANY_TAG.replace(s, " ")
        s = decodeEntities(s)
        s = collapseWhitespace(s)
        val truncated = s.length > limit
        val text = if (truncated) s.take(limit).trimEnd() else s
        return text to truncated
    }

    /** Düz metin girdilerde yalnızca boşluk sadeleştirme + kırpma uygulanır. */
    internal fun plainToText(
        raw: String,
        maxChars: Int,
    ): Pair<String, Boolean> {
        val limit = maxChars.coerceAtLeast(1)
        val s = collapseWhitespace(raw.replace("\r\n", "\n").replace('\r', '\n'))
        val truncated = s.length > limit
        val text = if (truncated) s.take(limit).trimEnd() else s
        return text to truncated
    }

    private fun collapseWhitespace(input: String): String {
        var s = input.replace('\u00A0', ' ')
        s = SPACES.replace(s, " ")
        s = s.lines().joinToString("\n") { it.trim() }
        s = BLANK_LINES.replace(s, "\n\n")
        return s.trim()
    }

    private fun collapseInline(input: String): String = SPACES.replace(input, " ")

    private fun stripTags(input: String): String = ANY_TAG.replace(input, " ")

    /** Yaygın ad ve sayısal HTML varlıklarını çözer. */
    internal fun decodeEntities(input: String): String {
        if (!input.contains('&')) return input
        return ENTITY.replace(input) { match ->
            val body = match.groupValues[1]
            when {
                body == "amp" -> {
                    "&"
                }

                body == "lt" -> {
                    "<"
                }

                body == "gt" -> {
                    ">"
                }

                body == "quot" -> {
                    "\""
                }

                body == "apos" -> {
                    "'"
                }

                body == "nbsp" -> {
                    " "
                }

                body.startsWith("#x") || body.startsWith("#X") -> {
                    codePointOf(body.substring(2), 16)
                }

                body.startsWith("#") -> {
                    codePointOf(body.substring(1), 10)
                }

                else -> {
                    match.value
                }
            }
        }
    }

    private fun codePointOf(
        digits: String,
        radix: Int,
    ): String =
        try {
            val cp = digits.toInt(radix)
            if (cp in 1..Character.MAX_CODE_POINT) String(Character.toChars(cp)) else ""
        } catch (t: Throwable) {
            ""
        }

    private fun charsetFrom(contentType: String): Charset {
        val match = Regex("""charset\s*=\s*"?([\w-]+)""", RegexOption.IGNORE_CASE).find(contentType)
        val name = match?.groupValues?.get(1).orEmpty()
        return try {
            if (name.isBlank()) StandardCharsets.UTF_8 else Charset.forName(name)
        } catch (t: Throwable) {
            StandardCharsets.UTF_8
        }
    }
}

/** `web_search` çıktısının araç döngüsüne basılan düz metin biçimi. */
fun WebSearchResult.render(): String {
    if (error != null) return "web_search hatası: $error"
    if (hits.isEmpty()) return "'$query' için sonuç bulunamadı."
    val sb = StringBuilder()
    sb.append("Arama: ").append(query).append('\n')
    hits.forEachIndexed { index, hit ->
        sb
            .append('[')
            .append(index + 1)
            .append("] ")
            .append(hit.title)
            .append('\n')
        sb.append("    ").append(hit.url).append('\n')
        if (hit.snippet.isNotBlank()) sb.append("    ").append(hit.snippet).append('\n')
    }
    if (truncated) sb.append("(sonuçlar maxResults ile sınırlı)")
    return sb.toString().trimEnd()
}

/** `web_fetch` çıktısının araç döngüsüne basılan düz metin biçimi. */
fun WebFetchResult.render(): String {
    if (error != null) return "web_fetch hatası: $error"
    val sb = StringBuilder()
    sb
        .append("URL: ")
        .append(url)
        .append(" (HTTP ")
        .append(status)
        .append(")\n")
    if (contentType.isNotBlank()) sb.append("Content-Type: ").append(contentType).append('\n')
    sb.append("---\n").append(text)
    if (truncated) sb.append("\n[... içerik kırpıldı ...]")
    return sb.toString()
}

/** Varsayılan taşıyıcı: `HttpURLConnection` ile zaman sınırlı, [WebRequest.maxBytes] capped indirme. */
object DefaultHttpFetcher : HttpFetcher {
    override fun fetch(req: WebRequest): WebRawResponse {
        val conn =
            (URI(req.url).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = req.method
                connectTimeout = req.connectTimeoutMs.coerceAtLeast(1)
                readTimeout = req.readTimeoutMs.coerceAtLeast(1)
                // Redirects are followed by fetchChecked, which re-checks SSRF on every hop.
                instanceFollowRedirects = false
                req.headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
        try {
            val status = conn.responseCode
            val headers =
                conn.headerFields.entries
                    .filter { it.key != null }
                    .associate { (k, v) -> k!! to v.joinToString(", ") }
            val stream = if (status in 200..399) conn.inputStream else conn.errorStream
            val body =
                if (stream == null) {
                    ByteArray(0)
                } else {
                    // Some servers, such as Stack Exchange's, compress every answer, whether or not one asks for it.
                    val zipped = conn.contentEncoding.equals("gzip", ignoreCase = true)
                    stream.use { (if (zipped) GZIPInputStream(it) else it).readNBytes(req.maxBytes.coerceAtLeast(1) + 1) }
                }
            return WebRawResponse(status, headers, body)
        } finally {
            conn.disconnect()
        }
    }
}
