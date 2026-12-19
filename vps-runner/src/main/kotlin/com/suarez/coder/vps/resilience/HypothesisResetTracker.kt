package com.suarez.coder.vps.resilience

import java.security.MessageDigest
import java.util.Locale

/**
 * Normalized identity of one test/compile failure: the test name or source file that failed plus a stable hash of
 * the normalized error text. Two failures with the same [FailureSignature] are the same root cause.
 */
data class FailureSignature(
    val testNameOrFile: String,
    val normalizedErrorHash: String,
) {
    /** Stable key for logs and cards: `testNameOrFile#hash`. */
    fun key(): String = "$testNameOrFile#$normalizedErrorHash"

    companion object {
        /**
         * Builds a signature from a raw error output. The text is lowercased and stripped of volatile tokens
         * (hex/uuid ids, long digit runs, timestamps, absolute paths, whitespace) before it is hashed with
         * SHA-256, so the same root cause always maps to the same hash.
         */
        fun of(
            testNameOrFile: String,
            rawError: String,
        ): FailureSignature {
            val cleaned =
                rawError
                    .lowercase(Locale.ROOT)
                    .replace(UUID_RE, "<id>")
                    .replace(TIMESTAMP_RE, "<ts>")
                    .replace(HEX_RE, "<id>")
                    .replace(LONG_DIGITS_RE, "#")
                    .replace(PATH_RE, "<path>")
                    .replace(WHITESPACE_RE, " ")
                    .trim()
            return FailureSignature(
                testNameOrFile = testNameOrFile.trim(),
                normalizedErrorHash = sha256Hex(cleaned),
            )
        }

        private fun sha256Hex(text: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private val UUID_RE = Regex("""[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}""")
        private val TIMESTAMP_RE = Regex("""\d{4}-\d{2}-\d{2}[t ]\d{2}:\d{2}(?::\d{2})?(?:\.\d+)?(?:z|[+-]\d{2}:?\d{2})?""")
        private val HEX_RE = Regex("""\b[0-9a-f]{8,}\b""")
        private val LONG_DIGITS_RE = Regex("""\d{4,}""")
        private val PATH_RE = Regex("""(?:/[\w.\-]+){2,}""")
        private val WHITESPACE_RE = Regex("""\s+""")
    }
}

/**
 * Actionable steering card emitted when the exact same test/compile failure repeats consecutively. It never aborts
 * the job; it tells the worker to step back, discard the failing approach, and test an alternative root cause.
 */
data class HypothesisResetCard(
    val repeatCount: Int,
    val failureSignature: String,
    val previousDiffSummary: String,
    val steeringPrompt: String,
)

/**
 * P21c: tracks test/compile failure signatures `(testNameOrFile, normalizedErrorHash)` across worker turns.
 *
 * When the exact same failure repeats [threshold] (default 2) times consecutively, the tracker does NOT abort the
 * job; it emits a concise [HypothesisResetCard] instructing the worker to step back, discard the failing approach,
 * and test an alternative root cause. The streak resets cleanly whenever a different error appears or tests pass.
 *
 * Gated by the `TESSERA_HYPOTHESIS_RESET=on` environment flag (default OFF). The tracker is 100% fail-open: every
 * public method swallows any exception and returns `null` (or a no-op), so it can never break the job.
 *
 * The environment lookup is injectable ([envProvider]) so unit tests stay deterministic. All methods are
 * synchronized; the tracker is safe to share across job threads.
 */
class HypothesisResetTracker(
    private val envProvider: () -> String? = { System.getenv(ENV_FLAG) },
    val threshold: Int = DEFAULT_THRESHOLD,
) {
    private val lock = Any()

    /** Last failure signature seen, plus how many times it repeated in a row. */
    private var lastSignature: FailureSignature? = null
    private var consecutive: Int = 0

    /** True when `TESSERA_HYPOTHESIS_RESET=on`; any other value (including unset) means OFF. */
    fun enabled(): Boolean =
        runCatching { envProvider()?.trim()?.equals("on", ignoreCase = true) == true }
            .getOrDefault(false)

    /**
     * Records one test/compile failure for the current worker turn. Returns a [HypothesisResetCard] when the exact
     * same failure has now repeated [threshold] times consecutively, otherwise `null`. After emitting a card the
     * streak resets so the worker is not nagged every subsequent turn. Never throws (fail-open).
     */
    fun recordFailure(
        testNameOrFile: String,
        rawError: String,
        previousDiffSummary: String = "",
    ): HypothesisResetCard? =
        runCatching {
            if (!enabled()) return null
            val signature = FailureSignature.of(testNameOrFile, rawError)
            synchronized(lock) {
                consecutive =
                    if (lastSignature == signature) {
                        consecutive + 1
                    } else {
                        lastSignature = signature
                        1
                    }
                if (consecutive < threshold) return null
                val repeat = consecutive
                resetStreak()
                HypothesisResetCard(
                    repeatCount = repeat,
                    failureSignature = signature.key(),
                    previousDiffSummary = previousDiffSummary.trim(),
                    steeringPrompt = steeringPrompt(signature, repeat),
                )
            }
        }.getOrNull()

    /**
     * Records that tests passed (or the failure was otherwise resolved): clears the consecutive streak so a later
     * repeat of the same failure must build the streak up again. Never throws (fail-open).
     */
    fun recordPass() {
        runCatching {
            synchronized(lock) { resetStreak() }
        }
    }

    /** Current consecutive repeat count for the last signature; 0 when no failure is tracked. */
    fun currentStreak(): Int = runCatching { synchronized(lock) { consecutive } }.getOrDefault(0)

    private fun resetStreak() {
        lastSignature = null
        consecutive = 0
    }

    private fun steeringPrompt(
        signature: FailureSignature,
        repeat: Int,
    ): String =
        "HYPOTHESIS RESET: the same failure in '${signature.testNameOrFile}' has now repeated $repeat times in a " +
            "row (signature ${signature.normalizedErrorHash.take(12)}). Step back: do NOT keep patching the current " +
            "approach. Discard it (revert the failing edits), re-read the failing test/compile error, and form a " +
            "different hypothesis about the root cause. Verify the new hypothesis with a minimal change before " +
            "continuing; if it fails too, try a third, structurally different approach instead of iterating."

    companion object {
        /** Environment flag name; the tracker is active only when this equals `on` (case-insensitive). */
        const val ENV_FLAG = "TESSERA_HYPOTHESIS_RESET"

        /** Consecutive identical failures that trigger a [HypothesisResetCard]. */
        const val DEFAULT_THRESHOLD = 2
    }
}
