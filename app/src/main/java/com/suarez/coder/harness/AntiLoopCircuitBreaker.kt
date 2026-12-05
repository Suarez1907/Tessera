package com.suarez.coder.harness

import java.security.MessageDigest

/**
 * Tek kanonik deterministik anti-döngü devre kesicisi (\$0 maliyet):
 * 1. Araç tekrarı ([observe](tool, args)): aynı araç çağrısı art arda [limit] kez tekrarlanırsa oturumu durdurur.
 * 2. Hata-strateji müdahalesi ([observe](path, error, fileLines) / [next]): aynı (dosya, hata) çifti tekrarlanırsa
 *    strateji değiştirir (`apply_diff` -> `replace_lines`/`whole_file`) veya kilitli Mimar'dan 5 satırlık yönlendirme alır.
 */
class AntiLoopCircuitBreaker(
    private val limit: Int = DEFAULT_LIMIT,
    private val freeOnlyMode: Boolean = false,
    private val architectModel: String = "",
    private val wholeFileRewriteMaxLines: Int = 400,
    private val freeAlternativeModel: String = "",
) {
    data class Decision(val blocked: Boolean, val repeats: Int, val key: String)

    enum class Strategy { APPLY_DIFF, REPLACE_LINES, WHOLE_FILE, ASK_ARCHITECT, ESCALATE_FREE_FAMILY }

    enum class Action { NONE, SWITCH_STRATEGY, ARCHITECT_NUDGE, FREE_ALT }

    data class Nudge(val model: String, val instruction: String, val maxOut: Int = MAX_OUT, val thinking: String = THINKING)

    data class Intervention(val action: Action, val strategy: Strategy, val message: String, val nudge: Nudge? = null) {
        val isIntervention: Boolean get() = action != Action.NONE
    }

    data class NextAction(
        val strategy: Strategy,
        val promptTail: String?,
        val lockModel: Boolean,
    )

    private var lastKey: String? = null
    private var repeats = 0
    private val repeatCounts = LinkedHashMap<String, Int>()
    private val counts = LinkedHashMap<String, Int>()

    /** Araç çağrısı tekrarı kontrolü. */
    fun observe(tool: String, args: String): Decision {
        val key = fingerprint(tool, args)
        if (key == lastKey) repeats++ else { lastKey = key; repeats = 1 }
        return Decision(repeats >= limit, repeats, key)
    }

    fun reset() {
        lastKey = null
        repeats = 0
        repeatCounts.clear()
        counts.clear()
    }

    /** A new commit is a new CI observation, not a repeat of the previous `ci_wait`. */
    fun resetConsecutiveToolCalls() {
        lastKey = null
        repeats = 0
    }

    fun blockMessage(tool: String, repeats: Int): String =
        "Aynı araç çağrısı $repeats kez tekrarlandı ($tool). Döngü kesicisi durdu: " +
            "aynı yolu tekrar deneme; dosyayı yeniden oku veya farklı bir araç/kullanım seç."

    /** Deterministik sıradaki aksiyon: strateji döndürür veya freeOnlyMode/Mimar kararı verir. */
    fun next(filePath: String, errSigHash: Int, currentStrategy: Strategy, freeOnlyMode: Boolean): NextAction {
        val key = filePath.trim() + "#" + errSigHash
        val n = (repeatCounts[key] ?: 0) + 1
        repeatCounts[key] = n
        if (n < MAX_REPEATS) {
            val nextStrategy = when (currentStrategy) {
                Strategy.APPLY_DIFF -> Strategy.REPLACE_LINES
                else -> Strategy.WHOLE_FILE
            }
            return NextAction(nextStrategy, "apply_diff yerine replace_lines kullan", false)
        }
        repeatCounts[key] = 0
        return if (freeOnlyMode) {
            NextAction(Strategy.ESCALATE_FREE_FAMILY, null, false)
        } else {
            NextAction(
                Strategy.ASK_ARCHITECT,
                "Sadece 5 satırlık nokta atışı düzeltme tarif et. maxOut=400. thinking=low.",
                true,
            )
        }
    }

    fun resetRepeats(path: String) {
        val prefix = path.trim() + "#"
        repeatCounts.keys.filter { it.startsWith(prefix) }.forEach { repeatCounts.remove(it) }
    }

    /** Kilitli mimar modeli: bu kesici tarafından asla değiştirilmez. */
    val lockedArchitectModel: String get() = architectModel

    fun signature(error: String?): String {
        val normalized = (error ?: "")
            .lowercase()
            .replace(Regex(":\\d+:\\d+"), ":L:C")
            .replace(Regex("\\b\\d+\\b"), "N")
            .replace(Regex("\\s+"), " ")
            .trim()
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(12)
    }

    fun observationCount(path: String, error: String?): Int = counts[key(path, error)] ?: 0

    fun reset(path: String) {
        val prefix = path.trim() + "#"
        counts.keys.filter { it.startsWith(prefix) }.forEach { counts.remove(it) }
    }

    /** Bir hata gözlemi kaydeder ve gerekiyorsa deterministik müdahaleyi döndürür. */
    fun observe(path: String, error: String?, fileLines: Int): Intervention {
        val k = key(path, error)
        val n = (counts[k] ?: 0) + 1
        counts[k] = n
        if (n < REPEAT_THRESHOLD) return Intervention(Action.NONE, Strategy.APPLY_DIFF, "")
        if (n == REPEAT_THRESHOLD) {
            val strategy = if (fileLines <= wholeFileRewriteMaxLines) Strategy.WHOLE_FILE else Strategy.REPLACE_LINES
            val how = if (strategy == Strategy.WHOLE_FILE) "dosyanın tamamını github_write_files ile yaz"
            else "github_apply_diff yerine replace_lines kullan (start_line/end_line)"
            return Intervention(
                Action.SWITCH_STRATEGY, strategy,
                "Aynı hata üst üste 2 kez: düzenleme stratejisi değiştirildi - " + how + ".",
            )
        }
        if (freeOnlyMode) {
            val alt = freeAlternativeModel.ifBlank { "farklı bir ücretsiz model" }
            return Intervention(
                Action.FREE_ALT, Strategy.REPLACE_LINES,
                "Aynı hata " + n + " kez tekrarlandı. Ücretli mimara çıkılmaz (freeOnlyMode): " + alt +
                    " veya sadeleştirilmiş mikro-plan kullan.",
            )
        }
        val instruction = buildString {
            append("Aynı derleme hatası " + n + " kez tekrarlandı (dosya: " + path + ", imza: " + signature(error) + ").")
            append('\n').append("Hata: ").append((error ?: "").replace("\n", " ").take(200))
            append("\nEn fazla 5 satırlık nokta atışı düzeltme ver; gerekçe yazma.")
            append("\nBiçim: path + SEARCH/REPLACE ya da start_line/end_line.")
            append("\nYalnızca eksik/yanlış sembolü düzelt, başka satıra dokunma.")
        }
        val model = architectModel.ifBlank { "kilitli mimar" }
        return Intervention(
            Action.ARCHITECT_NUDGE, Strategy.REPLACE_LINES,
            "Aynı hata " + n + " kez tekrarlandı: kilitli mimar " + model + " üzerinden 5 satırlık nokta atışı talimat alınıyor.",
            Nudge(model, instruction),
        )
    }

    private fun key(path: String, error: String?): String = path.trim() + "#" + signature(error)

    companion object {
        const val DEFAULT_LIMIT = 3
        const val REPEAT_THRESHOLD = 2
        const val MAX_OUT = 400
        const val THINKING = "low"
        const val MAX_NUDGE_LINES = 5
        const val MAX_REPEATS = 2

        /** Argüman sırası aynı kalır: JSON metni olduğu gibi özetlenir. */
        fun fingerprint(tool: String, args: String): String =
            tool + "|" + args.replace("\n", " ").trim()
    }
}
