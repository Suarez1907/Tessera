package com.suarez.coder.vps.verify

import com.suarez.coder.mesh.FailureRootCauseExtractor

/**
 * G3: a failed Gradle verify puts [FailureRootCauseExtractor]'s short root-cause summary at the top of the
 * feedback sent to the worker. Any failure of the extractor, or an empty result, yields `null`, and the caller
 * then sends the feedback exactly as before.
 */
object RootCauseFeedback {
    const val MAX_SUMMARY_CHARS = 300

    /** Returns a summary of at most [MAX_SUMMARY_CHARS] chars, or `null` when there is nothing to summarize. */
    fun summarize(
        gradleOutput: String,
        extractor: (String) -> String = { FailureRootCauseExtractor.extract(it) },
    ): String? {
        if (gradleOutput.isBlank()) return null
        val summary = runCatching { extractor(gradleOutput) }.getOrNull() ?: return null
        return summary.trim().take(MAX_SUMMARY_CHARS).takeIf { it.isNotBlank() }
    }

    /**
     * Builds the verify-failure feedback message. With no root cause it is byte-identical to the legacy message.
     * With one, the summary comes first and the errors-first body follows; the body shrinks so the total stays
     * within [bodyLimit].
     */
    fun verifyFeedbackMessage(
        turn: Int,
        baselineNote: String,
        focusedFeedback: String,
        exemplarHint: String?,
        rootCause: String?,
        bodyLimit: Int = 6_000,
    ): String {
        val prefix = if (rootCause.isNullOrBlank()) "" else "Kök neden özeti:\n$rootCause\n\n"
        val body = focusedFeedback.take(bodyLimit - prefix.length)
        return "Doğrulama geri bildirimi (tur #$turn):\n$prefix$baselineNote\n$body" +
            (exemplarHint?.let { "\n\n$it" } ?: "")
    }
}
