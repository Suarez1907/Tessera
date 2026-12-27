package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.llm.ModelRef

/** Which model makes the films. Until the user chooses one, it is the model that works in the chat. */
class FilmModels(
    saved: String,
    private val save: (String) -> Unit,
    private val ofChat: () -> ModelRef,
    /** The models of the providers whose key is there. */
    private val usable: () -> List<ModelRef>,
    private val about: (ModelRef) -> String = { "" },
) {
    var chosen by mutableStateOf(ModelRef.parse(saved))
        private set

    val chat: ModelRef get() = ofChat()

    /** The one for the next film. */
    val next: ModelRef get() = chosen ?: ofChat()

    /** Null goes back to the model of the chat. */
    fun choose(ref: ModelRef?) {
        chosen = ref
        save(ref?.key.orEmpty())
    }

    /** What there is to choose from, the ones that made good films in our trials first. */
    fun all(search: String = ""): List<ModelRef> {
        val words = search.lowercase().split(' ').filter { it.isNotEmpty() }
        return (usable() + listOfNotNull(chosen))
            .distinctBy { it.key }
            .filter { ref -> words.all { it in ref.label.lowercase() || it in shortModel(ref.model).lowercase() } }
            .sortedByDescending(::isTried)
    }

    fun priceOf(ref: ModelRef): String = about(ref)

    companion object {
        fun isTried(ref: ModelRef): Boolean = "amazon.ergo" in ref.model
    }
}

/** What went wrong with a film, in words that say what to do about it. */
internal object FilmTrouble {
    private val STATUS = Regex("""^LLM HTTP (\d{3})\b""")

    /** Time, tokens and cost at the end of a report. */
    private val TOTALS = Regex("""\s*\([^()]*·[^()]*\$[\d.,]+\)\s*$""")
    private const val MAX_CHARS = 400

    fun inWords(
        raw: String,
        /** The model that worked on it, as far as is known. */
        model: ModelRef?,
    ): String {
        val said = raw.replace(TOTALS, "").trim()
        val who = model?.provider?.label ?: "Modelin sağlayıcısı"
        return when (STATUS.find(said)?.groupValues?.get(1)?.toInt()) {
            null -> said.take(MAX_CHARS)
            401, 403 -> "$who API anahtarını kabul etmedi, film başlamadı. Aşağıdan başka bir model seçip yeniden dene ya da anahtarı Ayarlar'dan yenile."
            402 -> "$who hesabında bakiye kalmamış. Aşağıdan başka bir model seçip yeniden dene."
            404 -> "$who ${model?.let { shortModel(it.model) } ?: "bu"} modelini bulamadı. Aşağıdan başka bir model seçip yeniden dene."
            429 -> "$who şu an daha fazla istek kabul etmiyor. Biraz sonra yeniden dene ya da aşağıdan başka bir model seç."
            in 500..599 -> "$who tarafında bir sorun var. Biraz sonra yeniden dene ya da aşağıdan başka bir model seç."
            else -> "$who isteği geri çevirdi: ${said.substringAfter(": ").take(MAX_CHARS)}"
        }
    }
}
