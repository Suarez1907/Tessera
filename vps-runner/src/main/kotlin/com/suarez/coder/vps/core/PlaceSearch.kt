package com.suarez.coder.vps.core

import java.io.File
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Finds where a request belongs that names no file and no class, such as "jobs in the queue are gone after a restart". Its
 * words are looked up in the files and in the messages of past commits, whose files then count: how people talk about a
 * part of the code stands in its history more often than in the code.
 *
 * Measured on 42 requests taken from commits of this repository, with the code and the history as they were before each and
 * put into English by Ergo: a file that had to change was among the first five 22 times, and 26 times together with
 * [Meaning].
 */
internal class PlaceSearch(
    private val root: File,
    /** Paths relative to [root], without the files git ignores. */
    private val files: () -> List<String>,
    private val git: (List<String>) -> TreeState.Result,
    private val meaning: Meaning? = null,
) {
    /** Knows what files are about beyond their words. */
    fun interface Meaning {
        /** How well files fit [words], higher is better. Files it does not know yet are missing. */
        fun scores(
            words: String,
            paths: List<String>,
        ): Map<String, Float>
    }

    class Past(
        val title: String,
        val files: List<String>,
    )

    class Found(
        /** The likeliest first. */
        val files: List<String>,
        /** Past changes with the same words, the closest first. */
        val past: List<Past>,
        val usedMeaning: Boolean = false,
    )

    /** [words] have to be in the language of the code. [from] is the newest commit that counts. */
    fun find(
        words: String,
        from: String = TreeState.HEAD,
    ): Found {
        val query = Bm25(words)
        val code = files().filter(::counts)
        if (query.isEmpty || code.isEmpty() || code.size > MAX_FILES) return Found(emptyList(), emptyList())
        val known = code.toHashSet()
        val byWords = ranked(code, query.score(code.map { query.read(nameOf(it), textOf(it)) }))

        val past = history(from)
        val close = query.score(past.map { query.read("", "${it.title} ${it.body} ${it.files.joinToString(" ") { path -> path.substringAfterLast('/') }}") })
        val nearest = close.indices.filter { close[it] > 0 }.sortedByDescending { close[it] }.take(NEAREST)
        val base = median(close)
        val byHistory = HashMap<String, Double>()
        // A commit that touched one file says more about it than one that touched twenty.
        for (i in nearest) for (path in past[i].files) if (path in known) byHistory.merge(path, (close[i] - base) / sqrt(past[i].files.size.toDouble()), Double::plus)

        val byMeaning = meaning?.let { runCatching { it.scores(words, code) }.getOrNull() }.orEmpty()
        val lists = listOf(byWords, byHistory.entries.sortedByDescending { it.value }.map { it.key }, byMeaning.entries.sortedByDescending { it.value }.map { it.key })
        return Found(together(lists), nearest.take(PAST_SHOWN).map { i -> Past(past[i].title, past[i].files.filter { it in known }) }.filter { it.files.isNotEmpty() }, byMeaning.isNotEmpty())
    }

    /** The places as text for the first message; blank when nothing fits. */
    fun describe(
        words: String,
        found: Found = find(words),
        header: String = HEADER,
    ): String {
        if (found.files.isEmpty()) return ""
        val query = Bm25(words)
        return buildString {
            append(header)
            for (path in found.files.take(FILES_SHOWN)) {
                append("\n- ").append(path)
                for (line in fittingLines(path, query)) append("\n  ").append(line)
            }
            if (found.past.isNotEmpty()) append("\nPast changes with the same words:")
            for (change in found.past) append("\n- ${change.title.take(MAX_TITLE)} (${change.files.take(PAST_FILES).joinToString(", ") { it.substringAfterLast('/') }})")
        }
    }

    /** The declarations of [path] whose names have the most words of [query], as `line|text`. */
    private fun fittingLines(
        path: String,
        query: Bm25,
    ): List<String> {
        val lines = textOf(path).lines()
        return SourceOutline
            .declarations(path, lines)
            .map { it to query.read("", lines[it]).counts.count { n -> n > 0 } }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(LINES_SHOWN)
            .sortedBy { it.first }
            .map { (i, _) -> "${i + 1}|${lines[i].trim().removeSuffix("{").trimEnd().take(MAX_LINE)}" }
    }

    private class Commit(
        val title: String,
        val body: String,
        val files: List<String>,
    )

    private val counted = HashMap<String, Boolean>()

    /** True for code that is no test. The same files come up in commit after commit. */
    private fun counts(path: String): Boolean = counted.getOrPut(path) { SourceOutline.isCode(path) && !AffectedTests.isTestPath(path) }

    /** Commits with their code files. Those with many files, such as a new format for all of them, say nothing about any. */
    private fun history(from: String): List<Commit> {
        // Looking for renames needs the content of files, which a partial clone would fetch one by one.
        val log = git(listOf("git", "log", from, "--no-merges", "--no-renames", "--name-only", "-n", "$MAX_COMMITS", "--format=%x01%s%x02%b%x03"))
        if (log.exitCode != 0) return emptyList()
        return log.output.split('\u0001').drop(1).mapNotNull { entry ->
            val message = entry.substringBefore('\u0003')
            val paths = entry.substringAfter('\u0003', "").lines().filter { it.isNotEmpty() && counts(it) }
            if (paths.size !in 1..MAX_COMMIT_FILES) null else Commit(message.substringBefore('\u0002'), message.substringAfter('\u0002', "").replace(SPACES, " ").take(MAX_BODY), paths)
        }
    }

    private fun textOf(path: String): String = File(root, path).takeIf { it.length() <= MAX_FILE_BYTES }?.let { runCatching { it.readText() }.getOrNull() }.orEmpty()

    private fun nameOf(path: String): String = "$path $path"

    private fun ranked(
        paths: List<String>,
        scores: DoubleArray,
    ): List<String> = paths.indices.filter { scores[it] > 0 }.sortedByDescending { scores[it] }.map { paths[it] }

    /** Reciprocal rank fusion: a file that several lists have near their top comes first. */
    private fun together(lists: List<List<String>>): List<String> {
        val sum = LinkedHashMap<String, Double>()
        for (list in lists) list.take(FUSED).forEachIndexed { i, path -> sum.merge(path, 1.0 / (FUSION + i), Double::plus) }
        return sum.entries.sortedByDescending { it.value }.map { it.key }
    }

    private fun median(values: DoubleArray): Double = if (values.isEmpty()) 0.0 else values.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }

    /** The usual word score, for the words of one query. A name counts by its parts: `VpsJobStore` has the words vps, job and store. */
    private class Bm25(
        query: String,
    ) {
        class Doc(
            /** How often each word of the query is in the text. */
            val counts: IntArray,
            val length: Int,
        )

        private val places = HashMap<Long, Int>()

        init {
            eachWord(query) { hash, text -> if (text() !in SMALL_WORDS) places.putIfAbsent(hash, places.size) }
        }

        val isEmpty: Boolean get() = places.isEmpty()

        fun read(
            name: String,
            text: String,
        ): Doc {
            val counts = IntArray(places.size)
            var length = 0
            for (part in listOf(name, text)) {
                eachWord(part) { hash, _ ->
                    length++
                    places[hash]?.let { counts[it]++ }
                }
            }
            return Doc(counts, length)
        }

        fun score(docs: List<Doc>): DoubleArray {
            val mean = docs.sumOf { it.length.toDouble() } / docs.size.coerceAtLeast(1)
            val rarity = DoubleArray(places.size) { w -> docs.count { it.counts[w] > 0 }.let { n -> ln(1 + (docs.size - n + 0.5) / (n + 0.5)) } }
            return DoubleArray(docs.size) { d ->
                val doc = docs[d]
                doc.counts.indices.sumOf { w -> doc.counts[w].let { n -> if (n == 0) 0.0 else rarity[w] * n * (SATURATION + 1) / (n + SATURATION * (1 - LENGTH_SHARE + LENGTH_SHARE * doc.length / mean)) } }
            }
        }

        private inline fun eachWord(
            text: String,
            found: (Long, () -> String) -> Unit,
        ) {
            var i = 0
            while (i < text.length) {
                if (!text[i].isLetterOrDigit()) {
                    i++
                    continue
                }
                val from = i
                var hash = HASH_START
                do {
                    hash = (hash xor text[i].lowercaseChar().code.toLong()) * HASH_STEP
                    i++
                } while (i < text.length && text[i].isLetterOrDigit() && !(text[i].isUpperCase() && !text[i - 1].isUpperCase()))
                if (i - from >= 2) found(hash) { text.substring(from, i).lowercase() }
            }
        }
    }

    companion object {
        const val FILES_SHOWN = 6

        /** The tool of the worker. */
        const val NAME = "find_code"
        const val FOUND = "The files that fit best, the likeliest first, with their closest declarations:"
        private const val HEADER =
            "[harness] The task names no place in the code, so its words were looked up in the files and in past changes. These files fit best. " +
                "Start with the ones that look right and do not search for them again; when none does, search on your own."
        private const val MAX_FILES = 20_000
        private const val MAX_FILE_BYTES = 2_000_000L
        private const val MAX_COMMITS = 3_000
        private const val MAX_COMMIT_FILES = 25
        private const val MAX_BODY = 300
        private const val NEAREST = 20
        private const val FUSED = 60
        private const val FUSION = 20.0
        private const val LINES_SHOWN = 3
        private const val PAST_SHOWN = 3
        private const val PAST_FILES = 4
        private const val MAX_TITLE = 120
        private const val MAX_LINE = 140
        private const val SATURATION = 1.2
        private const val LENGTH_SHARE = 0.75
        private const val HASH_START = -3750763034362895579L
        private const val HASH_STEP = 1099511628211L
        private val SPACES = Regex("""\s+""")
        private val SMALL_WORDS = "the a an and or of to in on is are be it its for from with when don not let should at by as this that if there each into while no so only very me my them they we you".split(" ").toSet()
    }
}
