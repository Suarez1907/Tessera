package com.suarez.coder.tools

import android.util.Base64
import com.suarez.coder.llm.Http
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class ToolException(message: String) : Exception(message)

class GitHub(private val token: () -> String) {
    private val api get() = API

    /**
     * Short-lived read cache shared by every GitHub instance (foreground and background agents): file contents, trees
     * and default branches are read many times per task. Any write through this class clears the repo's entries, so
     * our own commits are always seen; external pushes show up after the TTL at the latest.
     */
    object ReadCache {
        private class Entry(val at: Long, val value: Any?, val size: Int)
        private val map = LinkedHashMap<String, Entry>(64, 0.75f, true)
        private var total = 0L
        const val MAX_CHARS = 6_000_000L
        const val MAX_ITEM_CHARS = 400_000
        var hits = 0L; private set
        var misses = 0L; private set

        @Synchronized fun get(key: String, ttlMs: Long, now: Long = System.currentTimeMillis()): Pair<Boolean, Any?> {
            val e = map[key] ?: return (false to null).also { misses++ }
            if (now - e.at > ttlMs) { map.remove(key); total -= e.size; misses++; return false to null }
            hits++
            return true to e.value
        }

        @Synchronized fun put(key: String, value: Any?, size: Int, now: Long = System.currentTimeMillis()) {
            if (size > MAX_ITEM_CHARS) return
            map.remove(key)?.let { total -= it.size }
            map[key] = Entry(now, value, size); total += size
            val it = map.entries.iterator()
            while ((total > MAX_CHARS || map.size > 300) && it.hasNext()) { val e = it.next(); total -= e.value.size; it.remove() }
        }

        /** Drops a repo's entries (blank = everything). */
        @Synchronized fun invalidate(repo: String) {
            val prefix = repo.lowercase() + "|"
            val it = map.entries.iterator()
            while (it.hasNext()) { val e = it.next(); if (repo.isBlank() || e.key.startsWith(prefix)) { total -= e.value.size; it.remove() } }
        }

        @Synchronized fun clear() { map.clear(); total = 0 }
        fun key(repo: String, vararg parts: String?) = repo.lowercase() + "|" + parts.joinToString("|") { it ?: "" }

        const val FILE_TTL = 90_000L
        const val TREE_TTL = 60_000L
        const val BRANCH_TTL = 600_000L
    }

    /**
     * Conditional requests: GET responses are kept with their ETag; asking again with If-None-Match returns 304 when
     * nothing changed, which GitHub does not count against the rate limit and which carries no body.
     */
    object ETags {
        private class Entry(val etag: String, val body: String, val type: String?)
        private val map = LinkedHashMap<String, Entry>(64, 0.75f, true)
        private var total = 0L
        const val MAX_CHARS = 8_000_000L
        var revalidated = 0L; private set
        var stored = 0L; private set

        @Synchronized fun etag(key: String): String? = map[key]?.etag
        @Synchronized fun hit(key: String): Http.Result? = map[key]?.let { revalidated++; Http.Result(200, it.body, it.type, etag = it.etag) }
        @Synchronized fun put(key: String, etag: String, body: String, type: String?) {
            if (body.length > ReadCache.MAX_ITEM_CHARS) return
            map.remove(key)?.let { total -= it.body.length }
            map[key] = Entry(etag, body, type); total += body.length; stored++
            val it = map.entries.iterator()
            while (total > MAX_CHARS && it.hasNext()) { val e = it.next(); total -= e.value.body.length; it.remove() }
        }
        @Synchronized fun clear() { map.clear(); total = 0 }
    }

    private suspend fun <T> cached(key: String, ttl: Long, size: (T) -> Int, load: suspend () -> T): T {
        val (hit, v) = ReadCache.get(key, ttl)
        @Suppress("UNCHECKED_CAST")
        if (hit) return v as T
        return load().also { ReadCache.put(key, it, size(it)) }
    }

    /** [base64]: content is base64-encoded binary (documents); it goes through a blob instead of inline text. */
    data class FileChange(val path: String, val content: String?, val delete: Boolean, val base64: Boolean = false)

    /**
     * The token only ever goes to the configured API host: an absolute URL (pagination, artifact links) must be on the
     * same scheme+host+port as [API]; anything else — a URL a model wrote after reading a web page or an issue — is
     * refused instead of receiving `Authorization: Bearer <token>`.
     */
    internal fun resolveUrl(path: String): String {
        if (!path.startsWith("http://", true) && !path.startsWith("https://", true)) {
            return api + (if (path.startsWith("/")) path else "/$path")
        }
        val want = api.toHttpUrlOrNull() ?: throw ToolException("GitHub API adresi geçersiz")
        val got = path.toHttpUrlOrNull() ?: throw ToolException("Geçersiz URL")
        if (got.scheme != want.scheme || !got.host.equals(want.host, true) || got.port != want.port) {
            throw ToolException("GitHub token yalnızca ${want.host} adresine gönderilir; ${got.host} reddedildi.")
        }
        return got.toString()
    }

    /** Builds an authenticated request (for streaming downloads). */
    fun request(method: String, path: String, accept: String = "application/vnd.github+json"): Request {
        val t = token()
        if (t.isBlank()) throw ToolException("GitHub token girilmemiş.")
        val url = resolveUrl(path)
        return Request.Builder().url(url)
            .header("Authorization", "Bearer $t").header("Accept", accept)
            .header("X-GitHub-Api-Version", "2022-11-28").header("User-Agent", "Coder-Android")
            .method(method, null).build()
    }

    /** Commit sha of a branch/tag (default branch when [ref] is null). */
    /** Head of a branch, or null when the branch does not exist (404). Other failures throw. */
    suspend fun branchSha(repo: String, branch: String): String? {
        val r = call("GET", "/repos/$repo/git/ref/heads/${enc(branch)}")
        if (r.code == 404) return null
        if (r.code !in 200..299) throw ToolException("Branch okunamadı ($branch): HTTP ${r.code}")
        return JSONObject(r.body).getJSONObject("object").getString("sha")
    }

    /**
     * Force-reset and force-push are closed, including on main and master.
     * Rewind opens a new branch at [sha] via [createBranchAt] instead.
     */
    suspend fun resetBranch(repo: String, branch: String, sha: String?) {
        checkWrite(repo, branch)
        throw ToolException("Force reset kapalı ($branch${sha?.let { " @ ${it.take(7)}" } ?: ""}). " +
            "Geri alma yalnızca coder/rewind-* dalı açar; main ve master hareket ettirilmez.")
    }

    /** Paths changed between two commits/branches (compare API), at most a few hundred. */
    suspend fun changedSince(repo: String, base: String, head: String): List<String> {
        val o = json("GET", "/repos/$repo/compare/${enc(base)}...${enc(head)}")
        val a = o.optJSONArray("files") ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it).optString("filename") }.filter { it.isNotBlank() }
    }

    /** Files changed by the head commit of a branch with their patches (for @diff). */
    suspend fun lastCommitDiff(repo: String, branch: String?, maxChars: Int = 15_000): String {
        val ref = branch?.takeIf { it.isNotBlank() } ?: defaultBranch(repo)
        val o = json("GET", "/repos/$repo/commits/${enc(ref)}")
        val sb = StringBuilder("Son commit ${o.optString("sha").take(7)} ($ref): ${o.optJSONObject("commit")?.optString("message")?.lineSequence()?.firstOrNull() ?: ""}\n")
        val files = o.optJSONArray("files") ?: JSONArray()
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            sb.append("\n### ").append(f.optString("filename")).append(" (").append(f.optString("status")).append(")\n").append(f.optString("patch"))
            if (sb.length > maxChars) { sb.setLength(maxChars); sb.append("\n…(kesildi)"); break }
        }
        return sb.toString()
    }

    suspend fun headSha(repo: String, ref: String?): String {
        val r = ref?.takeIf { it.isNotBlank() } ?: defaultBranch(repo)
        val res = call("GET", "/repos/$repo/commits/${enc(r)}", accept = "application/vnd.github.sha")
        if (res.code !in 200..299) throw ToolException("Commit bulunamadı ($r): HTTP ${res.code}")
        return res.body.trim()
    }

    private suspend fun call(method: String, path: String, body: Any? = null, accept: String = "application/vnd.github+json"): Http.Result {
        val t = token()
        if (t.isBlank()) throw ToolException("GitHub token girilmemiş. Kullanıcıdan Ayarlar'a GitHub token eklemesini iste.")
        val url = resolveUrl(path)
        val reqBody = when {
            body != null -> body.toString().toRequestBody(Http.JSON)
            method in setOf("POST", "PUT", "PATCH") -> "{}".toRequestBody(Http.JSON)
            else -> null
        }
        val b = Request.Builder().url(url)
            .header("Authorization", "Bearer $t")
            .header("Accept", accept)
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "Coder-Android")
            .method(method, reqBody)
        val key = "$accept|$url"
        if (method == "GET") ETags.etag(key)?.let { b.header("If-None-Match", it) }
        val r = Http.execute(b.build())
        if (method == "GET") {
            if (r.code == 304) ETags.hit(key)?.let { return it }
            val etag = r.etag
            if (r.code == 200 && !etag.isNullOrBlank()) ETags.put(key, etag, r.body, r.contentType)
        }
        return r
    }

    /**
     * Many files in one GraphQL request (instead of one REST call each); results land in the read cache, so the
     * following [readFileRaw] calls are free. Files GraphQL cannot give as text (binary, truncated) and any GraphQL
     * failure fall back to REST.
     */
    suspend fun readFilesBatch(repo: String, ref: String?, paths: List<String>): Map<String, String?> {
        val r = ref?.takeIf { it.isNotBlank() }
        val want = paths.map { it.trim('/') }.filter { it.isNotBlank() }.distinct()
            .filter { !ReadCache.get(ReadCache.key(repo, "file", r, it), ReadCache.FILE_TTL).first }
        val out = LinkedHashMap<String, String?>()
        val (owner, name) = repo.split('/').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
        if (want.size > 1 && owner.isNotBlank() && name.isNotBlank()) {
            for (chunk in want.chunked(GRAPHQL_BATCH)) {
                val res = runCatching { graphqlFiles(owner, name, r ?: "HEAD", chunk) }.getOrNull() ?: break
                for ((p, text) in res) {
                    out[p] = text
                    ReadCache.put(ReadCache.key(repo, "file", r, p), text, text?.length ?: 8)
                }
            }
        }
        for (p in paths.map { it.trim('/') }.distinct()) if (p !in out) out[p] = readFileRaw(repo, p, r)
        return out
    }

    /** path -> text (null: missing); paths that need REST (binary/truncated) are left out. */
    private suspend fun graphqlFiles(owner: String, name: String, ref: String, paths: List<String>): Map<String, String?> {
        fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val fields = paths.mapIndexed { i, p -> "f$i: object(expression: ${q("$ref:$p")}) { ... on Blob { text isBinary isTruncated } }" }
        val query = "query { repository(owner: ${q(owner)}, name: ${q(name)}) { ${fields.joinToString(" ")} } }"
        val r = call("POST", "/graphql", JSONObject().put("query", query))
        if (r.code !in 200..299) throw ToolException("GraphQL ${r.code}")
        val root = JSONObject(r.body)
        if (root.has("errors") && root.optJSONObject("data")?.optJSONObject("repository") == null) throw ToolException("GraphQL hatası")
        val repoObj = root.getJSONObject("data").getJSONObject("repository")
        val out = LinkedHashMap<String, String?>()
        paths.forEachIndexed { i, p ->
            val o = repoObj.optJSONObject("f$i")
            when {
                o == null -> out[p] = null // no such file at that ref
                o.optBoolean("isBinary") || o.optBoolean("isTruncated") || o.isNull("text") -> Unit // REST fallback
                else -> out[p] = o.getString("text")
            }
        }
        return out
    }

    private suspend fun json(method: String, path: String, body: Any? = null): JSONObject {
        val r = call(method, path, body)
        if (r.code !in 200..299) throw ToolException("GitHub $method $path -> ${r.code}: ${r.body.take(800)}")
        return if (r.body.isBlank()) JSONObject() else JSONObject(r.body)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun encPath(p: String) = p.trim('/').split('/').joinToString("/") { enc(it) }

    suspend fun defaultBranch(repo: String): String = cached(ReadCache.key(repo, "default"), ReadCache.BRANCH_TTL, { 64 }) {
        json("GET", "/repos/$repo").getString("default_branch")
    }

    suspend fun listRepos(): String {
        val r = call("GET", "/user/repos?per_page=100&sort=updated&affiliation=owner,collaborator,organization_member")
        if (r.code !in 200..299) throw ToolException("GitHub -> ${r.code}: ${r.body.take(500)}")
        val arr = JSONArray(r.body)
        return (0 until arr.length()).joinToString("\n") {
            val o = arr.getJSONObject(it)
            "${o.getString("full_name")}  [${if (o.getBoolean("private")) "private" else "public"}, default: ${o.optString("default_branch")}]" +
                (o.optString("description").takeIf { d -> d.isNotBlank() && d != "null" }?.let { d -> " - $d" } ?: "")
        }.ifBlank { "(Hiç repo yok)" }
    }

    /** ProfileSheet repo/branch picker model. */
    data class UserRepo(
        val fullName: String,
        val defaultBranch: String,
        val isPrivate: Boolean,
        val description: String,
        val updatedAt: String
    )

    /** Repos the token can see (owner/collaborator/org member), most recently updated first. */
    suspend fun listUserRepos(perPage: Int = 100): List<UserRepo> {
        val r = call("GET", "/user/repos?per_page=$perPage&sort=updated&affiliation=owner,collaborator,organization_member")
        if (r.code !in 200..299) throw ToolException("Repolar alınamadı: HTTP ${r.code}: ${r.body.take(300)}")
        return parseUserReposJson(r.body)
    }

    /** Repository search for the picker; most recently updated first. Blank query -> empty list. */
    suspend fun searchRepositories(query: String, perPage: Int = 20): List<UserRepo> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val r = call("GET", "/search/repositories?q=${enc(q)}&sort=updated&order=desc&per_page=$perPage")
        if (r.code !in 200..299) throw ToolException("Repo araması başarısız: HTTP ${r.code}")
        return parseSearchRepositoriesJson(r.body)
    }

    /** Branch names of [repo] (owner/name). */
    suspend fun listBranches(repo: String, perPage: Int = 100): List<String> {
        val name = repo.trim().trim('/')
        if (name.isBlank()) throw ToolException("Repo adı boş.")
        val r = call("GET", "/repos/$name/branches?per_page=$perPage")
        if (r.code !in 200..299) throw ToolException("Dallar alınamadı ($name): HTTP ${r.code}")
        return parseBranchesJson(r.body)
    }

    data class TreeEntry(val path: String, val size: Long, val sha: String = "")

    /** Returns (branch, blobs) or null if the repository is empty. */
    suspend fun treeEntries(repo: String, ref: String?): Pair<String, List<TreeEntry>>? {
        val branch = ref?.takeIf { it.isNotBlank() } ?: defaultBranch(repo)
        return cached(ReadCache.key(repo, "tree", branch), ReadCache.TREE_TTL, { r -> (r?.second?.sumOf { it.path.length + 48 } ?: 16).coerceAtMost(ReadCache.MAX_ITEM_CHARS) }) {
            loadTree(repo, branch)
        }
    }

    private suspend fun loadTree(repo: String, branch: String): Pair<String, List<TreeEntry>>? {
        val r = call("GET", "/repos/$repo/git/trees/${enc(branch)}?recursive=1")
        if (r.code == 409) return null
        if (r.code !in 200..299) throw ToolException("GitHub -> ${r.code}: ${r.body.take(500)}")
        val arr = JSONObject(r.body).getJSONArray("tree")
        val out = ArrayList<TreeEntry>()
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            if (e.getString("type") == "blob") out += TreeEntry(e.getString("path"), e.optLong("size"), e.optString("sha"))
        }
        return branch to out
    }

    suspend fun tree(repo: String, ref: String?, filter: (TreeEntry) -> Boolean = { true }): String {
        val (branch, all) = treeEntries(repo, ref) ?: return "(Repo boş, henüz commit yok)"
        val lines = all.filter(filter).map { "${it.path} (${it.size} B)" }
        val hidden = all.size - lines.size
        val limit = 1500
        val head = "Branch: $branch, ${lines.size} dosya" + (if (hidden > 0) " ($hidden dosya filtrelendi: build/bağımlılık/binary/.gitignore)" else "") + "\n"
        return head + lines.take(limit).joinToString("\n") + (if (lines.size > limit) "\n... (${lines.size - limit} dosya daha)" else "")
    }

    suspend fun readFileRaw(repo: String, path: String, ref: String?): String? =
        cached(ReadCache.key(repo, "file", ref?.takeIf { it.isNotBlank() }, path.trim('/')), ReadCache.FILE_TTL, { it?.length ?: 8 }) {
            loadFileRaw(repo, path, ref)
        }

    private suspend fun loadFileRaw(repo: String, path: String, ref: String?): String? {
        val q = ref?.takeIf { it.isNotBlank() }?.let { "?ref=${enc(it)}" } ?: ""
        val r = call("GET", "/repos/$repo/contents/${encPath(path)}$q", accept = "application/vnd.github.raw+json")
        if (r.code == 404) return null
        if (r.code !in 200..299) throw ToolException("GitHub -> ${r.code}: ${r.body.take(500)}")
        directoryListing(r.body)?.let { return it }
        return r.body
    }

    companion object {
        /** New scripts are committed executable: `gradlew`, `*.sh`, `*.bash`. */
        fun modeForNewFile(path: String): String {
            val name = path.substringAfterLast('/')
            return if (name == "gradlew" || name.endsWith(".sh") || name.endsWith(".bash")) "100755" else "100644"
        }

        /** Skipped and neutral checks count as passed, as GitHub counts them. */
        internal fun stateOfChecks(checks: JSONArray): PullRequestState {
            val all = (0 until checks.length()).map { checks.getJSONObject(it) }
            val (done, open) = all.partition { it.optString("status") == "completed" }
            val failing = done.filter { it.optString("conclusion") !in setOf("success", "skipped", "neutral") }.map { it.optString("name") }
            val ci =
                when {
                    failing.isNotEmpty() -> "FAILED"
                    open.isNotEmpty() -> "PENDING"
                    done.isNotEmpty() -> "GREEN"
                    else -> ""
                }
            return PullRequestState(merged = false, ci = ci, failing = failing)
        }

        /** API root; end-to-end tests point it at a fake GitHub. */
        @Volatile var API = "https://api.github.com"
        const val GRAPHQL_BATCH = 40

        /** Pencereli okuma (VPS paritesi): parametresiz tam okumada döndürülen en fazla satır sayısı. */
        const val READ_DEFAULT_WINDOW_LINES = 250

        /** start_line/end_line verildiğinde tek okumada döndürülen en fazla satırlık pencere. */
        const val READ_MAX_WINDOW_LINES = 300

        /** Pencerelenmiş okumanın alt bilgisi: kalan satırlar için net devam yönlendirmesi. */
        fun readWindowFooter(totalLines: Int): String =
            "[Dosya toplam $totalLines satır; kalanı için start_line/end_line veya find_references kullan]"

        /**
         * A contents request for a folder returns a JSON array of entries. Files may also start with '['
         * (TOML sections like `[versions]`, JSON arrays), so only a real array of {type, path} objects counts.
         */
        fun directoryListing(body: String): String? {
            if (!body.trimStart().startsWith("[")) return null
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: return null
            val entries = (0 until arr.length()).map { arr.opt(it) }
            if (entries.isEmpty() || entries.any { it !is JSONObject || !it.has("type") || !it.has("path") }) return null
            return "(Bu bir klasör)\n" + entries.joinToString("\n") { e -> (e as JSONObject).let { "${it.getString("type")}: ${it.getString("path")}" } }
        }

        /** Releases JSON -> short Turkish summary: tag, date, draft/pre-release flags, assets with download links. */
        fun releaseSummary(body: String, limit: Int): String {
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: return "Sürüm listesi okunamadı."
            if (arr.length() == 0) return "Bu repoda henüz sürüm (release) yok."
            val sb = StringBuilder("Sürümler (en yeni önce):\n")
            for (i in 0 until minOf(arr.length(), limit.coerceIn(1, 20))) {
                val o = arr.optJSONObject(i) ?: continue
                val tag = o.optString("tag_name")
                sb.append("- ").append(tag.ifBlank { "(etiketsiz)" })
                o.optString("name").takeIf { it.isNotBlank() && it != tag }?.let { sb.append(" — ").append(it) }
                if (o.optBoolean("draft")) sb.append(" (taslak)")
                if (o.optBoolean("prerelease")) sb.append(" (ön izleme)")
                o.optString("published_at").take(10).takeIf { it.isNotBlank() }?.let { sb.append(' ').append(it) }
                sb.append('\n')
                val assets = o.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val a = assets.optJSONObject(j) ?: continue
                    sb.append("  asset: ").append(a.optString("name"))
                    sb.append(" (").append(sizeText(a.optLong("size"))).append(") ")
                    sb.append(a.optString("browser_download_url").ifBlank { a.optString("url") }).append('\n')
                }
            }
            return sb.toString().trimEnd()
        }

        /** GET /user/repos body -> picker models (bad JSON -> empty list). */
        fun parseUserReposJson(body: String): List<UserRepo> = runCatching {
            val arr = JSONArray(body)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { userRepo(it) }
        }.getOrDefault(emptyList())

        /** GET /search/repositories body -> picker models (bad JSON -> empty list). */
        fun parseSearchRepositoriesJson(body: String): List<UserRepo> = runCatching {
            val arr = JSONObject(body).optJSONArray("items") ?: return emptyList()
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { userRepo(it) }
        }.getOrDefault(emptyList())

        /** GET /repos/{repo}/branches body -> branch names. */
        fun parseBranchesJson(body: String): List<String> = runCatching {
            val arr = JSONArray(body)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name") }
                .filter { !it.isNullOrBlank() && it != "null" }
        }.getOrDefault(emptyList())

        private fun userRepo(o: JSONObject): UserRepo = UserRepo(
            fullName = o.optString("full_name"),
            defaultBranch = o.optString("default_branch"),
            isPrivate = o.optBoolean("private"),
            description = o.optString("description").takeIf { !o.isNull("description") && it != "null" }.orEmpty(),
            updatedAt = o.optString("updated_at").takeIf { it != "null" }.orEmpty()
        )

        private fun sizeText(bytes: Long): String = when {
            bytes >= 1_048_576 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1_048_576.0)
            bytes >= 1024 -> "${bytes / 1024} KB"
            else -> "$bytes B"
        }
    }

    /**
     * Reads a file. Whole-file reads come without per-line numbers (they add ~9% tokens); ranged reads keep them,
     * since the model needs them to ask for the next range.
     */
    suspend fun readFile(repo: String, path: String, ref: String?, startLine: Int?, endLine: Int?): String {
        val text = readFileRaw(repo, path, ref) ?: throw ToolException("Dosya bulunamadı: $path")
        val lines = text.split("\n")
        if (startLine == null && endLine == null) {
            // Pencereli okuma: 250 satırdan uzun dosyada tüm içeriği bağlama yığma; ilk pencere + devam alt bilgisi.
            if (lines.size > READ_DEFAULT_WINDOW_LINES) {
                return "$path (${lines.size} satır)\n" + lines.take(READ_DEFAULT_WINDOW_LINES).joinToString("\n") +
                    "\n" + readWindowFooter(lines.size)
            }
            val limit = 80_000
            return "$path (${lines.size} satır)\n" + if (text.length <= limit) text
            else text.take(limit) + "\n... (kesildi; devamı için start_line kullan, toplam ${lines.size} satır)"
        }
        val from = (startLine ?: 1).coerceAtLeast(1)
        val requestedTo = (endLine ?: lines.size).coerceAtMost(lines.size)
        val to = minOf(requestedTo, from + READ_MAX_WINDOW_LINES - 1)
        val sb = StringBuilder()
        for (i in from..to) {
            sb.append(i).append(": ").append(lines[i - 1]).append('\n')
            if (sb.length > 80_000) {
                sb.append("... (kesildi; satır ${i + 1}'den itibaren devam etmek için start_line kullan, toplam ${lines.size} satır)")
                break
            }
        }
        if (to < requestedTo) sb.append(readWindowFooter(lines.size)).append('\n')
        return sb.toString()
    }

    /** Creates a single commit with all changes on [branch] (created from [baseBranch]/default if missing). */
    /**
     * Exam runs: every write must go to the one scratch branch; PRs, merges, deletions and workflow dispatches are refused.
     * Returns why a write is refused, or null when allowed.
     */
    var writeGuard: ((repo: String, branch: String?) -> String?)? = null

    /**
     * The single gate every commit passes, whatever path made it (tool calls, architect/orchestrator/DAG runners,
     * zero-cost cache patches, codemods, merges): the agent wires it to "known repository + confirmation for the
     * default branch". It may suspend for a user answer or throw [ToolException] to refuse.
     */
    @Volatile var commitGate: (suspend (repo: String, branch: String) -> Unit)? = null

    /** Merges ask the same gate with the base branch they land on. */
    @Volatile var mergeGate: (suspend (repo: String, number: Int) -> Unit)? = null

    private fun checkWrite(repo: String, branch: String?) {
        writeGuard?.invoke(repo, branch)?.let { throw ToolException(it) }
        ReadCache.invalidate(repo)
    }

    /**
     * Keeps the file mode of existing files (gradlew, *.sh stay executable). Only the changed paths are looked up,
     * one recursive tree read per commit; on any failure the caller falls back to [modeForNewFile].
     */
    private suspend fun existingModes(repo: String, treeSha: String, paths: List<String>): Map<String, String> {
        if (paths.isEmpty()) return emptyMap()
        val r = runCatching { call("GET", "/repos/$repo/git/trees/$treeSha?recursive=1") }.getOrNull() ?: return emptyMap()
        if (r.code !in 200..299) return emptyMap()
        val arr = runCatching { JSONObject(r.body).optJSONArray("tree") }.getOrNull() ?: return emptyMap()
        val wanted = paths.toHashSet()
        val out = HashMap<String, String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val p = o.optString("path")
            if (p in wanted && o.optString("type") == "blob") {
                val mode = o.optString("mode")
                // Symlinks (120000) are rewritten as regular files; everything else keeps its mode.
                if (mode == "100644" || mode == "100755") out[p] = mode
            }
        }
        return out
    }

    suspend fun commitFiles(repo: String, branch: String, message: String, files: List<FileChange>, baseBranch: String?): String {
        checkWrite(repo, branch)
        commitGate?.invoke(repo, branch)
        if (files.isEmpty()) throw ToolException("Değiştirilecek dosya yok.")
        var refRes = call("GET", "/repos/$repo/git/ref/heads/${enc(branch)}")
        if (refRes.code == 409) return commitToEmptyRepo(repo, branch, message, files)
        if (refRes.code == 404) {
            val base = baseBranch?.takeIf { it.isNotBlank() } ?: defaultBranch(repo)
            val baseRef = call("GET", "/repos/$repo/git/ref/heads/${enc(base)}")
            if (baseRef.code == 409) return commitToEmptyRepo(repo, branch, message, files)
            if (baseRef.code == 404) {
                // A mistyped base branch used to create an orphan branch with no history. Only a truly empty
                // repository (no default branch either) may start from scratch.
                val def = runCatching { defaultBranch(repo) }.getOrNull()
                if (def == null || def == base) return commitToEmptyRepo(repo, branch, message, files)
                val defaultRef = call("GET", "/repos/$repo/git/ref/heads/${enc(def)}")
                if (defaultRef.code == 409 || defaultRef.code == 404) return commitToEmptyRepo(repo, branch, message, files)
                throw ToolException("Taban dal bulunamadı: '$base'. Var olan bir dal adı ver (varsayılan: $def).")
            }
            if (baseRef.code !in 200..299) throw ToolException("Base branch alınamadı: ${baseRef.body.take(300)}")
            val sha = JSONObject(baseRef.body).getJSONObject("object").getString("sha")
            json("POST", "/repos/$repo/git/refs", JSONObject().put("ref", "refs/heads/$branch").put("sha", sha))
            refRes = call("GET", "/repos/$repo/git/ref/heads/${enc(branch)}")
        }
        if (refRes.code !in 200..299) throw ToolException("Branch alınamadı: ${refRes.body.take(300)}")
        val headSha = JSONObject(refRes.body).getJSONObject("object").getString("sha")
        val baseTree = json("GET", "/repos/$repo/git/commits/$headSha").getJSONObject("tree").getString("sha")
        val modes = existingModes(repo, baseTree, files.filterNot { it.delete }.map { it.path.trim('/') })
        val entries = JSONArray()
        for (f in files) {
            val path = f.path.trim('/')
            val e = JSONObject().put("path", path).put("mode", modes[path] ?: modeForNewFile(path)).put("type", "blob")
            when {
                f.delete -> e.put("sha", JSONObject.NULL)
                f.base64 -> e.put("sha", json("POST", "/repos/$repo/git/blobs",
                    JSONObject().put("content", f.content ?: "").put("encoding", "base64")).getString("sha"))
                else -> e.put("content", f.content ?: "")
            }
            entries.put(e)
        }
        val newTree = json("POST", "/repos/$repo/git/trees", JSONObject().put("base_tree", baseTree).put("tree", entries)).getString("sha")
        val commit = json("POST", "/repos/$repo/git/commits",
            JSONObject().put("message", message).put("tree", newTree).put("parents", JSONArray().put(headSha)))
        val commitSha = commit.getString("sha")
        json("PATCH", "/repos/$repo/git/refs/heads/${enc(branch)}", JSONObject().put("sha", commitSha))
        ReadCache.invalidate(repo)
        return "Commit oluşturuldu: ${commitSha.take(7)} on $branch (${files.size} dosya)\nhttps://github.com/$repo/commit/$commitSha"
    }

    /** The Git Data API does not work on an empty repo, so the first files go through the contents API. */
    private suspend fun commitToEmptyRepo(repo: String, branch: String, message: String, files: List<FileChange>): String {
        val entries = JSONArray()
        for (f in files.filterNot { it.delete }) {
            val entry = JSONObject().put("path", f.path.trim('/')).put("mode", modeForNewFile(f.path.trim('/'))).put("type", "blob")
            if (f.base64) {
                entry.put("sha", json("POST", "/repos/$repo/git/blobs",
                    JSONObject().put("content", f.content ?: "").put("encoding", "base64")).getString("sha"))
            } else {
                entry.put("content", f.content ?: "")
            }
            entries.put(entry)
        }
        if (entries.length() == 0) throw ToolException("Boş repoda silinecek dosya yok.")
        val treeSha = json("POST", "/repos/$repo/git/trees", JSONObject().put("tree", entries)).getString("sha")
        val commitSha = json("POST", "/repos/$repo/git/commits", JSONObject()
            .put("message", message).put("tree", treeSha).put("parents", JSONArray())).getString("sha")
        json("POST", "/repos/$repo/git/refs", JSONObject().put("ref", "refs/heads/$branch").put("sha", commitSha))
        ReadCache.invalidate(repo)
        return "Boş repo için atomik commit oluşturuldu: ${commitSha.take(7)} on $branch (${entries.length()} dosya)\nhttps://github.com/$repo/commit/$commitSha"
    }

    /** Creates [branch] pointing at an exact commit (exam runs start from the task's original base). */
    suspend fun createBranchAt(repo: String, branch: String, sha: String) {
        checkWrite(repo, branch)
        json("POST", "/repos/$repo/git/refs", JSONObject().put("ref", "refs/heads/$branch").put("sha", sha))
    }

    suspend fun createBranch(repo: String, branch: String, from: String?): String {
        checkWrite(repo, branch)
        val base = from?.takeIf { it.isNotBlank() } ?: defaultBranch(repo)
        val sha = json("GET", "/repos/$repo/git/ref/heads/${enc(base)}").getJSONObject("object").getString("sha")
        json("POST", "/repos/$repo/git/refs", JSONObject().put("ref", "refs/heads/$branch").put("sha", sha))
        return "Branch oluşturuldu: $branch ($base üzerinden, ${sha.take(7)})"
    }

    suspend fun createPullRequest(repo: String, title: String, head: String, base: String?, body: String?, draft: Boolean = false): String {
        checkWrite(repo, null)
        val b = base?.takeIf { it.isNotBlank() } ?: defaultBranch(repo)
        val payload = JSONObject().put("title", title).put("head", head).put("base", b).put("body", body ?: "")
        if (draft) payload.put("draft", true)
        val pr = json("POST", "/repos/$repo/pulls", payload)
        val kind = if (draft || pr.optBoolean("draft")) "Taslak PR" else "PR"
        return "$kind #${pr.getInt("number")} açıldı: ${pr.getString("html_url")}"
    }

    suspend fun mergePullRequest(repo: String, number: Int, method: String, title: String?): String {
        checkWrite(repo, null)
        mergeGate?.invoke(repo, number)
        val body = JSONObject().put("merge_method", method)
        title?.let { body.put("commit_title", it) }
        val o = json("PUT", "/repos/$repo/pulls/$number/merge", body)
        return "PR #$number birleştirildi (${method}, ${o.optString("sha").take(7)}). https://github.com/$repo/pull/$number"
    }

    /** Recent releases with their assets, so the agent can point at a real download link instead of guessing. */
    suspend fun releases(repo: String, limit: Int): String {
        val r = call("GET", "/repos/$repo/releases?per_page=${limit.coerceIn(1, 20)}")
        if (r.code !in 200..299) throw ToolException("GitHub -> ${r.code}: ${r.body.take(500)}")
        return releaseSummary(r.body, limit)
    }

    /** The newest workflow_dispatch run of [workflowFile] on [branch] created at or after [sinceMs], optionally for [headSha]. */
    suspend fun dispatchedRun(repo: String, workflowFile: String, branch: String, sinceMs: Long, headSha: String? = null): Run? {
        val r = call("GET", "/repos/$repo/actions/workflows/${enc(workflowFile)}/runs?event=workflow_dispatch&branch=${enc(branch)}&per_page=5")
        if (r.code !in 200..299) return null
        val arr = JSONObject(r.body).optJSONArray("workflow_runs") ?: return null
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { o ->
                runCatching { java.time.Instant.parse(o.optString("created_at")).toEpochMilli() }.getOrDefault(0L) >= sinceMs - 60_000 &&
                    (headSha.isNullOrBlank() || o.optString("head_sha") == headSha)
            }
            .maxByOrNull { it.optString("created_at") }
            ?.let { o -> Run(o.getLong("id"), o.optString("name"), o.optString("status"),
                o.optString("conclusion").takeIf { !o.isNull("conclusion") && it.isNotBlank() }, o.optString("html_url")) }
    }

    suspend fun run(repo: String, runId: Long): Run {
        val o = json("GET", "/repos/$repo/actions/runs/$runId")
        return Run(o.getLong("id"), o.optString("name"), o.optString("status"),
            o.optString("conclusion").takeIf { !o.isNull("conclusion") && it.isNotBlank() }, o.optString("html_url"))
    }

    /** (artifact id, name) of a run. */
    suspend fun artifacts(repo: String, runId: Long): List<Pair<Long, String>> {
        val r = call("GET", "/repos/$repo/actions/runs/$runId/artifacts?per_page=20")
        if (r.code !in 200..299) return emptyList()
        val arr = JSONObject(r.body).optJSONArray("artifacts") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { it.getLong("id") to it.optString("name") }
    }

    data class StarredRepo(val fullName: String, val description: String, val topics: List<String>, val stars: Int)

    /** Repositories the user starred (newest first), up to [maxPages] pages of 100. */
    suspend fun starredRepos(maxPages: Int = 3): List<StarredRepo> {
        val out = ArrayList<StarredRepo>()
        for (page in 1..maxPages) {
            val r = call("GET", "/user/starred?per_page=100&page=$page")
            if (r.code !in 200..299) throw ToolException("Yıldızlı repolar alınamadı: HTTP ${r.code}")
            val batch = Starred.parse(r.body)
            out += batch
            if (batch.size < 100) break
        }
        return out
    }

    object Starred {
        fun parse(body: String): List<StarredRepo> = runCatching {
            val arr = JSONArray(body)
            (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
                StarredRepo(o.getString("full_name"), o.optString("description").takeIf { !o.isNull("description") }.orEmpty(),
                    o.optJSONArray("topics")?.let { t -> (0 until t.length()).map { t.optString(it) } }.orEmpty(), o.optInt("stargazers_count"))
            }
        }.getOrDefault(emptyList())
    }

    data class CommitInfo(val sha: String, val parents: List<String>, val files: List<Pair<String, String>>)

    /** Parents and (filename, status) of a commit. */
    suspend fun commitInfo(repo: String, sha: String): CommitInfo {
        val o = json("GET", "/repos/$repo/commits/$sha")
        val parents = o.optJSONArray("parents")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("sha") } }.orEmpty()
        val files = o.optJSONArray("files")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).let { f -> f.optString("filename") to f.optString("status") } } }.orEmpty()
        return CommitInfo(o.optString("sha"), parents, files)
    }

    data class FoundRepo(val fullName: String, val stars: Int, val description: String, val pushedAt: String)

    /** Public repository search (the scout); most-starred first. */
    suspend fun searchRepos(query: String, perPage: Int = 10): List<FoundRepo> {
        val r = call("GET", "/search/repositories?q=${enc(query)}&sort=stars&order=desc&per_page=$perPage")
        if (r.code !in 200..299) throw ToolException("Arama başarısız: HTTP ${r.code}")
        val arr = JSONObject(r.body).optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            FoundRepo(it.getString("full_name"), it.optInt("stargazers_count"), it.optString("description").takeIf { d -> d != "null" }.orEmpty(), it.optString("pushed_at"))
        }
    }

    data class PrInfo(
        val number: Int,
        val title: String,
        val head: String,
        val url: String,
        val baseBranch: String = "",
        val draft: Boolean = false,
    )

    suspend fun openPullRequests(repo: String): List<PrInfo> {
        val r = call("GET", "/repos/$repo/pulls?state=open&per_page=50")
        if (r.code !in 200..299) throw ToolException("PR listesi alınamadı: HTTP ${r.code}")
        val arr = JSONArray(r.body)
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            PrInfo(
                number = o.getInt("number"),
                title = o.optString("title"),
                head = o.optJSONObject("head")?.optString("ref").orEmpty(),
                url = o.optString("html_url"),
                baseBranch = o.optJSONObject("base")?.optString("ref").orEmpty(),
                draft = o.optBoolean("draft", false),
            )
        }
    }

    /** Merges; returns (HTTP code, message or merge sha). 405/409 mean "not mergeable / conflict". */
    suspend fun tryMerge(repo: String, number: Int, method: String): Pair<Int, String> {
        checkWrite(repo, null)
        val r = call("PUT", "/repos/$repo/pulls/$number/merge", JSONObject().put("merge_method", method))
        val body = runCatching { JSONObject(r.body) }.getOrNull()
        return r.code to (if (r.code in 200..299) body?.optString("sha").orEmpty() else body?.optString("message") ?: r.body.take(300))
    }

    suspend fun closePullRequest(repo: String, number: Int) {
        checkWrite(repo, null)
        json("PATCH", "/repos/$repo/pulls/$number", JSONObject().put("state", "closed"))
    }

    suspend fun deleteBranch(repo: String, branch: String): Boolean {
        if (writeGuard != null) return false
        ReadCache.invalidate(repo)
        return call("DELETE", "/repos/$repo/git/refs/heads/${enc(branch)}").code in 200..299
    }

    /** "path +add −del" lines of a pull request. */
    suspend fun pullRequestFiles(repo: String, number: Int): List<String> {
        val r = call("GET", "/repos/$repo/pulls/$number/files?per_page=50")
        if (r.code !in 200..299) return emptyList()
        val arr = JSONArray(r.body)
        return (0 until arr.length()).map { i -> arr.getJSONObject(i).let { "${it.optString("filename")} +${it.optInt("additions")} −${it.optInt("deletions")}" } }
    }

    /** P35b: head branch of a pull request (read-only), or null. */
    suspend fun pullRequestHeadRef(repo: String, number: Int): String? {
        val r = call("GET", "/repos/$repo/pulls/$number")
        if (r.code !in 200..299) throw ToolException("GitHub -> ${r.code}: ${r.body.take(300)}")
        return runCatching { JSONObject(r.body).getJSONObject("head").optString("ref") }.getOrNull()?.ifBlank { null }
    }

    /** [ci] is GREEN, FAILED or PENDING, or empty when no check has shown up. */
    data class PullRequestState(
        val merged: Boolean,
        val ci: String,
        val failing: List<String>,
        /** Closed without being merged. */
        val closed: Boolean = false,
        /** The target branch has changed the same places. GitHub takes a moment to find out and says nothing until then. */
        val conflict: Boolean = false,
    )

    /** How a pull request stands right now: whether it is merged, and the checks on its newest commit. Null when GitHub does not say. */
    suspend fun pullRequestState(repo: String, number: Int): PullRequestState? {
        val pr = call("GET", "/repos/$repo/pulls/$number").takeIf { it.code in 200..299 }?.let { JSONObject(it.body) } ?: return null
        if (pr.optBoolean("merged")) return PullRequestState(merged = true, ci = "", failing = emptyList())
        val sha = pr.optJSONObject("head")?.optString("sha").orEmpty()
        val checks = call("GET", "/repos/$repo/commits/$sha/check-runs?per_page=100").takeIf { it.code in 200..299 }?.let { JSONObject(it.body).optJSONArray("check_runs") }
        return stateOfChecks(checks ?: JSONArray()).copy(closed = pr.optString("state") == "closed", conflict = pr.opt("mergeable") == false)
    }

    /** P35b: every changed file name of a pull request, all pages (read-only). */
    suspend fun pullRequestFileNames(repo: String, number: Int): List<String> {
        val out = ArrayList<String>()
        for (page in 1..30) {
            val r = call("GET", "/repos/$repo/pulls/$number/files?per_page=100&page=$page")
            if (r.code !in 200..299) break
            val arr = runCatching { JSONArray(r.body) }.getOrNull() ?: break
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.optString("filename")?.takeIf { it.isNotBlank() }?.let { out += it }
            if (arr.length() < 100) break
        }
        return out
    }

    /** Unified-diff text of a pull request built from the files API (`patch` fields), capped at [maxChars]. */
    suspend fun pullRequestPatch(repo: String, number: Int, maxChars: Int = 40_000): String {
        val r = call("GET", "/repos/$repo/pulls/$number/files?per_page=100")
        if (r.code !in 200..299) return ""
        val arr = runCatching { JSONArray(r.body) }.getOrNull() ?: return ""
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val name = f.optString("filename")
            sb.append("--- a/").append(name).append('\n').append("+++ b/").append(name).append('\n')
            sb.append(f.optString("patch")).append('\n')
            if (sb.length >= maxChars) break
        }
        return sb.toString().take(maxChars)
    }

    /** Starts a workflow_dispatch run; [workflow] is the file name (e.g. android.yml) or id. */
    suspend fun dispatchWorkflow(repo: String, workflow: String, ref: String?, inputs: JSONObject?): String {
        checkWrite(repo, null)
        val branch = ref?.takeIf { it.isNotBlank() } ?: defaultBranch(repo)
        val body = JSONObject().put("ref", branch)
        if (inputs != null && inputs.length() > 0) body.put("inputs", inputs)
        json("POST", "/repos/$repo/actions/workflows/${enc(workflow)}/dispatches", body)
        return "Workflow '$workflow' $branch üzerinde başlatıldı. Sonucu görmek için ci_wait(ref=\"$branch\") çağır."
    }

    /** Actions API helper used by the Zero-VPS watchdog; false means the reusable workflow is absent (HTTP 404). */
    suspend fun triggerWorkflowDispatch(repo: String, workflowFile: String, ref: String): Boolean {
        checkWrite(repo, null)
        return actionsApi().triggerWorkflowDispatch(repo, workflowFile, ref)
    }

    /** Update a behind PR branch using GitHub's server-side update-branch endpoint; never merges the PR. */
    suspend fun updatePullRequestBranch(repo: String, prNumber: Int) {
        checkWrite(repo, null)
        actionsApi().updatePullRequestBranch(repo, prNumber)
    }

    /** Failing checks plus annotations and failed Actions job/step names, secret-redacted and capped at 6,000 chars. */
    suspend fun getFailingCheckLogsSummary(repo: String, headSha: String): String =
        actionsApi().getFailingCheckLogsSummary(repo, headSha)

    /** Synchronize only when the PR head is behind its base. Returns true if a server-side update was requested. */
    suspend fun updatePullRequestBranchIfBehind(repo: String, prNumber: Int): Boolean {
        val pull = json("GET", "/repos/$repo/pulls/$prNumber")
        // base.sha / head.sha are plain strings in the pulls API (they used to be read as objects, so this never ran).
        val baseSha = pull.optJSONObject("base")?.optString("sha").orEmpty()
        val headSha = pull.optJSONObject("head")?.optString("sha").orEmpty()
        if (baseSha.isBlank() || headSha.isBlank()) return false
        val comparison = json("GET", "/repos/$repo/compare/${enc(baseSha)}...${enc(headSha)}")
        if (comparison.optInt("behind_by", 0) <= 0) return false
        updatePullRequestBranch(repo, prNumber)
        return true
    }

    private fun actionsApi(): com.suarez.coder.github.GitHub =
        com.suarez.coder.github.GitHub { path ->
            val response = call("GET", path)
            if (response.code !in 200..299) throw ToolException("GitHub HTTP ${response.code}: ${response.body.take(180)}")
            response.body
        }.apply {
            apiRequest = { method, path, body ->
                val payload: Any? = body?.takeIf { it.isNotBlank() }?.let {
                    runCatching { JSONObject(it) }.getOrElse { _ -> throw ToolException("GitHub API body geçerli JSON değil") }
                }
                val response = this@GitHub.call(method, path, payload)
                com.suarez.coder.github.GitHubApiResponse(response.code, response.body)
            }
        }

    // ---- GitHub Actions ----

    data class Run(val id: Long, val name: String, val status: String, val conclusion: String?, val url: String)

    suspend fun runsForSha(repo: String, sha: String): List<Run> {
        val o = json("GET", "/repos/$repo/actions/runs?head_sha=$sha&per_page=20")
        val arr = o.optJSONArray("workflow_runs") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val r = arr.getJSONObject(i)
            Run(r.getLong("id"), r.optString("name"), r.optString("status"),
                r.optString("conclusion").takeIf { !r.isNull("conclusion") && it.isNotBlank() }, r.optString("html_url"))
        }
    }

    data class Job(val id: Long, val name: String, val conclusion: String?)

    /** Re-runs only the failed jobs of a run (same commit): the flaky-failure check. */
    suspend fun rerunFailedJobs(repo: String, runId: Long): Boolean {
        checkWrite(repo, null)
        return call("POST", "/repos/$repo/actions/runs/$runId/rerun-failed-jobs").code in 200..299
    }

    suspend fun jobs(repo: String, runId: Long): List<Job> {
        val arr = json("GET", "/repos/$repo/actions/runs/$runId/jobs?per_page=50").optJSONArray("jobs") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val j = arr.getJSONObject(i)
            Job(j.getLong("id"), j.optString("name"), j.optString("conclusion").takeIf { !j.isNull("conclusion") && it.isNotBlank() })
        }
    }

    /**
     * A downloadable APK built for [sha]: a release asset of a release targeting that commit (or [branch]),
     * else the first artifact of the given runs. Returns a link the chat/installer understands, or null.
     */
    suspend fun apkLinkFor(repo: String, sha: String, branch: String?, runIds: List<Long>): String? =
        shipFor(repo, sha, branch)?.apkUrl ?: artifactLink(repo, runIds)

    /** The release published for [sha]/[branch] (Auto-Ship), with its tag and page for the chat. */
    suspend fun shipFor(repo: String, sha: String, branch: String?): com.suarez.coder.ci.AutoShip.Ship? {
        val rel = call("GET", "/repos/$repo/releases?per_page=10")
        if (rel.code !in 200..299) return null
        return com.suarez.coder.ci.AutoShip.pick(rel.body, sha, branch)
    }

    /** First artifact of the given runs (the app downloads it with the token), or null. */
    suspend fun artifactLink(repo: String, runIds: List<Long>): String? {
        for (id in runIds) {
            val res = call("GET", "/repos/$repo/actions/runs/$id/artifacts?per_page=10")
            if (res.code !in 200..299) continue
            val arts = JSONObject(res.body).optJSONArray("artifacts") ?: continue
            if (arts.length() > 0) return "https://api.github.com/repos/$repo/actions/artifacts/${arts.getJSONObject(0).getLong("id")}"
        }
        return null
    }

    suspend fun jobLog(repo: String, jobId: Long): String {
        val r = call("GET", "/repos/$repo/actions/jobs/$jobId/logs")
        if (r.code !in 200..299) throw ToolException("Log alınamadı (HTTP ${r.code})")
        return r.body
    }

    suspend fun searchCode(query: String): String {
        val r = call("GET", "/search/code?per_page=30&q=${enc(query)}")
        if (r.code !in 200..299) throw ToolException("GitHub -> ${r.code}: ${r.body.take(500)}")
        val items = JSONObject(r.body).getJSONArray("items")
        return (0 until items.length()).joinToString("\n") {
            val o = items.getJSONObject(it)
            "${o.getJSONObject("repository").getString("full_name")}: ${o.getString("path")}"
        }.ifBlank { "(Sonuç yok)" }
    }

    /**
     * Open pull requests with combined GitHub Actions check status.
     * Read-only: no merge, no dispatch. Failing check names are attached when CI is red.
     */
    suspend fun listOpenPullRequestsWithChecks(
        repo: String,
        limit: Int = 8,
    ): List<com.suarez.coder.github.OpenPullRequestWithChecks> {
        val radar = com.suarez.coder.github.GitHub { path ->
            val res = call("GET", path)
            if (res.code !in 200..299) throw ToolException("GitHub HTTP ${res.code}: ${res.body.take(180)}")
            res.body
        }
        return radar.listOpenPullRequestsWithChecks(repo, limit)
    }

    suspend fun raw(method: String, path: String, body: String?): String {
        // The model-facing github_api tool takes API paths only ("/repos/..."); full URLs are not accepted here at all.
        if (!path.trim().startsWith("/")) throw ToolException("github_api yalnızca \"/\" ile başlayan API yollarını kabul eder: $path")
        if (method.uppercase() != "GET") checkWrite("", null)
        val parsedBody: Any? = body?.takeIf { it.isNotBlank() }?.let {
            runCatching { JSONObject(it) }.getOrElse { _ -> runCatching { JSONArray(it) }.getOrElse { _ -> throw ToolException("body geçerli JSON değil") } }
        }
        val r = call(method.uppercase(), path, parsedBody)
        val text = r.body
        return "HTTP ${r.code}\n" + if (text.length > 40_000) text.take(40_000) + "\n... (kesildi, ${text.length} karakter)" else text
    }
}
