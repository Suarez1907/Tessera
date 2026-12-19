package com.suarez.coder.council

import kotlinx.coroutines.CancellationException

/**
 * P35b: turns source lines in a Konsey message into a read-only [CouncilEvidencePack].
 *
 * A source line is one of:
 * - `kaynak: github owner/repo[@ref] [path/prefix]` (a whole repo, a folder or one file)
 * - `kaynak: pr owner/repo#123` (a pull request's diff and the full text of its changed files)
 * - a bare GitHub link: `https://github.com/o/r`, `/tree/ref/dir`, `/blob/ref/file` or `/pull/N`.
 * Every other line stays the debate topic. Nothing here writes anywhere; a source that fails to load is
 * reported in [CouncilEvidenceLoad.failures] and the others still load. There is no size cap: the
 * council reads every page (see [CouncilEvidencePacker]); only binary and generated files are skipped.
 */
sealed interface CouncilSource {
    data class Repo(val repo: String, val ref: String?, val prefix: String) : CouncilSource

    data class PullRequest(val repo: String, val number: Int) : CouncilSource
}

/** What the loader needs from GitHub; the app backs it with its own read-only client. */
interface CouncilSourceFetcher {
    /** (path, size in bytes) of every file at [ref] (default branch when null). */
    suspend fun listFiles(repo: String, ref: String?): List<Pair<String, Long>>

    suspend fun readFiles(repo: String, ref: String?, paths: List<String>): Map<String, String?>

    /** (head ref, unified diff) of the pull request. */
    suspend fun pullRequest(repo: String, number: Int): Pair<String?, String>

    /** Changed file paths of the pull request. */
    suspend fun pullRequestFiles(repo: String, number: Int): List<String>
}

data class CouncilEvidenceLoad(
    val topic: String,
    val sources: List<CouncilSource>,
    val pack: CouncilEvidencePack?,
    val failures: List<String>,
)

object CouncilEvidenceLoader {
    private val REPO = Regex("""[A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9._-]+""")
    private val KAYNAK = Regex("""^\s*(?:kaynak|source)\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val URL =
        Regex("""^\s*https://github\.com/([A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9._-]+?)(?:\.git)?(?:/(tree|blob)/([^/\s]+)(?:/(\S*))?|/pull/(\d+)\S*)?/?\s*$""")

    private val SKIP_DIRS = listOf("build/", ".git/", "node_modules/", ".gradle/", ".idea/", "dist/", "out/", "vendor/")
    private val TEXT_EXT =
        setOf(
            "kt", "kts", "java", "md", "txt", "json", "jsonl", "yml", "yaml", "toml", "xml", "gradle", "properties",
            "py", "js", "ts", "tsx", "jsx", "go", "rs", "c", "h", "cpp", "hpp", "cs", "swift", "rb", "php", "sh",
            "sql", "html", "css", "scss", "csv", "tsv", "ini", "cfg", "conf", "proto", "graphql", "dart", "lua",
        )

    /** Largest single file read; bigger blobs are almost always generated data, not code to review. */
    const val MAX_FILE_BYTES = 1_000_000L

    const val DEFAULT_TOPIC = "Ekteki inceleme materyalini incele; hataları, riskleri ve iyileştirmeleri önem sırasıyla listele."

    fun parse(message: String): Pair<String, List<CouncilSource>> {
        val sources = ArrayList<CouncilSource>()
        val topicLines = ArrayList<String>()
        for (line in message.lines()) {
            val src = parseLine(line)
            if (src != null) sources += src else topicLines += line
        }
        return topicLines.joinToString("\n").trim() to sources.distinct()
    }

    internal fun parseLine(line: String): CouncilSource? {
        URL.matchEntire(line)?.let { m ->
            val repo = m.groupValues[1]
            val pr = m.groupValues[5]
            if (pr.isNotEmpty()) return CouncilSource.PullRequest(repo, pr.toInt())
            val ref = m.groupValues[3].ifBlank { null }
            return CouncilSource.Repo(repo, ref, m.groupValues[4].trim('/'))
        }
        val body = KAYNAK.matchEntire(line)?.groupValues?.get(1)?.trim() ?: return null
        val parts = body.split(Regex("\\s+"))
        val kind = parts.firstOrNull()?.lowercase() ?: return null
        val target = parts.getOrNull(1) ?: return null
        return when (kind) {
            "github", "repo", "dosya", "klasor", "klasör" -> {
                val repo = target.substringBefore('@')
                if (!REPO.matches(repo)) return null
                val ref = target.substringAfter('@', "").ifBlank { null }
                CouncilSource.Repo(repo, ref, parts.getOrNull(2)?.trim('/').orEmpty())
            }
            "pr" -> {
                val repo = target.substringBefore('#')
                val n = target.substringAfter('#', "").toIntOrNull() ?: parts.getOrNull(2)?.trimStart('#')?.toIntOrNull()
                if (!REPO.matches(repo) || n == null) null else CouncilSource.PullRequest(repo, n)
            }
            else -> null
        }
    }

    fun isReviewable(path: String, size: Long): Boolean {
        if (size > MAX_FILE_BYTES) return false
        val p = "/" + path
        if (SKIP_DIRS.any { p.contains("/$it") }) return false
        val name = path.substringAfterLast('/')
        if (name.endsWith(".lock") || name.endsWith(".min.js")) return false
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in TEXT_EXT || name in setOf("Dockerfile", "Makefile", "LICENSE", "README")
    }

    /**
     * Loads every source and any [attachments] (name to text) into one pack. Returns a null pack when there is
     * nothing to read, so the caller keeps the plain debate.
     */
    suspend fun load(
        message: String,
        fetcher: CouncilSourceFetcher?,
        attachments: List<Pair<String, String>> = emptyList(),
        title: String = "Konsey inceleme paketi",
    ): CouncilEvidenceLoad {
        val (topic, sources) = parse(message)
        val docs = ArrayList<CouncilEvidenceDoc>()
        val failures = ArrayList<String>()
        attachments.forEach { (name, text) -> if (text.isNotBlank()) docs += CouncilEvidenceDoc("ek/$name", text) }
        for (src in sources) {
            try {
                if (fetcher == null) error("GitHub bağlı değil")
                docs += loadSource(src, fetcher)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                failures += "${label(src)}: ${e.message?.take(160) ?: e.javaClass.simpleName}"
            }
        }
        val pack = docs.distinctBy { it.path }.takeIf { it.isNotEmpty() }?.let { CouncilEvidencePack(title, it) }
        return CouncilEvidenceLoad(topic.ifBlank { DEFAULT_TOPIC }, sources, pack, failures)
    }

    fun label(src: CouncilSource): String =
        when (src) {
            is CouncilSource.Repo -> src.repo + (src.ref?.let { "@$it" } ?: "") + (if (src.prefix.isNotEmpty()) " ${src.prefix}" else "")
            is CouncilSource.PullRequest -> "${src.repo}#${src.number}"
        }

    private suspend fun loadSource(
        src: CouncilSource,
        fetcher: CouncilSourceFetcher,
    ): List<CouncilEvidenceDoc> =
        when (src) {
            is CouncilSource.Repo -> {
                val prefix = src.prefix
                val files =
                    fetcher
                        .listFiles(src.repo, src.ref)
                        .filter { (p, _) -> prefix.isEmpty() || p == prefix || p.startsWith("$prefix/") }
                        .filter { (p, size) -> p == prefix || isReviewable(p, size) }
                        .map { it.first }
                if (files.isEmpty()) error("okunacak metin dosyası bulunamadı")
                val texts = fetcher.readFiles(src.repo, src.ref, files)
                files.mapNotNull { p -> texts[p]?.let { CouncilEvidenceDoc("${src.repo}/$p", it) } }
                    .ifEmpty { error("dosyalar okunamadı") }
            }
            is CouncilSource.PullRequest -> {
                val (headRef, diff) = fetcher.pullRequest(src.repo, src.number)
                val out = ArrayList<CouncilEvidenceDoc>()
                if (diff.isNotBlank()) out += CouncilEvidenceDoc("${src.repo}#${src.number}/diff.patch", diff)
                val changed = fetcher.pullRequestFiles(src.repo, src.number).filter { isReviewable(it, 0) }
                if (changed.isNotEmpty()) {
                    val texts = runCatching { fetcher.readFiles(src.repo, headRef, changed) }.getOrDefault(emptyMap())
                    changed.forEach { p -> texts[p]?.let { out += CouncilEvidenceDoc("${src.repo}#${src.number}/$p", it) } }
                }
                out.ifEmpty { error("PR boş ya da okunamadı") }
            }
        }
}
