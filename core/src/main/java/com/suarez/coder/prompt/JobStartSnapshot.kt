package com.suarez.coder.prompt

/**
 * İş başında BİR KEZ yakalanan dondurulmuş bağlam anlık görüntüsü. Sonraki turlarda toolkit/NPU
 * ipuçları değişse bile bu görüntü yeniden üretilmez; değişimler öneke değil, yalnızca sona eklenen
 * dinamik kuyruğa (delta) yazılır. Böylece önek bayt bazında sabit kalır.
 *
 * Alanlar deterministik/sıralı olmalıdır (çağıran sıralar): [staticPrefix] sabit metin,
 * [toolkitSummary] sıralı `INSTALLED_TOOLKIT_SUMMARY`, [npuHintsBlock] sıralı+tekil NPU ipuçları.
 */
data class JobStartSnapshot(
    val staticPrefix: String,
    val toolkitSummary: String,
    val npuHintsBlock: String,
) {
    /** Önek bileşenlerinin parmak izi (telemetri/değişmezlik denetimi). */
    val sha256: String = CanonicalJson.sha256Hex(staticPrefix + "\u0000" + toolkitSummary + "\u0000" + npuHintsBlock)

    companion object {
        fun capture(
            staticPrefix: String,
            toolkitSummary: String,
            npuHintsBlock: String,
        ): JobStartSnapshot =
            JobStartSnapshot(
                staticPrefix = staticPrefix.replace("\r\n", "\n").trimEnd(),
                toolkitSummary = toolkitSummary.replace("\r\n", "\n").trimEnd(),
                npuHintsBlock = npuHintsBlock.replace("\r\n", "\n").trimEnd(),
            )
    }
}
