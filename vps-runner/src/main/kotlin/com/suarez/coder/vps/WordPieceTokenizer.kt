package com.suarez.coder.vps

import java.io.File
import java.text.Normalizer
import java.util.Locale

/**
 * BERT uyumlu, küçük harfe indiren WordPiece tokenizer'ı (all-MiniLM-L6-v2 `vocab.txt` ile).
 *
 * Adımlar: lowercase → NFD ile aksan ayırma (Mn işaretleri atılır) → boşluk ve noktalama ayrımı →
 * her kelime için en uzun-eşleşen WordPiece (`##` alt parçalar) → `[CLS] ... [SEP]`, en çok [maxLength] token.
 * Çince karakter ayrımı (CJK) bilinçli olarak yok; model İngilizce ağırlıklı kullanım için seçildi.
 */
class WordPieceTokenizer(vocab: Map<String, Int>) {

    private val vocab: Map<String, Int> = HashMap(vocab)
    private val clsId: Int
    private val sepId: Int
    private val unkId: Int

    init {
        clsId = requireToken(CLS)
        sepId = requireToken(SEP)
        unkId = requireToken(UNK)
    }

    private fun requireToken(token: String): Int =
        requireNotNull(vocab[token]) { "vocab.txt içinde $token yok" }

    /** Model girdisi: [ids], dikkat [mask] (1 = gerçek token) ve [typeIds] (hepsi 0). */
    class Encoding(val ids: LongArray, val mask: LongArray, val typeIds: LongArray)

    fun encode(text: String, maxLength: Int = DEFAULT_MAX_LENGTH): Encoding {
        require(maxLength >= 3) { "maxLength en az 3 olmalı ([CLS], bir token, [SEP])" }
        val pieceIds = basicTokenize(text)
            .flatMap { wordPiece(it) }
            .take(maxLength - 2)
            .map { vocab.getValue(it).toLong() }
        val ids = LongArray(pieceIds.size + 2)
        ids[0] = clsId.toLong()
        pieceIds.forEachIndexed { i, id -> ids[i + 1] = id }
        ids[ids.size - 1] = sepId.toLong()
        return Encoding(ids, LongArray(ids.size) { 1L }, LongArray(ids.size))
    }

    /** Kelimeyi WordPiece parçalarına böler; eşleşmeyen kelime tek [UNK] olur. */
    internal fun wordPiece(word: String): List<String> {
        if (word.length > MAX_CHARS_PER_WORD) return listOf(UNK)
        val pieces = ArrayList<String>()
        var start = 0
        while (start < word.length) {
            var end = word.length
            var match: String? = null
            while (start < end) {
                val candidate = if (start == 0) word.substring(0, end) else "##" + word.substring(start, end)
                if (vocab.containsKey(candidate)) {
                    match = candidate
                    break
                }
                end--
            }
            if (match == null) return listOf(UNK)
            pieces.add(match)
            start = end
        }
        return pieces
    }

    companion object {
        const val CLS = "[CLS]"
        const val SEP = "[SEP]"
        const val UNK = "[UNK]"
        const val DEFAULT_MAX_LENGTH = 256
        private const val MAX_CHARS_PER_WORD = 100

        /** `vocab.txt` dosyasını okur: her satır bir token, satır numarası = id. */
        fun fromVocabFile(file: File): WordPieceTokenizer {
            val vocab = HashMap<String, Int>()
            file.useLines { lines ->
                lines.forEachIndexed { index, line ->
                    val token = line.trimEnd('\r', '\n')
                    if (token.isNotEmpty() && !vocab.containsKey(token)) vocab[token] = index
                }
            }
            return WordPieceTokenizer(vocab)
        }

        /** Temel bölme: lowercase, aksan atma, boşluk ve noktalama ayrımı. */
        internal fun basicTokenize(text: String): List<String> {
            val normalized = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            val out = ArrayList<String>()
            val current = StringBuilder()
            fun flush() {
                if (current.isNotEmpty()) {
                    out.add(current.toString())
                    current.setLength(0)
                }
            }
            for (ch in normalized) {
                when {
                    Character.getType(ch) == Character.NON_SPACING_MARK.toInt() -> Unit
                    ch == '\u0000' || ch == '\uFFFD' -> Unit
                    Character.isWhitespace(ch) -> flush()
                    Character.isISOControl(ch) -> Unit
                    isPunctuation(ch) -> {
                        flush()
                        out.add(ch.toString())
                    }
                    else -> current.append(ch)
                }
            }
            flush()
            return out
        }

        private fun isPunctuation(ch: Char): Boolean {
            val cp = ch.code
            if (cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126) return true
            val type = Character.getType(ch)
            return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                type == Character.DASH_PUNCTUATION.toInt() ||
                type == Character.START_PUNCTUATION.toInt() ||
                type == Character.END_PUNCTUATION.toInt() ||
                type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.OTHER_PUNCTUATION.toInt() ||
                type == Character.MATH_SYMBOL.toInt() ||
                type == Character.CURRENCY_SYMBOL.toInt() ||
                type == Character.MODIFIER_SYMBOL.toInt() ||
                type == Character.OTHER_SYMBOL.toInt()
        }
    }
}
