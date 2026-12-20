package com.suarez.coder.prompt

import org.json.JSONObject

/**
 * **Sadece sona eklenen dinamik kuyruk** (Append-Only Dynamic Tail).
 *
 * İşçi mesaj listesini sarar: önek mesajları (sistem + ilk kullanıcı) iş başında dondurulur ve
 * sonraki turlarda yalnızca listenin SONUNA yeni mesaj eklenir. Önceki mesajlar asla yerinde
 * değiştirilmez, yeniden yazılmaz veya yeniden sıralanmaz; böylece sunucu tarafı KV-cache öneki
 * bayt bazında korunur.
 *
 * Salt okunur [List] arayüzü dışarıya mutasyon açmaz; tek yazma yolu [plusAssign] / [appendTurnTail]
 * ile sona eklemedir. [verify] her turda önek değişmezliğini denetler.
 */
class AppendOnlyTail private constructor(
    private val items: ArrayList<JSONObject>,
    private val prefixBytes: List<String>,
) : AbstractList<JSONObject>() {
    /**
     * P2-3 contract: callers get a copy of each message, never the stored object. A caller that edits the copy
     * cannot change the cached prefix. Edits made through the list have no effect on the tail.
     */
    override val size: Int get() = items.size

    override fun get(index: Int): JSONObject = copyOf(items[index])

    /** İş başında dondurulmuş önek mesajı sayısı (sistem + ilk kullanıcı). */
    val prefixCount: Int get() = prefixBytes.size

    /** Dondurulmuş önek bayt diziliminin parmak izi. */
    val prefixSha256: String = CanonicalJson.sha256Hex(prefixBytes.joinToString("\u0000"))

    /** Yalnızca sona ekler; önceki mesajlara dokunmaz. Savunma amaçlı kopya eklenir. */
    operator fun plusAssign(message: JSONObject) {
        items.add(JSONObject(message.toString()))
    }

    /**
     * B17: appends [message]. Appending a `user` message starts a new turn, so every assistant message before it is
     * now an older turn, and its `reasoning_content` is removed right here, once. Assistant messages in the current
     * turn keep theirs, because the tool-call round trip needs them. An older message is therefore changed only at
     * the append that ends its turn. After that its bytes never change, so the cached prefix stays stable.
     */
    fun appendStrippingOlderReasoning(message: JSONObject) {
        if (message.optString("role") == "user") {
            for (earlier in items) {
                if (earlier.optString("role") == "assistant") earlier.remove(REASONING_KEY)
            }
        }
        items.add(JSONObject(message.toString()))
    }

    /**
     * Tur numarası / canlı hata / yeni tool sonuçları gibi dinamik veriyi sona ekler.
     * Öneke değil kuyruğa yazılır; önceki mesajlar değişmez.
     */
    fun appendTurnTail(message: JSONObject): JSONObject {
        val copy = JSONObject(message.toString())
        items.add(copy)
        return copy
    }

    /** Önek değişmezliği + append-only denetimi (üretimde çökme yerine rapor). */
    fun verify(): PrefixInvariants.Report = PrefixInvariants.verify(prefixBytes, items)

    companion object {
        private const val REASONING_KEY = "reasoning_content"

        /** [prefix] mesajlarını dondurarak boş bir kuyruk oluşturur. */
        fun of(prefix: List<JSONObject>): AppendOnlyTail {
            val copies = ArrayList(prefix.map { copyOf(it) })
            // P2-3: the frozen prefix is compared on canonical JSON, so key order and formatting never count as a change.
            return AppendOnlyTail(copies, copies.map { CanonicalJson.write(it) })
        }

        /** A deep copy of [message], made from its canonical text. */
        private fun copyOf(message: JSONObject): JSONObject = JSONObject(message.toString())

        /**
         * Dinamik tur geri bildirimini taşıyan kullanıcı mesajı kurar (yalnızca sona eklenmek üzere).
         * Şablon sabittir; tur numarası ve gövde kuyrukta yer alır, öneke sızmaz.
         */
        fun buildDynamicTurnTailMessage(
            turn: Int,
            body: String,
        ): JSONObject =
            JSONObject()
                .put("role", "user")
                .put("content", "Araç çıktıları (tur #$turn):\n$body")
    }
}
