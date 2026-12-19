package com.suarez.coder.vps

/**
 * PR açıldıktan sonra işçi döngüsünün ne zaman sonlandırılacağını karar verir (P22b).
 *
 * Bir iş, yerel Gradle doğrulamasını geçip Draft PR açtıktan sonra, CI kırmızı değilse
 * tamamlandı sayılır. Bu durumda işçi döngüsü kalan tur bütçesini tüketmez; redundant araç
 * çağrıları veya son mesajsız turlar işi ERROR'a çevirmez. CI kırmızıysa (FAILED) veya durum
 * bilinmiyorsa karar değişmez ve eski davranış korunur: tur bütçesi dolunca iş hata verir.
 */
object PostPrCompletionPolicy {
    /** PR açıldıktan sonra üst üste bu kadar araç çağrısı içermeyen, son mesaj da olmayan tur gelirse iş tamamlanır. */
    const val NO_TOOL_STALL_LIMIT = 2

    /** PR açıldıktan sonra doğrulanmamış (`verified=false`) işçi turu üst sınırı. Aşılınca iş tamamlanır. */
    const val POST_PR_TURN_CAP = 10

    const val REASON_TURN_BUDGET = "turn_budget"
    const val REASON_TURN_CAP = "post_pr_turn_cap"
    const val REASON_NO_TOOL_STALL = "no_tool_stall"

    /** CI durumları: PR kırmızı değil. `GREEN`, arka planda izlenen (`BACKGROUND`) veya CI'sı olmayan (`SKIPPED`) PR. */
    private val COMPLETABLE_CI_STATUSES =
        setOf(
            VpsGitHubCiWatcher.STATUS_GREEN,
            VpsWheelJobRunner.STATUS_CI_BACKGROUND,
            VpsGitHubCiWatcher.STATUS_SKIPPED,
        )

    /**
     * Mevcut açık PR ile işi tamamlamak güvenli mi? Salt okunur ve değerlendirme (`evalOnly`) işlerinde
     * PR zaten açılmaz; böyle işler bu karara hiç girmez.
     */
    fun canCompleteWithExistingPr(
        prUrl: String?,
        ciStatus: String,
        readOnly: Boolean,
        evalOnly: Boolean,
    ): Boolean = !readOnly && !evalOnly && !prUrl.isNullOrBlank() && ciStatus.trim().uppercase() in COMPLETABLE_CI_STATUSES

    /**
     * Döngüyü durdurma nedeni. [postPrWorkerTurns] PR sonrası doğrulanmamış tur sayısı,
     * [noToolStreak] üst üste araçsız-mesajsız tur sayısı. Durdurma gerekmiyorsa null.
     */
    fun stopReason(
        postPrWorkerTurns: Int,
        noToolStreak: Int,
    ): String? =
        when {
            noToolStreak >= NO_TOOL_STALL_LIMIT -> REASON_NO_TOOL_STALL
            postPrWorkerTurns > POST_PR_TURN_CAP -> REASON_TURN_CAP
            else -> null
        }

    /** Kullanıcıya ve olaylara giden kısa Türkçe açıklama. */
    fun describe(reason: String): String =
        when (reason) {
            REASON_NO_TOOL_STALL -> "PR açıldıktan sonra işçi araç çağrısı yapmadı; açık PR korunarak iş tamamlandı."
            REASON_TURN_CAP -> "PR açıldıktan sonra $POST_PR_TURN_CAP doğrulanmamış işçi turu aşıldı; açık PR korunarak iş tamamlandı."
            else -> "İşçi tur bütçesi PR açıldıktan sonra doldu; açık PR korunarak iş tamamlandı."
        }
}
