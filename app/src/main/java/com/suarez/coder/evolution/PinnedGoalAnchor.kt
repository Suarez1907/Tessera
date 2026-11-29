package com.suarez.coder.evolution

/**
 * Sabit Hedef Çapası (Pinned Goal Anchor).
 *
 * `FREE_AGENT` / `FAST_SMALL` turlarında dinamik kullanıcı mesajına
 * (static prefix'i BOZMADAN) 3 satırlık sabit çapa ekler:
 *
 *   [HEDEF] ...
 *   [TAMAMLANAN] ...
 *   [ŞİMDİKİ TEK ADIM] ...
 *
 * Küçük/ücretsiz modeller uzun bağlamda hedeften sapar (goal drift).
 * Bu çapa her turda hedefi, tamamlananları ve tek sonraki adımı hatırlatır.
 * ÖNEMLİ: Yalnızca dinamik kullanıcı mesajına eklenir; statik sistem öneki
 * ve prompt önbelleği bayt bazında değişmez.
 */
class PinnedGoalAnchor {
    enum class Mode { FREE_AGENT, FAST_SMALL, OTHER }

    data class Anchor(
        val goal: String,
        val completed: String,
        val nextStep: String,
    ) {
        /** 3 satırlık sabit format. */
        fun render(): String = buildString {
            append("[HEDEF] ").append(goal.trim().ifBlank { "-" }).append('\n')
            append("[TAMAMLANAN] ").append(completed.trim().ifBlank { "-" }).append('\n')
            append("[ŞİMDİKİ TEK ADIM] ").append(nextStep.trim().ifBlank { "-" })
        }
    }

    /** Bu modda çapa eklenir mi? */
    fun applies(mode: Mode): Boolean = mode == Mode.FREE_AGENT || mode == Mode.FAST_SMALL

    /**
     * Dinamik kullanıcı mesajına çapayı ekler. Statik öneke dokunmaz.
     *
     * @param userMessage O turun dinamik kullanıcı mesajı
     * @param mode Tur modu
     * @param goal Sabit hedef (kullanıcının asıl isteği)
     * @param completed O ana kadar tamamlanan adımların kısa özeti
     * @param nextStep Atılması gereken TEK sonraki adım
     * @return Çapa eklenmiş mesaj (mode uymuyorsa mesaj aynen döner)
     */
    fun apply(
        userMessage: String,
        mode: Mode,
        goal: String,
        completed: String,
        nextStep: String,
    ): String {
        if (!applies(mode)) return userMessage
        if (userMessage.contains("[HEDEF]")) return userMessage // zaten çapa var: iki kez ekleme
        val anchor = Anchor(goal, completed, nextStep).render()
        return if (userMessage.isBlank()) anchor else userMessage.trimEnd() + "\n\n" + anchor
    }

    companion object {
        /** Sabit çapa satırlarının başlıkları (test ve doğrulama için). */
        val HEADERS = listOf("[HEDEF]", "[TAMAMLANAN]", "[ŞİMDİKİ TEK ADIM]")
    }
}
