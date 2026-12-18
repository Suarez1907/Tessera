package com.suarez.coder.vps.chat

import java.util.Locale

/**
 * Deterministic checks that run before the engine proposes a coding job. The model still decides
 * routing. These checks only veto a proposal that clearly does not fit the user's message.
 */
object ConversationalChatGuards {
    /** Returns why a coding job cannot be proposed for this request, or null when it can. */
    fun codingJobRejection(request: ChatTurnRequest): String? =
        when {
            request.repo.isNullOrBlank() ->
                "No repository is selected, so no coding job can be proposed. Tell the user to select a repository."
            !isCodeChangeRequest(request.message) ->
                "The user did not ask for a code change. Answer the question instead of proposing a coding job."
            else -> null
        }

    /**
     * True when the message asks to write, change, fix, or ship code, in Turkish or English.
     * Matching ignores case and Turkish diacritics, so "düzelt" and "duzelt" both match.
     */
    fun isCodeChangeRequest(message: String): Boolean {
        val text = fold(message)
        return CODE_CHANGE_CUES.any { it.containsMatchIn(text) }
    }

    private fun fold(text: String): String =
        text.lowercase(Locale.forLanguageTag("tr")).map { DIACRITICS[it] ?: it }.joinToString("")

    private val DIACRITICS =
        mapOf('ı' to 'i', 'ğ' to 'g', 'ş' to 's', 'ç' to 'c', 'ö' to 'o', 'ü' to 'u', 'â' to 'a', 'î' to 'i', 'û' to 'u')

    private val CODE_CHANGE_CUES =
        listOf(
            // English
            Regex("\\b(fix|fixes|fixing|bug|implement|refactor|rename|patch|commit|modify|change|update|edit|write|create|add|remove|delete)\\b"),
            Regex("\\bpr\\b|pull request|merge request"),
            // Turkish stems, folded to ASCII
            Regex("\\byaz|duzelt|degistir|degisiklik|ekle|olustur|guncelle|duzenle|kaldir|gelistir|uygula|onar|tamir|kodla|cek istegi"),
            Regex("\\bsil\\b|\\bsil(in|mek|ebilir)"),
        )
}
