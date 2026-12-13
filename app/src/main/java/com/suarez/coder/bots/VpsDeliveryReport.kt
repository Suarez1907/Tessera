package com.suarez.coder.bots

import org.json.JSONObject

/** One completion card for a fire-and-forget VPS delivery. The first line is stable. */
object VpsDeliveryReport {
    const val PREFIX = "Teslimat tamamlandı"

    /** Header of a run that produced no commit and no PR (kept in sync with the runner's summary). */
    const val EMPTY_PREFIX = "Teslimat yok — değişiklik yapılmadı, PR açılmadı"

    fun isCard(text: String): Boolean = text.lineSequence().firstOrNull()?.trim().let { it == PREFIX || it == EMPTY_PREFIX }

    /** True for a card whose run changed nothing. */
    fun isEmptyDelivery(text: String): Boolean = text.lineSequence().firstOrNull()?.trim() == EMPTY_PREFIX

    fun render(json: JSONObject): String {
        val failing = buildList {
            val arr = json.optJSONArray("failingChecks") ?: return@buildList
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
        val pr = json.optString("prUrl").trim().takeIf { it.isNotBlank() && it != "null" }
        val security = json.optString("securityGate").lineSequence().map { it.trim() }.filter { it.isNotBlank() }
            .take(4).joinToString(" · ").take(240).takeIf { it.isNotBlank() }
        val delivered = pr != null || json.optString("headSha").isNotBlank()
        return buildString {
            appendLine(if (delivered) PREFIX else EMPTY_PREFIX)
            append("PR: ").appendLine(pr ?: "yok")
            append("Dal: ").appendLine(json.optString("branch").ifBlank { "yok" })
            append("Commit: ").appendLine(json.optString("headSha").ifBlank { "yok" })
            append("GitHub CI: ").appendLine(json.optString("ciStatus").ifBlank { "SKIPPED" })
            if (failing.isNotEmpty()) append("Kırmızı kontroller: ").appendLine(failing.joinToString(", "))
            append("Test: ").appendLine(json.optString("localTest").ifBlank { "yok" })
            val diffStat = json.optString("diffStat").trim().ifBlank { "yok" }
            append("Dosyalar: ").appendLine(diffStat.take(2_000))
            append("Güvenlik: ").appendLine(security?.take(180) ?: "yok")
            appendLine(json.optString("npuSavings").ifBlank { "NPU tasarrufu: yok" })
            val note = json.optString("stopNote").trim()
            if (note.isNotBlank()) append("Not: ").appendLine(note.take(500))
            val telemetry = json.optString("telemetry").trim()
            if (telemetry.isNotBlank()) append(telemetry)
        }.trimEnd()
    }

    fun prUrl(text: String): String? =
        Regex("(?m)^PR: (https://\\S+)").find(text)?.groupValues?.getOrNull(1)

    fun field(text: String, label: String): String =
        Regex("(?m)^${Regex.escape(label)}: (.+)$").find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
}
