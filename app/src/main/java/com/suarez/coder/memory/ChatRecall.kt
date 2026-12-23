package com.suarez.coder.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Base64
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finds a chat again by what it was about, also when the user remembers it in other words than those that were written.
 *
 * Tried with 42 real requests in Turkish, each looked for in other words. The right chat was among the first five 15 times
 * by words alone, 21 times with MiniLM (which knows English), 31 times with multilingual-e5-small and 36 times with
 * EmbeddingGemma 2, which does best without the words.
 */
class ChatRecall(
    /** Keeps what the model made of each message, so that it reads a message only once. */
    private val file: File,
    private val chats: () -> List<Chat>,
    /** What the user wrote in a chat, oldest first. */
    private val said: (id: String) -> List<String>,
    private val model: Model,
) {
    data class Chat(
        val id: String,
        val updatedAt: Long,
    )

    interface Model {
        /** Changes with everything that changes the vectors. Null while no model is installed and switched on. */
        fun name(): String?

        /** True for a model that finds more without the help of the words. */
        fun isBestAlone(): Boolean

        suspend fun document(text: String): FloatArray?

        suspend fun question(text: String): FloatArray?
    }

    private class Read(
        val updatedAt: Long,
        val cards: List<String>,
        val words: Map<String, Int>,
    )

    private val lock = Mutex()
    private val read = HashMap<String, Read>()
    private var vectorsOf: String? = null
    private val vectors = HashMap<String, ByteArray>()

    /** The chats that fit [query], the best first. Uses what the model has read so far and does not wait for more. */
    suspend fun find(
        query: String,
        byWordsAlone: Boolean = false,
    ): List<String> {
        val all = lock.withLock { readChats() }
        val byWords = ranks(byWords(query, all))
        val asked = model.name()?.takeUnless { byWordsAlone }?.let { withTimeoutOrNull(QUESTION_MS) { guarded { model.question(query) } } }
        val byMeaning = if (asked == null) emptyMap() else ranks(lock.withLock { byMeaning(asked, all) })
        val alone = model.isBestAlone()
        return all.keys
            .associateWith { id ->
                val meaning = byMeaning[id]
                val words = byWords[id].takeUnless { alone && meaning != null }
                listOfNotNull(meaning, words).sumOf { 1.0 / (FIRST_RANKS + it) }
            }.filterValues { it > 0 }
            .entries
            .sortedByDescending { it.value }
            .take(MAX_FOUND)
            .map { it.key }
    }

    /** Lets the model read the messages that it has not seen yet, those of the newest chats first. */
    suspend fun prepare() {
        val name = model.name() ?: return
        val missing =
            lock.withLock {
                val cards = readChats().values.sortedByDescending { it.updatedAt }.flatMap { it.cards }.distinct()
                load(name, cards)
                cards.filter { key(it) !in vectors }
            }
        for (part in missing.chunked(SAVE_EVERY)) {
            val made = ArrayList<Pair<String, ByteArray>>()
            for (card in part) made += key(card) to small(guarded { model.document(card) } ?: break)
            lock.withLock {
                if (vectorsOf != name) return
                vectors.putAll(made)
                runCatching { file.appendText(made.joinToString("") { (key, vector) -> line(key, vector) }) }
            }
            // No memory for the model, or it does not run on this phone.
            if (made.size < part.size) return
        }
    }

    private suspend fun guarded(ask: suspend () -> FloatArray?): FloatArray? =
        try {
            ask()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    // ---- what was said -------------------------------------------------------------------------------------------

    private fun readChats(): Map<String, Read> {
        val now = chats()
        read.keys.retainAll(now.mapTo(HashSet()) { it.id })
        for (chat in now) {
            if (read[chat.id]?.updatedAt == chat.updatedAt) continue
            val texts = runCatching { said(chat.id) }.getOrDefault(emptyList()).map { it.trim().take(MAX_CARD_CHARS) }.filter { it.isNotEmpty() }
            // The first message says what a chat is about, and the last ones where it went.
            val cards = (texts.take(FIRST_CARDS) + texts.drop(FIRST_CARDS).takeLast(LAST_CARDS)).filterIndexed { n, text -> n == 0 || stems(text).size >= MIN_WORDS }
            read[chat.id] = Read(chat.updatedAt, cards, texts.flatMap(::stems).groupingBy { it }.eachCount())
        }
        return now.associate { it.id to read.getValue(it.id) }
    }

    private fun byWords(
        query: String,
        all: Map<String, Read>,
    ): Map<String, Double> {
        val asked = stems(query).toSet()
        val length = all.values.sumOf { it.words.values.sum() }.toDouble() / all.size.coerceAtLeast(1)
        val rare = asked.associateWith { word -> all.values.count { word in it.words }.let { n -> ln(1 + (all.size - n + 0.5) / (n + 0.5)) } }
        return all.mapValues { (_, chat) ->
            val norm = 1.2 * (0.25 + 0.75 * chat.words.values.sum() / length.coerceAtLeast(1.0))
            asked.sumOf { word -> chat.words[word]?.let { n -> rare.getValue(word) * n * 2.2 / (n + norm) } ?: 0.0 }
        }.filterValues { it > 0 }
    }

    private fun byMeaning(
        asked: FloatArray,
        all: Map<String, Read>,
    ): Map<String, Double> {
        if (vectorsOf != model.name()) load(model.name() ?: return emptyMap(), all.values.flatMap { it.cards })
        val out = HashMap<String, Double>()
        for ((id, chat) in all) {
            chat.cards.mapNotNull { vectors[key(it)] }.filter { it.size == asked.size }.maxOfOrNull { likeness(asked, it) }?.let { out[id] = it }
        }
        return out
    }

    private fun ranks(scores: Map<String, Double>): Map<String, Int> =
        scores.entries
            .sortedByDescending { it.value }
            .withIndex()
            .associate { (rank, entry) -> entry.key to rank }

    // ---- what the model made of it -------------------------------------------------------------------------------

    /** Loads the vectors of [cards]. Those of another model or of deleted chats go. */
    private fun load(
        name: String,
        cards: List<String>,
    ) {
        if (vectorsOf == name) return
        vectors.clear()
        vectorsOf = name
        val wanted = cards.mapTo(HashSet(), ::key)
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        if (lines.firstOrNull() == name) {
            for (line in lines.drop(1)) {
                val key = line.substringBefore(' ')
                // The last line can be cut off when the app was stopped while writing it.
                if (key in wanted) runCatching { Base64.getDecoder().decode(line.substringAfter(' ')) }.onSuccess { vectors[key] = it }
            }
        }
        runCatching {
            file.absoluteFile.parentFile?.mkdirs()
            file.writeText(name + "\n" + vectors.entries.joinToString("") { line(it.key, it.value) })
        }
    }

    private fun line(
        key: String,
        vector: ByteArray,
    ) = "$key ${Base64.getEncoder().encodeToString(vector)}\n"

    private fun key(card: String): String =
        MessageDigest.getInstance("SHA-256").digest(card.toByteArray()).take(KEY_BYTES).joinToString("") { "%02x".format(it) }

    private fun small(vector: FloatArray): ByteArray {
        val largest = vector.maxOfOrNull { kotlin.math.abs(it) }?.takeIf { it > 0 } ?: 1f
        return ByteArray(vector.size) { (vector[it] / largest * SCALE).roundToInt().toByte() }
    }

    private fun likeness(
        a: FloatArray,
        b: ByteArray,
    ): Double {
        var both = 0.0
        var first = 0.0
        var second = 0.0
        for (i in a.indices) {
            both += a[i].toDouble() * b[i]
            first += a[i].toDouble() * a[i]
            second += b[i].toDouble() * b[i]
        }
        return if (first == 0.0 || second == 0.0) 0.0 else both / sqrt(first * second)
    }

    companion object {
        /** With the time that a phone needs to load the model. */
        private const val QUESTION_MS = 20_000L
        private const val MAX_FOUND = 8
        private const val MAX_CARD_CHARS = 1_000
        private const val FIRST_CARDS = 3
        private const val LAST_CARDS = 9
        private const val MIN_WORDS = 3
        private const val SAVE_EVERY = 10
        private const val FIRST_RANKS = 5
        private const val KEY_BYTES = 10
        private const val SCALE = 127f
        private const val STEM = 5
        private const val MIN_LETTERS = 3
        private val WORD = Regex("""[\p{L}\d]+""")
        private val MARKS = Regex("""\p{Mn}+""")

        /**
         * The beginnings of the words in [text]: Turkish puts its endings behind the word. Without the dots and hooks, which
         * many leave out when they type.
         */
        internal fun stems(text: String): List<String> =
            WORD
                .findAll(MARKS.replace(Normalizer.normalize(text.lowercase(java.util.Locale.ROOT), Normalizer.Form.NFD), "").replace('ı', 'i'))
                .map { it.value }
                .filter { it.length >= MIN_LETTERS }
                .map { it.take(STEM) }
                .toList()

        /** With the model that is installed on this phone. */
        fun modelOf(embeddings: OnDeviceEmbeddingManager): Model =
            object : Model {
                override fun name(): String? {
                    val unified = embeddings.state.value.unifiedModel
                    if (!unified.enabled || unified.status != OnDeviceEmbeddingManager.DownloadStatus.READY) return null
                    return embeddings.currentIndexSignature().let { "${it.modelId}:${it.dimension}" }
                }

                override fun isBestAlone(): Boolean = embeddings.activeUnifiedModelFile()?.name == OnDeviceEmbeddingManager.GEMMA2_FILE_NAME

                override suspend fun document(text: String): FloatArray? = embeddings.embedDocument(text)?.vector

                override suspend fun question(text: String): FloatArray? = embeddings.embedQuery(text)?.vector
            }
    }
}
