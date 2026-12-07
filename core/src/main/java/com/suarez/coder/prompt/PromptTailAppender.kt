package com.suarez.coder.prompt

/**
 * **Sadece Sona Eklenen Dinamik Kuyruk (Append-Only Dynamic Tail)** sarmalayıcısı.
 *
 * Tur numaraları, canlı hatalar, watchdog yönlendirmeleri ve yeni tool sonuçları yalnızca
 * mesaj listesinin EN SONUNA yeni mesaj olarak eklenir. Sistem mesajı (indeks 0) ve önceki
 * turların mesajları asla yerinde güncellenmez, kırpılmaz veya yeniden yazılmaz; bu yüzden
 * sunucu tarafı KV-cache öneki turlar arasında bayt-bayt özdeş kalır.
 *
 * [List] arayüzü salt-okunur delege edilir: dışarıdan `set`/`removeAt`/`clear` erişimi yoktur.
 * Tek yazma yolu [append] / `+=` operatörüdür.
 */
class PromptTailAppender<T> private constructor(
    private val backing: MutableList<T>,
) : List<T> by backing {

    /** Yeni mesajı yalnızca sona ekler; önceki mesajlara dokunmaz. */
    fun append(message: T): PromptTailAppender<T> {
        backing.add(message)
        return this
    }

    /** `tail += message` sözdizimi için append-only operatör. */
    operator fun plusAssign(message: T) {
        append(message)
    }

    /** O ana kadarki mesajların bağımsız kopyası (LLM isteği gövdesi için). */
    fun snapshot(): List<T> = backing.toList()

    companion object {
        fun <T> of(vararg initial: T): PromptTailAppender<T> = PromptTailAppender(initial.toMutableList())
        fun <T> empty(): PromptTailAppender<T> = PromptTailAppender(mutableListOf())
    }
}
