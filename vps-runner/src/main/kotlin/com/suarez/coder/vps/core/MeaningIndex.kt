package com.suarez.coder.vps.core

import com.suarez.coder.vps.OnnxMiniLmEmbeddingBackend
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * What the files of all repositories are about, as vectors of a small language model that runs on this machine. A vector
 * belongs to the content of a file, so a repository is read once and after that only what changed. Reading happens beside
 * the jobs on one thread: a job takes what is known by then and never waits.
 *
 * With 42 requests in English, MiniLM (90 MB) helped the search no less than EmbeddingGemma 2. It needs a tenth of a second
 * for a part of a file, EmbeddingGemma 2 more than one.
 */
class MeaningIndex(
    private val store: File,
    /** The vector of a text, or null when the model cannot give one. Called from one thread at a time for files, and from jobs. */
    private val embed: (String) -> FloatArray?,
    private val log: (String) -> Unit = { System.err.println(it) },
) : AutoCloseable {
    /** The vectors of one file, its [CodeCard]s one behind the other, one byte for each number. */
    private val known: MutableMap<String, ByteArray> by lazy(::load)
    private val asked = ConcurrentHashMap.newKeySet<String>()
    private val reader =
        Executors.newSingleThreadExecutor { work ->
            Thread(work, "meaning-index").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }

    /** The index as one worktree sees it. [blobs] names the content of each file. */
    internal fun of(
        root: File,
        blobs: () -> Map<String, String>,
    ): PlaceSearch.Meaning =
        PlaceSearch.Meaning { words, paths ->
            val contents = blobs()
            val wanted = paths.mapNotNull { path -> contents[path]?.let { path to it } }
            val (read, unread) = wanted.partition { it.second in known }
            readLater(root, unread)
            val query = if (read.isEmpty()) null else embed(words)
            if (query == null) emptyMap() else read.mapNotNull { (path, blob) -> known[blob]?.let { best(query, it) }?.let { path to it } }.toMap()
        }

    /** The card of a file that fits [query] best speaks for the file. */
    private fun best(
        query: FloatArray,
        cards: ByteArray,
    ): Float? {
        if (cards.isEmpty() || cards.size % query.size != 0) return null
        return (cards.indices step query.size).maxOf { from ->
            var sum = 0f
            for (i in query.indices) sum += query[i] * cards[from + i]
            sum / SCALE
        }
    }

    /** The files are read here and now, because the worktree is gone when the job is. */
    private fun readLater(
        root: File,
        files: List<Pair<String, String>>,
    ) {
        val fresh = files.filter { asked.add(it.second) }.map { (path, blob) -> blob to CodeCard.of(path, runCatching { File(root, path).readText() }.getOrDefault("")) }
        if (fresh.isEmpty()) return
        runCatching {
            reader.execute {
                val startedAt = System.nanoTime()
                val done = LinkedHashMap<String, ByteArray>()
                for ((blob, cards) in fresh) {
                    val vectors = cards.map { runCatching { embed(it) }.getOrNull() }
                    // A model that fails is asked again for this file by the next job.
                    if (vectors.any { it == null } || Thread.currentThread().isInterrupted) asked.remove(blob) else done[blob] = packed(vectors.filterNotNull())
                    if (done.size >= SAVE_EVERY) save(done)
                }
                save(done)
                log("INFO [MeaningIndex] ${fresh.size} files read in ${TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAt)} s, ${known.size} known")
            }
        }
    }

    private fun packed(vectors: List<FloatArray>): ByteArray =
        ByteArray(vectors.sumOf { it.size }).also { bytes ->
            var i = 0
            for (vector in vectors) for (x in vector) bytes[i++] = (x * SCALE).roundToInt().coerceIn(-SCALE.toInt(), SCALE.toInt()).toByte()
        }

    /** Takes [done] in and adds it to the end of the file. */
    private fun save(done: MutableMap<String, ByteArray>) {
        if (done.isEmpty()) return
        known.putAll(done)
        runCatching {
            store.parentFile?.mkdirs()
            DataOutputStream(FileOutputStream(store, true).buffered()).use { out ->
                for ((blob, bytes) in done) {
                    out.writeUTF(blob)
                    out.writeInt(bytes.size)
                    out.write(bytes)
                }
            }
        }.onFailure { log("WARN [MeaningIndex] not saved: ${it.javaClass.simpleName}") }
        done.clear()
    }

    /** A file that was cut off in the middle of an entry, or that grew too large, starts anew. */
    private fun load(): MutableMap<String, ByteArray> {
        val found = ConcurrentHashMap<String, ByteArray>()
        if (!store.isFile) return found
        val whole =
            store.length() <= MAX_STORE_BYTES &&
                runCatching {
                    DataInputStream(store.inputStream().buffered()).use { input ->
                        while (true) {
                            input.mark(1)
                            if (input.read() < 0) break
                            input.reset()
                            val blob = input.readUTF()
                            val size = input.readInt()
                            require(size in 0..MAX_ENTRY_BYTES)
                            found[blob] = ByteArray(size).also(input::readFully)
                        }
                    }
                }.isSuccess
        if (!whole) {
            found.clear()
            store.delete()
        }
        asked += found.keys
        return found
    }

    /** For tests: waits until everything asked for has been read. */
    internal fun awaitReading() {
        reader.submit {}.get(1, TimeUnit.MINUTES)
    }

    override fun close() {
        reader.shutdownNow()
    }

    companion object {
        private const val SCALE = 127f
        private const val SAVE_EVERY = 100
        private const val MAX_STORE_BYTES = 200_000_000L
        private const val MAX_ENTRY_BYTES = 1_000_000

        /** Null when the model is not installed here. The search then goes by words alone. */
        fun onThisMachine(store: File): MeaningIndex? {
            val model = OnnxMiniLmEmbeddingBackend.sharedOrFallback() as? OnnxMiniLmEmbeddingBackend ?: return null
            return MeaningIndex(store, { text -> runCatching { runBlocking { model.embedWithModel(text, null) } }.getOrNull() })
        }
    }
}

/**
 * What a file is about, short enough for a small model: its name, its comments and the lines that declare something. The
 * bodies of functions are left out.
 */
internal object CodeCard {
    private const val MAX_CHARS = 1_000
    private const val MAX_CARDS = 3
    private const val MAX_LINE = 140
    private const val MIN_COMMENT = 25
    private const val MAX_INDENT = 4
    private val PARTS = Regex("(?<=[a-z0-9])(?=[A-Z])")
    private val MARKS = charArrayOf('/', '*', '#', ' ', '\t', '"')

    fun of(
        path: String,
        text: String,
    ): List<String> {
        val folder = path.substringBeforeLast('/', "").split('/').takeLast(2).joinToString("/")
        val head = "${path.substringAfterLast('/').substringBeforeLast('.').replace(PARTS, " ")} ($folder)\n"
        val lines = text.lines()
        val declared = SourceOutline.declarations(path, lines, withProperties = true).toHashSet()
        val cards = ArrayList<String>()
        val card = StringBuilder()
        var inComment = false
        for ((i, line) in lines.withIndex()) {
            val said = line.trim()
            if (said.startsWith("/*")) inComment = true
            val part =
                when {
                    inComment || said.startsWith("*") -> said.trim(*MARKS)
                    said.startsWith("//") || said.startsWith("# ") -> said.trim(*MARKS).takeIf { it.length > MIN_COMMENT }.orEmpty()
                    i in declared && line.length - line.trimStart().length <= MAX_INDENT -> said.trimEnd('{', ' ', '=').take(MAX_LINE)
                    else -> ""
                }
            if ("*/" in said) inComment = false
            if (part.isEmpty()) continue
            if (card.length + part.length > MAX_CHARS && card.isNotEmpty()) {
                cards += head + card
                card.clear()
                if (cards.size == MAX_CARDS) return cards
            }
            card.append(part).append('\n')
        }
        if (card.isNotEmpty() || cards.isEmpty()) cards += head + card
        return cards
    }
}
