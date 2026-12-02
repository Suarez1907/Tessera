package com.suarez.coder.memory

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import kotlin.math.min

/**
 * Saf Kotlin ONNX embedding tokenizer katmanı.
 *
 * Desteklenen formatlar:
 *  - **WordPiece** (`vocab.txt` veya `tokenizer.json` `"type": "WordPiece"`, ör. `all-MiniLM-L6-v2`)
 *  - **Unigram** (`tokenizer.json` `"type": "Unigram"`, Viterbi DP + Metaspace `'▁'`, ör. `multilingual-e5-small`)
 *  - **BPE** (`tokenizer.json` `"type": "BPE"`, ilkel açık-adresli merge tablosu, ör. `EmbeddingGemma 2`)
 *
 * Büyük (`16-31 MB`) `tokenizer.json` dosyalarını bellek taşması olmadan akış (streaming)
 * okuyucusuyla doğrudan ilkel dizilere ve sözlüğe yükler.
 */
class OnnxTokenizer private constructor(
    val kind: Kind,
    val maxSeqLength: Int,
    private val vocab: Map<String, Int>,
    private val lowercase: Boolean,
    private val stripAccents: Boolean,
    private val clsId: Int,
    private val sepId: Int,
    private val padId: Int,
    private val unkId: Int,
    private val continuationPrefix: String,
    private val useMetaspace: Boolean,
    private val unigramScores: FloatArray?,
    private val maxPieceLength: Int,
    private val bpeMerges: LongIntTable?,
    private val idToToken: Array<String?>?,
) {
    enum class Kind {
        WORD_PIECE,
        UNIGRAM,
        BPE,
    }

    data class EncodedSequence(
        val inputIds: LongArray,
        val attentionMask: LongArray,
        val tokenTypeIds: LongArray,
    )

    fun vocabSize(): Int = vocab.size

    fun encode(text: String, maxLen: Int = maxSeqLength): EncodedSequence {
        val limit = maxLen.coerceIn(4, MAX_SUPPORTED_SEQ_LEN)
        val bodyBudget = (limit - SPECIAL_TOKENS_WRAPPER_COUNT).coerceAtLeast(1)
        val clean = text.trim()

        val contentIds = if (clean.isEmpty()) {
            emptyList()
        } else {
            when (kind) {
                Kind.WORD_PIECE -> encodeWordPiece(clean, bodyBudget)
                Kind.UNIGRAM -> encodeUnigram(clean, bodyBudget)
                Kind.BPE -> encodeBpe(clean, bodyBudget)
            }
        }

        val totalLen = min(limit, contentIds.size + 2)
        val inputIds = LongArray(totalLen)
        val attentionMask = LongArray(totalLen)
        val tokenTypeIds = LongArray(totalLen)

        var pos = 0
        if (clsId >= 0) {
            inputIds[pos] = clsId.toLong()
            attentionMask[pos] = 1L
            pos++
        }
        val copyCount = min(contentIds.size, totalLen - pos - if (sepId >= 0) 1 else 0)
        for (i in 0 until copyCount) {
            inputIds[pos] = contentIds[i].toLong()
            attentionMask[pos] = 1L
            pos++
        }
        if (sepId >= 0 && pos < totalLen) {
            inputIds[pos] = sepId.toLong()
            attentionMask[pos] = 1L
            pos++
        }

        val actualIds = if (pos == totalLen) inputIds else inputIds.copyOf(pos)
        val actualMask = if (pos == totalLen) attentionMask else attentionMask.copyOf(pos)
        val actualTypes = if (pos == totalLen) tokenTypeIds else tokenTypeIds.copyOf(pos)
        return EncodedSequence(actualIds, actualMask, actualTypes)
    }

    private fun encodeWordPiece(text: String, maxBodyTokens: Int): List<Int> {
        var prepared = text
        if (lowercase) {
            prepared = prepared.lowercase()
        }
        if (stripAccents) {
            prepared = stripCombiningMarks(prepared)
        }
        val preTokens = bertPreTokenize(prepared)
        val out = ArrayList<Int>(min(maxBodyTokens, preTokens.size * 2))
        for (word in preTokens) {
            if (out.size >= maxBodyTokens) break
            if (word.length > MAX_WORDPIECE_WORD_CHARS) {
                out += unkId
                continue
            }
            var start = 0
            val subIds = ArrayList<Int>(4)
            var matchedAll = true
            while (start < word.length) {
                var end = word.length
                var foundId = -1
                while (start < end) {
                    val piece = if (start == 0) {
                        word.substring(start, end)
                    } else {
                        continuationPrefix + word.substring(start, end)
                    }
                    val id = vocab[piece]
                    if (id != null) {
                        foundId = id
                        break
                    }
                    end--
                }
                if (foundId < 0) {
                    matchedAll = false
                    break
                }
                subIds += foundId
                start = end
            }
            if (!matchedAll) {
                out += unkId
            } else {
                for (id in subIds) {
                    if (out.size >= maxBodyTokens) break
                    out += id
                }
            }
        }
        return out
    }

    private fun encodeUnigram(text: String, maxBodyTokens: Int): List<Int> {
        val scores = unigramScores ?: return emptyList()
        val normalized = normalizeSpaces(text)
        val chunks = splitMetaspaceChunks(normalized, addPrefixSpace = useMetaspace)
        val out = ArrayList<Int>(min(maxBodyTokens, chunks.size * 2))

        for (chunk in chunks) {
            if (out.size >= maxBodyTokens) break
            val n = chunk.length
            if (n == 0) continue
            val bestScore = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
            val bestBack = IntArray(n + 1) { -1 }
            val bestId = IntArray(n + 1) { unkId }
            bestScore[0] = 0.0

            for (i in 0 until n) {
                if (bestScore[i].isInfinite()) continue
                val upper = min(n, i + maxPieceLength)
                var matchedAny = false
                for (j in (i + 1)..upper) {
                    val sub = chunk.substring(i, j)
                    val id = vocab[sub]
                    if (id != null && id < scores.size) {
                        val cand = bestScore[i] + scores[id].toDouble()
                        if (cand > bestScore[j]) {
                            bestScore[j] = cand
                            bestBack[j] = i
                            bestId[j] = id
                        }
                        matchedAny = true
                    }
                }
                if (!matchedAny || bestBack[i + 1] == -1) {
                    val unkCand = bestScore[i] - 20.0
                    if (unkCand > bestScore[i + 1]) {
                        bestScore[i + 1] = unkCand
                        bestBack[i + 1] = i
                        bestId[i + 1] = unkId
                    }
                }
            }

            val reversed = ArrayList<Int>(n)
            var cur = n
            while (cur > 0) {
                val prev = bestBack[cur]
                if (prev < 0) break
                reversed += bestId[cur]
                cur = prev
            }
            for (k in reversed.indices.reversed()) {
                if (out.size >= maxBodyTokens) break
                out += reversed[k]
            }
        }
        return out
    }

    private fun encodeBpe(text: String, maxBodyTokens: Int): List<Int> {
        val merges = bpeMerges ?: return emptyList()
        val tokensTable = idToToken ?: return emptyList()
        val normalized = if (lowercase) text.lowercase() else text
        val collapsed = normalizeSpaces(normalized)
        val chunks = if (useMetaspace) {
            splitMetaspaceChunks(collapsed, addPrefixSpace = false)
        } else {
            collapsed.split(' ').filter { it.isNotEmpty() }
        }

        val out = ArrayList<Int>(min(maxBodyTokens, chunks.size * 2))
        val sym = ArrayList<Int>(32)

        for (chunk in chunks) {
            if (out.size >= maxBodyTokens) break
            val wholeId = vocab[chunk]
            if (wholeId != null) {
                out += wholeId
                continue
            }
            sym.clear()
            var idx = 0
            while (idx < chunk.length) {
                val cp = chunk.codePointAt(idx)
                val charCount = Character.charCount(cp)
                val ch = chunk.substring(idx, idx + charCount)
                val directId = vocab[ch]
                if (directId != null) {
                    sym += directId
                } else {
                    val utf8 = ch.toByteArray(StandardCharsets.UTF_8)
                    for (b in utf8) {
                        val hex = BYTE_TOKENS[b.toInt() and 0xFF]
                        sym += (vocab[hex] ?: unkId)
                    }
                }
                idx += charCount
            }

            while (sym.size >= 2) {
                var bestRank = Int.MAX_VALUE
                var bestPos = -1
                var bestMergedId = -1
                for (i in 0 until sym.size - 1) {
                    val rank = merges.get(packPair(sym[i], sym[i + 1]))
                    if (rank >= 0 && rank < bestRank) {
                        val leftStr = sym[i].takeIf { it in tokensTable.indices }?.let { tokensTable[it] }
                        val rightStr = sym[i + 1].takeIf { it in tokensTable.indices }?.let { tokensTable[it] }
                        val mergedId = if (leftStr != null && rightStr != null) vocab[leftStr + rightStr] else null
                        if (mergedId != null) {
                            bestRank = rank
                            bestPos = i
                            bestMergedId = mergedId
                        }
                    }
                }
                if (bestPos < 0 || bestMergedId < 0) break
                sym[bestPos] = bestMergedId
                sym.removeAt(bestPos + 1)
            }

            for (id in sym) {
                if (out.size >= maxBodyTokens) break
                out += id
            }
        }
        return out
    }

    internal class LongIntTable(initialCapacity: Int) {
        private val capacity = nextPowerOfTwo(initialCapacity.coerceAtLeast(16))
        private val mask = capacity - 1
        private val keys = LongArray(capacity) { EMPTY_KEY }
        private val values = IntArray(capacity)

        fun putIfAbsent(key: Long, value: Int) {
            var slot = mix64(key) and mask
            while (true) {
                val existing = keys[slot]
                if (existing == EMPTY_KEY) {
                    keys[slot] = key
                    values[slot] = value
                    return
                }
                if (existing == key) return
                slot = (slot + 1) and mask
            }
        }

        fun get(key: Long): Int {
            var slot = mix64(key) and mask
            while (true) {
                val existing = keys[slot]
                if (existing == EMPTY_KEY) return -1
                if (existing == key) return values[slot]
                slot = (slot + 1) and mask
            }
        }

        companion object {
            private const val EMPTY_KEY = -1L

            private fun nextPowerOfTwo(n: Int): Int {
                var x = n - 1
                x = x or (x shr 1)
                x = x or (x shr 2)
                x = x or (x shr 4)
                x = x or (x shr 8)
                x = x or (x shr 16)
                return (x + 1).coerceAtLeast(16)
            }

            private fun mix64(z: Long): Int {
                var x = z
                x = (x xor (x ushr 33)) * -0xae502812aa7333L
                x = (x xor (x ushr 33)) * -0x3b314601e57a13adL
                return ((x xor (x ushr 33)) ushr 32).toInt()
            }
        }
    }

    /** Bellek-dostu akışkan `tokenizer.json` okuyucusu (30+ MB JSON için sıfır DOM yükü). */
    private class StreamingTokenizerParser(reader: Reader) {
        private val br = if (reader is BufferedReader) reader else BufferedReader(reader, 64 * 1024)
        private val sb = StringBuilder(64)

        var maxSeqLength: Int = DEFAULT_MAX_SEQ_LEN
        var lowercase: Boolean = false
        var stripAccents: Boolean = false
        var useMetaspace: Boolean = false
        var continuationPrefix: String = "##"
        var modelType: String = ""
        var unkId: Int = -1
        var unkToken: String = "<unk>"
        val addedTokens = HashMap<String, Int>()
        val vocab = HashMap<String, Int>(32_768)
        var unigramScores: MutableList<Float>? = null
        var maxPieceLen: Int = 1
        var idToToken: MutableList<String?>? = null
        val mergePairs = ArrayList<Pair<Int, Int>>()

        fun parse(): OnnxTokenizer {
            expect('{')
            while (true) {
                val c = nextNonWs()
                if (c == '}'.code || c == -1) break
                if (c == ','.code) continue
                pushBackOrReadString(c)
                val key = readStringBody()
                expect(':')
                when (key) {
                    "truncation" -> parseTruncation()
                    "added_tokens" -> parseAddedTokens()
                    "normalizer" -> parseNormalizer()
                    "pre_tokenizer" -> parsePreTokenizer()
                    "model" -> parseModel()
                    else -> skipValue()
                }
            }

            for ((tok, id) in addedTokens) {
                vocab.putIfAbsent(tok, id)
            }

            val kind = when (modelType.lowercase()) {
                "unigram" -> Kind.UNIGRAM
                "bpe" -> Kind.BPE
                else -> Kind.WORD_PIECE
            }

            val clsId = when (kind) {
                Kind.WORD_PIECE -> vocab["[CLS]"] ?: addedTokens["[CLS]"] ?: 101
                Kind.UNIGRAM -> vocab["<s>"] ?: addedTokens["<s>"] ?: 0
                Kind.BPE -> vocab["<bos>"] ?: addedTokens["<bos>"] ?: vocab["<s>"] ?: 2
            }
            val sepId = when (kind) {
                Kind.WORD_PIECE -> vocab["[SEP]"] ?: addedTokens["[SEP]"] ?: 102
                Kind.UNIGRAM -> vocab["</s>"] ?: addedTokens["</s>"] ?: 2
                Kind.BPE -> vocab["<eos>"] ?: addedTokens["<eos>"] ?: vocab["</s>"] ?: 1
            }
            val padId = vocab["[PAD]"] ?: vocab["<pad>"] ?: 0
            val resolvedUnkId = if (unkId >= 0) {
                unkId
            } else {
                vocab[unkToken] ?: vocab["[UNK]"] ?: vocab["<unk>"] ?: if (kind == Kind.WORD_PIECE) 100 else 3
            }

            val scoresArr = unigramScores?.let { list ->
                FloatArray(list.size) { list[it] }
            }

            val bpeTable = if (kind == Kind.BPE && mergePairs.isNotEmpty()) {
                val cap = (mergePairs.size * 2).coerceAtLeast(64)
                LongIntTable(cap).apply {
                    for (rank in mergePairs.indices) {
                        val (a, b) = mergePairs[rank]
                        putIfAbsent(packPair(a, b), rank)
                    }
                }
            } else null

            val tokensArr = if (kind == Kind.BPE) {
                val maxId = vocab.values.maxOrNull() ?: 0
                arrayOfNulls<String>(maxId + 1).also { arr ->
                    for ((t, id) in vocab) {
                        if (id in arr.indices) arr[id] = t
                    }
                }
            } else null

            return OnnxTokenizer(
                kind = kind,
                maxSeqLength = maxSeqLength.coerceIn(16, MAX_SUPPORTED_SEQ_LEN),
                vocab = vocab,
                lowercase = lowercase,
                stripAccents = stripAccents,
                clsId = clsId,
                sepId = sepId,
                padId = padId,
                unkId = resolvedUnkId,
                continuationPrefix = continuationPrefix,
                useMetaspace = useMetaspace || kind == Kind.UNIGRAM || kind == Kind.BPE,
                unigramScores = scoresArr,
                maxPieceLength = maxPieceLen.coerceAtLeast(1),
                bpeMerges = bpeTable,
                idToToken = tokensArr,
            )
        }

        private fun parseTruncation() {
            val first = nextNonWs()
            if (first != '{'.code) {
                skipFromFirst(first)
                return
            }
            while (true) {
                val c = nextNonWs()
                if (c == '}'.code || c == -1) break
                if (c == ','.code) continue
                pushBackOrReadString(c)
                val k = readStringBody()
                expect(':')
                if (k == "max_length") {
                    readIntOrNull()?.let { maxSeqLength = it }
                } else {
                    skipValue()
                }
            }
        }

        private fun parseAddedTokens() {
            val first = nextNonWs()
            if (first != '['.code) {
                skipFromFirst(first)
                return
            }
            while (true) {
                val c = nextNonWs()
                if (c == ']'.code || c == -1) break
                if (c == ','.code) continue
                if (c != '{'.code) {
                    skipFromFirst(c)
                    continue
                }
                var id = -1
                var content: String? = null
                while (true) {
                    val ic = nextNonWs()
                    if (ic == '}'.code || ic == -1) break
                    if (ic == ','.code) continue
                    pushBackOrReadString(ic)
                    val k = readStringBody()
                    expect(':')
                    when (k) {
                        "id" -> id = readIntOrNull() ?: -1
                        "content" -> content = readStringOrNull()
                        else -> skipValue()
                    }
                }
                if (id >= 0 && content != null) {
                    addedTokens[content] = id
                }
            }
        }

        private fun parseNormalizer() {
            val first = nextNonWs()
            if (first != '{'.code) {
                skipFromFirst(first)
                return
            }
            while (true) {
                val c = nextNonWs()
                if (c == '}'.code || c == -1) break
                if (c == ','.code) continue
                pushBackOrReadString(c)
                val k = readStringBody()
                expect(':')
                when (k) {
                    "lowercase" -> lowercase = readBooleanOrNull() ?: lowercase
                    "strip_accents" -> stripAccents = readBooleanOrNull() ?: stripAccents
                    "content" -> if (readStringOrNull() == METASPACE_STR) useMetaspace = true
                    "type" -> {
                        val t = readStringOrNull()
                        if (t == "BertNormalizer") {
                            lowercase = true
                            stripAccents = true
                        } else if (t == "Lowercase") {
                            lowercase = true
                        }
                    }
                    else -> skipValue()
                }
            }
        }

        private fun parsePreTokenizer() {
            val first = nextNonWs()
            if (first != '{'.code) {
                skipFromFirst(first)
                return
            }
            while (true) {
                val c = nextNonWs()
                if (c == '}'.code || c == -1) break
                if (c == ','.code) continue
                pushBackOrReadString(c)
                val k = readStringBody()
                expect(':')
                when (k) {
                    "type" -> {
                        val t = readStringOrNull()
                        if (t == "Metaspace") useMetaspace = true
                    }
                    "replacement" -> if (readStringOrNull() == METASPACE_STR) useMetaspace = true
                    else -> skipValue()
                }
            }
        }

        private fun parseModel() {
            val first = nextNonWs()
            if (first != '{'.code) {
                skipFromFirst(first)
                return
            }
            while (true) {
                val c = nextNonWs()
                if (c == '}'.code || c == -1) break
                if (c == ','.code) continue
                pushBackOrReadString(c)
                val k = readStringBody()
                expect(':')
                when (k) {
                    "type" -> modelType = readStringOrNull().orEmpty()
                    "unk_id" -> unkId = readIntOrNull() ?: unkId
                    "unk_token" -> unkToken = readStringOrNull() ?: unkToken
                    "continuing_subword_prefix" -> continuationPrefix = readStringOrNull() ?: continuationPrefix
                    "vocab" -> parseVocab()
                    "merges" -> parseMerges()
                    else -> skipValue()
                }
            }
        }

        private fun parseVocab() {
            val first = nextNonWs()
            when (first) {
                '{'.code -> {
                    while (true) {
                        val c = nextNonWs()
                        if (c == '}'.code || c == -1) break
                        if (c == ','.code) continue
                        pushBackOrReadString(c)
                        val token = readStringBody()
                        expect(':')
                        val id = readIntOrNull()
                        if (id != null) {
                            vocab[token] = id
                            if (token.length > maxPieceLen) maxPieceLen = token.length
                        }
                    }
                }
                '['.code -> {
                    val scores = ArrayList<Float>(32_768)
                    var idx = 0
                    while (true) {
                        val c = nextNonWs()
                        if (c == ']'.code || c == -1) break
                        if (c == ','.code) continue
                        if (c != '['.code) {
                            skipFromFirst(c)
                            continue
                        }
                        expect('"')
                        val token = readStringBody()
                        expect(',')
                        val score = readFloatOrNull() ?: 0f
                        expect(']')
                        vocab[token] = idx
                        scores += score
                        if (token.length > maxPieceLen) maxPieceLen = token.length
                        idx++
                    }
                    unigramScores = scores
                }
                else -> skipFromFirst(first)
            }
        }

        private fun parseMerges() {
            val first = nextNonWs()
            if (first != '['.code) {
                skipFromFirst(first)
                return
            }
            while (true) {
                val c = nextNonWs()
                if (c == ']'.code || c == -1) break
                if (c == ','.code) continue
                when (c) {
                    '"'.code -> {
                        val entry = readStringBody()
                        val sp = entry.indexOf(' ')
                        if (sp > 0 && sp < entry.length - 1) {
                            val a = vocab[entry.substring(0, sp)]
                            val b = vocab[entry.substring(sp + 1)]
                            if (a != null && b != null) mergePairs += (a to b)
                        }
                    }
                    '['.code -> {
                        expect('"')
                        val left = readStringBody()
                        expect(',')
                        expect('"')
                        val right = readStringBody()
                        expect(']')
                        val a = vocab[left]
                        val b = vocab[right]
                        if (a != null && b != null) mergePairs += (a to b)
                    }
                    else -> skipFromFirst(c)
                }
            }
        }

        private var lookahead: Int = -2

        private fun nextChar(): Int {
            val la = lookahead
            if (la != -2) {
                lookahead = -2
                return la
            }
            return br.read()
        }

        private fun nextNonWs(): Int {
            while (true) {
                val c = nextChar()
                if (c == -1 || c > ' '.code) return c
            }
        }

        private fun expect(expected: Char) {
            val c = nextNonWs()
            if (c != expected.code) {
                error("JSON beklenen '$expected', okunan '${if (c == -1) "EOF" else c.toChar()}'")
            }
        }

        private fun pushBackOrReadString(firstChar: Int) {
            if (firstChar != '"'.code) {
                error("JSON string bekleniyordu, okunan '${firstChar.toChar()}'")
            }
        }

        private fun readStringBody(): String {
            sb.setLength(0)
            while (true) {
                val c = nextChar()
                if (c == -1 || c == '"'.code) break
                if (c == '\\'.code) {
                    when (val esc = nextChar()) {
                        '"'.code, '\\'.code, '/'.code -> sb.append(esc.toChar())
                        'b'.code -> sb.append('\b')
                        'f'.code -> sb.append('\u000C')
                        'n'.code -> sb.append('\n')
                        'r'.code -> sb.append('\r')
                        't'.code -> sb.append('\t')
                        'u'.code -> {
                            var code = 0
                            repeat(4) {
                                val h = nextChar()
                                val d = Character.digit(h, 16)
                                if (d >= 0) code = (code shl 4) or d
                            }
                            sb.append(code.toChar())
                        }
                        else -> if (esc != -1) sb.append(esc.toChar())
                    }
                } else {
                    sb.append(c.toChar())
                }
            }
            return sb.toString()
        }

        private fun readStringOrNull(): String? {
            val c = nextNonWs()
            if (c == '"'.code) return readStringBody()
            skipFromFirst(c)
            return null
        }

        private fun readNumberToken(firstChar: Int): String {
            sb.setLength(0)
            var c = firstChar
            while (c != -1 && (c in '0'.code..'9'.code || c == '-'.code || c == '+'.code ||
                    c == '.'.code || c == 'e'.code || c == 'E'.code)
            ) {
                sb.append(c.toChar())
                c = nextChar()
            }
            lookahead = c
            return sb.toString()
        }

        private fun readIntOrNull(): Int? {
            val c = nextNonWs()
            return if (c == '-'.code || c in '0'.code..'9'.code) {
                readNumberToken(c).toIntOrNull()
            } else {
                skipFromFirst(c)
                null
            }
        }

        private fun readFloatOrNull(): Float? {
            val c = nextNonWs()
            return if (c == '-'.code || c in '0'.code..'9'.code) {
                readNumberToken(c).toFloatOrNull()
            } else {
                skipFromFirst(c)
                null
            }
        }

        private fun readBooleanOrNull(): Boolean? {
            val c = nextNonWs()
            if (c == 't'.code) {
                skipLiteralRest()
                return true
            }
            if (c == 'f'.code) {
                skipLiteralRest()
                return false
            }
            skipFromFirst(c)
            return null
        }

        private fun skipLiteralRest() {
            while (true) {
                val c = nextChar()
                if (c == -1 || c !in 'a'.code..'z'.code) {
                    lookahead = c
                    return
                }
            }
        }

        private fun skipValue() {
            skipFromFirst(nextNonWs())
        }

        private fun skipFromFirst(first: Int) {
            when (first) {
                '"'.code -> readStringBody()
                '{'.code -> {
                    var depth = 1
                    while (depth > 0) {
                        val c = nextChar()
                        if (c == -1) break
                        when (c) {
                            '"'.code -> readStringBody()
                            '{'.code -> depth++
                            '}'.code -> depth--
                        }
                    }
                }
                '['.code -> {
                    var depth = 1
                    while (depth > 0) {
                        val c = nextChar()
                        if (c == -1) break
                        when (c) {
                            '"'.code -> readStringBody()
                            '['.code -> depth++
                            ']'.code -> depth--
                        }
                    }
                }
                't'.code, 'f'.code, 'n'.code -> skipLiteralRest()
                '-'.code, in '0'.code..'9'.code -> readNumberToken(first)
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_SEQ_LEN = 256
        const val MAX_SUPPORTED_SEQ_LEN = 2048
        private const val MAX_WORDPIECE_WORD_CHARS = 100
        private const val SPECIAL_TOKENS_WRAPPER_COUNT = 2
        private const val METASPACE_CHAR = '\u2581'
        private const val METASPACE_STR = "\u2581"

        private val BYTE_TOKENS: Array<String> = Array(256) { b ->
            String.format("<0x%02X>", b)
        }

        internal fun packPair(a: Int, b: Int): Long =
            (a.toLong() shl 32) or (b.toLong() and 0xFFFF_FFFFL)

        fun loadFromDirectory(dir: File, maxSeqLength: Int = DEFAULT_MAX_SEQ_LEN): OnnxTokenizer? {
            if (!dir.isDirectory) return null
            val tokJson = File(dir, "tokenizer.json").takeIf { it.isFile && it.length() > 0L }
            val vocabTxt = File(dir, "vocab.txt").takeIf { it.isFile && it.length() > 0L }
            val chosen = when {
                tokJson != null && vocabTxt != null ->
                    if (tokJson.lastModified() >= vocabTxt.lastModified()) tokJson else vocabTxt
                tokJson != null -> tokJson
                vocabTxt != null -> vocabTxt
                else -> return null
            }
            return runCatching {
                if (chosen.name.equals("vocab.txt", ignoreCase = true)) {
                    FileInputStream(chosen).use { fromVocabTxt(it, maxSeqLength = maxSeqLength) }
                } else {
                    FileInputStream(chosen).use { fromTokenizerJson(it) }
                }
            }.getOrNull()
        }

        fun fromVocabTxt(
            input: InputStream,
            lowercase: Boolean = true,
            maxSeqLength: Int = DEFAULT_MAX_SEQ_LEN,
        ): OnnxTokenizer {
            val vocab = HashMap<String, Int>(32_768)
            BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { br ->
                var idx = 0
                while (true) {
                    val line = br.readLine() ?: break
                    val tok = line.trimEnd('\r', '\n')
                    if (tok.isNotEmpty() || idx == 0) {
                        vocab[tok] = idx
                    }
                    idx++
                }
            }
            return OnnxTokenizer(
                kind = Kind.WORD_PIECE,
                maxSeqLength = maxSeqLength,
                vocab = vocab,
                lowercase = lowercase,
                stripAccents = lowercase,
                clsId = vocab["[CLS]"] ?: 101,
                sepId = vocab["[SEP]"] ?: 102,
                padId = vocab["[PAD]"] ?: 0,
                unkId = vocab["[UNK]"] ?: 100,
                continuationPrefix = "##",
                useMetaspace = false,
                unigramScores = null,
                maxPieceLength = 1,
                bpeMerges = null,
                idToToken = null,
            )
        }

        fun fromTokenizerJson(input: InputStream): OnnxTokenizer {
            InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
                return StreamingTokenizerParser(reader).parse()
            }
        }

        internal fun bertPreTokenize(text: String): List<String> {
            val out = ArrayList<String>(16)
            val current = StringBuilder()
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val charCount = Character.charCount(cp)
                when {
                    Character.isWhitespace(cp) -> {
                        if (current.isNotEmpty()) {
                            out += current.toString()
                            current.setLength(0)
                        }
                    }
                    isPunctuationOrCjk(cp) -> {
                        if (current.isNotEmpty()) {
                            out += current.toString()
                            current.setLength(0)
                        }
                        out += text.substring(i, i + charCount)
                    }
                    else -> current.appendCodePoint(cp)
                }
                i += charCount
            }
            if (current.isNotEmpty()) out += current.toString()
            return out
        }

        internal fun splitMetaspaceChunks(text: String, addPrefixSpace: Boolean): List<String> {
            val parts = text.split(' ').filter { it.isNotEmpty() }
            if (parts.isEmpty()) return emptyList()
            return parts.mapIndexed { idx, part ->
                if (idx == 0 && !addPrefixSpace) part else "$METASPACE_CHAR$part"
            }
        }

        private fun normalizeSpaces(text: String): String {
            val out = StringBuilder(text.length)
            var prevSpace = false
            for (ch in text) {
                if (ch.isWhitespace()) {
                    if (!prevSpace && out.isNotEmpty()) {
                        out.append(' ')
                        prevSpace = true
                    }
                } else {
                    out.append(ch)
                    prevSpace = false
                }
            }
            if (out.isNotEmpty() && out[out.length - 1] == ' ') {
                out.setLength(out.length - 1)
            }
            return out.toString()
        }

        private fun stripCombiningMarks(text: String): String {
            val nfd = Normalizer.normalize(text, Normalizer.Form.NFD)
            val sb = StringBuilder(nfd.length)
            for (ch in nfd) {
                if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        private fun isPunctuationOrCjk(cp: Int): Boolean {
            if ((cp in 0x4E00..0x9FFF) || (cp in 0x3400..0x4DBF) || (cp in 0xF900..0xFAFF)) return true
            if (cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126) return true
            val type = Character.getType(cp)
            return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                type == Character.DASH_PUNCTUATION.toInt() ||
                type == Character.START_PUNCTUATION.toInt() ||
                type == Character.END_PUNCTUATION.toInt() ||
                type == Character.OTHER_PUNCTUATION.toInt() ||
                type == Character.MATH_SYMBOL.toInt() ||
                type == Character.CURRENCY_SYMBOL.toInt() ||
                type == Character.OTHER_SYMBOL.toInt()
        }
    }
}
